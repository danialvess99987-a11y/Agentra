package com.agentra.app.agent

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.agentra.app.action.ActionExecutor
import com.agentra.app.action.ActionPlanner
import com.agentra.app.config.AppConfig
import com.agentra.app.hierarchy.HierarchyDumper
import com.agentra.app.hierarchy.NotificationReader
import com.agentra.app.llm.LLMInterface
import com.agentra.app.screenshot.ScreenshotManager
import com.agentra.app.service.AgentAccessibilityService
import com.agentra.app.service.WakeWordService
import com.agentra.app.ui.adapter.LogAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Autonomous AI Agent loop:
 * 1. Receive user command (voice or text)
 * 2. Perceive screen (screenshot + UI hierarchy + notifications)
 * 3. Plan next step via multimodal LLM
 * 4. Check SafetyGuard before sensitive actions (payment, transfer, send message, delete)
 * 5. Execute action via AccessibilityService and await completion
 * 6. Re-inspect screen, detect unchanged UI / errors, adapt and retry
 * 7. Repeat until FINISHED, CALL_USER, user STOP, or safety/iteration limit
 */
class AgentCore(
    private val context: Context,
    private val screenshotManager: ScreenshotManager,
    private val config: AppConfig,
    private val accessibilityService: AgentAccessibilityService? = null
) {
    @Volatile
    private var isRunning = false

    private val llm = LLMInterface(config)
    private val actionExecutor = ActionExecutor(context).also {
        accessibilityService?.let { service -> it.setAccessibilityService(service) }
    }
    private val actionHistory = mutableListOf<ActionHistoryEntry>()
    private var consecutiveFailures = 0

    data class ActionHistoryEntry(
        val thought: String?,
        val action: String,
        val result: String,
        val success: Boolean
    )

    suspend fun execute(command: String, onLog: (String, LogAdapter.LogType) -> Unit) {
        if (isRunning) {
            emit(onLog, "Agent allaqachon ishlamoqda. Avval STOP bosing.", LogAdapter.LogType.INFO)
            return
        }

        isRunning = true
        consecutiveFailures = 0
        actionHistory.clear()
        AgentSessionBus.clearError()
        AgentSessionBus.setAgentRunning(true) { stop() }
        WakeWordService.pauseForAgent(context)

        val (screenW, screenH) = actionExecutor.getScreenSize()
        val actionPlanner = ActionPlanner(screenW, screenH)
        var previousScreenHash: Int? = null
        var unchangedCount = 0

        emit(onLog, "Vazifa boshlandi: $command", LogAdapter.LogType.INFO)

        try {
            var iteration = 0
            while (isRunning && iteration < ActionPlanner.MAX_ITERATIONS) {
                iteration++
                if (!checkPreconditions(onLog)) break

                val activeService = accessibilityService ?: AgentAccessibilityService.instance
                activeService?.let { actionExecutor.setAccessibilityService(it) }

                emit(onLog, "[$iteration/${ActionPlanner.MAX_ITERATIONS}] Ekran tahlil qilinmoqda...", LogAdapter.LogType.INFO)

                val screenshotBase64 = withContext(Dispatchers.IO) {
                    val bmp = screenshotManager.captureScreen()
                    if (bmp != null) {
                        try {
                            bitmapToBase64(bmp)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    } else {
                        null
                    }
                }

                if (screenshotBase64 == null) {
                    emit(onLog, "Screenshot olinmadi — UI ierarxiya orqali davom etilmoqda...", LogAdapter.LogType.INFO)
                }

                val hierarchyDump = withContext(Dispatchers.IO) {
                    activeService?.let {
                        HierarchyDumper.dumpInteractive(it.rootInActiveWindow, screenW, screenH)
                    } ?: ""
                }

                val currentHash = hierarchyDump.hashCode()
                val screenChangedNote = if (previousScreenHash != null && previousScreenHash == currentHash) {
                    unchangedCount++
                    "\n[System Notice: Screen UI hierarchy did NOT change after the previous action (unchanged count: $unchangedCount). Try a different coordinate, scroll, or alternative approach.]"
                } else {
                    unchangedCount = 0
                    ""
                }
                previousScreenHash = currentHash

                val notifications = withContext(Dispatchers.IO) {
                    NotificationReader.getNotificationsText()
                }

                emit(onLog, "AI rejalashtirmoqda (${config.modelName})...", LogAdapter.LogType.AGENT)

                val response = withContext(Dispatchers.IO) {
                    llm.sendMessage(
                        userMessage = command,
                        screenshotBase64 = screenshotBase64,
                        actionHistory = buildActionHistory() + screenChangedNote,
                        hierarchyDump = hierarchyDump,
                        notifications = notifications
                    )
                }

                if (response == null) {
                    val err = llm.lastError ?: "LLM javob bermadi"
                    emit(onLog, err, LogAdapter.LogType.ERROR)
                    consecutiveFailures++
                    if (consecutiveFailures >= ActionPlanner.MAX_FAILED_ATTEMPTS) {
                        emit(onLog, "Ketma-ket xatolar limitiga yetildi. Agent to‘xtatildi.", LogAdapter.LogType.ERROR)
                        break
                    }
                    delay(1200L)
                    continue
                }

                val plan = actionPlanner.parsePlan(response)
                val latestThought = plan.thoughts.lastOrNull()
                plan.thoughts.forEach { thought ->
                    emit(onLog, "💭 $thought", LogAdapter.LogType.AGENT)
                }

                val actions = plan.actions
                if (actions.isEmpty()) {
                    if (response.contains("finished", ignoreCase = true) ||
                        response.contains("done", ignoreCase = true)
                    ) {
                        emit(onLog, "Vazifa bajarildi!", LogAdapter.LogType.INFO)
                        break
                    }
                    emit(onLog, "AI harakatni aniq JSON formatda qaytarmadi, qayta urinilmoqda...", LogAdapter.LogType.ERROR)
                    consecutiveFailures++
                    actionHistory.add(
                        ActionHistoryEntry(latestThought, "PARSE_ERROR", "Invalid JSON action format", false)
                    )
                    if (consecutiveFailures >= ActionPlanner.MAX_FAILED_ATTEMPTS) {
                        emit(onLog, "Maksimal xatolar soniga yetildi.", LogAdapter.LogType.ERROR)
                        break
                    }
                    continue
                }

                for (action in actions) {
                    if (!isRunning) break

                    if (action.type == ActionExecutor.ActionType.FINISHED) {
                        val summary = action.text?.takeIf { it.isNotBlank() } ?: "Vazifa muvaffaqiyatli yakunlandi!"
                        emit(onLog, "✅ $summary", LogAdapter.LogType.INFO)
                        isRunning = false
                        break
                    }

                    if (action.type == ActionExecutor.ActionType.CALL_USER) {
                        val reason = action.text?.takeIf { it.isNotBlank() } ?: "Foydalanuvchi yordami kerak."
                        emit(onLog, "🙋 $reason", LogAdapter.LogType.INFO)
                        isRunning = false
                        break
                    }

                    // Safety confirmation gate for payments, transfers, purchases, sending messages, deleting data
                    if (config.requireSafetyConfirmation) {
                        val targetContext = if (action.normalizedX != null && action.normalizedY != null) {
                            val xPx = (action.normalizedX * screenW).toInt()
                            val yPx = (action.normalizedY * screenH).toInt()
                            HierarchyDumper.describeElementAt(activeService?.rootInActiveWindow, xPx, yPx)
                        } else ""

                        val safety = SafetyGuard.check(action, latestThought, command, targetContext)
                        if (safety.requiresConfirmation) {
                            val approved = AgentSessionBus.requestUserConfirmation(safety.category, safety.reason)
                            if (!approved) {
                                emit(onLog, "🛑 Foydalanuvchi sezgir amalni bekor qildi (${safety.category}).", LogAdapter.LogType.INFO)
                                isRunning = false
                                break
                            }
                            emit(onLog, "✅ Foydalanuvchi tasdiqladi (${safety.category}).", LogAdapter.LogType.INFO)
                        }
                    }

                    val result = actionExecutor.executeSuspend(action)
                    val logType = if (result.success) LogAdapter.LogType.ACTION else LogAdapter.LogType.ERROR
                    emit(onLog, "${action.type.name}: ${result.message}", logType)

                    actionHistory.add(
                        ActionHistoryEntry(latestThought, action.type.name, result.message, result.success)
                    )

                    if (!result.success) {
                        consecutiveFailures++
                        if (consecutiveFailures >= ActionPlanner.MAX_FAILED_ATTEMPTS) {
                            emit(onLog, "Ketma-ket muvaffaqiyatsizliklar limitiga yetildi.", LogAdapter.LogType.ERROR)
                            isRunning = false
                            break
                        }
                    } else {
                        consecutiveFailures = 0
                    }

                    val settleDelay = config.executionDelay.coerceIn(300L, 3000L)
                    delay(settleDelay)
                }
            }

            if (isRunning && actionHistory.size >= ActionPlanner.MAX_ITERATIONS) {
                emit(onLog, "Maksimal qadamlar limitiga (${ActionPlanner.MAX_ITERATIONS}) yetildi.", LogAdapter.LogType.INFO)
            }
        } finally {
            isRunning = false
            AgentSessionBus.setAgentRunning(false)
            WakeWordService.resumeAfterAgent(context)
            emit(onLog, "Agent to‘xtatildi", LogAdapter.LogType.INFO)
        }
    }

    private fun emit(onLog: (String, LogAdapter.LogType) -> Unit, message: String, type: LogAdapter.LogType) {
        val safe = SafetyGuard.redactSecrets(message, config.apiKey)
        AgentSessionBus.emitLog(safe, type)
        onLog(safe, type)
    }

    private fun checkPreconditions(onLog: (String, LogAdapter.LogType) -> Unit): Boolean {
        if (!isRunning) return false
        if (!screenshotManager.isCaptureActive() && AgentAccessibilityService.instance == null) {
            emit(onLog, "Accessibility xizmati faol emas! Settings → Accessibility bo‘limidan yoqing.", LogAdapter.LogType.ERROR)
            return false
        }
        return true
    }

    fun stop() {
        isRunning = false
        AgentSessionBus.resolveConfirmation(false)
    }

    fun getActionHistory(): List<ActionHistoryEntry> = actionHistory.toList()

    private fun buildActionHistory(): String {
        if (actionHistory.isEmpty()) return ""
        return buildString {
            appendLine("\n## Action History:")
            actionHistory.takeLast(10).forEachIndexed { i, e ->
                appendLine("${i + 1}. [${e.action}] -> ${e.result} ${if (e.success) "(success)" else "(failed)"}")
            }
        }
    }

    /**
     * Memory-safe aspect-ratio-preserving downscaler tuned for POCO C65 limited RAM.
     */
    private fun bitmapToBase64(bitmap: Bitmap): String {
        val maxDim = 960
        val scale = minOf(
            1f,
            maxDim.toFloat() / maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        )
        val targetW = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * scale).roundToInt().coerceAtLeast(1)

        val outputStream = ByteArrayOutputStream()
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        try {
            scaled.compress(Bitmap.CompressFormat.JPEG, 65, outputStream)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
        return Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
    }
}
