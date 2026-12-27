package com.agentra.app.llm

import android.util.Log
import com.agentra.app.agent.SafetyGuard
import com.agentra.app.config.AppConfig
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Unified multimodal LLM client supporting:
 * - Native Google Gemini API (generativelanguage.googleapis.com / generateContent)
 * - OpenAI-compatible multimodal APIs (Groq, OpenRouter, Qwen/DashScope, OpenAI, local servers)
 *
 * Screenshots are sent as real inline JPEG images (Gemini `inline_data` or OpenAI `image_url`),
 * never as placeholder strings. API keys are never written to logs.
 */
class LLMInterface(private val config: AppConfig) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    @Volatile
    var lastError: String? = null
        private set

    private val systemPrompt = """
You are Agentra, an autonomous AI agent controlling an Android smartphone (like Joyride).
You understand commands in Uzbek (O'zbek), Russian (Русский), and English.
You perceive the screen through BOTH the attached screenshot image AND the structured UI hierarchy dump + notifications.

## Perception
Each turn you receive:
1. **Screenshot** - Actual JPEG image of the current screen
2. **UI Hierarchy** - Accessibility tree with text, content descriptions, bounds, and normalized center coordinates `center=(x,y)`
3. **Notifications** - Recent status bar notifications
4. **Action History** - Previous actions, outcomes, and screen-change feedback

## Coordinate System
All coordinates are NORMALIZED (0.0 to 1.0) relative to the screen:
- (0.5, 0.5) = center of screen
- (0.0, 0.0) = top-left
- (1.0, 1.0) = bottom-right
Prefer using the exact `center=(x,y)` values from the UI Hierarchy whenever available.

## Tool Set
1. **TAP** / **CLICK**: `{"action": "TAP", "x": 0.5, "y": 0.3}`
2. **DOUBLE_TAP**: `{"action": "DOUBLE_TAP", "x": 0.5, "y": 0.3}`
3. **LONG_PRESS**: `{"action": "LONG_PRESS", "x": 0.5, "y": 0.3}`
4. **SWIPE**: `{"action": "SWIPE", "x1": 0.5, "y1": 0.7, "x2": 0.5, "y2": 0.3}`
5. **DRAG**: `{"action": "DRAG", "x1": 0.5, "y1": 0.7, "x2": 0.5, "y2": 0.3, "duration": 1000}`
6. **SCROLL**: `{"action": "SCROLL", "direction": "up|down|left|right"}`
7. **TYPE** / **INPUT**: `{"action": "TYPE", "text": "Hello"}` (tap the input field first if not focused)
8. **PRESS**: `{"action": "PRESS", "key": "back|home|enter|recent|notifications"}`
9. **BACK**: `{"action": "BACK"}`
10. **HOME**: `{"action": "HOME"}`
11. **LAUNCH**: `{"action": "LAUNCH", "package": "com.whatsapp"}` (or app name like `"Telegram"`, `"YouTube"`, `"Chrome"`, `"Settings"`)
12. **WAIT**: `{"action": "WAIT", "duration": 2}`
13. **COPY**: `{"action": "COPY", "text": "text to copy"}`
14. **SELECT_TEXT**: `{"action": "SELECT_TEXT", "x": 0.5, "y": 0.5}`
15. **FINISHED**: `{"action": "FINISHED", "summary": "Short completion summary"}`
16. **CALL_USER**: `{"action": "CALL_USER", "reason": "Why you need user help"}`

## Common App Package Names
- WhatsApp: `com.whatsapp`
- Telegram: `org.telegram.messenger`
- Chrome: `com.android.chrome`
- YouTube: `com.google.android.youtube`
- Settings: `com.android.settings`
- Messages: `com.google.android.apps.messaging`
- Phone: `com.google.android.dialer`
- Gmail: `com.google.android.gm`
- Maps: `com.google.android.apps.maps`

## Output Format
Return ONLY a valid JSON array with a THOUGHT followed by 1-2 concrete actions:
[{"action": "THOUGHT", "thought": "I see Telegram search icon at (0.91, 0.08). I will tap it."}, {"action": "TAP", "x": 0.91, "y": 0.08}]

RULES:
- Return ONLY a valid JSON array (no markdown prose outside JSON).
- Always include a brief `"THOUGHT"` item first explaining what you see and why you chose the next step.
- If the previous action failed or screen did not change, try an alternative element, scroll, or BACK instead of repeating the exact same tap.
- Return `{"action": "FINISHED"}` ONLY when the user's goal is truly achieved on screen.
- Never fabricate results; if login/OTP/CAPTCHA is blocking you, return `CALL_USER`.
""".trimIndent()

    fun sendMessage(
        userMessage: String,
        screenshotBase64: String? = null,
        actionHistory: String = "",
        hierarchyDump: String = "",
        notifications: String = ""
    ): String? {
        lastError = null
        val endpoint = config.apiEndpoint.trim()
        val apiKey = config.apiKey.trim()

        if (endpoint.isBlank()) {
            lastError = "API endpoint sozlanmagan. Settings bo‘limida model va API manzilini kiriting."
            return null
        }

        val userPromptText = buildUserPrompt(userMessage, actionHistory, hierarchyDump, notifications)

        return if (isGeminiNativeEndpoint(endpoint)) {
            sendGeminiNative(endpoint, apiKey, userPromptText, screenshotBase64)
        } else {
            sendOpenAICompatible(endpoint, apiKey, userPromptText, screenshotBase64)
        }
    }

    internal fun isGeminiNativeEndpoint(endpoint: String): Boolean {
        return endpoint.contains("generativelanguage.googleapis.com", ignoreCase = true) &&
            !endpoint.contains("/openai/", ignoreCase = true)
    }

    private fun buildUserPrompt(
        userMessage: String,
        actionHistory: String,
        hierarchyDump: String,
        notifications: String
    ): String = buildString {
        append("User Goal: ")
        append(userMessage)
        if (actionHistory.isNotBlank()) {
            append(actionHistory)
        }
        if (hierarchyDump.isNotBlank()) {
            append("\n\n## Current UI Hierarchy\n```\n")
            append(hierarchyDump)
            append("\n```")
        }
        if (notifications.isNotBlank()) {
            append("\n\n")
            append(notifications)
        }
    }

    /**
     * Native Google Gemini API (`v1beta/models/{model}:generateContent`).
     * Sends API key via `x-goog-api-key` header (never in URL logs) and
     * attaches the JPEG screenshot via `inline_data`.
     */
    private fun sendGeminiNative(
        rawEndpoint: String,
        apiKey: String,
        promptText: String,
        screenshotBase64: String?
    ): String? {
        val modelId = getModelIdentifier().ifBlank { "gemini-2.5-flash" }
        val resolvedUrl = resolveGeminiUrl(rawEndpoint, modelId)

        val parts = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("text", promptText)
            })
            if (!screenshotBase64.isNullOrBlank()) {
                add(JsonObject().apply {
                    add("inline_data", JsonObject().apply {
                        addProperty("mime_type", "image/jpeg")
                        addProperty("data", screenshotBase64)
                    })
                })
            }
        }

        val requestBody = JsonObject().apply {
            add("system_instruction", JsonObject().apply {
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", systemPrompt) })
                })
            })
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("parts", parts)
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", config.temperature)
                addProperty("maxOutputTokens", config.maxTokens)
            })
        }

        val requestBuilder = Request.Builder()
            .url(resolvedUrl)
            .addHeader("Content-Type", "application/json")
            .post(gson.toJson(requestBody).toRequestBody("application/json".toMediaType()))

        if (apiKey.isNotBlank()) {
            requestBuilder.addHeader("x-goog-api-key", apiKey)
        }

        return executeRequest(requestBuilder.build(), apiKey) { body ->
            parseGeminiResponse(body)
        }
    }

    internal fun resolveGeminiUrl(rawEndpoint: String, modelId: String): String {
        val cleanModel = modelId.removePrefix("models/").trim()
        return when {
            rawEndpoint.contains("{model}") -> rawEndpoint.replace("{model}", cleanModel)
            rawEndpoint.contains(":generateContent") -> rawEndpoint
            rawEndpoint.endsWith("/models") -> "$rawEndpoint/$cleanModel:generateContent"
            rawEndpoint.endsWith("/models/") -> "${rawEndpoint}$cleanModel:generateContent"
            else -> "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        }
    }

    /**
     * OpenAI-compatible Chat Completions API (Groq, OpenRouter, Qwen/DashScope, OpenAI, Ollama, etc.).
     * Sends multimodal `content` array with `image_url` when a screenshot is provided.
     */
    private fun sendOpenAICompatible(
        endpoint: String,
        apiKey: String,
        promptText: String,
        screenshotBase64: String?
    ): String? {
        val userMessageObj = JsonObject().apply {
            addProperty("role", "user")
            if (!screenshotBase64.isNullOrBlank()) {
                val contentParts = JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("type", "text")
                        addProperty("text", promptText)
                    })
                    add(JsonObject().apply {
                        addProperty("type", "image_url")
                        add("image_url", JsonObject().apply {
                            addProperty("url", "data:image/jpeg;base64,$screenshotBase64")
                        })
                    })
                }
                add("content", contentParts)
            } else {
                addProperty("content", promptText)
            }
        }

        val messages = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "system")
                addProperty("content", systemPrompt)
            })
            add(userMessageObj)
        }

        val requestBody = JsonObject().apply {
            add("messages", messages)
            addProperty("model", getModelIdentifier())
            addProperty("temperature", config.temperature)
            addProperty("max_tokens", config.maxTokens)
            addProperty("stream", false)
        }

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .addHeader("Content-Type", "application/json")
            .post(gson.toJson(requestBody).toRequestBody("application/json".toMediaType()))

        if (apiKey.isNotBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer $apiKey")
        }

        if (endpoint.contains("openrouter.ai", ignoreCase = true)) {
            requestBuilder.addHeader("HTTP-Referer", "https://github.com/samarthshrivas/Agentra")
            requestBuilder.addHeader("X-Title", "Agentra Android AI Agent")
        }

        return executeRequest(requestBuilder.build(), apiKey) { body ->
            parseOpenAIResponse(body)
        }
    }

    private fun executeRequest(
        request: Request,
        apiKey: String,
        parser: (String) -> String?
    ): String? {
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val parsed = parser(body)
                    if (parsed == null) {
                        lastError = "Model javobini o‘qib bo‘lmadi (bo‘sh yoki noto‘g‘ri JSON)."
                    }
                    parsed
                } else {
                    val safeBody = SafetyGuard.redactSecrets(body.take(240), apiKey)
                    lastError = when (response.code) {
                        401, 403 -> "API key noto‘g‘ri yoki ruxsat yo‘q (HTTP ${response.code})."
                        429 -> "Bepul API limiti (rate limit) vaqtincha to‘ldi (HTTP 429). Biroz kuting yoki boshqa bepul model tanlang."
                        404 -> "Model yoki endpoint topilmadi (HTTP 404). Model nomini tekshiring."
                        else -> "API xatosi (HTTP ${response.code}): $safeBody"
                    }
                    Log.w(TAG, SafetyGuard.redactSecrets("LLM HTTP ${response.code}", apiKey))
                    null
                }
            }
        } catch (e: Exception) {
            val safeMsg = SafetyGuard.redactSecrets(e.message ?: "Tarmoq xatosi", apiKey)
            lastError = "Tarmoq/API xatosi: $safeMsg"
            Log.e(TAG, "LLM request error: $safeMsg")
            null
        }
    }

    private fun getModelIdentifier(): String = config.modelName.trim()

    private fun parseGeminiResponse(responseBody: String): String? {
        return try {
            val json = gson.fromJson(responseBody, JsonObject::class.java)
            val candidates = json.getAsJsonArray("candidates") ?: return null
            val firstCandidate = candidates.firstOrNull()?.asJsonObject ?: return null
            val parts = firstCandidate
                .getAsJsonObject("content")
                ?.getAsJsonArray("parts") ?: return null

            val combined = buildString {
                parts.forEach { el ->
                    val text = el.asJsonObject.get("text")?.asString
                    if (!text.isNullOrBlank()) {
                        append(text)
                    }
                }
            }.trim()

            combined.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseOpenAIResponse(responseBody: String): String? {
        return try {
            val json = gson.fromJson(responseBody, JsonObject::class.java)
            val firstChoice = json.getAsJsonArray("choices")
                ?.firstOrNull()
                ?.asJsonObject ?: return null

            val msgContent = firstChoice.getAsJsonObject("message")?.get("content")
            when {
                msgContent != null && msgContent.isJsonPrimitive -> msgContent.asString.takeIf { it.isNotBlank() }
                msgContent != null && msgContent.isJsonArray -> {
                    msgContent.asJsonArray
                        .mapNotNull { it.asJsonObject.get("text")?.asString }
                        .joinToString("\n")
                        .takeIf { it.isNotBlank() }
                }
                else -> firstChoice.getAsJsonObject("delta")
                    ?.get("content")
                    ?.asString
                    ?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "LLMInterface"
    }
}
