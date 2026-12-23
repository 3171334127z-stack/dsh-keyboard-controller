package com.dsh.keyboardcontroller.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dsh.keyboardcontroller.R
import com.dsh.keyboardcontroller.data.ControllerPrefs
import com.dsh.keyboardcontroller.databinding.ActivityMainBinding
import com.dsh.keyboardcontroller.engine.AuthTokenHelper
import com.dsh.keyboardcontroller.engine.SpeedMode
import com.dsh.keyboardcontroller.engine.TypingState
import com.dsh.keyboardcontroller.service.BridgeForegroundService
import com.dsh.keyboardcontroller.service.BridgeRuntimeState
import com.dsh.keyboardcontroller.service.KeyboardAccessibilityService
import kotlinx.coroutines.launch

/**
 * Minimal configuration, status, and test playground UI.
 * This app is a DSH Agent keyboard control service — NOT an IME, NOT a chat app, NOT an AI Agent.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ControllerPrefs
    private var tokenRevealed = false

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Permission is optional for bridge operation; notifications show pause/stop controls when granted.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = ControllerPrefs(this)

        maybeRequestNotificationPermission()
        loadPrefsIntoUi()
        bindControls()
        observeRuntimeState()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemStatus()
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun loadPrefsIntoUi() {
        binding.editPort.setText(prefs.port.toString())
        binding.switchLanMode.isChecked = prefs.lanMode
        binding.switchClipboardFallback.isChecked = prefs.allowClipboardFallback
        binding.switchPreferIc.isChecked = prefs.preferInputConnection
        binding.switchAutoStart.isChecked = prefs.autoStartOnBoot

        when (prefs.defaultSpeedMode) {
            SpeedMode.FAST -> binding.chipSpeedFast.isChecked = true
            SpeedMode.NORMAL -> binding.chipSpeedNormal.isChecked = true
            SpeedMode.NATURAL -> binding.chipSpeedNatural.isChecked = true
        }

        binding.sliderCharDelay.value = prefs.naturalCharDelayMs.toFloat().coerceIn(0f, 300f)
        binding.sliderJitter.value = prefs.naturalJitterMs.toFloat().coerceIn(0f, 150f)
        binding.sliderPunctPause.value = prefs.naturalPunctuationPauseMs.toFloat().coerceIn(0f, 1000f)
        binding.sliderNewlinePause.value = prefs.naturalNewlinePauseMs.toFloat().coerceIn(0f, 1000f)
        updateSliderLabels()
        renderToken()
    }

    private fun bindControls() {
        binding.btnOpenAccessibility.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure {
                Toast.makeText(this, getString(R.string.toast_open_settings_failed), Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToggleBridge.setOnClickListener {
            val running = BridgeRuntimeState.state.value.serverRunning
            if (running) {
                startService(Intent(this, BridgeForegroundService::class.java).setAction(BridgeForegroundService.ACTION_STOP_SERVICE))
            } else {
                savePortAndNetworkPrefs()
                BridgeForegroundService.start(this, BridgeForegroundService.ACTION_START)
            }
        }

        binding.btnApplyNetwork.setOnClickListener {
            savePortAndNetworkPrefs()
            if (BridgeRuntimeState.state.value.serverRunning) {
                BridgeForegroundService.start(this, BridgeForegroundService.ACTION_RESTART)
            }
            Toast.makeText(this, getString(R.string.toast_saved), Toast.LENGTH_SHORT).show()
        }

        binding.btnRevealToken.setOnClickListener {
            tokenRevealed = !tokenRevealed
            renderToken()
        }

        binding.btnCopyToken.setOnClickListener {
            val token = prefs.getOrCreateToken()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("dsh_keyboard_token", token))
            Toast.makeText(this, getString(R.string.toast_token_copied), Toast.LENGTH_SHORT).show()
        }

        binding.btnRegenerateToken.setOnClickListener {
            prefs.regenerateToken()
            tokenRevealed = false
            renderToken()
            Toast.makeText(this, getString(R.string.toast_token_regenerated), Toast.LENGTH_SHORT).show()
        }

        binding.switchLanMode.setOnCheckedChangeListener { _, checked ->
            prefs.lanMode = checked
        }
        binding.switchClipboardFallback.setOnCheckedChangeListener { _, checked ->
            prefs.allowClipboardFallback = checked
        }
        binding.switchPreferIc.setOnCheckedChangeListener { _, checked ->
            prefs.preferInputConnection = checked
        }
        binding.switchAutoStart.setOnCheckedChangeListener { _, checked ->
            prefs.autoStartOnBoot = checked
        }

        binding.chipGroupSpeed.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chip_speed_fast -> SpeedMode.FAST
                R.id.chip_speed_natural -> SpeedMode.NATURAL
                else -> SpeedMode.NORMAL
            }
            prefs.defaultSpeedMode = mode
        }

        binding.sliderCharDelay.addOnChangeListener { _, value, _ ->
            prefs.naturalCharDelayMs = value.toLong()
            updateSliderLabels()
        }
        binding.sliderJitter.addOnChangeListener { _, value, _ ->
            prefs.naturalJitterMs = value.toLong()
            updateSliderLabels()
        }
        binding.sliderPunctPause.addOnChangeListener { _, value, _ ->
            prefs.naturalPunctuationPauseMs = value.toLong()
            updateSliderLabels()
        }
        binding.sliderNewlinePause.addOnChangeListener { _, value, _ ->
            prefs.naturalNewlinePauseMs = value.toLong()
            updateSliderLabels()
        }

        binding.btnTaskPause.setOnClickListener {
            BridgeForegroundService.start(this, BridgeForegroundService.ACTION_PAUSE)
        }
        binding.btnTaskResume.setOnClickListener {
            BridgeForegroundService.start(this, BridgeForegroundService.ACTION_RESUME)
        }
        binding.btnTaskStop.setOnClickListener {
            BridgeForegroundService.start(this, BridgeForegroundService.ACTION_STOP_TASK)
        }

        binding.playgroundSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                Toast.makeText(
                    this,
                    getString(R.string.toast_search_triggered, v.text?.length ?: 0),
                    Toast.LENGTH_SHORT
                ).show()
                true
            } else {
                false
            }
        }
    }

    private fun savePortAndNetworkPrefs() {
        val raw = binding.editPort.text?.toString()?.trim()?.toIntOrNull()
        if (raw != null && raw in 1024..65535) {
            prefs.port = raw
        } else {
            binding.editPort.setText(prefs.port.toString())
            Toast.makeText(this, getString(R.string.toast_invalid_port), Toast.LENGTH_SHORT).show()
        }
        prefs.lanMode = binding.switchLanMode.isChecked
    }

    private fun updateSliderLabels() {
        binding.labelCharDelay.text = getString(R.string.label_char_delay_fmt, prefs.naturalCharDelayMs)
        binding.labelJitter.text = getString(R.string.label_jitter_fmt, prefs.naturalJitterMs)
        binding.labelPunctPause.text = getString(R.string.label_punct_pause_fmt, prefs.naturalPunctuationPauseMs)
        binding.labelNewlinePause.text = getString(R.string.label_newline_pause_fmt, prefs.naturalNewlinePauseMs)
    }

    private fun renderToken() {
        val token = prefs.getOrCreateToken()
        binding.textTokenValue.text = if (tokenRevealed) token else AuthTokenHelper.maskToken(token)
        binding.btnRevealToken.setText(if (tokenRevealed) R.string.btn_hide else R.string.btn_show)
    }

    private fun refreshSystemStatus() {
        val svc = KeyboardAccessibilityService.getInstance()
        val a11yOk = svc != null
        binding.textA11yStatus.text = if (a11yOk) {
            getString(R.string.status_enabled)
        } else {
            getString(R.string.status_disabled)
        }
        val imeId = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull().orEmpty()
        var imeLabel = imeId
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.firstOrNull { it.id == imeId }?.let {
                imeLabel = it.loadLabel(packageManager).toString()
            }
        }
        binding.textActiveIme.text = getString(
            R.string.status_active_ime_fmt,
            imeLabel.ifBlank { getString(R.string.status_unknown) }
        )
        val icSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val icReady = svc?.isInputConnectionReady() == true
        binding.textBackendStatus.text = when {
            !icSupported -> getString(R.string.backend_api_legacy, Build.VERSION.SDK_INT)
            icReady -> getString(R.string.backend_ic_ready)
            else -> getString(R.string.backend_ic_waiting)
        }
    }

    private fun observeRuntimeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BridgeRuntimeState.state.collect { snap ->
                    binding.textBridgeStatus.text = if (snap.serverRunning) {
                        getString(R.string.status_bridge_running_fmt, snap.bindHost, snap.port)
                    } else if (!snap.lastServerError.isNullOrBlank()) {
                        getString(R.string.status_bridge_error_fmt, snap.lastServerError)
                    } else {
                        getString(R.string.status_bridge_stopped)
                    }
                    binding.btnToggleBridge.setText(
                        if (snap.serverRunning) R.string.btn_stop_bridge else R.string.btn_start_bridge
                    )

                    val a11yOk = snap.accessibilityConnected || KeyboardAccessibilityService.getInstance() != null
                    binding.textA11yStatus.text = if (a11yOk) {
                        getString(R.string.status_enabled)
                    } else {
                        getString(R.string.status_disabled)
                    }

                    val p = snap.progress
                    binding.progressTyping.progress = p.percent
                    binding.textTaskState.text = getString(
                        R.string.status_task_fmt,
                        p.state.wireName,
                        p.typedUnits,
                        p.totalUnits,
                        p.percent,
                        p.activeBackend.wireName
                    )
                    binding.textTaskError.text = p.lastError?.let { "${it.code}: ${it.message}" }.orEmpty()

                    val isRunning = p.state == TypingState.RUNNING
                    val isPaused = p.state == TypingState.PAUSED
                    binding.btnTaskPause.isEnabled = isRunning
                    binding.btnTaskResume.isEnabled = isPaused
                    binding.btnTaskStop.isEnabled = isRunning || isPaused
                }
            }
        }
    }
}
