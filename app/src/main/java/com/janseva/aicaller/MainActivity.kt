package com.janseva.aicaller

import android.Manifest
import android.app.DatePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.janseva.aicaller.databinding.ActivityMainBinding
import com.janseva.aicaller.databinding.DialogAddContactBinding
import com.janseva.aicaller.databinding.DialogFixReplyBinding
import com.janseva.aicaller.databinding.DialogFollowupBinding
import com.janseva.aicaller.databinding.ItemChatBubbleBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: CallStorage
    private val gemini = GeminiClient()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val contacts = mutableListOf<ContactItem>()
    private lateinit var adapter: ContactAdapter
    private var searchQuery = ""
    private var activeInterestFilter = "ALL"

    private var telephonyManager: TelephonyManager? = null
    private var telephonyCallback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var availableHindiVoices: List<Voice> = emptyList()
    private var mediaPlayer: MediaPlayer? = null
    private val ttsHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    // Live AI Talk state
    private var speechRecognizer: SpeechRecognizer? = null
    private var aiTalkActive = false
    private var isThinkingOrSpeaking = false
    private var introSpoken = false
    private var activeCustomerContext = ""
    private val chatHistory = mutableListOf<Pair<String, String>>()

    // Training Studio state
    private var trainRole = "customer" // "customer" or "owner"
    private var trainSpeakReplies = true
    private var trainIntroSpoken = false
    private var lastTrainCustomerMsg = ""
    private var lastTrainAiMsg = ""
    private val trainHistory = mutableListOf<Pair<String, String>>()
    private val trainTranscriptLines = mutableListOf<String>()
    private var dictatingForTrain = false

    // Queue state
    private var queueRunning = false
    private var activeContactId: String? = null
    private var sawOffhook = false
    private var nextCallRunnable: Runnable? = null

    private var activeDialogBinding: DialogAddContactBinding? = null

    private val csvPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCsvFromUri(uri)
    }

    private val csvExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) exportCsvToUri(uri)
    }

    private val phoneContactPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        fillDialogFromPhonebookUri(uri)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val callGranted = grants[Manifest.permission.CALL_PHONE] == true || hasPermission(Manifest.permission.CALL_PHONE)
        val stateGranted = grants[Manifest.permission.READ_PHONE_STATE] == true || hasPermission(Manifest.permission.READ_PHONE_STATE)
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true || hasPermission(Manifest.permission.RECORD_AUDIO)
        if (stateGranted) registerPhoneListener()
        refreshBluetoothStatus()
        when {
            callGranted && stateGranted && micGranted -> toast("Permissions ready!")
            callGranted && stateGranted -> toast("Phone permissions granted!")
            micGranted -> toast("Mic permission granted!")
            else -> toast("Allow Phone / Mic / Bluetooth permissions in Settings.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = CallStorage(this)
        storage.ensureLatestPrompt()
        contacts.addAll(storage.loadContacts())

        tts = try {
            TextToSpeech(this, this, "com.google.android.tts")
        } catch (_: Exception) {
            TextToSpeech(this, this)
        }
        telephonyManager = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager

        setupTabs()
        setupUi()
        setupTrainUi()
        selectTab(0)

        if (hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            registerPhoneListener()
        }
        updateHeaderKeyBadge()
        updateVoiceAndRulesBadges()
        refreshBluetoothStatus()
        updateSummary()
    }

    private fun setupTabs() {
        binding.tabAiTalk.setOnClickListener { selectTab(0) }
        binding.tabContacts.setOnClickListener { selectTab(1) }
        binding.tabTrain.setOnClickListener { selectTab(2) }
        binding.tabSettings.setOnClickListener { selectTab(3) }
    }

    private fun selectTab(index: Int) {
        binding.panelAiTalk.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.panelContacts.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.panelTrain.visibility = if (index == 2) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (index == 3) View.VISIBLE else View.GONE

        val tabs = listOf(binding.tabAiTalk, binding.tabContacts, binding.tabTrain, binding.tabSettings)
        tabs.forEachIndexed { i, tv ->
            val selected = i == index
            tv.setBackgroundResource(if (selected) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
            tv.setTextColor(if (selected) Color.WHITE else ContextCompat.getColor(this, R.color.text_secondary))
        }
        if (index == 3) refreshBluetoothStatus()
    }

    private fun setupUi() {
        binding.etApiKey.setText(storage.apiKey)
        binding.etModel.setText(storage.primaryModel)
        binding.etDelaySec.setText(storage.delaySeconds.toString())
        binding.etTtsUrl.setText(storage.ttsServerUrl)
        binding.etTtsToken.setText(storage.ttsServerToken)
        binding.etSystemPrompt.setText(storage.systemPrompt)

        binding.swTwoPhoneMode.isChecked = storage.twoPhoneMode
        binding.swTwoPhoneMode.setOnCheckedChangeListener { _, checked ->
            storage.twoPhoneMode = checked
            updateKeepScreenOn()
            toast(
                if (checked) "2-Phone Mode ON (Screen Awake + 350ms Echo Guard)"
                else "2-Phone Mode OFF"
            )
        }

        binding.swDetailedMode.isChecked = storage.detailedReplyMode
        binding.swDetailedMode.setOnCheckedChangeListener { _, checked ->
            storage.detailedReplyMode = checked
            updateVoiceAndRulesBadges()
            toast(
                if (checked) "Full Detail Human Replies ON"
                else "Short Replies ON"
            )
        }

        binding.swBluetoothAudio.isChecked = storage.bluetoothAudioEnabled
        binding.swBluetoothAudio.setOnCheckedChangeListener { _, checked ->
            storage.bluetoothAudioEnabled = checked
            if (checked) {
                ensureBluetoothPermissionIfNeeded()
                applyBluetoothAudioRouting(true)
            } else {
                applyBluetoothAudioRouting(false)
            }
            refreshBluetoothStatus()
        }

        binding.btnRefreshBt.setOnClickListener {
            ensureBluetoothPermissionIfNeeded()
            refreshBluetoothStatus()
        }
        binding.btnOpenBtSettings.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .onFailure { toast("Could not open Bluetooth settings.") }
        }
        binding.btnSyncRulesLaptop.setOnClickListener { syncRulesToLaptop() }

        updateTonePresetButtons()
        binding.btnToneWarm.setOnClickListener { setVoicePreset("warm") }
        binding.btnToneCalm.setOnClickListener { setVoicePreset("calm") }
        binding.btnToneFast.setOnClickListener { setVoicePreset("fast") }

        binding.btnPresetMadhur.setOnClickListener {
            binding.etTtsUrl.setText("http://127.0.0.1:8000")
            binding.etTtsToken.setText("")
            saveSettingsFromInputs()
            updateVoiceAndRulesBadges()
            speakAiReply(
                "हैलो जी, यह USB के माध्यम से मधुर और स्वाभाविक हिंदी आवाज़ का टेस्ट है। अब आवाज़ बिल्कुल साफ़ आ रही होगी।",
                resumeListeningAfter = false
            )
        }

        binding.btnPresetPhoneVoice.setOnClickListener {
            binding.etTtsUrl.setText("")
            binding.etTtsToken.setText("")
            saveSettingsFromInputs()
            updateVoiceAndRulesBadges()
            applyVoicePresetToTts()
            speakAiReply(
                "जी बिल्कुल, यह फोन की Google HD हिंदी आवाज़ का टेस्ट है। आराम से बात सुनकर बताइए कैसी लग रही है।",
                resumeListeningAfter = false
            )
        }

        binding.btnPreviewVoice.setOnClickListener {
            saveSettingsFromInputs()
            updateVoiceAndRulesBadges()
            applyVoicePresetToTts()
            speakAiReply(
                "हैलो जी, मैं जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहा हूँ। देखिए, अब मैं आराम से और इंसान जैसी साफ़ भाषा में बात करूँगा।",
                resumeListeningAfter = false
            )
        }

        binding.btnResetPrompt.setOnClickListener {
            val fresh = storage.resetSystemPromptToDefault()
            binding.etSystemPrompt.setText(fresh)
            toast("Default v1.7.0 prompt restored!")
        }

        binding.chipPmAwas.setOnClickListener { speakQuickScript("PM Awas Docs", CallStorage.SCRIPT_PM_AWAS_DOCS) }
        binding.chipEligibility.setOnClickListener { speakQuickScript("Jodhpur Eligibility", CallStorage.SCRIPT_ELIGIBILITY) }
        binding.chipScholarship.setOnClickListener { speakQuickScript("Scholarship Docs", CallStorage.SCRIPT_SCHOLARSHIP_DOCS) }
        binding.chipAddress.setOnClickListener { speakQuickScript("Office Address", CallStorage.SCRIPT_ADDRESS) }
        binding.chipRecall.setOnClickListener { speakQuickScript("Recall Follow-up", CallStorage.SCRIPT_RECALL) }

        adapter = ContactAdapter(
            items = contacts,
            onCallNow = { item -> startSingleCall(item) },
            onFollowUp = { item -> showFollowUpDialog(item) },
            onToggleSkip = { item ->
                item.status = if (item.status == CallStatus.SKIPPED) CallStatus.PENDING else CallStatus.SKIPPED
                persistAndRefresh()
            },
            onToggleDnd = { item ->
                item.status = if (item.status == CallStatus.DND) CallStatus.PENDING else CallStatus.DND
                persistAndRefresh()
            },
            onPreviewGemini = { item -> generateAndPreviewScript(item, speakPreview = true) },
            onDelete = { item ->
                contacts.removeAll { it.id == item.id }
                persistAndRefresh()
                toast("Removed ${item.name}")
            }
        )
        binding.rvContacts.layoutManager = LinearLayoutManager(this)
        binding.rvContacts.adapter = adapter

        binding.filterAll.setOnClickListener { setInterestFilter("ALL") }
        binding.filterInterested.setOnClickListener { setInterestFilter("INTERESTED") }
        binding.filterToday.setOnClickListener { setInterestFilter("TODAY") }
        binding.filterCallback.setOnClickListener { setInterestFilter("CALLBACK") }
        binding.filterNotInt.setOnClickListener { setInterestFilter("NOT_INTERESTED") }

        binding.etSearchContacts.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyContactFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnSaveSettings.setOnClickListener {
            saveSettingsFromInputs()
            updateHeaderKeyBadge()
            updateVoiceAndRulesBadges()
            toast("Settings saved!")
        }

        binding.btnAddContact.setOnClickListener { showAddContactDialog() }
        binding.btnQuickAddContact.setOnClickListener {
            selectTab(1)
            showAddContactDialog()
        }

        binding.btnImportCsv.setOnClickListener {
            csvPicker.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel"))
        }

        binding.btnExportCsv.setOnClickListener {
            if (contacts.isEmpty()) {
                toast("No contacts to export.")
            } else {
                csvExporter.launch("call_results.csv")
            }
        }

        binding.btnStartQueue.setOnClickListener {
            saveSettingsFromInputs()
            if (!ensurePhonePermissions()) return@setOnClickListener
            if (contacts.none { it.status == CallStatus.PENDING }) {
                toast("No PENDING contacts. Tap '+ Add Contact' or import CSV.")
                return@setOnClickListener
            }
            queueRunning = true
            updateSummary()
            scheduleNextCall(delayMs = 300L)
        }

        binding.btnPauseQueue.setOnClickListener {
            queueRunning = false
            cancelScheduledCall()
            toast("Queue paused.")
            updateSummary()
        }

        binding.btnResetPending.setOnClickListener {
            queueRunning = false
            cancelScheduledCall()
            for (c in contacts) {
                if (c.status != CallStatus.DND) {
                    c.status = CallStatus.PENDING
                    c.lastError = ""
                }
            }
            persistAndRefresh()
            toast("Reset non-DND contacts to PENDING.")
        }

        binding.btnStartAiTalk.setOnClickListener {
            saveSettingsFromInputs()
            updateHeaderKeyBadge()
            updateVoiceAndRulesBadges()
            if (!ensureMicPermission()) return@setOnClickListener
            if (storage.apiKey.isBlank()) {
                selectTab(3)
                toast("Paste & Save your Gemini API Key first!")
                return@setOnClickListener
            }
            startAiTalkLoop()
        }

        binding.btnStopAiTalk.setOnClickListener {
            stopAiTalkLoop()
            binding.tvAiStateBadge.text = "STOPPED"
            toast("AI Talk stopped.")
        }

        binding.btnClearChat.setOnClickListener {
            stopAiTalkLoop()
            chatHistory.clear()
            introSpoken = false
            activeCustomerContext = ""
            binding.llChatBubbles.removeAllViews()
            binding.tvChatEmpty.visibility = View.VISIBLE
            binding.llChatBubbles.addView(binding.tvChatEmpty)
            binding.tvActiveCustomerBanner.text = "Customer ka naam likhein aur Start AI Talk dabayein."
            binding.tvAiStateBadge.text = "READY"
        }
    }

    // =========================================================================
    // TRAINING STUDIO (As Customer / As Owner + Rule Extraction)
    // =========================================================================

    private fun setupTrainUi() {
        updateTrainRoleButtons()

        binding.btnRoleCustomer.setOnClickListener {
            trainRole = "customer"
            updateTrainRoleButtons()
        }
        binding.btnRoleOwner.setOnClickListener {
            trainRole = "owner"
            updateTrainRoleButtons()
        }

        binding.btnTrainSend.setOnClickListener {
            val text = binding.etTrainInput.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) return@setOnClickListener
            binding.etTrainInput.setText("")
            submitTrainingMessage(text)
        }

        binding.btnTrainMic.setOnClickListener {
            if (!ensureMicPermission()) return@setOnClickListener
            startTrainDictation()
        }

        binding.chipFixLast.setOnClickListener { showFixLastReplyDialog() }
        binding.chipExtractRules.setOnClickListener { extractRulesFromTrainChat() }
        binding.chipViewRules.setOnClickListener { showViewEditRulesDialog() }
        binding.chipSpeakTrain.setOnClickListener {
            trainSpeakReplies = !trainSpeakReplies
            binding.chipSpeakTrain.text = if (trainSpeakReplies) "Speak: ON" else "Speak: OFF"
        }
        binding.chipClearTrain.setOnClickListener {
            trainHistory.clear()
            trainTranscriptLines.clear()
            trainIntroSpoken = false
            lastTrainCustomerMsg = ""
            lastTrainAiMsg = ""
            binding.llTrainBubbles.removeAllViews()
            binding.tvTrainEmpty.visibility = View.VISIBLE
            binding.llTrainBubbles.addView(binding.tvTrainEmpty)
            toast("Training chat cleared (saved rules safe!).")
        }
    }

    private fun updateTrainRoleButtons() {
        val asCustomer = trainRole == "customer"
        if (asCustomer) {
            binding.btnRoleCustomer.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_emerald_dark))
            binding.btnRoleCustomer.setTextColor(Color.WHITE)
            binding.btnRoleOwner.setBackgroundColor(Color.TRANSPARENT)
            binding.btnRoleOwner.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            binding.etTrainInput.hint = "Customer bankar sawaal likhein..."
        } else {
            binding.btnRoleOwner.setBackgroundColor(Color.parseColor("#B45309"))
            binding.btnRoleOwner.setTextColor(Color.WHITE)
            binding.btnRoleCustomer.setBackgroundColor(Color.TRANSPARENT)
            binding.btnRoleCustomer.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.etTrainInput.hint = "Owner instruction / sahi jawab likhein..."
        }
    }

    private fun submitTrainingMessage(text: String) {
        saveSettingsFromInputs()
        if (storage.apiKey.isBlank()) {
            selectTab(3)
            toast("Paste & Save your Gemini API Key first!")
            return
        }

        if (trainRole == "owner") {
            addBubbleTo(binding.llTrainBubbles, binding.svTrainChat, binding.tvTrainEmpty, "owner", text, "Owner Teaching")
            trainTranscriptLines.add("Owner (Correction/Rule): $text")
            lifecycleScope.launch {
                val distilled = gemini.distillOwnerRule(
                    apiKey = storage.apiKey,
                    primaryModel = storage.primaryModel,
                    lastCustomerMsg = lastTrainCustomerMsg,
                    lastAiMsg = lastTrainAiMsg,
                    ownerInstruction = text
                )
                val finalRule = if (distilled.ok && distilled.text.isNotBlank()) distilled.text else text
                storage.appendLearnedRule(finalRule)
                updateVoiceAndRulesBadges()
                addBubbleTo(
                    binding.llTrainBubbles,
                    binding.svTrainChat,
                    binding.tvTrainEmpty,
                    "ai",
                    "Rule saved (#${storage.getLearnedRulesList().size}): $finalRule",
                    "Saved to Gemini"
                )
                toast("Owner rule saved!")
            }
            return
        }

        // Customer role-play turn
        lastTrainCustomerMsg = text
        addBubbleTo(binding.llTrainBubbles, binding.svTrainChat, binding.tvTrainEmpty, "user", text, "Customer (Test)")
        trainTranscriptLines.add("Customer: $text")
        trainHistory.add("user" to text)
        while (trainHistory.size > 18) trainHistory.removeAt(0)

        lifecycleScope.launch {
            val res = gemini.generateReply(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                systemPrompt = storage.buildEffectivePrompt(),
                history = trainHistory.toList(),
                customerContext = "Training simulation chat at Jan Seva Kendra e-Mitra with customer role-play.",
                alreadyIntroduced = trainIntroSpoken,
                detailedMode = storage.detailedReplyMode,
                hasCustomRules = storage.learnedRules.isNotBlank()
            )
            trainIntroSpoken = true
            lastTrainAiMsg = res.text
            trainHistory.add("model" to res.text)
            while (trainHistory.size > 18) trainHistory.removeAt(0)
            trainTranscriptLines.add("AI: ${res.text}")
            addBubbleTo(binding.llTrainBubbles, binding.svTrainChat, binding.tvTrainEmpty, "ai", res.text, "AI Reply (Tap Fix if wrong)")
            if (trainSpeakReplies) {
                speakAiReply(res.text, resumeListeningAfter = false)
            }
        }
    }

    private fun startTrainDictation() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition unavailable on this phone.")
            return
        }
        ensureRecognizerReady()
        dictatingForTrain = true
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        toast("Speak now in Hindi...")
        runCatching { speechRecognizer?.startListening(intent) }
    }

    private fun showFixLastReplyDialog() {
        if (lastTrainAiMsg.isBlank()) {
            toast("Send at least 1 Customer message first so you can fix the AI reply.")
            return
        }
        val db = DialogFixReplyBinding.inflate(layoutInflater)
        db.tvDialogTitle.text = "Fix Last AI Reply"
        db.tvDialogSubtitle.text = "AI ne bola:\n\"$lastTrainAiMsg\"\n\nNeeche likhein ki asli Owner (aap) kaise jawab dete:"
        db.etDialogInput.hint = "e.g. जी बिल्कुल, आराम से बताता हूँ..."
        db.btnDialogSave.text = "Save as Rule"

        val dialog = AlertDialog.Builder(this).setView(db.root).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        db.btnDialogCancel.setOnClickListener { dialog.dismiss() }
        db.btnDialogSave.setOnClickListener {
            val better = db.etDialogInput.text?.toString()?.trim().orEmpty()
            if (better.isEmpty()) {
                db.etDialogInput.error = "Write how AI should reply"
                return@setOnClickListener
            }
            dialog.dismiss()
            trainTranscriptLines.add("Owner (Fixed AI Reply): $better")
            addBubbleTo(binding.llTrainBubbles, binding.svTrainChat, binding.tvTrainEmpty, "owner", "Fix: $better", "Owner Correction")
            lifecycleScope.launch {
                val res = gemini.distillOwnerRule(
                    apiKey = storage.apiKey,
                    primaryModel = storage.primaryModel,
                    lastCustomerMsg = lastTrainCustomerMsg,
                    lastAiMsg = lastTrainAiMsg,
                    ownerInstruction = better
                )
                val rule = if (res.ok && res.text.isNotBlank()) res.text else better
                storage.appendLearnedRule(rule)
                updateVoiceAndRulesBadges()
                addBubbleTo(
                    binding.llTrainBubbles,
                    binding.svTrainChat,
                    binding.tvTrainEmpty,
                    "ai",
                    "Updated Rule #${storage.getLearnedRulesList().size}: $rule",
                    "Rule Learned"
                )
                toast("Fixed & saved as Gemini rule!")
            }
        }
        dialog.show()
    }

    private fun extractRulesFromTrainChat() {
        if (trainTranscriptLines.isEmpty()) {
            toast("Chat a bit in Train tab first (Customer / Owner).")
            return
        }
        if (storage.apiKey.isBlank()) {
            toast("Paste & Save Gemini API Key first.")
            return
        }
        toast("Extracting rules with Gemini...")
        lifecycleScope.launch {
            val res = gemini.extractTrainingRules(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                trainingTranscript = trainTranscriptLines.joinToString("\n"),
                existingRules = storage.learnedRules
            )
            if (!res.ok || res.text.isBlank()) {
                toast("Rule extraction failed: ${res.error.ifBlank { "empty" }}")
                return@launch
            }
            showViewEditRulesDialog(prefilledRules = res.text, title = "Review & Save Extracted Rules")
        }
    }

    private fun showViewEditRulesDialog(
        prefilledRules: String? = null,
        title: String = "Learned Gemini Rules"
    ) {
        val db = DialogFixReplyBinding.inflate(layoutInflater)
        db.tvDialogTitle.text = title
        db.tvDialogSubtitle.text = "Ye saare rules AI Talk, Opening Scripts, aur Train chat mein automatic lagte hain."
        db.etDialogInput.setText(prefilledRules ?: storage.learnedRules)
        db.etDialogInput.hint = "1. ...\n2. ..."
        db.etDialogInput.minLines = 7
        db.btnDialogSave.text = "Save Rules"
        db.btnDialogExtra.visibility = View.VISIBLE
        db.btnDialogExtra.text = "Clear All"

        val dialog = AlertDialog.Builder(this).setView(db.root).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        db.btnDialogExtra.setOnClickListener {
            storage.learnedRules = ""
            updateVoiceAndRulesBadges()
            dialog.dismiss()
            toast("All learned rules cleared.")
        }
        db.btnDialogCancel.setOnClickListener { dialog.dismiss() }
        db.btnDialogSave.setOnClickListener {
            storage.learnedRules = db.etDialogInput.text?.toString()?.trim().orEmpty()
            updateVoiceAndRulesBadges()
            dialog.dismiss()
            toast("Saved ${storage.getLearnedRulesList().size} active rules!")
        }
        dialog.show()
    }

    // =========================================================================
    // VOICE TONE + BLUETOOTH HFP + LAPTOP SYNC
    // =========================================================================

    private fun setVoicePreset(preset: String) {
        storage.voicePreset = preset
        updateTonePresetButtons()
        applyVoicePresetToTts()
        updateVoiceAndRulesBadges()
        toast("Voice style: ${preset.replaceFirstChar { it.uppercase() }}")
    }

    private fun updateTonePresetButtons() {
        val active = storage.voicePreset
        val map = listOf(
            "warm" to binding.btnToneWarm,
            "calm" to binding.btnToneCalm,
            "fast" to binding.btnToneFast
        )
        for ((key, tv) in map) {
            val isSel = active == key
            tv.setBackgroundResource(if (isSel) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
            tv.setTextColor(if (isSel) Color.WHITE else ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun applyVoicePresetToTts() {
        val engine = tts ?: return
        when (storage.voicePreset) {
            "calm" -> {
                engine.setSpeechRate(0.89f)
                engine.setPitch(0.93f)
            }
            "fast" -> {
                engine.setSpeechRate(1.04f)
                engine.setPitch(0.98f)
            }
            else -> { // "warm" default — calmer, less robotic Hindi prosody
                engine.setSpeechRate(0.96f)
                engine.setPitch(0.94f)
            }
        }
    }

    private fun ensureBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            permissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
        }
    }

    private fun findConnectedBluetoothAudioDevice(): AudioDeviceInfo? {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return null
        return runCatching {
            val devs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.availableCommunicationDevices
            } else {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            }
            devs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }.getOrNull()
    }

    private fun refreshBluetoothStatus() {
        val btDev = findConnectedBluetoothAudioDevice()
        if (btDev != null) {
            val name = btDev.productName?.toString().orEmpty().ifBlank { "Bluetooth Audio Device" }
            val routeTag = if (storage.bluetoothAudioEnabled) "ROUTING ON" else "Paired"
            binding.tvBtStatus.text = "Connected: $name ($routeTag)"
            binding.tvBtStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.tvBtHeaderPill.text = if (storage.bluetoothAudioEnabled) "BT ON" else "BT READY"
            binding.tvBtHeaderPill.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            binding.tvBtStatus.text = "No Bluetooth audio device connected. Pair headset / laptop BT dongle first."
            binding.tvBtStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvBtHeaderPill.text = "BT OFF"
            binding.tvBtHeaderPill.setTextColor(Color.parseColor("#CBD5E1"))
        }
    }

    @Suppress("DEPRECATION")
    private fun applyBluetoothAudioRouting(enable: Boolean) {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enable) {
                    val bt = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                    if (bt != null) {
                        am.mode = AudioManager.MODE_IN_COMMUNICATION
                        am.setCommunicationDevice(bt)
                    }
                } else {
                    am.clearCommunicationDevice()
                    am.mode = AudioManager.MODE_NORMAL
                }
            } else {
                if (enable) {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                } else {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
            }
        }
    }

    private fun syncRulesToLaptop() {
        saveSettingsFromInputs()
        val baseUrl = storage.ttsServerUrl.ifBlank { "http://127.0.0.1:8000" }.trimEnd('/').removeSuffix("/tts")
        val fullPrompt = storage.buildEffectivePrompt()
        toast("Syncing rules to laptop...")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val payload = JSONObject().put("prompt", fullPrompt).toString()
                    val req = Request.Builder()
                        .url("$baseUrl/api/system-prompt")
                        .put(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    ttsHttp.newCall(req).execute().use { resp ->
                        resp.isSuccessful to "HTTP ${resp.code}"
                    }
                } catch (e: Exception) {
                    false to (e.message ?: "unreachable")
                }
            }
            if (result.first) {
                toast("Rules synced to laptop ($baseUrl)!")
            } else {
                toast("Laptop sync failed (${result.second}). Check USB adb reverse or Wi-Fi URL.")
            }
        }
    }

    // =========================================================================
    // LIVE AI TALK + BUBBLES
    // =========================================================================

    private fun speakQuickScript(label: String, text: String) {
        saveSettingsFromInputs()
        updateVoiceAndRulesBadges()
        addBubbleTo(binding.llChatBubbles, binding.svTranscript, binding.tvChatEmpty, "ai", text, label)
        chatHistory.add("model" to text)
        while (chatHistory.size > 18) chatHistory.removeAt(0)
        speakAiReply(text, resumeListeningAfter = aiTalkActive)
    }

    private fun updateHeaderKeyBadge() {
        val hasKey = storage.apiKey.isNotBlank()
        binding.tvHeaderBadge.text = if (hasKey) "API READY" else "KEY NEEDED"
        binding.tvHeaderBadge.setTextColor(
            ContextCompat.getColor(this, if (hasKey) R.color.accent_green else R.color.accent_amber)
        )
    }

    private fun updateVoiceAndRulesBadges() {
        val url = storage.ttsServerUrl
        val voiceLabel = when {
            url.contains("127.0.0.1") || url.contains("localhost") -> "MADHUR USB"
            url.isNotBlank() -> "REMOTE TTS"
            else -> "GOOGLE HD"
        }
        val ruleCount = storage.getLearnedRulesList().size
        val detailLabel = if (storage.detailedReplyMode) "Full Detail ON" else "Short Mode"
        binding.tvVoiceModeBadge.text = voiceLabel
        binding.tvHeaderSubtitle.text = "Paota • $voiceLabel • Rules: $ruleCount"
        binding.tvTrainRulesBadge.text = "$ruleCount Rules"
        binding.tvActiveRulesSummary.text =
            "${storage.voicePreset.replaceFirstChar { it.uppercase() }} tone • $detailLabel • $ruleCount learned rules"
    }

    private fun addBubbleTo(
        container: LinearLayout,
        scroll: ScrollView,
        emptyView: View,
        role: String,
        text: String,
        labelOverride: String? = null
    ) {
        if (emptyView.parent != null) {
            container.removeView(emptyView)
        }
        val b = ItemChatBubbleBinding.inflate(LayoutInflater.from(this), container, false)
        val isUser = role == "user"
        val isOwner = role == "owner"
        b.bubbleRow.gravity = if (isUser || isOwner) Gravity.END else Gravity.START
        b.bubbleCard.setBackgroundResource(
            when {
                isOwner -> R.drawable.bg_bubble_owner
                isUser -> R.drawable.bg_bubble_user
                else -> R.drawable.bg_bubble_ai
            }
        )
        b.tvBubbleSender.text = labelOverride ?: when {
            isOwner -> "Owner"
            isUser -> "Caller / You"
            else -> "AI Assistant"
        }
        b.tvBubbleSender.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    isOwner -> R.color.accent_amber
                    isUser -> R.color.accent_green
                    else -> R.color.accent_blue
                }
            )
        )
        b.tvBubbleTime.text = timeFmt.format(Date())
        b.tvBubbleText.text = text

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = if (isUser || isOwner) Gravity.END else Gravity.START
            bottomMargin = (8 * resources.displayMetrics.density).toInt()
        }
        container.addView(b.root, params)

        while (container.childCount > 36) {
            container.removeViewAt(0)
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun ensureMicPermission(): Boolean {
        if (hasPermission(Manifest.permission.RECORD_AUDIO)) return true
        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        return false
    }

    private fun ensureRecognizerReady() {
        if (speechRecognizer != null) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { sr ->
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!dictatingForTrain && aiTalkActive) binding.tvAiStateBadge.text = "LISTENING..."
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    if (!dictatingForTrain && aiTalkActive) binding.tvAiStateBadge.text = "THINKING..."
                }

                override fun onError(error: Int) {
                    if (dictatingForTrain) {
                        dictatingForTrain = false
                        return
                    }
                    if (!aiTalkActive || isThinkingOrSpeaking) return
                    val delay = if (
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) 300L else 550L
                    mainHandler.postDelayed({ if (aiTalkActive && !isThinkingOrSpeaking) beginListening() }, delay)
                }

                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (dictatingForTrain) {
                        dictatingForTrain = false
                        if (spoken.isNotEmpty()) {
                            binding.etTrainInput.setText(spoken)
                            submitTrainingMessage(spoken)
                        }
                        return
                    }
                    if (spoken.isEmpty()) {
                        if (aiTalkActive && !isThinkingOrSpeaking) beginListening()
                        return
                    }
                    handleSpokenUserTurn(spoken)
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun startAiTalkLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition is not available on this phone.")
            return
        }
        dictatingForTrain = false
        aiTalkActive = true
        isThinkingOrSpeaking = false
        binding.tvAiStateBadge.text = "ACTIVE"
        updateKeepScreenOn()
        checkMediaVolumeForTwoPhoneMode()
        if (storage.bluetoothAudioEnabled) {
            applyBluetoothAudioRouting(true)
        }

        val typedName = binding.etActiveCustomerName.text?.toString()?.trim().orEmpty()
        if (typedName.isNotBlank()) {
            activeCustomerContext = "Customer name: $typedName"
            binding.tvActiveCustomerBanner.text = "Talking with: $typedName ji"
        }

        ensureRecognizerReady()

        if (!introSpoken) {
            val opening = CallStorage.buildOpeningGreeting(typedName)
            introSpoken = true
            chatHistory.add("model" to opening)
            addBubbleTo(binding.llChatBubbles, binding.svTranscript, binding.tvChatEmpty, "ai", opening, "AI Opening (1x only)")
            speakAiReply(opening, resumeListeningAfter = true)
        } else {
            beginListening()
        }
    }

    private fun stopAiTalkLoop() {
        aiTalkActive = false
        isThinkingOrSpeaking = false
        updateKeepScreenOn()
        if (storage.bluetoothAudioEnabled) applyBluetoothAudioRouting(false)
        runCatching { speechRecognizer?.cancel() }
        runCatching { tts?.stop() }
        releaseMediaPlayer()
    }

    private fun releaseMediaPlayer() {
        mediaPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
    }

    private fun updateKeepScreenOn() {
        if (aiTalkActive && storage.twoPhoneMode) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun checkMediaVolumeForTwoPhoneMode() {
        if (!storage.twoPhoneMode) return
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        if (cur * 100 / max < 40) {
            toast("Media Volume low hai ($cur/$max) — Volume Up badhayein taaki Phone 1 clearly sune!")
        }
    }

    private fun scheduleResumeListening() {
        val tailDelayMs = if (storage.twoPhoneMode) 350L else 120L
        mainHandler.postDelayed({
            if (aiTalkActive && !isThinkingOrSpeaking) {
                beginListening()
            }
        }, tailDelayMs)
    }

    private fun beginListening() {
        if (!aiTalkActive || isThinkingOrSpeaking) return
        dictatingForTrain = false
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        runCatching { speechRecognizer?.startListening(intent) }
    }

    private fun handleSpokenUserTurn(userText: String) {
        isThinkingOrSpeaking = true
        binding.tvAiStateBadge.text = "THINKING..."
        chatHistory.add("user" to userText)
        while (chatHistory.size > 18) chatHistory.removeAt(0)
        addBubbleTo(binding.llChatBubbles, binding.svTranscript, binding.tvChatEmpty, "user", userText)
        autoRecordCustomerFollowUp(userText)

        lifecycleScope.launch {
            val res = gemini.generateReply(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                systemPrompt = storage.buildEffectivePrompt(),
                history = chatHistory.toList(),
                customerContext = activeCustomerContext,
                alreadyIntroduced = introSpoken,
                detailedMode = storage.detailedReplyMode,
                hasCustomRules = storage.learnedRules.isNotBlank()
            )
            introSpoken = true
            chatHistory.add("model" to res.text)
            while (chatHistory.size > 18) chatHistory.removeAt(0)
            addBubbleTo(binding.llChatBubbles, binding.svTranscript, binding.tvChatEmpty, "ai", res.text)
            binding.tvAiStateBadge.text = "SPEAKING..."
            speakAiReply(res.text, resumeListeningAfter = aiTalkActive)
        }
    }

    private fun autoRecordCustomerFollowUp(userText: String) {
        val detection = GeminiClient.classifyCustomerReply(userText) ?: return
        val activeName = binding.etActiveCustomerName.text?.toString()?.trim().orEmpty()
        val target = activeContactId?.let { id -> contacts.firstOrNull { it.id == id } }
            ?: if (activeName.isNotBlank()) contacts.firstOrNull { it.name.equals(activeName, ignoreCase = true) } else null

        if (target != null) {
            target.interest = detection.interest
            if (detection.visitDate.isNotBlank()) target.visitDate = detection.visitDate
            target.lastReply = detection.summary
            if (target.followUpNote.isBlank() || detection.visitDate.isNotBlank()) {
                target.followUpNote = detection.summary
            }
            persistAndRefresh()
            val dPart = if (detection.visitDate.isNotBlank()) " • ${detection.visitDate}" else ""
            addBubbleTo(
                binding.llChatBubbles,
                binding.svTranscript,
                binding.tvChatEmpty,
                "owner",
                "Recorded for ${target.name}: ${detection.interest.name}$dPart",
                "Follow-Up Saved"
            )
        } else {
            val dPart = if (detection.visitDate.isNotBlank()) " • ${detection.visitDate}" else ""
            addBubbleTo(
                binding.llChatBubbles,
                binding.svTranscript,
                binding.tvChatEmpty,
                "owner",
                "Detected: ${detection.interest.name}$dPart (Add/select contact to save in list)",
                "Follow-Up Detected"
            )
        }
    }

    private fun speakAiReply(text: String, resumeListeningAfter: Boolean) {
        isThinkingOrSpeaking = true
        binding.tvAiStateBadge.text = "SPEAKING..."
        val remoteUrl = storage.ttsServerUrl
        if (remoteUrl.isNotBlank()) {
            lifecycleScope.launch {
                val audioFile = fetchRemoteTtsAudio(remoteUrl, storage.ttsServerToken, text)
                if (audioFile != null && (!resumeListeningAfter || aiTalkActive)) {
                    playAudioFile(audioFile, resumeListeningAfter)
                } else {
                    if (!resumeListeningAfter) {
                        val hint = if (remoteUrl.contains("127.0.0.1")) {
                            "USB Madhur server unreachable — laptop server & adb reverse check karein. Using Google HD."
                        } else {
                            "Remote TTS failed — using Google HD voice."
                        }
                        toast(hint)
                    }
                    speakWithGoogleTts(text, resumeListeningAfter)
                }
            }
            return
        }
        speakWithGoogleTts(text, resumeListeningAfter)
    }

    private suspend fun fetchRemoteTtsAudio(baseUrl: String, token: String, text: String): File? =
        withContext(Dispatchers.IO) {
            try {
                val payload = JSONObject()
                    .put("text", text)
                    .put("language", "hi")
                    .toString()
                val cleanBase = baseUrl.trimEnd('/').removeSuffix("/tts")
                val reqBuilder = Request.Builder()
                    .url("$cleanBase/tts")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (token.isNotBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer $token")
                }
                ttsHttp.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    if (bytes.size < 200) return@withContext null
                    val ctype = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    val ext = if (ctype.contains("mpeg") || ctype.contains("mp3")) "mp3" else "wav"
                    val out = File(cacheDir, "remote_tts_reply.$ext")
                    out.writeBytes(bytes)
                    out
                }
            } catch (_: Exception) {
                null
            }
        }

    private fun playAudioFile(file: File, resumeListeningAfter: Boolean) {
        releaseMediaPlayer()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            if (storage.bluetoothAudioEnabled) AudioAttributes.USAGE_VOICE_COMMUNICATION
                            else AudioAttributes.USAGE_MEDIA
                        )
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    releaseMediaPlayer()
                    isThinkingOrSpeaking = false
                    if (aiTalkActive && resumeListeningAfter) {
                        scheduleResumeListening()
                    } else if (!aiTalkActive) {
                        binding.tvAiStateBadge.text = "READY"
                    }
                }
                setOnErrorListener { _, _, _ ->
                    releaseMediaPlayer()
                    isThinkingOrSpeaking = false
                    if (aiTalkActive && resumeListeningAfter) scheduleResumeListening()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
        } catch (_: Exception) {
            releaseMediaPlayer()
            isThinkingOrSpeaking = false
            if (aiTalkActive && resumeListeningAfter) scheduleResumeListening()
        }
    }

    private fun speakWithGoogleTts(text: String, resumeListeningAfter: Boolean) {
        if (!ttsReady) {
            isThinkingOrSpeaking = false
            if (resumeListeningAfter && aiTalkActive) {
                scheduleResumeListening()
            }
            return
        }
        applyVoicePresetToTts()
        val uttId = if (resumeListeningAfter) "ai_turn_${System.currentTimeMillis()}" else "preview_${System.currentTimeMillis()}"
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId)
    }

    private fun saveSettingsFromInputs() {
        storage.apiKey = binding.etApiKey.text?.toString().orEmpty()
        storage.primaryModel = binding.etModel.text?.toString().orEmpty()
        val parsedDelay = binding.etDelaySec.text?.toString()?.toIntOrNull() ?: 5
        storage.delaySeconds = parsedDelay
        binding.etDelaySec.setText(storage.delaySeconds.toString())
        storage.ttsServerUrl = binding.etTtsUrl.text?.toString().orEmpty()
        storage.ttsServerToken = binding.etTtsToken.text?.toString().orEmpty()
        val prompt = binding.etSystemPrompt.text?.toString().orEmpty()
        if (prompt.isNotBlank()) storage.systemPrompt = prompt
    }

    // =========================================================================
    // CONTACTS & CSV QUEUE
    // =========================================================================

    private fun showAddContactDialog() {
        val db = DialogAddContactBinding.inflate(layoutInflater)
        activeDialogBinding = db

        val dialog = AlertDialog.Builder(this).setView(db.root).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        db.btnPickPhonebook.setOnClickListener {
            val pickIntent = Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
            runCatching { phoneContactPicker.launch(pickIntent) }
                .onFailure { toast("Could not open phone contacts.") }
        }

        db.btnCancelAdd.setOnClickListener {
            activeDialogBinding = null
            dialog.dismiss()
        }

        db.btnConfirmAdd.setOnClickListener {
            val name = db.etContactName.text?.toString()?.trim().orEmpty()
            val rawPhone = db.etContactPhone.text?.toString()?.trim().orEmpty()
            val notes = db.etContactNotes.text?.toString()?.trim().orEmpty()
            val normalized = CsvParser.normalizePhone(rawPhone)

            if (normalized == null) {
                db.etContactPhone.error = "Enter a valid phone number"
                return@setOnClickListener
            }
            val finalName = name.ifBlank { "Customer" }

            val existing = contacts.firstOrNull { it.phone == normalized }
            if (existing != null) {
                val idx = contacts.indexOf(existing)
                contacts[idx] = existing.copy(
                    name = finalName,
                    notes = notes.ifBlank { existing.notes },
                    status = CallStatus.PENDING
                )
                toast("Updated $finalName ($normalized)")
            } else {
                contacts.add(0, ContactItem(name = finalName, phone = normalized, notes = notes))
                toast("Added $finalName ($normalized)")
            }
            persistAndRefresh()
            activeDialogBinding = null
            dialog.dismiss()
        }

        dialog.setOnDismissListener { activeDialogBinding = null }
        dialog.show()
    }

    private fun fillDialogFromPhonebookUri(uri: Uri) {
        val db = activeDialogBinding ?: return
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        runCatching {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    db.etContactName.setText(cursor.getString(0).orEmpty())
                    db.etContactPhone.setText(cursor.getString(1).orEmpty())
                }
            }
        }.onFailure {
            toast("Could not read selected contact.")
        }
    }

    private fun importCsvFromUri(uri: Uri) {
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                it.readText()
            }.orEmpty()
            val parsed = CsvParser.parse(raw)
            if (parsed.isEmpty()) {
                toast("CSV had no valid numbers. Format: name,phone,notes")
                return
            }
            queueRunning = false
            cancelScheduledCall()
            contacts.addAll(0, parsed.filter { p -> contacts.none { it.phone == p.phone } })
            persistAndRefresh()
            toast("Imported ${parsed.size} contacts!")
        } catch (exc: Exception) {
            toast("CSV import error: ${exc.message}")
        }
    }

    private fun exportCsvToUri(uri: Uri) {
        try {
            val csvText = CsvParser.exportCsv(contacts)
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(csvText.toByteArray(Charsets.UTF_8))
            }
            toast("Exported ${contacts.size} rows!")
        } catch (exc: Exception) {
            toast("CSV export error: ${exc.message}")
        }
    }

    private fun ensurePhonePermissions(): Boolean {
        val missing = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.CALL_PHONE)) missing.add(Manifest.permission.CALL_PHONE)
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) missing.add(Manifest.permission.READ_PHONE_STATE)
        return if (missing.isEmpty()) {
            registerPhoneListener()
            true
        } else {
            permissionLauncher.launch(missing.toTypedArray())
            false
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun registerPhoneListener() {
        val tm = telephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (telephonyCallback != null) return
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleCallStateChanged(state)
                }
            }
            try {
                tm.registerTelephonyCallback(mainExecutor, cb)
                telephonyCallback = cb
            } catch (_: SecurityException) {
            }
        } else {
            @Suppress("DEPRECATION")
            if (legacyPhoneListener != null) return
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallStateChanged(state)
                }
            }
            try {
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyPhoneListener = listener
            } catch (_: SecurityException) {
            }
        }
    }

    private fun handleCallStateChanged(state: Int) {
        val currentId = activeContactId ?: return
        val contact = contacts.firstOrNull { it.id == currentId } ?: return

        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                sawOffhook = true
                contact.status = CallStatus.CALLING
                binding.tvQueueStatus.text = "CALLING ${contact.name} (${contact.phone})..."
                persistAndRefresh()
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (sawOffhook) {
                    sawOffhook = false
                    activeContactId = null
                    contact.status = CallStatus.DONE
                    contact.calledAtMs = System.currentTimeMillis()
                    persistAndRefresh()
                    if (queueRunning) {
                        val waitMs = storage.delaySeconds * 1000L
                        binding.tvQueueStatus.text = "CALL ENDED • NEXT IN ${storage.delaySeconds}s..."
                        scheduleNextCall(waitMs)
                    }
                }
            }
        }
    }

    private fun scheduleNextCall(delayMs: Long) {
        cancelScheduledCall()
        val runnable = Runnable {
            if (!queueRunning) return@Runnable
            val next = contacts.firstOrNull { it.status == CallStatus.PENDING }
            if (next == null) {
                queueRunning = false
                binding.tvQueueStatus.text = "QUEUE COMPLETED"
                toast("All contacts processed!")
                updateSummary()
                return@Runnable
            }
            startSingleCall(next)
        }
        nextCallRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelScheduledCall() {
        nextCallRunnable?.let { mainHandler.removeCallbacks(it) }
        nextCallRunnable = null
    }

    private fun startSingleCall(contact: ContactItem) {
        if (contact.status == CallStatus.DND) {
            toast("${contact.name} is marked DND (skipped).")
            return
        }
        saveSettingsFromInputs()
        if (!ensurePhonePermissions()) return

        binding.etActiveCustomerName.setText(contact.name)
        chatHistory.clear()
        introSpoken = false
        activeCustomerContext = "Customer name: ${contact.name}, phone: ${contact.phone}" +
            (if (contact.notes.isNotBlank()) ", notes: ${contact.notes}" else "")
        binding.tvActiveCustomerBanner.text = "Active Contact: ${contact.name} (${contact.phone})"

        generateAndPreviewScript(contact, speakPreview = false)
        activeContactId = contact.id
        sawOffhook = false
        contact.status = CallStatus.CALLING
        contact.lastError = ""
        persistAndRefresh()

        try {
            val intent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse("tel:${Uri.encode(contact.phone, "+")}")
            }
            startActivity(intent)
        } catch (exc: Exception) {
            activeContactId = null
            contact.status = CallStatus.FAILED
            contact.lastError = exc.message ?: "Dial failed"
            persistAndRefresh()
            if (queueRunning) {
                scheduleNextCall(storage.delaySeconds * 1000L)
            }
        }
    }

    private fun generateAndPreviewScript(contact: ContactItem, speakPreview: Boolean) {
        saveSettingsFromInputs()
        binding.etActiveCustomerName.setText(contact.name)
        binding.tvActiveCustomerBanner.text = "Contact: ${contact.name} (${contact.phone})"
        lifecycleScope.launch {
            val res = gemini.generateOpeningScript(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                systemPrompt = storage.buildEffectivePrompt(),
                contact = contact,
                hasCustomRules = storage.learnedRules.isNotBlank()
            )
            contact.aiScript = res.text
            if (!res.ok && res.error.isNotBlank()) contact.lastError = res.error
            addBubbleTo(binding.llChatBubbles, binding.svTranscript, binding.tvChatEmpty, "ai", res.text, "Script (${contact.name})")
            persistAndRefresh()
            if (speakPreview) {
                speakAiReply(res.text, resumeListeningAfter = false)
            }
        }
    }

    // =========================================================================
    // TTS INIT & VOICE PICKER
    // =========================================================================

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val hiResult = tts?.setLanguage(Locale("hi", "IN"))
            ttsReady = hiResult != TextToSpeech.LANG_MISSING_DATA && hiResult != TextToSpeech.LANG_NOT_SUPPORTED
            if (!ttsReady) {
                tts?.language = Locale("en", "IN")
                ttsReady = true
                toast("Hindi voice pack missing — using Indian English TTS.")
            } else {
                applyVoicePresetToTts()
                setupHindiVoicePicker()
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        isThinkingOrSpeaking = false
                        if (aiTalkActive && utteranceId?.startsWith("ai_turn_") == true) {
                            scheduleResumeListening()
                        } else if (!aiTalkActive) {
                            binding.tvAiStateBadge.text = "READY"
                        }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        isThinkingOrSpeaking = false
                        if (aiTalkActive && utteranceId?.startsWith("ai_turn_") == true) {
                            scheduleResumeListening()
                        } else if (!aiTalkActive) {
                            binding.tvAiStateBadge.text = "READY"
                        }
                    }
                }
            })
        } else {
            ttsReady = false
            toast("Google TTS init failed — check Speech Services by Google.")
        }
    }

    private fun setupHindiVoicePicker() {
        val engine = tts ?: return
        val voices = runCatching {
            engine.voices
                ?.filter { it.locale.language.equals("hi", ignoreCase = true) }
                ?.sortedByDescending { voiceScore(it) }
                .orEmpty()
        }.getOrDefault(emptyList())

        availableHindiVoices = voices
        if (voices.isEmpty()) return

        val savedName = storage.preferredVoiceName
        val selectedIdx = voices.indexOfFirst { it.name == savedName }.takeIf { it >= 0 } ?: 0
        runCatching { engine.voice = voices[selectedIdx] }

        val labels = voices.mapIndexed { idx, v ->
            val short = v.name.removePrefix("hi-in-x-").removePrefix("hi-IN-")
            val hdTag = if (v.isNetworkConnectionRequired) " (HD)" else " (Offline)"
            "Voice ${idx + 1}: $short$hdTag"
        }
        val spinnerAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        binding.spinnerVoice.adapter = spinnerAdapter
        binding.spinnerVoice.setSelection(selectedIdx, false)
        binding.spinnerVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val chosen = availableHindiVoices.getOrNull(pos) ?: return
                storage.preferredVoiceName = chosen.name
                runCatching { tts?.voice = chosen }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun voiceScore(v: Voice): Int {
        val n = v.name.lowercase(Locale.ROOT)
        var score = v.quality
        if (n.contains("hie") || n.contains("hid") || n.contains("hib")) score += 400
        if (v.isNetworkConnectionRequired) score += 150
        return score
    }

    private fun setInterestFilter(filter: String) {
        activeInterestFilter = filter
        val chips = listOf(
            "ALL" to binding.filterAll,
            "INTERESTED" to binding.filterInterested,
            "TODAY" to binding.filterToday,
            "CALLBACK" to binding.filterCallback,
            "NOT_INTERESTED" to binding.filterNotInt
        )
        for ((key, tv) in chips) {
            val sel = key == filter
            tv.setBackgroundResource(if (sel) R.drawable.bg_tab_active else R.drawable.bg_chip)
            if (sel) tv.setTextColor(Color.WHITE) else {
                val c = when (key) {
                    "INTERESTED" -> R.color.accent_green
                    "TODAY" -> R.color.accent_blue
                    "CALLBACK" -> R.color.accent_amber
                    "NOT_INTERESTED" -> R.color.accent_red
                    else -> R.color.text_secondary
                }
                tv.setTextColor(ContextCompat.getColor(this, c))
            }
        }
        applyContactFilter()
    }

    private fun showFollowUpDialog(item: ContactItem) {
        val db = DialogFollowupBinding.inflate(layoutInflater)
        db.tvFuSubtitle.text = "${item.name} (${item.phone})"
        var chosenInterest = if (item.interest == InterestStatus.UNKNOWN) InterestStatus.INTERESTED else item.interest
        db.etFuDate.setText(item.visitDate)
        db.etFuNote.setText(item.followUpNote.ifBlank { item.lastReply })

        fun paintInterest() {
            val pairs = listOf(
                InterestStatus.INTERESTED to db.btnFuInterested,
                InterestStatus.CALLBACK to db.btnFuCallback,
                InterestStatus.NOT_INTERESTED to db.btnFuNotInt
            )
            for ((st, tv) in pairs) {
                val active = st == chosenInterest
                tv.setBackgroundResource(if (active) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
                if (active) tv.setTextColor(Color.WHITE) else {
                    val col = when (st) {
                        InterestStatus.INTERESTED -> R.color.accent_green
                        InterestStatus.CALLBACK -> R.color.accent_amber
                        else -> R.color.accent_red
                    }
                    tv.setTextColor(ContextCompat.getColor(this, col))
                }
            }
        }
        paintInterest()

        val fmt = SimpleDateFormat("dd MMM", Locale.getDefault())
        fun dateOffset(days: Int, word: String): String {
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, days)
            return "$word (${fmt.format(cal.time)})"
        }

        db.btnFuInterested.setOnClickListener { chosenInterest = InterestStatus.INTERESTED; paintInterest() }
        db.btnFuCallback.setOnClickListener { chosenInterest = InterestStatus.CALLBACK; paintInterest() }
        db.btnFuNotInt.setOnClickListener { chosenInterest = InterestStatus.NOT_INTERESTED; paintInterest() }
        db.btnFuToday.setOnClickListener { db.etFuDate.setText(dateOffset(0, "आज")) }
        db.btnFuTomorrow.setOnClickListener { db.etFuDate.setText(dateOffset(1, "कल")) }
        db.btnFuDayAfter.setOnClickListener { db.etFuDate.setText(dateOffset(2, "परसों")) }
        db.btnFuPickDate.setOnClickListener {
            val cal = Calendar.getInstance()
            DatePickerDialog(this, { _, y, m, d ->
                val picked = Calendar.getInstance().apply { set(y, m, d) }
                db.etFuDate.setText(SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(picked.time))
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }

        val dialog = AlertDialog.Builder(this).setView(db.root).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        db.btnFuCancel.setOnClickListener { dialog.dismiss() }
        db.btnFuSave.setOnClickListener {
            item.interest = chosenInterest
            item.visitDate = db.etFuDate.text?.toString()?.trim().orEmpty()
            item.followUpNote = db.etFuNote.text?.toString()?.trim().orEmpty()
            persistAndRefresh()
            dialog.dismiss()
            toast("Follow-up saved for ${item.name}!")
        }
        dialog.show()
    }

    private fun applyContactFilter() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = contacts.filter { item ->
            val matchesSearch = q.isEmpty() ||
                item.name.lowercase(Locale.ROOT).contains(q) ||
                item.phone.lowercase(Locale.ROOT).contains(q) ||
                item.notes.lowercase(Locale.ROOT).contains(q) ||
                item.visitDate.lowercase(Locale.ROOT).contains(q) ||
                item.followUpNote.lowercase(Locale.ROOT).contains(q)
            val matchesInterest = when (activeInterestFilter) {
                "INTERESTED" -> item.interest == InterestStatus.INTERESTED
                "CALLBACK" -> item.interest == InterestStatus.CALLBACK
                "NOT_INTERESTED" -> item.interest == InterestStatus.NOT_INTERESTED
                "TODAY" -> item.visitDate.contains("आज") || item.visitDate.contains("कल")
                else -> true
            }
            matchesSearch && matchesInterest
        }
        adapter.submitList(filtered)
        binding.tvEmptyContacts.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.rvContacts.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun persistAndRefresh() {
        storage.saveContacts(contacts)
        updateSummary()
    }

    private fun updateSummary() {
        binding.tvStatTotal.text = contacts.size.toString()
        binding.tvStatPending.text = contacts.count { it.status == CallStatus.PENDING }.toString()
        binding.tvStatDone.text = contacts.count { it.status == CallStatus.DONE }.toString()
        binding.tvStatDnd.text = contacts.count { it.status == CallStatus.DND }.toString()
        binding.tvQueueStatus.text = if (queueRunning) "QUEUE RUNNING" else "QUEUE PAUSED"
        applyContactFilter()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        stopAiTalkLoop()
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        cancelScheduledCall()
        tts?.stop()
        tts?.shutdown()
        val tm = telephonyManager
        if (tm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                telephonyCallback?.let { runCatching { tm.unregisterTelephonyCallback(it) } }
            } else {
                @Suppress("DEPRECATION")
                legacyPhoneListener?.let { runCatching { tm.listen(it, PhoneStateListener.LISTEN_NONE) } }
            }
        }
        super.onDestroy()
    }
}
