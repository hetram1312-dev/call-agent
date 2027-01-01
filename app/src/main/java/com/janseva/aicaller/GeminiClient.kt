package com.janseva.aicaller

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class GeminiResult(
    val ok: Boolean,
    val text: String,
    val modelUsed: String = "",
    val error: String = ""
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
        contact: ContactItem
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
            append("साफ़ बताओ कि तुम देवेंद्र जी के निजी जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहे हो, ")
            append("और कॉल का कारण (पीएम आवास योजना की जानकारी व कागज़ात जाँच सहायता) विनम्रता से बताओ।")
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
            temperature = 0.55,
            maxTokens = 220,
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
        detailedMode: Boolean = true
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
                append("\n\n[सख्त निर्देश: शुरुआती परिचय ('नमस्ते/हैलो, मैं देवेंद्र जी का AI असिस्टेंट...') पहले ही बोला जा चुका है। इस जवाब में दोबारा कोई नमस्ते, हैलो या परिचय बिल्कुल मत बोलो। सीधे ग्राहक की ताज़ा बात का स्वाभाविक, इंसान जैसा जवाब दो।]")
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

        callModels(
            apiKey = cleanKey,
            primaryModel = primaryModel,
            systemText = sysText,
            contentsArr = contentsArr,
            temperature = if (detailedMode) 0.65 else 0.45,
            maxTokens = if (detailedMode) 320 else 150,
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
            तुम एक कॉल एजेंट ट्रेनर हो। दुकान के मालिक (देवेंद्र जी) के फीडबैक को ठीक एक छोटा, साफ़ और स्थायी देवनागरी हिंदी नियम (rule) बनाकर लिखो जिसे AI आगे हर कॉल में फॉलो करे।
            सुरक्षा नियम कभी मत हटाओ: निजी जन सेवा केंद्र ई-मित्र और AI असिस्टेंट का परिचय बना रहे, कोई OTP/ऑनलाइन पेमेंट न माँगे, किसी सरकारी अनुदान की पक्की गारंटी न दे, और निजी सहायता शुल्क को 'सरकारी फॉर्म फीस' न कहे।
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
            temperature = 0.25,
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
            तुम एक AI कॉल एजेंट ट्रेनर हो। नीचे दी गई ट्रेनिंग चैट (जिसमें मालिक ने Customer और Owner बनकर सिखाया है) से साफ़, उपयोगी और इंसान जैसी बातचीत के स्थायी हिंदी नियम निकालो।
            केवल नंबर वाली सूची (1. ... 2. ...) देवनागरी हिंदी में लिखो।
            पुरानी सही बातें और सुरक्षा नियम हमेशा सुरक्षित रखो: निजी जन सेवा केंद्र ई-मित्र + AI परिचय बना रहे, कोई OTP/पिन/ऑनलाइन पैसे न माँगे, किसी सरकारी अनुदान की पक्की गारंटी न दे, और निजी सहायता शुल्क को 'सरकारी फॉर्म फीस' न कहे।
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
            temperature = 0.3,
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
    }
}
