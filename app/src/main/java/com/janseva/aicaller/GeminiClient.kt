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
                text = "नमस्ते ${contact.name}, मैं निजी जन सेवा केंद्र ई-मित्र से AI असिस्टेंट बोल रहा हूँ। कृपया Gemini API Key सेटिंग्स में डालें।",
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
            append("ग्राहक के लिए 1-2 छोटे, विनम्र, साफ़ हिंदी वाक्यों में शुरुआती कॉल स्क्रिप्ट लिखो (स्पष्ट AI परिचय के साथ)।")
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
                    .put("temperature", 0.5)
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
                            text = fallbackLine(contact.name),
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
            text = fallbackLine(contact.name),
            error = lastError.ifEmpty { "All models failed" }
        )
    }

    suspend fun generateReply(
        apiKey: String,
        primaryModel: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        customerContext: String = ""
    ): GeminiResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiResult(
                ok = false,
                text = "नमस्ते, कृपया सेटिंग्स में Gemini API Key डालकर Save करें।",
                error = "API key missing"
            )
        }

        val models = linkedSetOf(
            primaryModel.ifBlank { "gemini-3.5-flash-lite" },
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
        ).toList()

        val sysText = if (customerContext.isNotBlank()) {
            "$systemPrompt\n\nActive call context: $customerContext"
        } else {
            systemPrompt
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
                    .put("temperature", 0.5)
                    .put("maxOutputTokens", 140)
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
                            text = fallbackLine("जी"),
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
            text = fallbackLine("जी"),
            error = lastError.ifEmpty { "All models failed" }
        )
    }

    private fun fallbackLine(name: String): String {
        return "नमस्ते $name, मैं देवेंद्र जी के निजी जन सेवा केंद्र ई-मित्र से AI असिस्टेंट बोल रहा हूँ। बताइए, मैं आपकी क्या मदद कर सकता हूँ?"
    }
}
