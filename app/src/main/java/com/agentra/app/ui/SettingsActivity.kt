package com.agentra.app.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.agentra.app.R
import com.agentra.app.config.AIProvider
import com.agentra.app.config.AppConfig
import com.agentra.app.databinding.ActivitySettingsBinding
import com.agentra.app.service.FloatingPromptService
import com.agentra.app.service.WakeWordService

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var config: AppConfig
    private var suppressProviderSelection = true

    private val providers = AIProvider.entries
    private val voiceLanguageOptions = listOf(
        "auto" to "Avto (Tizim tili)",
        "uz-UZ" to "O‘zbekcha (uz-UZ)",
        "ru-RU" to "Русский (ru-RU)",
        "en-US" to "English (en-US)"
    )

    private val microphonePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicrophonePermission()
        binding.switchMicrophone.isChecked = granted
        updateMicrophoneStatus(granted)
        if (granted && binding.switchWakeWord.isChecked) {
            WakeWordService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        config = AppConfig(this)
        setupToolbar()
        setupAIConfig()
        setupAssistantConfig()
        setupPermissions()
        loadSettings()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { saveSettings() }
    }

    private fun setupAIConfig() {
        val providerLabels = providers.map { it.displayName }
        binding.spinnerProvider.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            providerLabels
        )
        binding.spinnerProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressProviderSelection) {
                    suppressProviderSelection = false
                    return
                }
                val selected = providers[position]
                config.providerId = selected.id
                binding.etModel.setText(selected.defaultModel)
                binding.etApiEndpoint.setText(selected.defaultEndpoint)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val langLabels = voiceLanguageOptions.map { it.second }
        binding.spinnerVoiceLanguage.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            langLabels
        )

        binding.sliderTemperature.addOnChangeListener { _, value, _ ->
            binding.tvTemperature.text = String.format("%.1f", value)
        }

        binding.sliderMaxTokens.addOnChangeListener { _, value, _ ->
            binding.tvMaxTokens.text = value.toInt().toString()
        }
    }

    private fun setupAssistantConfig() {
        binding.switchWakeWord.setOnCheckedChangeListener { _, isChecked ->
            config.isWakeWordEnabled = isChecked
            updateWakeWordStatus()
            if (isChecked) {
                if (hasMicrophonePermission()) {
                    WakeWordService.start(this)
                } else {
                    requestMicrophonePermission()
                }
            } else {
                WakeWordService.stop(this)
            }
        }

        binding.etWakeWordPhrase.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val phrase = binding.etWakeWordPhrase.text?.toString()?.trim()
                if (!phrase.isNullOrBlank()) {
                    config.wakeWordPhrase = phrase
                    if (config.isWakeWordEnabled && hasMicrophonePermission()) {
                        WakeWordService.stop(this)
                        WakeWordService.start(this)
                    }
                }
            }
        }

        binding.layoutDefaultAssistant.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    })
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.default_assistant_instructions, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun setupPermissions() {
        binding.layoutMicrophone.setOnClickListener {
            if (!hasMicrophonePermission()) {
                requestMicrophonePermission()
            } else {
                Toast.makeText(this, "Microphone permission already granted", Toast.LENGTH_SHORT).show()
            }
        }

        binding.switchMicrophone.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !hasMicrophonePermission()) {
                requestMicrophonePermission()
            }
        }

        binding.layoutAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.switchAccessibility.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != isAccessibilityEnabled()) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        binding.layoutTestTools.setOnClickListener {
            startActivity(Intent(this, TestToolsActivity::class.java))
        }

        binding.switchFloatingButton.setOnCheckedChangeListener { _, isChecked ->
            config.isFloatingButtonEnabled = isChecked
            if (isChecked) {
                if (hasOverlayPermission()) {
                    FloatingPromptService.start(this)
                } else {
                    requestOverlayPermission()
                    binding.switchFloatingButton.isChecked = false
                }
            } else {
                FloatingPromptService.stop(this)
            }
            updateFloatingButtonStatus()
        }

        binding.layoutFloatingButton.setOnClickListener {
            binding.switchFloatingButton.isChecked = !binding.switchFloatingButton.isChecked
        }

        binding.switchSafetyConfirm.setOnCheckedChangeListener { _, isChecked ->
            config.requireSafetyConfirmation = isChecked
        }

        binding.layoutBatteryOpt.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        binding.btnSaveSettings.setOnClickListener { saveSettings() }
    }

    private fun loadSettings() {
        suppressProviderSelection = true
        val effectiveProvider = config.getEffectiveProvider()
        val providerIdx = providers.indexOf(effectiveProvider).coerceAtLeast(0)
        binding.spinnerProvider.setSelection(providerIdx)

        // If still on placeholder example.com endpoint, default UI to Free Gemini preset
        val endpoint = if (config.apiEndpoint.contains("api.example.com")) {
            AIProvider.GEMINI_FREE.defaultEndpoint
        } else {
            config.apiEndpoint
        }
        val model = if (config.apiEndpoint.contains("api.example.com")) {
            AIProvider.GEMINI_FREE.defaultModel
        } else {
            config.modelName
        }

        binding.etModel.setText(model)
        binding.etApiEndpoint.setText(endpoint)
        binding.etApiKey.setText(config.apiKey)
        binding.sliderTemperature.value = config.temperature.coerceIn(0f, 1f)
        binding.sliderMaxTokens.value = config.maxTokens.toFloat().coerceIn(256f, 8192f)
        binding.tvTemperature.text = String.format("%.1f", binding.sliderTemperature.value)
        binding.tvMaxTokens.text = binding.sliderMaxTokens.value.toInt().toString()

        val langIdx = voiceLanguageOptions.indexOfFirst { it.first == config.voiceLanguage }.coerceAtLeast(0)
        binding.spinnerVoiceLanguage.setSelection(langIdx)

        binding.switchSafetyConfirm.isChecked = config.requireSafetyConfirmation
        binding.switchWakeWord.isChecked = config.isWakeWordEnabled
        binding.etWakeWordPhrase.setText(config.wakeWordPhrase)
        binding.switchFloatingButton.isChecked = config.isFloatingButtonEnabled
        updateFloatingButtonStatus()
        updateBatteryOptStatus()
    }

    private fun saveSettings() {
        val selectedProvider = providers[binding.spinnerProvider.selectedItemPosition.coerceIn(providers.indices)]
        config.providerId = selectedProvider.id
        config.modelName = binding.etModel.text?.toString()?.trim().takeUnless { it.isNullOrBlank() }
            ?: selectedProvider.defaultModel
        config.apiEndpoint = binding.etApiEndpoint.text?.toString()?.trim().takeUnless { it.isNullOrBlank() }
            ?: selectedProvider.defaultEndpoint
        config.apiKey = binding.etApiKey.text?.toString()?.trim().orEmpty()
        config.temperature = binding.sliderTemperature.value
        config.maxTokens = binding.sliderMaxTokens.value.toInt()
        config.voiceLanguage = voiceLanguageOptions[binding.spinnerVoiceLanguage.selectedItemPosition.coerceIn(voiceLanguageOptions.indices)].first
        config.requireSafetyConfirmation = binding.switchSafetyConfirm.isChecked

        val phrase = binding.etWakeWordPhrase.text?.toString()?.trim()
        if (!phrase.isNullOrBlank()) {
            config.wakeWordPhrase = phrase
        }
        config.isWakeWordEnabled = binding.switchWakeWord.isChecked
        config.save()

        if (config.isWakeWordEnabled && hasMicrophonePermission()) {
            WakeWordService.stop(this)
            WakeWordService.start(this)
        }

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
        finish()
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestMicrophonePermission() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        microphonePermissionLauncher.launch(perms.toTypedArray())
    }

    private fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
        Toast.makeText(this, "Grant the 'Display over other apps' permission", Toast.LENGTH_LONG).show()
    }

    private fun updateFloatingButtonStatus() {
        val enabled = config.isFloatingButtonEnabled && hasOverlayPermission()
        binding.switchFloatingButton.isChecked = enabled
        binding.tvFloatingButtonStatus.text = when {
            enabled -> "Floating AI button active"
            !hasOverlayPermission() -> "Requires overlay permission"
            else -> getString(R.string.floating_button_summary)
        }
        binding.tvFloatingButtonStatus.setTextColor(
            getColor(if (enabled) R.color.status_success else R.color.on_surface_variant)
        )
    }

    private fun updateBatteryOptStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        binding.tvBatteryOptStatus.text = if (ignoring) {
            "Unrestricted (POCO / HyperOS background OK)"
        } else {
            "Tap to disable battery restrictions for background mic"
        }
        binding.tvBatteryOptStatus.setTextColor(
            getColor(if (ignoring) R.color.status_success else R.color.status_error)
        )
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any { it.id.contains(packageName) }
    }

    private fun updateWakeWordStatus() {
        val enabled = config.isWakeWordEnabled
        binding.tvWakeWordStatus.text = if (enabled) {
            getString(R.string.wake_word_listening, config.wakeWordPhrase)
        } else {
            getString(R.string.wake_word_disabled)
        }
        binding.tvWakeWordStatus.setTextColor(
            getColor(if (enabled) R.color.status_success else R.color.on_surface_variant)
        )
    }

    private fun updateMicrophoneStatus(granted: Boolean) {
        binding.tvMicrophoneStatus.text = if (granted) "Granted" else "Not granted"
        binding.tvMicrophoneStatus.setTextColor(
            getColor(if (granted) R.color.status_success else R.color.status_error)
        )
        binding.switchMicrophone.isChecked = granted
    }

    private fun updateAccessibilityStatus() {
        val enabled = isAccessibilityEnabled()
        binding.switchAccessibility.isChecked = enabled
        binding.tvAccessibilityStatus.text = if (enabled) "Enabled" else "Not enabled"
        binding.tvAccessibilityStatus.setTextColor(
            getColor(if (enabled) R.color.status_success else R.color.status_error)
        )
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
        updateWakeWordStatus()
        updateMicrophoneStatus(hasMicrophonePermission())
        updateFloatingButtonStatus()
        updateBatteryOptStatus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        saveSettings()
    }
}
