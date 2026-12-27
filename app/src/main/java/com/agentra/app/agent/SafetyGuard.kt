package com.agentra.app.agent

import com.agentra.app.action.ActionExecutor
import java.util.Locale

/**
 * Safety guard that inspects planned actions and current screen context
 * before executing irreversible or sensitive operations:
 * payments, money transfers, purchases, sending messages, or deleting data.
 */
object SafetyGuard {

    data class SafetyCheckResult(
        val requiresConfirmation: Boolean,
        val category: String = "",
        val reason: String = ""
    )

    private val paymentKeywords = listOf(
        "pay", "payment", "transfer", "send money", "checkout", "buy now", "purchase",
        "place order", "confirm order", "confirm payment", "pay now", "withdraw",
        "to'lov", "tolov", "o'tkazish", "otkazish", "xarid", "sotib olish", "pul o'tkaz",
        "оплатить", "оплата", "перевести", "перевод", "купить", "покупка", "подтвердить заказ"
    )

    private val deleteKeywords = listOf(
        "delete", "remove", "erase", "uninstall", "clear all", "factory reset", "format",
        "o'chirish", "ochirish", "yo'q qilish", "olib tashlash",
        "удалить", "стереть", "очистить всё", "сброс"
    )

    private val sendMessageKeywords = listOf(
        "send message", "send email", "send sms", "post", "publish",
        "xabar yubor", "yuborish", "jo'natish", "jonatish",
        "отправить сообщение", "отправить", "опубликовать"
    )

    private val sensitiveButtonLabels = listOf(
        "send", "pay", "transfer", "buy", "purchase", "confirm", "delete", "remove", "uninstall",
        "yuborish", "jo'natish", "to'lash", "o'tkazish", "o'chirish", "sotib olish",
        "отправить", "оплатить", "перевести", "удалить", "купить"
    )

    /**
     * Evaluates whether an action requires explicit user confirmation before execution.
     */
    fun check(
        action: ActionExecutor.Action,
        thought: String?,
        userCommand: String,
        targetElementContext: String = ""
    ): SafetyCheckResult {
        // Non-mutating / passive actions never need confirmation
        if (action.type in setOf(
                ActionExecutor.ActionType.WAIT,
                ActionExecutor.ActionType.SCROLL,
                ActionExecutor.ActionType.SWIPE,
                ActionExecutor.ActionType.HOVER,
                ActionExecutor.ActionType.FINISHED,
                ActionExecutor.ActionType.CALL_USER,
                ActionExecutor.ActionType.COPY,
                ActionExecutor.ActionType.SELECT_TEXT
            )
        ) {
            return SafetyCheckResult(false)
        }

        val actionSignal = buildString {
            append(thought.orEmpty()).append(' ')
            append(targetElementContext).append(' ')
            append(action.text.orEmpty())
        }.lowercase(Locale.ROOT)

        val commandSignal = userCommand.lowercase(Locale.ROOT)

        // 1. Payments / transfers / purchases (highest risk)
        if (matchesAny(actionSignal, paymentKeywords) ||
            (action.type == ActionExecutor.ActionType.TAP && matchesAny(targetElementContext.lowercase(Locale.ROOT), listOf("pay", "transfer", "buy", "checkout", "to'lash", "o'tkazish", "оплатить", "перевести", "купить")))
        ) {
            return SafetyCheckResult(
                requiresConfirmation = true,
                category = "PAYMENT / TRANSFER",
                reason = "Tasdiqlash kerak: to‘lov, pul o‘tkazish yoki xarid amali (${describeAction(action, thought)})."
            )
        }

        // 2. Deleting data / uninstalling
        if (matchesAny(actionSignal, deleteKeywords)) {
            return SafetyCheckResult(
                requiresConfirmation = true,
                category = "DELETE DATA",
                reason = "Tasdiqlash kerak: ma’lumotni o‘chirish amali (${describeAction(action, thought)})."
            )
        }

        // 3. Sending messages (only on TAP/PRESS enter that actually submits/sends, not while launching WhatsApp or typing draft)
        if (action.type == ActionExecutor.ActionType.TAP ||
            (action.type == ActionExecutor.ActionType.PRESS && action.key.equals("enter", ignoreCase = true))
        ) {
            val isExplicitSendButton = matchesAny(
                targetElementContext.lowercase(Locale.ROOT),
                listOf("send", "yuborish", "jo'natish", "отправить")
            )
            val isSendThought = matchesAny(
                thought.orEmpty().lowercase(Locale.ROOT),
                listOf("tap send", "click send", "send button", "send the message", "press send", "yuborish tugma", "кнопку отправить")
            )
            if (isExplicitSendButton || isSendThought) {
                return SafetyCheckResult(
                    requiresConfirmation = true,
                    category = "SEND MESSAGE",
                    reason = "Tasdiqlash kerak: xabar yuborish amali (${describeAction(action, thought)})."
                )
            }
        }

        // 4. High-risk command with generic confirm button tap
        if (action.type == ActionExecutor.ActionType.TAP &&
            (matchesAny(commandSignal, paymentKeywords) || matchesAny(commandSignal, deleteKeywords)) &&
            matchesAny(targetElementContext.lowercase(Locale.ROOT), sensitiveButtonLabels)
        ) {
            return SafetyCheckResult(
                requiresConfirmation = true,
                category = "SENSITIVE ACTION",
                reason = "Tasdiqlash kerak: sezgir amal bajarilmoqda (${describeAction(action, thought)})."
            )
        }

        return SafetyCheckResult(false)
    }

    /**
     * Redacts API keys or Bearer tokens from any log or error string.
     */
    fun redactSecrets(text: String, apiKey: String? = null): String {
        var sanitized = text
        if (!apiKey.isNullOrBlank() && apiKey.length >= 6) {
            sanitized = sanitized.replace(apiKey, "[REDACTED_KEY]")
        }
        sanitized = sanitized.replace(Regex("Bearer\\s+[A-Za-z0-9._\\-]{8,}"), "Bearer [REDACTED]")
        sanitized = sanitized.replace(Regex("AIza[0-9A-Za-z\\-_]{20,}"), "[REDACTED_GEMINI_KEY]")
        sanitized = sanitized.replace(Regex("sk-[A-Za-z0-9._\\-]{12,}"), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("gsk_[A-Za-z0-9._\\-]{12,}"), "[REDACTED_GROQ_KEY]")
        sanitized = sanitized.replace(Regex("key=[A-Za-z0-9._\\-]{8,}"), "key=[REDACTED]")
        return sanitized
    }

    private fun matchesAny(text: String, keywords: List<String>): Boolean {
        if (text.isBlank()) return false
        return keywords.any { kw -> text.contains(kw) }
    }

    private fun describeAction(action: ActionExecutor.Action, thought: String?): String {
        val hint = thought?.take(80)?.trim()
        return if (!hint.isNullOrBlank()) "${action.type.name}: $hint" else action.type.name
    }
}
