package com.agentra.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.agentra.app.R
import com.agentra.app.agent.AgentCore
import com.agentra.app.agent.AgentSessionBus
import com.agentra.app.config.AppConfig
import com.agentra.app.screenshot.ScreenshotManager
import com.agentra.app.ui.MainActivity
import com.agentra.app.ui.adapter.LogAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Joyride-style floating AI assistant overlay service (`foregroundServiceType="specialUse"`).
 *
 * Allows running Agentra directly over WhatsApp, Telegram, YouTube, Chrome, Settings, etc.,
 * with live agent logs, microphone activity indicator, voice trigger button, START/STOP,
 * and inline safety confirmation before sensitive actions.
 */
class FloatingPromptService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var config: AppConfig
    private lateinit var screenshotManager: ScreenshotManager
    private var agentCore: AgentCore? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val recentLogs = ArrayDeque<String>()

    private var isExpanded = false
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var initialX = 0
    private var initialY = 0

    companion object {
        const val CHANNEL_ID = "agentra_floating_channel"
        const val NOTIFICATION_ID = 1003
        const val TAG = "FloatingPrompt"
        const val ACTION_RUN_COMMAND = "com.agentra.app.action.OVERLAY_RUN_COMMAND"
        const val EXTRA_COMMAND = "command"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) {
                AgentSessionBus.emitLog("Overlay ruxsati berilmagan (Display over other apps).", LogAdapter.LogType.ERROR)
                return
            }
            val intent = Intent(context, FloatingPromptService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start FloatingPromptService: ${e.message}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingPromptService::class.java))
        }

        fun executeVoiceCommand(context: Context, command: String) {
            val intent = Intent(context, FloatingPromptService::class.java).apply {
                action = ACTION_RUN_COMMAND
                putExtra(EXTRA_COMMAND, command)
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send command to FloatingPromptService: ${e.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        config = AppConfig(this)
        screenshotManager = ScreenshotManager(this)
        createNotificationChannel()
        observeSessionBus()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = createNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (overlayView == null) {
            createOverlay()
        }

        if (intent?.action == ACTION_RUN_COMMAND) {
            val cmd = intent.getStringExtra(EXTRA_COMMAND)?.trim()
            if (!cmd.isNullOrBlank()) {
                runAgentTaskInBackground(cmd)
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceRunning = false
        agentCore?.stop()
        serviceScope.cancel()
        removeOverlay()
        super.onDestroy()
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        }
    }

    private fun createOverlay() {
        val themedContext = ContextThemeWrapper(this, R.style.Theme_Agentra)
        overlayView = LayoutInflater.from(themedContext).inflate(R.layout.overlay_floating_prompt, null)

        val (screenW, screenH) = getScreenDimensions()
        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - 140).coerceAtLeast(0)
            y = screenH / 3
        }

        try {
            windowManager.addView(overlayView, layoutParams)
            setupFloatingButton()
            setupInputPanel()
        } catch (e: Exception) {
            Log.e(TAG, "Could not add overlay view: ${e.message}")
            overlayView = null
        }
    }

    private fun removeOverlay() {
        try {
            overlayView?.let { windowManager.removeView(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Error removing overlay", e)
        }
        overlayView = null
        layoutParams = null
    }

    private fun setupFloatingButton() {
        val floatingBtn = overlayView?.findViewById<View>(R.id.floatingBtn) ?: return

        floatingBtn.setOnClickListener { toggleExpanded() }

        floatingBtn.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    initialX = params.x
                    initialY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    try {
                        windowManager.updateViewLayout(overlayView, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.rawX - initialTouchX) < 12 && abs(event.rawY - initialTouchY) < 12) {
                        floatingBtn.performClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setupInputPanel() {
        val btnCancel = overlayView?.findViewById<View>(R.id.btnCancelOverlay)
        val btnSubmit = overlayView?.findViewById<View>(R.id.btnSubmitOverlay)
        val btnStop = overlayView?.findViewById<View>(R.id.btnStopOverlay)
        val btnVoice = overlayView?.findViewById<View>(R.id.btnVoiceOverlay)
        val btnApprove = overlayView?.findViewById<View>(R.id.btnSafetyApprove)
        val btnDeny = overlayView?.findViewById<View>(R.id.btnSafetyDeny)

        btnCancel?.setOnClickListener { collapse() }
        btnSubmit?.setOnClickListener { submitPrompt() }
        btnStop?.setOnClickListener { AgentSessionBus.requestStopAgent() }
        btnVoice?.setOnClickListener { WakeWordService.triggerDirectCommandCapture(this) }
        btnApprove?.setOnClickListener { AgentSessionBus.resolveConfirmation(true) }
        btnDeny?.setOnClickListener { AgentSessionBus.resolveConfirmation(false) }
    }

    private fun observeSessionBus() {
        serviceScope.launch {
            AgentSessionBus.logs.collect { event ->
                val line = "[${event.type.name}] ${event.message}"
                recentLogs.addLast(line)
                while (recentLogs.size > 25) recentLogs.removeFirst()
                val tvLogs = overlayView?.findViewById<TextView>(R.id.tvOverlayLogs)
                tvLogs?.text = recentLogs.joinToString("\n")
                val sv = overlayView?.findViewById<ScrollView>(R.id.svOverlayLogs)
                sv?.post { sv.fullScroll(View.FOCUS_DOWN) }
            }
        }

        serviceScope.launch {
            AgentSessionBus.isAgentRunning.collectLatest { running ->
                overlayView?.findViewById<View>(R.id.btnStopOverlay)?.visibility =
                    if (running) View.VISIBLE else View.GONE
                overlayView?.findViewById<View>(R.id.btnSubmitOverlay)?.visibility =
                    if (running) View.GONE else View.VISIBLE
                updateStatusHeader()
            }
        }

        serviceScope.launch {
            AgentSessionBus.micState.collectLatest { state ->
                val dot = overlayView?.findViewById<View>(R.id.micStatusDot)
                val colorRes = when (state) {
                    AgentSessionBus.MicState.LISTENING_WAKE_WORD,
                    AgentSessionBus.MicState.LISTENING_COMMAND -> R.color.status_success
                    AgentSessionBus.MicState.PAUSED_FOR_AGENT -> R.color.primary
                    AgentSessionBus.MicState.ERROR -> R.color.status_error
                    AgentSessionBus.MicState.STOPPED -> R.color.on_surface_variant
                }
                dot?.background?.setTint(getColor(colorRes))
                updateStatusHeader()
            }
        }

        serviceScope.launch {
            AgentSessionBus.pendingConfirmation.collectLatest { req ->
                val bar = overlayView?.findViewById<View>(R.id.safetyConfirmBar)
                val tvReason = overlayView?.findViewById<TextView>(R.id.tvSafetyReason)
                if (req != null) {
                    tvReason?.text = req.reason
                    bar?.visibility = View.VISIBLE
                    if (!isExpanded) expand()
                } else {
                    bar?.visibility = View.GONE
                }
            }
        }
    }

    private fun updateStatusHeader() {
        val tv = overlayView?.findViewById<TextView>(R.id.tvOverlayStatus) ?: return
        val running = AgentSessionBus.isAgentRunning.value
        val mic = AgentSessionBus.micState.value
        tv.text = if (running) "Agentra • Ishlamoqda..." else "Agentra • ${mic.label}"
    }

    private fun toggleExpanded() {
        if (isExpanded) collapse() else expand()
    }

    private fun expand() {
        val container = overlayView?.findViewById<View>(R.id.floatingBtnContainer) ?: return
        val inputPanel = overlayView?.findViewById<View>(R.id.inputPanel) ?: return

        container.visibility = View.GONE
        inputPanel.visibility = View.VISIBLE

        val (screenW, screenH) = getScreenDimensions()
        layoutParams?.let { params ->
            params.x = ((screenW - (308 * resources.displayMetrics.density).toInt()) / 2).coerceAtLeast(12)
            params.y = screenH / 8
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            try {
                windowManager.updateViewLayout(overlayView, params)
            } catch (_: Exception) {
            }
        }

        isExpanded = true
    }

    private fun collapse() {
        val container = overlayView?.findViewById<View>(R.id.floatingBtnContainer) ?: return
        val inputPanel = overlayView?.findViewById<View>(R.id.inputPanel) ?: return
        val etPrompt = overlayView?.findViewById<EditText>(R.id.etPrompt)

        etPrompt?.let {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }

        inputPanel.visibility = View.GONE
        container.visibility = View.VISIBLE

        layoutParams?.let { params ->
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            try {
                windowManager.updateViewLayout(overlayView, params)
            } catch (_: Exception) {
            }
        }

        isExpanded = false
    }

    private fun submitPrompt() {
        val etPrompt = overlayView?.findViewById<EditText>(R.id.etPrompt) ?: return
        val prompt = etPrompt.text?.toString()?.trim()
        if (prompt.isNullOrEmpty()) return
        etPrompt.text = null
        collapse()
        runAgentTaskInBackground(prompt)
    }

    private fun runAgentTaskInBackground(command: String) {
        if (AgentAccessibilityService.instance == null) {
            AgentSessionBus.emitLog("Accessibility xizmati yoqilmagan! Avval Settings → Accessibility dan yoqing.", LogAdapter.LogType.ERROR)
            expand()
            return
        }
        if (AgentSessionBus.isAgentRunning.value) {
            AgentSessionBus.emitLog("Agent allaqachon ishlamoqda.", LogAdapter.LogType.INFO)
            return
        }

        // Collapse overlay so the agent sees the real target app clearly
        if (isExpanded) collapse()

        val core = AgentCore(this, screenshotManager, config, AgentAccessibilityService.instance)
        agentCore = core
        serviceScope.launch {
            core.execute(command) { _, _ -> }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.floating_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.floating_channel_description)
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.floating_button_title))
            .setContentText(getString(R.string.floating_notification_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
