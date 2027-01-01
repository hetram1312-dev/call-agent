package com.janseva.aicaller

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GeminiResult(
    val ok: Boolean,
    val text: String,
    val modelUsed: String = "",
    val error: String = ""
)

data class FollowUpDetection(
    val interest: InterestStatus,
    val visitDate: String,
    val summary: String
)

class GeminiClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    suspend fun generateOpeningScript(
        apiKey: String,
        primaryModel: String,
        systemPrompt: String,
        contact: ContactItem,
        hasCustomRules: Boolean = false
    ): GeminiResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiResult(
                ok = false,
                text = CallStorage.buildOpeningGreeting(contact.name),
                error = "API key missing"
            )
        }

        val userPrompt = buildString {
            append("ग्राहक का नाम: ").append(contact.name).append('\n')
            append("फोन: ").append(contact.phone).append('\n')
            if (contact.notes.isNotBlank()) {
                append("कॉल का कारण/नोट: ").append(contact.notes).append('\n')
            }
            append("कॉल की पहली शुरुआती लाइन लिखो (सामान्य इंसान की तरह आत्मीय हिंदी में): ")
            append("'हैलो ").append(contact.name).append(" जी बोल रहे हैं क्या?' से शुरू करो, ")
            append("साफ़ बताओ कि तुम जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा (निजी सहायता केंद्र) से AI असिस्टेंट बोल रहे हो, ")
            append("किसी व्यक्ति विशेष का नाम मत लो, और कॉल का कारण (पीएम आवास योजना की जानकारी व कागज़ात जाँच सहायता) बताओ।")
        }

        val contentsArr = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
        )

        callModels(
            apiKey = cleanKey,
            primaryModel = primaryModel,
            systemText = systemPrompt,
            contentsArr = contentsArr,
            temperature = if (hasCustomRules) 0.35 else 0.52,
            maxTokens = 230,
            fallback = CallStorage.buildOpeningGreeting(contact.name),
            stripIntro = false
        )
    }

    suspend fun generateReply(
        apiKey: String,
        primaryModel: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        customerContext: String = "",
        alreadyIntroduced: Boolean = false,
        detailedMode: Boolean = true,
        hasCustomRules: Boolean = false
    ): GeminiResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiResult(
                ok = false,
                text = "कृपया सेटिंग्स में Gemini API Key डालकर Save करें।",
                error = "API key missing"
            )
        }

        val sysText = buildString {
            append(systemPrompt)
            if (customerContext.isNotBlank()) {
                append("\n\nActive call context: ").append(customerContext)
            }
            if (alreadyIntroduced) {
                append("\n\n[सख्त निर्देश: शुरुआती परिचय पहले ही बोला जा चुका है। इस जवाब में दोबारा कोई नमस्ते, हैलो या परिचय बिल्कुल मत बोलो। सीधे ग्राहक की ताज़ा बात का स्वाभाविक जवाब दो।]")
            }
        }

        val contentsArr = JSONArray()
        val trimmed = history.takeLast(18).dropWhile { it.first == "model" }
        for ((role, msg) in trimmed) {
            val apiRole = if (role == "model") "model" else "user"
            contentsArr.put(
                JSONObject()
                    .put("role", apiRole)
                    .put("parts", JSONArray().put(JSONObject().put("text", msg)))
            )
        }

        val temp = when {
            hasCustomRules -> 0.35
            detailedMode -> 0.60
            else -> 0.42
        }

        callModels(
            apiKey = cleanKey,
            primaryModel = primaryModel,
            systemText = sysText,
            contentsArr = contentsArr,
            temperature = temp,
            maxTokens = if (detailedMode) 340 else 155,
            fallback = "जी, आपकी आवाज़ ठीक से नहीं आई। कृपया एक बार फिर से बता दीजिए।",
            stripIntro = alreadyIntroduced
        )
    }

    /** Distills a single owner correction into one reusable Hindi rule. */
    suspend fun distillOwnerRule(
        apiKey: String,
        primaryModel: String,
        lastCustomerMsg: String,
        lastAiMsg: String,
        ownerInstruction: String
    ): GeminiResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiResult(ok = false, text = "", error = "API key missing")
        }

        val sys = """
            तुम एक कॉल एजेंट ट्रेनर हो। मालिक के फीडबैक को ठीक एक छोटा, स्पष्ट और सख्त देवनागरी हिंदी नियम बनाकर लिखो जिसे AI आगे हर कॉल में सबसे पहले फॉलो करे।
            हमेशा केवल 'जन सेवा केंद्र ई-मित्र' नाम रखो (किसी व्यक्ति विशेष का नाम मत लिखो)।
            सुरक्षा नियम कभी मत हटाओ: AI असिस्टेंट व निजी सहायता केंद्र का परिचय बना रहे, कोई OTP/ऑनलाइन पेमेंट न माँगे, किसी सरकारी अनुदान की पक्की गारंटी न दे, और निजी सहायता शुल्क को 'सरकारी फॉर्म फीस' न कहे।
            सिर्फ 1 लाइन का नियम लिखो — कोई heading, bullet, quote या extra explanation मत दो।
        """.trimIndent()

        val user = buildString {
            if (lastCustomerMsg.isNotBlank()) append("ग्राहक ने कहा: ").append(lastCustomerMsg).append('\n')
            if (lastAiMsg.isNotBlank()) append("AI ने पहले बोला: ").append(lastAiMsg).append('\n')
            append("मालिक का निर्देश / सही जवाब: ").append(ownerInstruction).append('\n')
            append("अब इससे एक साफ़ स्थायी हिंदी नियम बनाओ।")
        }

        val contentsArr = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", user)))
        )

        callModels(
            apiKey = cleanKey,
            primaryModel = primaryModel,
            systemText = sys,
            contentsArr = contentsArr,
            temperature = 0.2,
            maxTokens = 140,
            fallback = "",
            stripIntro = false
        )
    }

    /** Extracts clean permanent rules from the full training role-play log. */
    suspend fun extractTrainingRules(
        apiKey: String,
        primaryModel: String,
        trainingTranscript: String,
        existingRules: String
    ): GeminiResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiResult(ok = false, text = "", error = "API key missing")
        }

        val sys = """
            तुम एक AI कॉल एजेंट ट्रेनर हो। ट्रेनिंग चैट (Customer और Owner) से साफ़, सख्त और इंसान जैसी बातचीत के स्थायी हिंदी नियम निकालो।
            केवल नंबर वाली सूची (1. ... 2. ...) देवनागरी हिंदी में लिखो।
            हमेशा केवल 'जन सेवा केंद्र ई-मित्र' नाम रखो (किसी व्यक्ति विशेष का नाम मत लिखो)।
            सुरक्षा नियम सुरक्षित रखो: निजी सहायता केंद्र + AI परिचय बना रहे, कोई OTP/पिन/ऑनलाइन पैसे न माँगे, किसी सरकारी अनुदान की पक्की गारंटी न दे, और निजी सहायता शुल्क को 'सरकारी फॉर्म फीस' न कहे।
            कोई extra भूमिका, markdown (* ya #) या english explanation मत लिखो।
        """.trimIndent()

        val user = buildString {
            if (existingRules.isNotBlank()) {
                append("पहले के नियम:\n").append(existingRules).append("\n\n")
            }
            append("नई ट्रेनिंग चैट:\n").append(trainingTranscript).append("\n\n")
            append("अब पूरे अपडेटेड और साफ़ नियम (1, 2, 3...) लिखो।")
        }

        val contentsArr = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", user)))
        )

        callModels(
            apiKey = cleanKey,
            primaryModel = primaryModel,
            systemText = sys,
            contentsArr = contentsArr,
            temperature = 0.25,
            maxTokens = 520,
            fallback = "",
            stripIntro = false
        )
    }

    private fun callModels(
        apiKey: String,
        primaryModel: String,
        systemText: String,
        contentsArr: JSONArray,
        temperature: Double,
        maxTokens: Int,
        fallback: String,
        stripIntro: Boolean
    ): GeminiResult {
        val models = linkedSetOf(
            primaryModel.ifBlank { "gemini-3.5-flash-lite" },
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
        ).toList()

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemText))
                )
            )
            put("contents", contentsArr)
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", temperature)
                    .put("maxOutputTokens", maxTokens)
            )
        }.toString()

        var lastError = ""
        for (model in models) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonType))
                .build()

            try {
                http.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code} ($model)"
                        if (resp.code == 429 || resp.code == 404 || resp.code >= 500) {
                            return@use
                        }
                        return GeminiResult(
                            ok = false,
                            text = fallback,
                            modelUsed = model,
                            error = lastError
                        )
                    }
                    val root = JSONObject(bodyStr)
                    val rawText = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        .orEmpty()
                        .trim()
                        .replace("*", "")
                        .replace("#", "")
                    val cleaned = if (stripIntro) stripRepeatedIntro(rawText) else rawText
                    if (cleaned.isNotEmpty()) {
                        return GeminiResult(ok = true, text = cleaned, modelUsed = model)
                    }
                    lastError = "Empty response ($model)"
                }
            } catch (exc: Exception) {
                lastError = "${exc.javaClass.simpleName}: ${exc.message.orEmpty()}"
            }
        }

        return GeminiResult(
            ok = false,
            text = fallback,
            error = lastError.ifEmpty { "All models failed" }
        )
    }

    /** Guardrail that strips a repeated greeting sentence on subsequent turns. */
    private fun stripRepeatedIntro(text: String): String {
        val trimmed = text.trim()
        val match = REPEATED_INTRO_REGEX.find(trimmed) ?: return trimmed
        val remainder = trimmed.substring(match.range.last + 1).trim()
        return if (remainder.length >= 4) remainder else trimmed
    }

    companion object {
        private val REPEATED_INTRO_REGEX = Regex(
            """^(?:नमस्ते|नमस्कार|हैलो|हेलो)[^।!?]{0,140}(?:AI\s*असिस्टेंट|असिस्टेंट|जन सेवा केंद्र|ई-मित्र)[^।!?]*[।!?]\s*""",
            RegexOption.IGNORE_CASE
        )

        /**
         * Fast zero-latency Hindi/Hinglish/English detector for visit date & interest level.
         * Automatically records "आज", "कल", "परसों", weekdays, interested, callback, or not interested.
         */
        fun classifyCustomerReply(rawText: String): FollowUpDetection? {
            val t = rawText.trim().lowercase(Locale.ROOT)
            if (t.length < 2) return null

            val dateFmt = SimpleDateFormat("dd MMM", Locale.getDefault())
            fun offsetLabel(days: Int, word: String): String {
                val cal = Calendar.getInstance()
                cal.add(Calendar.DAY_OF_YEAR, days)
                return "$word (${dateFmt.format(cal.time)})"
            }

            // Detect explicit not-interested signals first
            val notIntKeywords = listOf(
                "नहीं चाहिए", "नहीं आना", "नहीं करवाना", "मत करो", "दिलचस्पी नहीं",
                "ज़रूरत नहीं", "जरूरत नहीं", "इंटरेस्ट नहीं", "गलत नंबर",
                "nahi chahiye", "nahi aana", "not interested", "wrong number", "don't call"
            )
            if (notIntKeywords.any { t.contains(it) }) {
                return FollowUpDetection(InterestStatus.NOT_INTERESTED, "", rawText.take(120))
            }

            // Detect relative dates
            val detectedDate = when {
                t.contains("परसों") || t.contains("parso") || t.contains("day after") -> offsetLabel(2, "परसों")
                t.contains("कल") || t.contains("kal") || t.contains("tomorrow") -> offsetLabel(1, "कल")
                t.contains("आज") || t.contains("aaj") || t.contains("today") -> offsetLabel(0, "आज")
                t.contains("सोमवार") || t.contains("monday") -> "सोमवार"
                t.contains("मंगलवार") || t.contains("tuesday") -> "मंगलवार"
                t.contains("बुधवार") || t.contains("wednesday") -> "बुधवार"
                t.contains("गुरुवार") || t.contains("thursday") -> "गुरुवार"
                t.contains("शुक्रवार") || t.contains("friday") -> "शुक्रवार"
                t.contains("शनिवार") || t.contains("saturday") -> "शनिवार"
                t.contains("रविवार") || t.contains("sunday") -> "रविवार"
                else -> ""
            }

            val callbackKeywords = listOf(
                "बाद में", "शाम को कॉल", "कॉल करना", "फोन करना", "बिज़ी", "बिजी", "व्यस्त",
                "call later", "busy", "baad mein", "shaam ko call"
            )
            if (callbackKeywords.any { t.contains(it) }) {
                return FollowUpDetection(InterestStatus.CALLBACK, detectedDate, rawText.take(120))
            }

            val intKeywords = listOf(
                "आऊँगा", "आऊंगा", "आऊँगी", "आएंगे", "आ जाऊँगा", "आ जाऊंगा", "आता हूँ",
                "ठीक है", "कागज़", "कागज", "दस्तावेज़", "करवाना है", "आना है", "आ सकता",
                "aaunga", "aunga", "aaungi", "aayenge", "interested", "kagaz", "documents"
            )
            if (detectedDate.isNotEmpty() || intKeywords.any { t.contains(it) }) {
                return FollowUpDetection(InterestStatus.INTERESTED, detectedDate, rawText.take(120))
            }

            return null
        }
    }
}
