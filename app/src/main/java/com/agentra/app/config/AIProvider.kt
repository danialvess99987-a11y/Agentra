package com.agentra.app.config

/**
 * Supported AI model providers, ordered with free-tier options first.
 *
 * Note: Google AI Pro consumer subscription is separate from Gemini API credits.
 * Google AI Studio provides a free API tier (no credit card required for free quota).
 */
enum class AIProvider(
    val id: String,
    val displayName: String,
    val defaultEndpoint: String,
    val defaultModel: String,
    val isGeminiNative: Boolean,
    val isFreeTier: Boolean,
    val keyUrl: String
) {
    GEMINI_FREE(
        id = "gemini_native",
        displayName = "Google Gemini (Native Free API)",
        defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
        defaultModel = "gemini-2.5-flash",
        isGeminiNative = true,
        isFreeTier = true,
        keyUrl = "https://aistudio.google.com/apikey"
    ),
    GROQ_FREE(
        id = "groq",
        displayName = "Groq (Free Vision Tier)",
        defaultEndpoint = "https://api.groq.com/openai/v1/chat/completions",
        defaultModel = "meta-llama/llama-4-scout-17b-16e-instruct",
        isGeminiNative = false,
        isFreeTier = true,
        keyUrl = "https://console.groq.com/keys"
    ),
    OPENROUTER_FREE(
        id = "openrouter",
        displayName = "OpenRouter (Free Models)",
        defaultEndpoint = "https://openrouter.ai/api/v1/chat/completions",
        defaultModel = "qwen/qwen2.5-vl-72b-instruct:free",
        isGeminiNative = false,
        isFreeTier = true,
        keyUrl = "https://openrouter.ai/keys"
    ),
    QWEN(
        id = "qwen",
        displayName = "Qwen / DashScope (OpenAI-Compatible)",
        defaultEndpoint = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
        defaultModel = "qwen-vl-plus",
        isGeminiNative = false,
        isFreeTier = false,
        keyUrl = "https://dashscope.console.aliyun.com/"
    ),
    CUSTOM_OPENAI(
        id = "custom_openai",
        displayName = "Custom OpenAI-Compatible API",
        defaultEndpoint = "https://api.openai.com/v1/chat/completions",
        defaultModel = "gpt-4o-mini",
        isGeminiNative = false,
        isFreeTier = false,
        keyUrl = ""
    );

    companion object {
        fun fromId(id: String?): AIProvider =
            entries.firstOrNull { it.id == id } ?: GEMINI_FREE

        fun detectFromEndpoint(endpoint: String): AIProvider = when {
            endpoint.contains("generativelanguage.googleapis.com", ignoreCase = true) -> GEMINI_FREE
            endpoint.contains("api.groq.com", ignoreCase = true) -> GROQ_FREE
            endpoint.contains("openrouter.ai", ignoreCase = true) -> OPENROUTER_FREE
            endpoint.contains("dashscope", ignoreCase = true) -> QWEN
            else -> CUSTOM_OPENAI
        }
    }
}
