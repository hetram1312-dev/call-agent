package com.janseva.aicaller

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.janseva.aicaller.databinding.ActivityMainBinding
import com.janseva.aicaller.databinding.DialogAddContactBinding
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: CallStorage
    private val gemini = GeminiClient()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val contacts = mutableListOf<ContactItem>()
    private lateinit var adapter: ContactAdapter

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
    private var speechRecognizer: SpeechRecognizer? = null
    private var aiTalkActive = false
    private var isThinkingOrSpeaking = false
    private var activeCustomerContext = ""
    private val chatHistory = mutableListOf<Pair<String, String>>()
    private val transcriptLines = mutableListOf<String>()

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
        if (callGranted && stateGranted && micGranted) {
            toast("All permissions ready!")
        } else if (callGranted && stateGranted) {
            toast("Phone permissions granted!")
        } else if (micGranted) {
            toast("Mic permission granted!")
        } else {
            toast("Allow Phone & Mic permissions in Settings.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = CallStorage(this)
        contacts.addAll(storage.loadContacts())
        tts = try {
            TextToSpeech(this, this, "com.google.android.tts")
        } catch (_: Exception) {
            TextToSpeech(this, this)
        }
        telephonyManager = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager

        setupTabs()
        setupUi()
        selectTab(0)

        if (hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            registerPhoneListener()
        }
        updateHeaderKeyBadge()
        updateSummary()
    }

    private fun setupTabs() {
        binding.tabAiTalk.setOnClickListener { selectTab(0) }
        binding.tabContacts.setOnClickListener { selectTab(1) }
        binding.tabSettings.setOnClickListener { selectTab(2) }
    }

    private fun selectTab(index: Int) {
        binding.panelAiTalk.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.panelContacts.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (index == 2) View.VISIBLE else View.GONE

        val tabs = listOf(binding.tabAiTalk, binding.tabContacts, binding.tabSettings)
        tabs.forEachIndexed { i, tv ->
            val selected = i == index
            tv.setBackgroundResource(if (selected) R.drawable.bg_tab_active else R.drawable.bg_tab_idle)
            tv.setTextColor(if (selected) Color.WHITE else ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun setupUi() {
        binding.etApiKey.setText(storage.apiKey)
        binding.etModel.setText(storage.primaryModel)
        binding.etDelaySec.setText(storage.delaySeconds.toString())
        binding.etTtsUrl.setText(storage.ttsServerUrl)
        binding.etTtsToken.setText(storage.ttsServerToken)
        binding.etSystemPrompt.setText(storage.systemPrompt)

        binding.btnPreviewVoice.setOnClickListener {
            saveSettingsFromInputs()
            speakAiReply(
                "नमस्ते, मैं देवेंद्र जी के जन सेवा केंद्र से AI असिस्टेंट बोल रहा हूँ। यह मेरी साफ़ और मधुर हिंदी आवाज़ है।",
                resumeListeningAfter = false
            )
        }

        adapter = ContactAdapter(
            items = contacts,
            onCallNow = { item -> startSingleCall(item) },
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

        binding.btnSaveSettings.setOnClickListener {
            saveSettingsFromInputs()
            updateHeaderKeyBadge()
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
            if (!ensureMicPermission()) return@setOnClickListener
            if (storage.apiKey.isBlank()) {
                selectTab(2)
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
            chatHistory.clear()
            transcriptLines.clear()
            activeCustomerContext = ""
            binding.tvActiveCustomerBanner.text = "Tap Start AI Talk to speak with Gemini hands-free."
            binding.tvActiveScript.text = "Chat cleared. Press Start AI Talk to begin."
        }
    }

    private fun showAddContactDialog() {
        val db = DialogAddContactBinding.inflate(layoutInflater)
        activeDialogBinding = db

        val dialog = AlertDialog.Builder(this)
            .setView(db.root)
            .create()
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

            // Avoid duplicate numbers quietly by updating existing entry
            val existing = contacts.firstOrNull { it.phone == normalized }
            if (existing != null) {
                val updated = existing.copy(
                    name = finalName,
                    notes = notes.ifBlank { existing.notes },
                    status = CallStatus.PENDING
                )
                val idx = contacts.indexOf(existing)
                contacts[idx] = updated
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
                    val name = cursor.getString(0).orEmpty()
                    val number = cursor.getString(1).orEmpty()
                    db.etContactName.setText(name)
                    db.etContactPhone.setText(number)
                }
            }
        }.onFailure {
            toast("Could not read selected contact.")
        }
    }

    private fun updateHeaderKeyBadge() {
        val hasKey = storage.apiKey.isNotBlank()
        binding.tvHeaderBadge.text = if (hasKey) "API READY" else "KEY NEEDED"
        binding.tvHeaderBadge.setTextColor(
            ContextCompat.getColor(this, if (hasKey) R.color.accent_green else R.color.accent_amber)
        )
    }

    private fun appendTranscript(line: String) {
        transcriptLines.add(line)
        while (transcriptLines.size > 20) transcriptLines.removeAt(0)
        binding.tvActiveScript.text = transcriptLines.joinToString("\n\n")
        binding.svTranscript.post { binding.svTranscript.fullScroll(View.FOCUS_DOWN) }
    }

    private fun ensureMicPermission(): Boolean {
        if (hasPermission(Manifest.permission.RECORD_AUDIO)) return true
        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        return false
    }

    private fun startAiTalkLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition is not available on this phone.")
            return
        }
        aiTalkActive = true
        isThinkingOrSpeaking = false
        binding.tvAiStateBadge.text = "ACTIVE"

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { sr ->
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (aiTalkActive) {
                            binding.tvAiStateBadge.text = "LISTENING..."
                        }
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        if (aiTalkActive) {
                            binding.tvAiStateBadge.text = "THINKING..."
                        }
                    }

                    override fun onError(error: Int) {
                        if (!aiTalkActive || isThinkingOrSpeaking) return
                        mainHandler.postDelayed({ if (aiTalkActive && !isThinkingOrSpeaking) beginListening() }, 450L)
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spoken = matches?.firstOrNull()?.trim().orEmpty()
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

        if (chatHistory.isEmpty()) {
            val opening = "नमस्ते, मैं देवेंद्र जी के निजी जन सेवा केंद्र ई-मित्र से AI असिस्टेंट बोल रहा हूँ। बताइए, मैं आपकी क्या मदद कर सकता हूँ?"
            appendTranscript("AI: $opening")
            speakAiReply(opening, resumeListeningAfter = true)
        } else {
            beginListening()
        }
    }

    private fun stopAiTalkLoop() {
        aiTalkActive = false
        isThinkingOrSpeaking = false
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

    private fun beginListening() {
        if (!aiTalkActive || isThinkingOrSpeaking) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { speechRecognizer?.startListening(intent) }
    }

    private fun handleSpokenUserTurn(userText: String) {
        isThinkingOrSpeaking = true
        binding.tvAiStateBadge.text = "THINKING..."
        chatHistory.add("user" to userText)
        while (chatHistory.size > 16) chatHistory.removeAt(0)
        appendTranscript("You: $userText")

        lifecycleScope.launch {
            val res = gemini.generateReply(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                systemPrompt = storage.systemPrompt,
                history = chatHistory.toList(),
                customerContext = activeCustomerContext
            )
            chatHistory.add("model" to res.text)
            while (chatHistory.size > 16) chatHistory.removeAt(0)
            appendTranscript("AI: ${res.text}")
            binding.tvAiStateBadge.text = "SPEAKING..."
            speakAiReply(res.text, resumeListeningAfter = aiTalkActive)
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
                        toast("Remote TTS failed — using Google HD voice.")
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
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    releaseMediaPlayer()
                    isThinkingOrSpeaking = false
                    if (aiTalkActive && resumeListeningAfter) {
                        beginListening()
                    } else if (!aiTalkActive) {
                        binding.tvAiStateBadge.text = "READY"
                    }
                }
                setOnErrorListener { _, _, _ ->
                    releaseMediaPlayer()
                    isThinkingOrSpeaking = false
                    if (aiTalkActive && resumeListeningAfter) beginListening()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
        } catch (_: Exception) {
            releaseMediaPlayer()
            isThinkingOrSpeaking = false
            if (aiTalkActive && resumeListeningAfter) beginListening()
        }
    }

    private fun speakWithGoogleTts(text: String, resumeListeningAfter: Boolean) {
        if (!ttsReady) {
            isThinkingOrSpeaking = false
            if (resumeListeningAfter && aiTalkActive) {
                mainHandler.postDelayed({ beginListening() }, 500L)
            }
            return
        }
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
                binding.tvQueueStatus.text = "Calling ${contact.name} (${contact.phone})..."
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
                        binding.tvQueueStatus.text = "Call ended. Next call in ${storage.delaySeconds}s..."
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
                binding.tvQueueStatus.text = "Queue completed!"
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

        generateAndPreviewScript(contact, speakPreview = false)
        activeCustomerContext = "Customer name: ${contact.name}, phone: ${contact.phone}" +
            (if (contact.notes.isNotBlank()) ", notes: ${contact.notes}" else "")
        binding.tvActiveCustomerBanner.text = "Active Contact: ${contact.name} (${contact.phone})"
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
        binding.tvActiveCustomerBanner.text = "Contact: ${contact.name} (${contact.phone})"
        lifecycleScope.launch {
            val res = gemini.generateOpeningScript(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                systemPrompt = storage.systemPrompt,
                contact = contact
            )
            contact.aiScript = res.text
            if (!res.ok && res.error.isNotBlank()) contact.lastError = res.error
            appendTranscript("Script (${contact.name}): ${res.text}")
            persistAndRefresh()
            if (speakPreview) {
                speakAiReply(res.text, resumeListeningAfter = false)
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val hiResult = tts?.setLanguage(Locale("hi", "IN"))
            ttsReady = hiResult != TextToSpeech.LANG_MISSING_DATA && hiResult != TextToSpeech.LANG_NOT_SUPPORTED
            if (!ttsReady) {
                tts?.language = Locale("en", "IN")
                ttsReady = true
                toast("Hindi voice pack missing — using Indian English TTS.")
            } else {
                tts?.setSpeechRate(0.94f)
                tts?.setPitch(0.98f)
                setupHindiVoicePicker()
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        isThinkingOrSpeaking = false
                        if (aiTalkActive && utteranceId?.startsWith("ai_turn_") == true) {
                            beginListening()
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
                            beginListening()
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
        // Prefer smoother Google Hindi voices (hid/hie/hib) and HD network voices
        if (n.contains("hie") || n.contains("hid") || n.contains("hib")) score += 400
        if (v.isNetworkConnectionRequired) score += 150
        return score
    }

    private fun persistAndRefresh() {
        storage.saveContacts(contacts)
        adapter.notifyDataSetChanged()
        updateSummary()
    }

    private fun updateSummary() {
        val total = contacts.size
        val pending = contacts.count { it.status == CallStatus.PENDING }
        val done = contacts.count { it.status == CallStatus.DONE }
        val dnd = contacts.count { it.status == CallStatus.DND }
        val stateLabel = if (queueRunning) "RUNNING" else "PAUSED"
        binding.tvQueueStatus.text = "$stateLabel  •  Total: $total  |  Pending: $pending  |  Done: $done  |  DND: $dnd"
        binding.tvEmptyContacts.visibility = if (total == 0) View.VISIBLE else View.GONE
        binding.rvContacts.visibility = if (total == 0) View.GONE else View.VISIBLE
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
