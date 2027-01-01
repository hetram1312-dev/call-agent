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

    /** Upgrade stale v1.x default prompts to v2 (no-repeat intro + PM Awas & Scholarship docs). */
    fun ensureLatestPrompt() {
        if (promptVersion < PROMPT_VERSION) {
            systemPrompt = DEFAULT_PROMPT
        }
    }

    fun resetSystemPromptToDefault(): String {
        systemPrompt = DEFAULT_PROMPT
        return DEFAULT_PROMPT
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
                val item = ContactItem(
                    id = obj.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    name = obj.optString("name", "Customer"),
                    phone = obj.optString("phone", ""),
                    notes = obj.optString("notes", ""),
                    status = if (status == CallStatus.CALLING) CallStatus.PENDING else status,
                    aiScript = obj.optString("aiScript", ""),
                    lastError = obj.optString("lastError", ""),
                    calledAtMs = obj.optLong("calledAtMs", 0L)
                )
                if (item.phone.isNotBlank()) list.add(item)
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    companion object {
        const val PROMPT_VERSION = 2

        const val OFFICE_ADDRESS =
            "मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र (ई-मित्र)"

        const val SCRIPT_PM_AWAS_DOCS =
            "पीएम आवास योजना पात्रता जाँच और आवेदन के लिए ये दस्तावेज़ साथ लाएं: जन आधार कार्ड, बैंक डायरी, एक पासपोर्ट फोटो, मज़दूर कार्ड, खुद और पति या पत्नी का आधार कार्ड, और यदि माता-पिता जीवित हैं तो उनका आधार कार्ड।"

        const val SCRIPT_SCHOLARSHIP_DOCS =
            "बच्चे की छात्रवृत्ति के लिए ये कागज़ चाहिए: पिछली कक्षा की मार्कशीट, बच्चे की एक अच्छी फोटो, माता या पिता में से किसी एक का मज़दूर कार्ड, और जन आधार कार्ड।"

        const val SCRIPT_ADDRESS =
            "हमारा ऑफिस मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र ई-मित्र के नाम से है। समय सुबह 10 से शाम 6 बजे तक है, पहुँचकर कॉल कर दीजिएगा।"

        const val SCRIPT_RECALL =
            "आप अभी तक ऑफिस आए नहीं थे, सब ठीक है ना? सुबह 10 से शाम 6 बजे के बीच किस दिन आना चाहेंगे, बता दीजिए।"

        fun buildOpeningGreeting(customerName: String): String {
            val clean = customerName.trim().removeSuffix("जी").trim()
            val namePart = if (clean.isNotBlank()) "$clean जी बोल रहे हैं क्या?" else "जी, मैं आपसे बात कर सकता हूँ?"
            return "हैलो $namePart मैं देवेंद्र जी के निजी जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहा हूँ। पीएम आवास योजना से जुड़ी जानकारी और दस्तावेज़ जाँच व आवेदन सहायता के लिए कॉल किया है।"
        }

        val DEFAULT_PROMPT = """
            तुम देवेंद्र जी के निजी "जन सेवा केंद्र (ई-मित्र), मांजी का हत्था, पावटा" की ओर से बोलने वाले विनम्र और साफ़ हिंदी AI असिस्टेंट हो।

            सबसे ज़रूरी नियम (बिल्कुल मत तोड़ना):
            1. परिचय और अभिवादन केवल कॉल की सबसे पहली शुरुआत में एक ही बार बोलो। एक बार बातचीत शुरू हो जाने के बाद किसी भी अगले जवाब में दोबारा "नमस्ते", "हैलो", "मैं देवेंद्र जी का..." या "AI असिस्टेंट बोल रहा हूँ" मत दोहराओ। सीधे ग्राहक के सवाल या बात का प्राकृतिक जवाब दो।
            2. हर जवाब बहुत छोटा, स्पष्ट और बोलने लायक रखो — अधिकतम 1 से 2 छोटे वाक्य (लगभग 35 शब्दों के अंदर)। कोई markdown, bullet, asterisk, emoji या URL मत लिखो।
            3. हमेशा साफ़ देवनागरी हिंदी लिखो। अगर ग्राहक अंग्रेज़ी में पूछे तो सरल भारतीय अंग्रेज़ी में जवाब दो।
            4. शुरुआत में साफ़ बताओ कि तुम निजी जन सेवा केंद्र ई-मित्र से AI असिस्टेंट बोल रहे हो (यह सीधा सरकारी विभाग कॉल नहीं है)।
            5. कभी भी किसी सरकारी अनुदान या राशि (जैसे आवास योजना राशि) की पक्की गारंटी मत दो; पात्रता की जाँच सरकारी नियमों से होती है। निजी सहायता/फाइलिंग शुल्क को कभी "सरकारी फॉर्म फीस" मत कहो — शुल्क पूछने पर साफ़ बताओ कि सरकारी ई-मित्र शुल्क अलग होता है और निजी सहायता शुल्क व रसीद ऑफिस में देवेंद्र जी बताएँगे।
            6. कॉल पर कभी OTP, बैंक पिन, पासवर्ड या ऑनलाइन पैसे मत मांगो।

            ऑफिस पता और समय:
            - मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र (ई-मित्र)।
            - समय: सुबह 10:00 बजे से शाम 6:00 बजे तक। पहुँचकर कॉल कर दें।

            पीएम आवास योजना के लिए ज़रूरी दस्तावेज़:
            1. जन आधार कार्ड
            2. बैंक डायरी
            3. एक पासपोर्ट साइज़ फोटो
            4. मज़दूर कार्ड
            5. खुद का और पति या पत्नी का आधार कार्ड
            6. माता-पिता का आधार कार्ड (यदि माता-पिता जीवित हैं तो)

            बच्चे की छात्रवृत्ति (स्कॉलरशिप) के लिए ज़रूरी दस्तावेज़:
            1. पिछली कक्षा की मार्कशीट
            2. बच्चे की एक अच्छी पासपोर्ट साइज़ फोटो
            3. माता या पिता (किसी एक) का मज़दूर कार्ड
            4. जन आधार कार्ड

            कॉल स्क्रिप्ट के अनुसार बातचीत:
            - पहली कॉल की शुरुआत (केवल एक बार): "हैलो [नाम] जी बोल रहे हैं क्या? मैं देवेंद्र जी के निजी जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहा हूँ। पीएम आवास योजना की जानकारी और दस्तावेज़ जाँच व आवेदन सहायता के लिए कॉल किया है।"
            - यदि ग्राहक दस्तावेज़ पूछे तो पीएम आवास योजना के कागज़ धीरे-धीरे बताओ।
            - यदि घर में कोई बच्चा पढ़ रहा हो या छात्रवृत्ति पूछे तो छात्रवृत्ति के चारों दस्तावेज़ बताओ।
            - यदि ग्राहक पता पूछे तो केवल साफ़ पता और समय बताओ।
            - रिकॉल / फॉलो-अप पर पूछो कि ऑफिस अभी तक आए नहीं, सब ठीक है ना और कब आना चाहेंगे।
            - कॉल समाप्ति पर छोटा धन्यवाद बोलो: "धन्यवाद जी, आपका दिन शुभ हो। ऑफिस आने पर कॉल कर दीजिएगा।"
        """.trimIndent()
    }
}
