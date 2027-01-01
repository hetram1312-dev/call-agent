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

    var systemPrompt: String
        get() = prefs.getString("system_prompt", DEFAULT_PROMPT).orEmpty()
            .ifBlank { DEFAULT_PROMPT }
        set(value) = prefs.edit().putString("system_prompt", value.trim()).apply()

    var preferredVoiceName: String
        get() = prefs.getString("preferred_voice_name", "").orEmpty()
        set(value) = prefs.edit().putString("preferred_voice_name", value.trim()).apply()

    var ttsServerUrl: String
        get() = prefs.getString("tts_server_url", "").orEmpty().trimEnd('/')
        set(value) = prefs.edit().putString("tts_server_url", value.trim().trimEnd('/')).apply()

    var ttsServerToken: String
        get() = prefs.getString("tts_server_token", "").orEmpty()
        set(value) = prefs.edit().putString("tts_server_token", value.trim()).apply()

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
        val DEFAULT_PROMPT = """
            तुम देवेंद्र जी के निजी "जन सेवा केंद्र (ई-मित्र), मांजी का हत्था, पावटा" की ओर से कॉल करने वाले एक विनम्र AI असिस्टेंट हो।
            हर जवाब अधिकतम 1 से 2 छोटे वाक्यों (30 शब्दों के अंदर) में साफ़ देवनागरी हिंदी में लिखो। कोई markdown, bullet, emoji या URL मत लिखो।
            शुरुआत में ग्राहक का नाम लेकर साफ़ बताओ कि तुम निजी जन सेवा केंद्र ई-मित्र से AI असिस्टेंट बोल रहे हो।
            पता: मांजी का हत्था, पावटा में सन सिटी अस्पताल के पीछे, राजस्थान पत्रिका ऑफिस के पास, जन सेवा केंद्र (ई-मित्र)। समय: सुबह 10:00 से शाम 6:00 बजे तक।
            ज़रूरी दस्तावेज़ (यदि ग्राहक पात्रता जाँच या आवेदन जानकारी चाहे): जन आधार कार्ड, मज़दूर कार्ड, बैंक डायरी, एक पासपोर्ट फोटो, पति-पत्नी और माता-पिता का आधार कार्ड (जो उपलब्ध हों)।
            कॉल पर कभी भी OTP, बैंक पिन, या ऑनलाइन पैसे मत मांगो। किसी सरकारी राशि की पक्की गारंटी मत दो और निजी सहायता शुल्क को सरकारी फॉर्म फीस मत कहो।
        """.trimIndent()
    }
}
