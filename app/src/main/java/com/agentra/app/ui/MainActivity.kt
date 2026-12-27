package com.agentra.app.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.agentra.app.R
import com.agentra.app.agent.AgentCore
import com.agentra.app.agent.AgentSessionBus
import com.agentra.app.config.AppConfig
import com.agentra.app.databinding.ActivityMainBinding
import com.agentra.app.screenshot.ScreenshotManager
import com.agentra.app.service.AgentAccessibilityService
import com.agentra.app.service.FloatingPromptService
import com.agentra.app.service.WakeWordService
import com.agentra.app.ui.adapter.LogAdapter
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var logAdapter: LogAdapter
    private lateinit var config: AppConfig
    private lateinit var agentCore: AgentCore
    private lateinit var screenshotManager: ScreenshotManager
    private var activeConfirmDialog: AlertDialog? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicrophonePermission()
        if (micGranted) {
            WakeWordService.triggerDirectCommandCapture(this)
        } else {
            addLog("Mikrofon ruxsati berilmadi.", LogAdapter.LogType.ERROR)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        config = AppConfig(this)
        screenshotManager = ScreenshotManager(this)
        agentCore = AgentCore(this, screenshotManager, config, AgentAccessibilityService.instance)

        setupUI()
        observeSessionBus()
        requestNotificationPermissionIfNeeded()
        checkAccessibility()
        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return

        if (intent.getBooleanExtra("wake_word_triggered", false)) {
            val voiceInput = intent.getStringExtra("voice_input").orEmpty().trim()
            if (voiceInput.isNotBlank()) {
                addLog("🎙️ Ovozli buyruq: \"$voiceInput\"", LogAdapter.LogType.AGENT)
                binding.etCommand.setText(voiceInput)
                if (intent.getBooleanExtra("auto_execute", false)) {
                    executeCommand()
                }
            }
        }

        if (intent.getBooleanExtra("assistant_triggered", false)) {
            addLog("Assistant triggered by system gesture", LogAdapter.LogType.INFO)
        }

        val floatingPrompt = intent.getStringExtra("floating_prompt")
        if (!floatingPrompt.isNullOrBlank()) {
            addLog("Quick task: \"$floatingPrompt\"", LogAdapter.LogType.USER)
            binding.etCommand.setText(floatingPrompt)
            executeCommand()
        }
    }

    private fun setupUI() {
        logAdapter = LogAdapter()
        binding.rvLogs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity).apply {
                stackFromEnd = true
            }
            adapter = logAdapter
        }

        binding.btnExecute.setOnClickListener { executeCommand() }
        binding.btnStop.setOnClickListener { stopExecution() }
        binding.btnClearLogs.setOnClickListener { logAdapter.clear() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnDebug.setOnClickListener {
            startActivity(Intent(this, DebugActivity::class.java))
        }
        binding.btnVoice.setOnClickListener {
            if (hasMicrophonePermission()) {
                WakeWordService.triggerDirectCommandCapture(this)
            } else {
                val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                permissionLauncher.launch(perms.toTypedArray())
            }
        }
    }

    private fun observeSessionBus() {
        lifecycleScope.launch {
            AgentSessionBus.isAgentRunning.collectLatest { running ->
                updateStatus(running)
            }
        }

        lifecycleScope.launch {
            AgentSessionBus.micState.collectLatest { state ->
                binding.tvMicStatus.text = state.label
                val colorRes = when (state) {
                    AgentSessionBus.MicState.LISTENING_WAKE_WORD,
                    AgentSessionBus.MicState.LISTENING_COMMAND -> R.color.status_success
                    AgentSessionBus.MicState.PAUSED_FOR_AGENT -> R.color.primary
                    AgentSessionBus.MicState.ERROR -> R.color.status_error
                    AgentSessionBus.MicState.STOPPED -> R.color.on_surface_variant
                }
                binding.statusIndicator.background?.setTint(getColor(colorRes))
            }
        }

        lifecycleScope.launch {
            AgentSessionBus.voiceCommands.collect { command ->
                if (!FloatingPromptService.isServiceRunning) {
                    binding.etCommand.setText(command)
                    if (!AgentSessionBus.isAgentRunning.value) {
                        executeCommand()
                    }
                }
            }
        }

        lifecycleScope.launch {
            AgentSessionBus.pendingConfirmation.collectLatest { req ->
                activeConfirmDialog?.dismiss()
                activeConfirmDialog = null
                if (req != null && !isFinishing && !FloatingPromptService.isServiceRunning) {
                    activeConfirmDialog = AlertDialog.Builder(this@MainActivity)
                        .setTitle("⚠️ ${req.category}")
                        .setMessage(req.reason)
                        .setCancelable(false)
                        .setPositiveButton("Tasdiqlash") { _, _ ->
                            AgentSessionBus.resolveConfirmation(true)
                        }
                        .setNegativeButton("Bekor qilish") { _, _ ->
                            AgentSessionBus.resolveConfirmation(false)
                        }
                        .show()
                }
            }
        }
    }

    private fun executeCommand() {
        val command = binding.etCommand.text?.toString()?.trim()
        if (command.isNullOrEmpty()) {
            addLog("Iltimos, buyruq kiriting yoki ovoz bilan ayting.", LogAdapter.LogType.ERROR)
            return
        }

        if (!isAccessibilityEnabled() || AgentAccessibilityService.instance == null) {
            addLog("Accessibility xizmati yoqilmagan! Settings → Accessibility bo‘limidan Agentra'ni yoqing.", LogAdapter.LogType.ERROR)
            return
        }

        if (config.apiKey.isBlank() && !config.apiEndpoint.contains("localhost") && !config.apiEndpoint.contains("127.0.0.1")) {
            addLog("API key kiritilmagan! Settings bo‘limida bepul Gemini/Groq/OpenRouter API kalitini kiriting.", LogAdapter.LogType.ERROR)
            return
        }

        agentCore = AgentCore(this, screenshotManager, config, AgentAccessibilityService.instance)
        updateStatus(true)
        addLog("Buyruq: $command", LogAdapter.LogType.USER)

        lifecycleScope.launch {
            agentCore.execute(command) { log, type ->
                runOnUiThread { addLog(log, type) }
            }
            runOnUiThread { updateStatus(false) }
        }
    }

    private fun stopExecution() {
        AgentSessionBus.requestStopAgent()
        agentCore.stop()
        updateStatus(false)
        addLog("Bajarish to‘xtatildi", LogAdapter.LogType.INFO)
    }

    private fun updateStatus(running: Boolean) {
        binding.tvStatus.text = if (running) getString(R.string.status_running) else getString(R.string.status_idle)
        binding.progressIndicator.isVisible = running
        binding.btnExecute.isVisible = !running
        binding.btnStop.isVisible = running
    }

    private fun addLog(message: String, type: LogAdapter.LogType) {
        logAdapter.addLog(message, type)
        if (logAdapter.itemCount > 0) {
            binding.rvLogs.smoothScrollToPosition(logAdapter.itemCount - 1)
        }
    }

    private fun checkAccessibility() {
        if (isAccessibilityEnabled()) {
            addLog("Accessibility xizmati faol", LogAdapter.LogType.INFO)
        } else {
            addLog("Accessibility o‘chiq — Settings → Accessibility dan yoqing", LogAdapter.LogType.INFO)
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            }
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any { it.id.contains(packageName) }
    }

    override fun onResume() {
        super.onResume()
        if (config.isWakeWordEnabled && hasMicrophonePermission() && !WakeWordService.isServiceRunning) {
            WakeWordService.start(this)
        }
        if (config.isFloatingButtonEnabled && Settings.canDrawOverlays(this) && !FloatingPromptService.isServiceRunning) {
            FloatingPromptService.start(this)
        }
    }

    override fun onDestroy() {
        activeConfirmDialog?.dismiss()
        super.onDestroy()
    }
}
