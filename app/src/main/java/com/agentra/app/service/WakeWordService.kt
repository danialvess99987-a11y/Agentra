package com.agentra.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.agentra.app.agent.AgentSessionBus
import com.agentra.app.config.AppConfig
import com.agentra.app.ui.MainActivity
import com.agentra.app.ui.adapter.LogAdapter
import java.util.Locale

/**
 * Android 15 compliant foreground microphone service (`foregroundServiceType="microphone"`).
 *
 * Features:
 * - Always-visible persistent notification (never covertly uses the microphone)
 * - Detects "Hey Agentra" across Uzbek, Russian, and English phonetic variations
 * - Supports one-shot ("Hey Agentra open YouTube") AND two-step ("Hey Agentra" -> command)
 * - Automatically pauses while AgentCore executes and resumes listening as soon as the task ends
 * - Uses partial WakeLock + exponential backoff for stability on POCO C65 (Android 15 / HyperOS)
 */
class WakeWordService : Service() {

    private lateinit var config: AppConfig
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var isListening = false
    private var shouldRestart = true
    private var pausedForAgent = false
    private var awaitingCommand = false
    private var consecutiveErrors = 0

    companion object {
        const val CHANNEL_ID = "agentra_wake_word_channel"
        const val NOTIFICATION_ID = 1002
        const val TAG = "WakeWordService"

        const val ACTION_STOP = "com.agentra.app.action.STOP_WAKE_WORD"
        const val ACTION_PAUSE_FOR_AGENT = "com.agentra.app.action.PAUSE_WAKE_WORD"
        const val ACTION_RESUME_AFTER_AGENT = "com.agentra.app.action.RESUME_WAKE_WORD"
        const val ACTION_LISTEN_COMMAND_NOW = "com.agentra.app.action.LISTEN_COMMAND_NOW"
        const val ACTION_WAKE_WORD_DETECTED = "com.agentra.app.action.WAKE_WORD_DETECTED"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        fun start(context: Context) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
                AgentSessionBus.emitLog("Mikrofon ruxsati berilmagan (RECORD_AUDIO).", LogAdapter.LogType.ERROR)
                return
            }
            val intent = Intent(context, WakeWordService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unable to start WakeWordService: ${e.message}")
                AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
                AgentSessionBus.emitLog("Mikrofon xizmatini ishga tushirib bo‘lmadi: ${e.message}", LogAdapter.LogType.ERROR)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
        }

        fun pauseForAgent(context: Context) {
            if (!isServiceRunning) return
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_PAUSE_FOR_AGENT
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun resumeAfterAgent(context: Context) {
            if (!isServiceRunning) return
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_RESUME_AFTER_AGENT
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun triggerDirectCommandCapture(context: Context) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                AgentSessionBus.emitLog("Ovozli buyruq uchun mikrofon ruxsati kerak.", LogAdapter.LogType.ERROR)
                return
            }
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_LISTEN_COMMAND_NOW
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unable to trigger voice command: ${e.message}")
            }
        }

        /**
         * Matches wake word across Uzbek, Russian, and English speech recognizer variations
         * and extracts any trailing command spoken in the same utterance.
         */
        internal fun matchWakeWordAndExtractCommand(text: String, configuredPhrase: String): Pair<Boolean, String> {
            val cleaned = text.trim()
            if (cleaned.isEmpty()) return false to ""

            val lower = cleaned.lowercase(Locale.ROOT)
            val customPhrase = configuredPhrase.lowercase(Locale.ROOT).trim()

            val variants = linkedSetOf(
                customPhrase,
                "hey agentra",
                "ey agentra",
                "hi agentra",
                "ok agentra",
                "hey agenda",
                "hey agent",
                "хей аджентра",
                "эй аджентра",
                "привет аджентра",
                "хей агента",
                "эй агента",
                "salom agentra",
                "hoy agentra",
                "agentra",
                "аджентра"
            ).filter { it.isNotBlank() }

            for (variant in variants) {
                val idx = lower.indexOf(variant)
                if (idx != -1) {
                    val after = cleaned.substring((idx + variant.length).coerceAtMost(cleaned.length))
                        .trim(' ', ',', '.', '!', '?', ':', '-')
                    return true to after
                }
            }
            return false to ""
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = AppConfig(this)
        isServiceRunning = true
        createNotificationChannel()
        registerStopReceiver()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = createNotification("Tinglamoqda: \"${config.wakeWordPhrase}\"")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Android 15 FGS microphone start failed: ${e.message}")
            AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
            AgentSessionBus.emitLog("Android 15 mikrofon FGS xatosi: ilovani ochiq holatda yoqing.", LogAdapter.LogType.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_PAUSE_FOR_AGENT -> {
                pausedForAgent = true
                awaitingCommand = false
                stopRecognizerOnly()
                AgentSessionBus.setMicState(AgentSessionBus.MicState.PAUSED_FOR_AGENT)
                updateNotification("Agent bajarilmoqda — mikrofon vaqtincha to‘xtatildi")
                return START_STICKY
            }
            ACTION_RESUME_AFTER_AGENT -> {
                pausedForAgent = false
                if (config.isWakeWordEnabled) {
                    shouldRestart = true
                    awaitingCommand = false
                    restartAfterDelay(600L)
                } else {
                    stopSelf()
                }
                return START_STICKY
            }
            ACTION_LISTEN_COMMAND_NOW -> {
                pausedForAgent = false
                shouldRestart = true
                awaitingCommand = true
                stopRecognizerOnly()
                startListening()
                return START_STICKY
            }
        }

        if (!config.isWakeWordEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }

        pausedForAgent = false
        shouldRestart = true
        awaitingCommand = false
        startListening()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceRunning = false
        shouldRestart = false
        pausedForAgent = false
        mainHandler.removeCallbacksAndMessages(null)
        stopRecognizerOnly()
        unregisterStopReceiver()
        releaseWakeLock()
        AgentSessionBus.setMicState(AgentSessionBus.MicState.STOPPED)
        super.onDestroy()
    }

    private fun startListening() {
        if (pausedForAgent || !shouldRestart || isListening) return
        if (!config.isWakeWordEnabled && !awaitingCommand) return

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
            AgentSessionBus.emitLog("Qurilmada SpeechRecognizer xizmati topilmadi (Google ilovasini tekshiring).", LogAdapter.LogType.ERROR)
            return
        }

        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                speechRecognizer?.setRecognitionListener(createRecognitionListener())

                val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    val lang = resolveRecognitionLanguage()
                    if (lang != null) {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
                    } else {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    }
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                }

                isListening = true
                if (awaitingCommand) {
                    AgentSessionBus.setMicState(AgentSessionBus.MicState.LISTENING_COMMAND)
                    updateNotification("Buyruqni ayting (O‘zbek / Русский / English)...")
                } else {
                    AgentSessionBus.setMicState(AgentSessionBus.MicState.LISTENING_WAKE_WORD)
                    updateNotification("Tinglamoqda: \"${config.wakeWordPhrase}\"")
                }

                speechRecognizer?.startListening(recognizerIntent)
            } catch (e: SecurityException) {
                isListening = false
                AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
                AgentSessionBus.emitLog("RECORD_AUDIO ruxsati yetishmaydi.", LogAdapter.LogType.ERROR)
            } catch (e: Exception) {
                isListening = false
                Log.e(TAG, "SpeechRecognizer start error: ${e.message}")
                scheduleBackoffRestart()
            }
        }
    }

    private fun resolveRecognitionLanguage(): String? {
        return when (config.voiceLanguage.lowercase(Locale.ROOT)) {
            "uz", "uz-uz" -> "uz-UZ"
            "ru", "ru-ru" -> "ru-RU"
            "en", "en-us" -> "en-US"
            else -> null // Auto / system default
        }
    }

    private fun createRecognitionListener(): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            isListening = true
            consecutiveErrors = 0
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListening = false
        }

        override fun onError(error: Int) {
            isListening = false
            if (pausedForAgent || !shouldRestart) return

            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                AgentSessionBus.setMicState(AgentSessionBus.MicState.ERROR)
                AgentSessionBus.emitLog("Mikrofon ruxsati rad etilgan.", LogAdapter.LogType.ERROR)
                stopSelf()
                return
            }

            if (awaitingCommand && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                awaitingCommand = false
                if (!config.isWakeWordEnabled) {
                    stopSelf()
                    return
                }
                restartAfterDelay(500L)
                return
            }

            val delayMs = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    consecutiveErrors = 0
                    450L
                }
                else -> {
                    consecutiveErrors++
                    (1000L * consecutiveErrors.coerceAtMost(6))
                }
            }
            restartAfterDelay(delayMs)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            if (matches.isEmpty()) {
                if (awaitingCommand && !config.isWakeWordEnabled) {
                    stopSelf()
                    return
                }
                awaitingCommand = false
                restartAfterDelay(450L)
                return
            }

            if (awaitingCommand) {
                val spokenCommand = matches.first().trim()
                awaitingCommand = false
                if (spokenCommand.isNotBlank()) {
                    dispatchVoiceCommand(spokenCommand)
                } else if (config.isWakeWordEnabled) {
                    restartAfterDelay(500L)
                } else {
                    stopSelf()
                }
                return
            }

            for (match in matches) {
                val (detected, inlineCommand) = matchWakeWordAndExtractCommand(match, config.wakeWordPhrase)
                if (detected) {
                    onWakeWordDetected(match, inlineCommand)
                    return
                }
            }

            if (shouldRestart && !pausedForAgent) {
                restartAfterDelay(450L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (awaitingCommand) return
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            for (match in matches) {
                val (detected, inlineCommand) = matchWakeWordAndExtractCommand(match, config.wakeWordPhrase)
                if (detected && inlineCommand.isEmpty()) {
                    // Only trigger on partial if wake word was clearly spoken without waiting for timeout
                    // If user is still speaking a full command ("Hey Agentra open YouTube"), let onResults capture the whole phrase!
                    if (match.trim().split(" ").size <= 2) {
                        onWakeWordDetected(match, "")
                        return
                    }
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun onWakeWordDetected(matchedText: String, inlineCommand: String) {
        Log.i(TAG, "Wake word detected!")
        stopRecognizerOnly()

        sendBroadcast(Intent(ACTION_WAKE_WORD_DETECTED).apply {
            setPackage(packageName)
            putExtra("text", matchedText)
        })

        if (inlineCommand.isNotBlank()) {
            AgentSessionBus.emitLog("🎙️ Uyg‘otuvchi so‘z aniqlandi: \"$inlineCommand\"", LogAdapter.LogType.USER)
            dispatchVoiceCommand(inlineCommand)
        } else {
            AgentSessionBus.emitLog("🎙️ \"${config.wakeWordPhrase}\" eshitildi! Buyruqni ayting...", LogAdapter.LogType.AGENT)
            awaitingCommand = true
            restartAfterDelay(250L)
        }
    }

    private fun dispatchVoiceCommand(command: String) {
        AgentSessionBus.emitVoiceCommand(command)

        // If floating overlay service is active, let it execute in place without leaving the current app!
        if (FloatingPromptService.isServiceRunning) {
            FloatingPromptService.executeVoiceCommand(this, command)
            return
        }

        // Otherwise bring MainActivity to front and execute immediately
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("wake_word_triggered", true)
            putExtra("voice_input", command)
            putExtra("auto_execute", true)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch MainActivity from background: ${e.message}")
            AgentSessionBus.emitLog("Buyruq qabul qilindi: $command (Floating overlay yoqilsa fonda ham bajariladi)", LogAdapter.LogType.INFO)
        }
    }

    private fun stopRecognizerOnly() {
        isListening = false
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            }
            speechRecognizer = null
        }
    }

    private fun restartAfterDelay(delayMs: Long) {
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (shouldRestart && !pausedForAgent) {
                startListening()
            }
        }, delayMs)
    }

    private fun scheduleBackoffRestart() {
        consecutiveErrors++
        restartAfterDelay((1500L * consecutiveErrors.coerceAtMost(6)))
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Agentra::WakeWordLock").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L) // 1 hour renewable partial wakelock
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire WakeLock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Agentra Mikrofon (Wake Word)",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Doimiy ovozli uyg‘otish (Hey Agentra) indikatori"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun createNotification(statusText: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(ACTION_STOP).apply { setPackage(packageName) }
        val stopPendingIntent = PendingIntent.getBroadcast(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Agentra — Mikrofon faol")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "To‘xtatish", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(statusText: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, createNotification(statusText))
        } catch (_: Exception) {
        }
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_STOP == intent.action) {
                config.isWakeWordEnabled = false
                stopSelf()
            }
        }
    }

    private fun registerStopReceiver() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, IntentFilter(ACTION_STOP), RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stopReceiver, IntentFilter(ACTION_STOP))
        }
    }

    private fun unregisterStopReceiver() {
        try {
            unregisterReceiver(stopReceiver)
        } catch (_: Exception) {
        }
    }
}
