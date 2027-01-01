package com.janseva.aicaller

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.janseva.aicaller.databinding.ActivityMainBinding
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
    private var speechRecognizer: SpeechRecognizer? = null
    private var aiTalkActive = false
    private var isThinkingOrSpeaking = false
    private var activeCustomerContext = ""
    private val chatHistory = mutableListOf<Pair<String, String>>()

    private var queueRunning = false
    private var activeContactId: String? = null
    private var sawOffhook = false
    private var nextCallRunnable: Runnable? = null

    private val csvPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCsvFromUri(uri)
    }

    private val csvExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) exportCsvToUri(uri)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val callGranted = grants[Manifest.permission.CALL_PHONE] == true || hasPermission(Manifest.permission.CALL_PHONE)
        val stateGranted = grants[Manifest.permission.READ_PHONE_STATE] == true || hasPermission(Manifest.permission.READ_PHONE_STATE)
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true || hasPermission(Manifest.permission.RECORD_AUDIO)
        if (stateGranted) registerPhoneListener()
        if (callGranted && stateGranted && micGranted) {
            toast("Permissions granted! Ready for AI Voice Talk & CSV dialing.")
        } else if (callGranted && stateGranted) {
            toast("Allow Microphone permission for live AI Voice Talk.")
        } else {
            toast("Allow Phone & Mic permissions to auto-dial and talk.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = CallStorage(this)
        contacts.addAll(storage.loadContacts())
        tts = TextToSpeech(this, this)
        telephonyManager = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager

        setupUi()
        if (hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            registerPhoneListener()
        }
        updateSummary()
    }

    private fun setupUi() {
        binding.etApiKey.setText(storage.apiKey)
        binding.etModel.setText(storage.primaryModel)
        binding.etDelaySec.setText(storage.delaySeconds.toString())
        binding.etSystemPrompt.setText(storage.systemPrompt)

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
            onPreviewGemini = { item -> generateAndPreviewScript(item, speakPreview = true) }
        )
        binding.rvContacts.layoutManager = LinearLayoutManager(this)
        binding.rvContacts.adapter = adapter

        binding.btnSaveSettings.setOnClickListener {
            saveSettingsFromInputs()
            toast("Settings saved!")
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
                toast("No PENDING contacts in queue. Import CSV or reset statuses.")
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
            if (!ensureMicPermission()) return@setOnClickListener
            if (storage.apiKey.isBlank()) {
                toast("Please enter & save your Gemini API Key first.")
                return@setOnClickListener
            }
            startAiTalkLoop()
        }

        binding.btnStopAiTalk.setOnClickListener {
            stopAiTalkLoop()
            toast("AI Talk stopped.")
        }

        binding.btnClearChat.setOnClickListener {
            chatHistory.clear()
            activeCustomerContext = ""
            binding.tvActiveScript.text = "Chat cleared. Tap 'Start AI Talk' to begin."
        }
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
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { sr ->
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (aiTalkActive) {
                            binding.tvActiveScript.text = "Listening (Hindi/English)... Speak now!"
                        }
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        if (aiTalkActive) {
                            binding.tvActiveScript.text = "Thinking with Gemini..."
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
            chatHistory.add("model" to opening)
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
        chatHistory.add("user" to userText)
        while (chatHistory.size > 16) chatHistory.removeAt(0)
        binding.tvActiveScript.text = "Caller: $userText\nGemini thinking..."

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
            val label = if (res.modelUsed.isNotBlank()) " [${res.modelUsed}]" else ""
            binding.tvActiveScript.text = "Caller: $userText\nAI$label: ${res.text}"
            speakAiReply(res.text, resumeListeningAfter = aiTalkActive)
        }
    }

    private fun speakAiReply(text: String, resumeListeningAfter: Boolean) {
        isThinkingOrSpeaking = true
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
                toast("CSV had no valid phone numbers. Format: name,phone,notes")
                return
            }
            queueRunning = false
            cancelScheduledCall()
            contacts.clear()
            contacts.addAll(parsed)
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
        binding.tvActiveScript.text = "Gemini preparing script for ${contact.name}..."
        lifecycleScope.launch {
            val res = gemini.generateOpeningScript(
                apiKey = storage.apiKey,
                primaryModel = storage.primaryModel,
                systemPrompt = storage.systemPrompt,
                contact = contact
            )
            contact.aiScript = res.text
            if (!res.ok && res.error.isNotBlank()) contact.lastError = res.error
            binding.tvActiveScript.text = if (res.modelUsed.isNotBlank()) {
                "[${res.modelUsed}] ${res.text}"
            } else {
                res.text
            }
            persistAndRefresh()
            if (speakPreview && ttsReady) {
                tts?.speak(res.text, TextToSpeech.QUEUE_FLUSH, null, "preview_${contact.id}")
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
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        isThinkingOrSpeaking = false
                        if (aiTalkActive && utteranceId?.startsWith("ai_turn_") == true) {
                            beginListening()
                        }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        isThinkingOrSpeaking = false
                        if (aiTalkActive && utteranceId?.startsWith("ai_turn_") == true) {
                            beginListening()
                        }
                    }
                }
            })
        }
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
        binding.tvQueueStatus.text = "$stateLabel • Total: $total | Pending: $pending | Done: $done | DND: $dnd"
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
