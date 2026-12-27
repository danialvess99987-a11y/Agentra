package com.agentra.app.agent

import com.agentra.app.ui.adapter.LogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide reactive event bus that synchronizes agent execution state,
 * live logs, microphone status, and safety confirmation dialogs between
 * AgentCore, WakeWordService, FloatingPromptService, and MainActivity.
 */
object AgentSessionBus {

    enum class MicState(val label: String) {
        STOPPED("Mikrofon o‘chiq"),
        LISTENING_WAKE_WORD("Tinglamoqda: \"Hey Agentra\""),
        LISTENING_COMMAND("Buyruqni ayting..."),
        PAUSED_FOR_AGENT("Agent ishlamoqda"),
        ERROR("Mikrofon xatosi")
    }

    data class LogEvent(
        val message: String,
        val type: LogAdapter.LogType,
        val timestamp: Long = System.currentTimeMillis()
    )

    data class ConfirmationRequest(
        val category: String,
        val reason: String,
        val deferred: CompletableDeferred<Boolean>
    )

    private val _isAgentRunning = MutableStateFlow(false)
    val isAgentRunning: StateFlow<Boolean> = _isAgentRunning.asStateFlow()

    private val _micState = MutableStateFlow(MicState.STOPPED)
    val micState: StateFlow<MicState> = _micState.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _logs = MutableSharedFlow<LogEvent>(replay = 50, extraBufferCapacity = 100)
    val logs: SharedFlow<LogEvent> = _logs.asSharedFlow()

    private val _pendingConfirmation = MutableStateFlow<ConfirmationRequest?>(null)
    val pendingConfirmation: StateFlow<ConfirmationRequest?> = _pendingConfirmation.asStateFlow()

    private val _voiceCommands = MutableSharedFlow<String>(extraBufferCapacity = 10)
    val voiceCommands: SharedFlow<String> = _voiceCommands.asSharedFlow()

    private var activeStopCallback: (() -> Unit)? = null

    fun setAgentRunning(running: Boolean, stopCallback: (() -> Unit)? = null) {
        _isAgentRunning.value = running
        activeStopCallback = if (running) stopCallback else null
        if (!running) {
            resolveConfirmation(false)
        }
    }

    fun requestStopAgent() {
        activeStopCallback?.invoke()
        _isAgentRunning.value = false
        resolveConfirmation(false)
    }

    fun setMicState(state: MicState) {
        _micState.value = state
    }

    fun emitLog(message: String, type: LogAdapter.LogType) {
        if (type == LogAdapter.LogType.ERROR) {
            _lastError.value = message
        }
        _logs.tryEmit(LogEvent(message, type))
    }

    fun clearError() {
        _lastError.value = null
    }

    fun emitVoiceCommand(command: String) {
        if (command.isNotBlank()) {
            _voiceCommands.tryEmit(command.trim())
        }
    }

    suspend fun requestUserConfirmation(category: String, reason: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        _pendingConfirmation.value = ConfirmationRequest(category, reason, deferred)
        emitLog("⚠️ $reason", LogAdapter.LogType.INFO)
        return try {
            deferred.await()
        } finally {
            if (_pendingConfirmation.value?.deferred === deferred) {
                _pendingConfirmation.value = null
            }
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        val current = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        if (!current.deferred.isCompleted) {
            current.deferred.complete(approved)
        }
    }
}
