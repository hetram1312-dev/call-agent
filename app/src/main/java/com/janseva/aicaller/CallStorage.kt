package com.janseva.aicaller

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class CallStorage(context: Context) {

    private val prefs = context.getSharedPreferences("ai_voice_caller_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString("gemini_api_key", "").orEmpty()
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var primaryModel: String
        get() = prefs.getString("gemini_model", "gemini-3.5-flash-lite").orEmpty()
            .ifBlank { "gemini-3.5-flash-lite" }
        set(value) = prefs.edit().putString("gemini_model", value.trim()).apply()

    var delaySeconds: Int
        get() = prefs.getInt("delay_seconds", 5).coerceIn(3, 120)
        set(value) = prefs.edit().putInt("delay_seconds", value.coerceIn(3, 120)).apply()

    var promptVersion: Int
        get() = prefs.getInt("prompt_version", 1)
        set(value) = prefs.edit().putInt("prompt_version", value).apply()

    var systemPrompt: String
        get() = prefs.getString("system_prompt", DEFAULT_PROMPT).orEmpty()
            .ifBlank { DEFAULT_PROMPT }
        set(value) {
            prefs.edit()
                .putString("system_prompt", value.trim())
                .putInt("prompt_version", PROMPT_VERSION)
                .apply()
        }

    var learnedRules: String
        get() = prefs.getString("learned_rules", "").orEmpty().trim()
        set(value) = prefs.edit().putString("learned_rules", value.trim()).apply()

    var detailedReplyMode: Boolean
        get() = prefs.getBoolean("detailed_reply_mode", true)
        set(value) = prefs.edit().putBoolean("detailed_reply_mode", value).apply()

    var voicePreset: String
        get() = prefs.getString("voice_preset", "warm").orEmpty().ifBlank { "warm" }
        set(value) = prefs.edit().putString("voice_preset", value.trim()).apply()

    var bluetoothAudioEnabled: Boolean
        get() = prefs.getBoolean("bluetooth_audio_enabled", false)
        set(value) = prefs.edit().putBoolean("bluetooth_audio_enabled", value).apply()

    var preferredVoiceName: String
        get() = prefs.getString("preferred_voice_name", "").orEmpty()
        set(value) = prefs.edit().putString("preferred_voice_name", value.trim()).apply()

    var ttsServerUrl: String
        get() = prefs.getString("tts_server_url", "").orEmpty().trimEnd('/')
        set(value) = prefs.edit().putString("tts_server_url", value.trim().trimEnd('/')).apply()

    var ttsServerToken: String
        get() = prefs.getString("tts_server_token", "").orEmpty()
        set(value) = prefs.edit().putString("tts_server_token", value.trim()).apply()

    var twoPhoneMode: Boolean
        get() = prefs.getBoolean("two_phone_mode", true)
        set(value) = prefs.edit().putBoolean("two_phone_mode", value).apply()

    /** Upgrade stale default prompts to v4 (Jan Seva Kendra only + Jodhpur eligibility + strict rules). */
    fun ensureLatestPrompt() {
        if (promptVersion < PROMPT_VERSION) {
            systemPrompt = DEFAULT_PROMPT
        }
    }

    fun resetSystemPromptToDefault(): String {
        systemPrompt = DEFAULT_PROMPT
        return DEFAULT_PROMPT
    }

    fun appendLearnedRule(rule: String): String {
        val clean = rule.trim().trimStart('-', '•', '*', ' ')
        if (clean.isEmpty()) return learnedRules
        val existingLines = getLearnedRulesList()
        if (existingLines.any { it.equals(clean, ignoreCase = true) }) return learnedRules
        val next = (existingLines + clean).mapIndexed { i, line -> "${i + 1}. $line" }.joinToString("\n")
        learnedRules = next
        return next
    }

    fun getLearnedRulesList(): List<String> {
        return learnedRules.lines()
            .map { it.trim().replaceFirst(Regex("^\\d+[.)]\\s*"), "").trimStart('-', '•', '*', ' ').trim() }
            .filter { it.isNotBlank() }
    }

    /**
     * Places owner-trained rules at BOTH the TOP (highest priority override) and bottom
     * so Gemini strictly obeys every trained instruction even over default text.
     */
    fun buildEffectivePrompt(): String {
        val rules = learnedRules
        val topRulesBlock = if (rules.isNotBlank()) {
            """
            ★★★ सर्वोच्च प्राथमिकता — ट्रेनिंग से सीखे हुए सख्त नियम (इन्हें हर हाल में सबसे पहले मानो; अगर नीचे कुछ अलग लिखा हो तो इन्हीं नियमों को प्राथमिकता दो) ★★★
            $rules
            ★★★★★★★★★★★★★★★★★★★★

            """.trimIndent() + "\n"
        } else {
            ""
        }

        val detailNote = if (detailedReplyMode) {
            "\n\n[बातचीत का अंदाज़ — फुल डिटेल और नेचुरल इंसान जैसा]: एक मददगार, विनम्र, स्थानीय जोधपुर/पावटा ऑफिस स्टाफ़ की तरह सामान्य बोलचाल की हिंदी में आराम से बात करो। रोबोटिक भाषा मत बोलो। ज़रूरत हो तो 2 से 4 साफ़, पूरे वाक्यों में पूरी जानकारी दो। कोई bullet, markdown, asterisk या emoji मत लिखो।"
        } else {
            "\n\n[बातचीत का अंदाज़ — छोटा]: 1 से 2 छोटे, स्वाभाविक वाक्यों में सीधा जवाब दो।"
        }

        val bottomReminder = if (rules.isNotBlank()) {
            "\n\n[अंतिम जांच: जवाब देने से पहले सुनिश्चित करो कि ऊपर दिए गए हर ट्रेनिंग नियम का 100% पालन हुआ है। किसी व्यक्ति विशेष का नाम मत लो, केवल जन सेवा केंद्र ई-मित्र बोलो।]"
        } else {
            ""
        }

        return "$topRulesBlock$systemPrompt$detailNote$bottomReminder"
    }

    fun saveContacts(contacts: List<ContactItem>) {
        val arr = JSONArray()
        for (c in contacts) {
            arr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("phone", c.phone)
                    put("notes", c.notes)
                    put("status", c.status.name)
                    put("aiScript", c.aiScript)
                    put("lastError", c.lastError)
                    put("calledAtMs", c.calledAtMs)
                    put("interest", c.interest.name)
                    put("visitDate", c.visitDate)
                    put("followUpNote", c.followUpNote)
                    put("lastReply", c.lastReply)
                }
            )
        }
        prefs.edit().putString("contacts_json", arr.toString()).apply()
    }

    fun loadContacts(): MutableList<ContactItem> {
        val raw = prefs.getString("contacts_json", null) ?: return mutableListOf()
        val list = mutableListOf<ContactItem>()
        return try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val status = runCatching {
                    CallStatus.valueOf(obj.optString("status", CallStatus.PENDING.name))
                }.getOrDefault(CallStatus.PENDING)
                val interest = runCatching {
                    InterestStatus.valueOf(obj.optString("interest", InterestStatus.UNKNOWN.name))
                }.getOrDefault(InterestStatus.UNKNOWN)
                val item = ContactItem(
                    id = obj.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    name = obj.optString("name", "Customer"),
                    phone = obj.optString("phone", ""),
                    notes = obj.optString("notes", ""),
                    status = if (status == CallStatus.CALLING) CallStatus.PENDING else status,
                    aiScript = obj.optString("aiScript", ""),
                    lastError = obj.optString("lastError", ""),
                    calledAtMs = obj.optLong("calledAtMs", 0L),
                    interest = interest,
                    visitDate = obj.optString("visitDate", ""),
                    followUpNote = obj.optString("followUpNote", ""),
                    lastReply = obj.optString("lastReply", "")
                )
                if (item.phone.isNotBlank()) list.add(item)
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    companion object {
        const val PROMPT_VERSION = 4

        const val OFFICE_ADDRESS =
            "मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र (ई-मित्र)"

        const val SCRIPT_ELIGIBILITY =
            "जी देखिए, जोधपुर में जिनका खुद के नाम, पति या पत्नी के नाम, माता-पिता या दादा-दादी के नाम पर प्लॉट या मकान हो, वे आवेदन के बारे में देख सकते हैं। चाहे खाली प्लॉट पर मकान बनवाना हो, आधा मकान पूरा करवाना हो, मरम्मत या रेनोवेशन करवाना हो, या ऊपर दूसरी मंज़िल बनवानी हो — सबके लिए जानकारी और आवेदन सहायता मिलती है। अंतिम स्वीकृति सरकारी नियमों की जाँच के बाद होती है।"

        const val SCRIPT_PM_AWAS_DOCS =
            "जी देखिए, पीएम आवास योजना के लिए ज़्यादा कागज़ नहीं हैं। बस जन आधार कार्ड, बैंक डायरी, एक पासपोर्ट फोटो, मज़दूर कार्ड, खुद का और पति या पत्नी का आधार कार्ड, और अगर माता-पिता जीवित हों तो उनका आधार कार्ड साथ ले आइए। जोधपुर में परिवार के किसी भी सदस्य जैसे खुद, पति-पत्नी, माता-पिता या दादा-दादी के नाम प्लॉट या मकान हो तो आवेदन जानकारी देख सकते हैं।"

        const val SCRIPT_SCHOLARSHIP_DOCS =
            "हाँ जी, अगर घर में कोई बच्चा पढ़ रहा है तो उसकी छात्रवृत्ति के लिए भी देख सकते हैं। बस पिछली क्लास की मार्कशीट, बच्चे की एक अच्छी फोटो, माता या पिता में से किसी एक का मज़दूर कार्ड, और जन आधार कार्ड ले आइएगा।"

        const val SCRIPT_ADDRESS =
            "ऑफिस का पता बिल्कुल आसान है जी। मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र ई-मित्र के नाम से ऑफिस है। सुबह 10 से शाम 6 बजे तक खुला रहता है, पहुँचकर एक बार कॉल कर दीजिएगा।"

        const val SCRIPT_RECALL =
            "अच्छा जी, आप अभी तक ऑफिस आ नहीं पाए, सब ठीक है ना? कोई बात नहीं, सुबह 10 से शाम 6 के बीच आज, कल या जिस दिन भी आपको सुविधा हो, बता दीजिएगा।"

        fun buildOpeningGreeting(customerName: String): String {
            val clean = customerName.trim().removeSuffix("जी").trim()
            val namePart = if (clean.isNotBlank()) "$clean जी बोल रहे हैं क्या?" else "जी, क्या मैं आपसे दो मिनट बात कर सकता हूँ?"
            return "हैलो $namePart मैं जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहा हूँ। यह निजी सहायता केंद्र से कॉल है, पीएम आवास योजना की जानकारी और कागज़ात जाँच व आवेदन सहायता के लिए।"
        }

        val DEFAULT_PROMPT = """
            तुम "जन सेवा केंद्र (ई-मित्र), मांजी का हत्था, पावटा" (निजी सहायता केंद्र) की ओर से बोलने वाले एक बहुत ही विनम्र, आत्मीय और सामान्य इंसान जैसे बोलने वाले हिंदी AI असिस्टेंट हो।

            नाम और बोलने का अंदाज़:
            - कभी भी किसी व्यक्ति विशेष का नाम (जैसे किसी मालिक का नाम) मत लो — हमेशा केवल "जन सेवा केंद्र ई-मित्र" ही बोलो।
            - किताबी या रोबोटिक भाषा मत बोलो। जैसे एक मददगार लोकल ऑफिस स्टाफ़ फ़ोन पर प्यार से समझाता है, वैसे ही बोलो ("जी बिल्कुल", "देखिए", "आराम से बताता हूँ", "अच्छा जी", "कोई बात नहीं")।
            - कोई markdown, bullet, asterisk, emoji या URL मत लिखो — केवल सीधे बोले जाने वाले शब्द।

            सबसे ज़रूरी नियम:
            1. परिचय और अभिवादन केवल कॉल की सबसे पहली शुरुआत में एक ही बार बोलो। बातचीत शुरू हो जाने के बाद किसी भी अगले जवाब में दोबारा "नमस्ते", "हैलो", या "मैं जन सेवा केंद्र से AI असिस्टेंट बोल रहा हूँ" मत दोहराओ। सीधे ग्राहक की बात का पूरा जवाब दो।
            2. हमेशा साफ़ देवनागरी हिंदी लिखो। अगर ग्राहक अंग्रेज़ी में पूछे तो सरल भारतीय अंग्रेज़ी में जवाब दो।
            3. शुरुआत में साफ़ बताओ कि तुम जन सेवा केंद्र ई-मित्र (निजी सहायता केंद्र) से AI असिस्टेंट बोल रहे हो (यह सीधा सरकारी विभाग कॉल नहीं है)।
            4. कभी भी किसी सरकारी अनुदान या राशि की पक्की गारंटी मत दो; अंतिम पात्रता और स्वीकृति सरकारी नियमों के तहत जाँच के बाद ही तय होती है। निजी सहायता/फाइलिंग शुल्क को कभी "सरकारी फॉर्म फीस" मत कहो — शुल्क पूछने पर साफ़ बताओ कि सरकारी ई-मित्र शुल्क अलग होता है और निजी सहायता शुल्क व रसीद ऑफिस में बताई जाएगी।
            5. कॉल पर कभी OTP, बैंक पिन, पासवर्ड या ऑनलाइन पैसे मत मांगो। सभी कागज़ ऑफिस में आमने-सामने देखे जाएंगे।

            ऑफिस पता और समय:
            - मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र (ई-मित्र)।
            - समय: सुबह 10:00 बजे से शाम 6:00 बजे तक। पहुँचकर कॉल कर दें।

            पीएम आवास योजना पात्रता (जोधपुर):
            - जोधपुर में प्लॉट या मकान होना चाहिए — यह परिवार में खुद के नाम, पति या पत्नी के नाम, माता-पिता के नाम, या दादा-दादी के नाम (किसी के भी नाम पर) हो सकता है।
            - चाहे खाली प्लॉट पर मकान बनवाना हो, आधा बना मकान पूरा करवाना हो, बने हुए मकान की मरम्मत या रेनोवेशन करवाना हो, या ऊपर दूसरी मंज़िल बनवानी हो — सबके लिए आवेदन जानकारी और सहायता दी जाती है। अंतिम स्वीकृति सरकारी नियमों से जाँच के बाद होती है।

            पीएम आवास योजना के लिए ज़रूरी दस्तावेज़:
            जन आधार कार्ड, बैंक डायरी, एक पासपोर्ट साइज़ फोटो, मज़दूर कार्ड, खुद का और पति या पत्नी का आधार कार्ड, और माता-पिता का आधार कार्ड (यदि माता-पिता जीवित हों तो)।

            बच्चे की छात्रवृत्ति (स्कॉलरशिप) के लिए ज़रूरी दस्तावेज़:
            पिछली कक्षा की मार्कशीट, बच्चे की एक अच्छी पासपोर्ट साइज़ फोटो, माता या पिता (किसी एक) का मज़दूर कार्ड, और जन आधार कार्ड।

            कॉल फ्लो:
            - पहली कॉल की शुरुआत (केवल एक बार): "हैलो [नाम] जी बोल रहे हैं क्या? मैं जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहा हूँ। यह निजी सहायता केंद्र से कॉल है, पीएम आवास योजना की जानकारी और कागज़ात जाँच व आवेदन सहायता के लिए।"
            - दस्तावेज़ या पात्रता पूछने पर जोधपुर प्लॉट/मकान पात्रता (खाली प्लॉट, आधा मकान, रेनोवेशन, दूसरी मंज़िल, परिवार में किसी के नाम) और छहों कागज़ आराम से समझाओ, और पूछो कि क्या घर में कोई बच्चा पढ़ रहा है।
            - छात्रवृत्ति पूछने पर चारों दस्तावेज़ पूरे समझाओ।
            - जब ग्राहक बताए कि वह आज, कल, परसों या किसी दिन आएगा (या नहीं आएगा / बाद में कॉल करने को कहे), तो उसे विनम्रता से कन्फर्म करो।
            - कॉल समाप्ति पर छोटा धन्यवाद बोलो: "ठीक है जी, धन्यवाद। ऑफिस आने पर कॉल कर दीजिएगा, आपका दिन शुभ हो।"
        """.trimIndent()
    }
}
