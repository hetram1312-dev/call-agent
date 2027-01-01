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
        .readTimeout(25, TimeUnit.SECONDS)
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

        val models = linkedSetOf(
            primaryModel.ifBlank { "gemini-3.5-flash-lite" },
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
        ).toList()

        val userPrompt = buildString {
            append("ग्राहक का नाम: ").append(contact.name).append('\n')
            append("फोन: ").append(contact.phone).append('\n')
            if (contact.notes.isNotBlank()) {
                append("कॉल का कारण/नोट: ").append(contact.notes).append('\n')
            }
            append("कॉल की केवल पहली शुरुआती लाइन लिखो (1-2 छोटे हिंदी वाक्य): ")
            append("'हैलो ").append(contact.name).append(" जी बोल रहे हैं क्या?' से शुरू करो, ")
            append("साफ़ बताओ कि तुम देवेंद्र जी के निजी जन सेवा केंद्र ई-मित्र, मांजी का हत्था, पावटा से AI असिस्टेंट बोल रहे हो, ")
            append("और कॉल का कारण (पीएम आवास योजना की जानकारी / दस्तावेज़ जाँच व सहायता) विनम्रता से बताओ।")
        }

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.45)
                    .put("maxOutputTokens", 180)
            )
        }.toString()

        var lastError = ""
        for (model in models) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$cleanKey"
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
                        return@withContext GeminiResult(
                            ok = false,
                            text = CallStorage.buildOpeningGreeting(contact.name),
                            modelUsed = model,
                            error = lastError
                        )
                    }
                    val root = JSONObject(bodyStr)
                    val text = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        .orEmpty()
                        .trim()
                        .replace("*", "")
                        .replace("#", "")
                    if (text.isNotEmpty()) {
                        return@withContext GeminiResult(ok = true, text = text, modelUsed = model)
                    }
                    lastError = "Empty response ($model)"
                }
            } catch (exc: Exception) {
                lastError = "${exc.javaClass.simpleName}: ${exc.message.orEmpty()}"
            }
        }

        GeminiResult(
            ok = false,
            text = CallStorage.buildOpeningGreeting(contact.name),
            error = lastError.ifEmpty { "All models failed" }
        )
    }

    suspend fun generateReply(
        apiKey: String,
        primaryModel: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        customerContext: String = "",
        alreadyIntroduced: Boolean = false
    ): GeminiResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiResult(
                ok = false,
                text = "कृपया सेटिंग्स में Gemini API Key डालकर Save करें।",
                error = "API key missing"
            )
        }

        val models = linkedSetOf(
            primaryModel.ifBlank { "gemini-3.5-flash-lite" },
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
        ).toList()

        val sysText = buildString {
            append(systemPrompt)
            if (customerContext.isNotBlank()) {
                append("\n\nActive call context: ").append(customerContext)
            }
            if (alreadyIntroduced) {
                append("\n\n[सख्त निर्देश: शुरुआती परिचय ('नमस्ते/हैलो, मैं देवेंद्र जी का AI असिस्टेंट...') पहले ही बोला जा चुका है। इस जवाब में दोबारा कोई नमस्ते, हैलो या परिचय बिल्कुल मत बोलो। सीधे ग्राहक की ताज़ा बात का छोटा जवाब दो।]")
            }
        }

        val contentsArr = JSONArray()
        val trimmed = history.takeLast(16).dropWhile { it.first == "model" }
        for ((role, msg) in trimmed) {
            val apiRole = if (role == "model") "model" else "user"
            contentsArr.put(
                JSONObject()
                    .put("role", apiRole)
                    .put("parts", JSONArray().put(JSONObject().put("text", msg)))
            )
        }

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", sysText))
                )
            )
            put("contents", contentsArr)
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.45)
                    .put("maxOutputTokens", 150)
            )
        }.toString()

        var lastError = ""
        for (model in models) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$cleanKey"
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
                        return@withContext GeminiResult(
                            ok = false,
                            text = retryLine(),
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
                    val cleaned = if (alreadyIntroduced) stripRepeatedIntro(rawText) else rawText
                    if (cleaned.isNotEmpty()) {
                        return@withContext GeminiResult(ok = true, text = cleaned, modelUsed = model)
                    }
                    lastError = "Empty response ($model)"
                }
            } catch (exc: Exception) {
                lastError = "${exc.javaClass.simpleName}: ${exc.message.orEmpty()}"
            }
        }

        GeminiResult(
            ok = false,
            text = retryLine(),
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

    private fun retryLine(): String {
        return "जी, आपकी आवाज़ ठीक से नहीं आई। कृपया एक बार फिर से बता दीजिए।"
    }

    companion object {
        private val REPEATED_INTRO_REGEX = Regex(
            """^(?:नमस्ते|नमस्कार|हैलो|हेलो)[^।!?]{0,120}(?:AI\s*असिस्टेंट|असिस्टेंट|जन सेवा केंद्र|ई-मित्र)[^।!?]*[।!?]\s*""",
            RegexOption.IGNORE_CASE
        )
    }
}
