package com.alk.simswitch

import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.alk.simswitch.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private enum class UiPhase { IDLE, RUNNING, SUCCESS, FAIL }
    private enum class ProbeState { CHECKING, OK, BAD }

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: SettingsStore

    private var logExpanded = false
    private var settingsExpanded = false
    private var deviceReachable = false
    private var probeState = ProbeState.CHECKING
    private var running = false
    private var currentTarget: AlkApi.SimTarget = AlkApi.SimTarget.EXTERNAL
    private var phase = UiPhase.IDLE
    private var probeJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val idleSteps: List<AlkApi.StepResult> = AlkApi.StepId.entries.map {
        AlkApi.StepResult(it, AlkApi.StepState.PENDING)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarAppearance()

        store = SettingsStore(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top + dp(8), bottom = bars.bottom + dp(16))
            insets
        }

        // Load fields even when the settings panel is collapsed so persistSettings()
        // does not overwrite a stored password with an empty EditText.
        binding.gatewayLayout.setTextInstantly(store.gateway)
        binding.passwordLayout.setTextInstantly(store.password)

        settingsExpanded = store.settingsExpanded
        applySettingsVisibility()

        renderSteps(idleSteps)
        renderWifiStatus()
        updateIdleCard()
        updateActionButtons()

        binding.btnToggleSettings.setOnClickListener {
            settingsExpanded = !settingsExpanded
            store.settingsExpanded = settingsExpanded
            applySettingsVisibility()
            if (!settingsExpanded) persistSettings()
        }
        binding.btnSwitchExt.setOnClickListener { confirmThenSwitch(AlkApi.SimTarget.EXTERNAL) }
        binding.btnSwitchInt.setOnClickListener { confirmThenSwitch(AlkApi.SimTarget.INTERNAL) }
        binding.btnToggleLog.setOnClickListener { toggleLog() }
    }

    override fun onStart() {
        super.onStart()
        registerNetworkCallback()
        startProbeLoop()
    }

    override fun onStop() {
        persistSettings()
        probeJob?.cancel()
        unregisterNetworkCallback()
        super.onStop()
    }

    private fun applySystemBarAppearance() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    private fun applySettingsVisibility() {
        binding.settingsPanel.visibility = if (settingsExpanded) View.VISIBLE else View.GONE
        binding.btnToggleSettings.setText(
            if (settingsExpanded) R.string.settings_hide else R.string.settings_show
        )
        if (settingsExpanded && !store.canPersistPassword) {
            binding.passwordLayout.helperText = getString(R.string.password_memory_only)
        } else {
            binding.passwordLayout.helperText = null
        }
    }

    private fun openSettingsAndFocusPassword() {
        if (!settingsExpanded) {
            settingsExpanded = true
            store.settingsExpanded = true
            applySettingsVisibility()
        }
        binding.settingsPanel.post {
            binding.passwordInput.requestFocus()
            binding.passwordInput.setSelection(binding.passwordInput.text?.length ?: 0)
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(binding.passwordInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun persistSettings() {
        val gateway = binding.gatewayInput.text?.toString()?.trim().orEmpty()
        // Always write password (including empty) so clearing the field clears storage.
        val password = binding.passwordInput.text?.toString().orEmpty()
        if (gateway.isNotBlank()) store.gateway = gateway
        store.password = password
    }

    private fun currentGateway(): String =
        binding.gatewayInput.text?.toString()?.trim().orEmpty()
            .ifBlank { store.gateway }

    private fun currentPassword(): String {
        val typed = binding.passwordInput.text?.toString()
        return if (typed != null) typed else store.password
    }

    private fun wifiBoundApi(gateway: String, password: String): AlkApi {
        val cm = getSystemService(ConnectivityManager::class.java)
        return AlkApi(gateway, password, WifiNetwork.find(cm), resources)
    }

    private fun confirmThenSwitch(target: AlkApi.SimTarget) {
        if (!deviceReachable) {
            showFailure(getString(R.string.err_not_reachable), idleSteps, target)
            return
        }
        val gateway = currentGateway()
        if (gateway.isEmpty()) {
            showFailure(getString(R.string.err_empty_gateway), idleSteps, target)
            return
        }
        if (currentPassword().isEmpty()) {
            openSettingsAndFocusPassword()
            showFailure(
                getString(R.string.err_empty_password),
                idleSteps,
                target,
                expandLog = false
            )
            return
        }
        val title = if (target == AlkApi.SimTarget.EXTERNAL) {
            R.string.confirm_title_ext
        } else {
            R.string.confirm_title_int
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(R.string.confirm_message)
            .setNegativeButton(R.string.confirm_cancel, null)
            .setPositiveButton(R.string.confirm_ok) { _, _ -> runSwitch(target) }
            .show()
    }

    private fun runSwitch(target: AlkApi.SimTarget) {
        persistSettings()
        currentTarget = target
        phase = UiPhase.RUNNING
        setRunning(true)
        binding.logView.text = ""
        appendLog(getString(R.string.log_start))
        showRunning()
        renderSteps(idleSteps)

        val gateway = currentGateway()
        val password = currentPassword()

        lifecycleScope.launch {
            try {
                val api = wifiBoundApi(gateway, password)
                val outcome = api.switchSim(
                    target = target,
                    onLog = { msg -> runOnUiThread { appendLog(msg) } },
                    onSteps = { steps -> runOnUiThread { renderSteps(steps) } }
                )
                when (outcome) {
                    is AlkApi.Outcome.Success -> showSuccess(outcome.steps, outcome.target)
                    is AlkApi.Outcome.Failure -> {
                        val msg = when (outcome.kind) {
                            AlkApi.FailKind.BAD_PASSWORD -> getString(R.string.err_bad_password)
                            AlkApi.FailKind.UNREACHABLE -> getString(R.string.err_unreachable)
                            AlkApi.FailKind.AT_FAILED -> getString(R.string.err_at_failed)
                            AlkApi.FailKind.UNKNOWN ->
                                getString(
                                    R.string.err_unknown,
                                    outcome.message ?: getString(R.string.err_generic)
                                )
                        }
                        showFailure(msg, outcome.steps, outcome.target, expandLog = true)
                    }
                }
            } catch (e: Exception) {
                showFailure(
                    getString(R.string.err_unknown, e.message ?: e.javaClass.simpleName),
                    idleSteps,
                    target,
                    expandLog = true
                )
            } finally {
                setRunning(false)
                refreshReachability()
            }
        }
    }

    private fun setRunning(isRunning: Boolean) {
        running = isRunning
        binding.progress.visibility = if (isRunning) View.VISIBLE else View.INVISIBLE
        binding.gatewayInput.isEnabled = !isRunning
        binding.passwordInput.isEnabled = !isRunning
        binding.btnToggleSettings.isEnabled = !isRunning
        updateActionButtons()
    }

    private fun updateActionButtons() {
        val enabled = deviceReachable && !running
        binding.btnSwitchExt.isEnabled = enabled
        binding.btnSwitchInt.isEnabled = enabled
        binding.btnSwitchExt.setText(R.string.btn_switch_ext)
        binding.btnSwitchInt.setText(R.string.btn_switch_int)
        if (running) {
            val active = if (currentTarget == AlkApi.SimTarget.EXTERNAL) {
                binding.btnSwitchExt
            } else {
                binding.btnSwitchInt
            }
            active.isEnabled = false
            active.text = getString(R.string.btn_running)
        }
    }

    private fun toggleLog() {
        logExpanded = !logExpanded
        binding.logScroll.visibility = if (logExpanded) View.VISIBLE else View.GONE
        binding.btnToggleLog.setText(
            if (logExpanded) R.string.log_toggle_hide else R.string.log_toggle_show
        )
    }

    private fun updateIdleCard() {
        if (phase != UiPhase.IDLE) return
        when (probeState) {
            ProbeState.CHECKING -> {
                binding.resultCard.setCardBackgroundColor(
                    ContextCompat.getColor(this, R.color.idle_soft)
                )
                binding.resultTitle.setText(R.string.result_checking_title)
                binding.resultTitle.setTextColor(ContextCompat.getColor(this, R.color.ink))
                binding.resultBody.setText(R.string.result_checking_body)
            }
            ProbeState.OK -> {
                binding.resultCard.setCardBackgroundColor(
                    ContextCompat.getColor(this, R.color.idle_soft)
                )
                binding.resultTitle.setText(R.string.result_idle_title)
                binding.resultTitle.setTextColor(ContextCompat.getColor(this, R.color.ink))
                binding.resultBody.setText(R.string.result_idle_body)
            }
            ProbeState.BAD -> {
                binding.resultCard.setCardBackgroundColor(
                    ContextCompat.getColor(this, R.color.wait_soft)
                )
                binding.resultTitle.setText(R.string.result_wait_title)
                binding.resultTitle.setTextColor(ContextCompat.getColor(this, R.color.muted))
                binding.resultBody.setText(R.string.result_wait_body)
            }
        }
    }

    private fun showRunning() {
        binding.resultCard.setCardBackgroundColor(ContextCompat.getColor(this, R.color.warn_soft))
        binding.resultTitle.setText(R.string.result_running_title)
        binding.resultTitle.setTextColor(ContextCompat.getColor(this, R.color.ink))
        binding.resultBody.setText(R.string.result_running_body)
    }

    private fun showSuccess(steps: List<AlkApi.StepResult>, target: AlkApi.SimTarget) {
        phase = UiPhase.SUCCESS
        currentTarget = target
        store.lastSimSlot = target.cardSwitchValue
        binding.resultCard.setCardBackgroundColor(ContextCompat.getColor(this, R.color.ok_soft))
        val titleRes = if (target == AlkApi.SimTarget.EXTERNAL) {
            R.string.result_ok_ext_title
        } else {
            R.string.result_ok_int_title
        }
        binding.resultTitle.setText(titleRes)
        binding.resultTitle.setTextColor(ContextCompat.getColor(this, R.color.ok))
        binding.resultBody.setText(R.string.result_ok_body)
        renderSteps(steps)
        appendLog(getString(titleRes))
        renderWifiStatus()
    }

    private fun showFailure(
        message: String,
        steps: List<AlkApi.StepResult>,
        target: AlkApi.SimTarget,
        expandLog: Boolean = true
    ) {
        phase = UiPhase.FAIL
        currentTarget = target
        binding.resultCard.setCardBackgroundColor(ContextCompat.getColor(this, R.color.err_soft))
        binding.resultTitle.setText(R.string.result_fail_title)
        binding.resultTitle.setTextColor(ContextCompat.getColor(this, R.color.err))
        binding.resultBody.text = message
        renderSteps(steps)
        appendLog(message)
        if (expandLog && !logExpanded) toggleLog()
    }

    private fun renderSteps(steps: List<AlkApi.StepResult>) {
        val container: LinearLayout = binding.stepsContainer
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        steps.forEach { step ->
            val row = inflater.inflate(R.layout.item_step, container, false)
            val mark = row.findViewById<TextView>(R.id.stepMark)
            val title = row.findViewById<TextView>(R.id.stepTitle)
            val status = row.findViewById<TextView>(R.id.stepStatus)
            title.setText(stepTitleRes(step.id))
            when (step.state) {
                AlkApi.StepState.PENDING -> {
                    mark.text = "○"
                    mark.setTextColor(ContextCompat.getColor(this, R.color.muted))
                    status.setText(R.string.step_pending)
                    status.setTextColor(ContextCompat.getColor(this, R.color.muted))
                }
                AlkApi.StepState.RUNNING -> {
                    mark.text = "●"
                    mark.setTextColor(ContextCompat.getColor(this, R.color.accent))
                    status.setText(R.string.step_running)
                    status.setTextColor(ContextCompat.getColor(this, R.color.accent))
                }
                AlkApi.StepState.OK -> {
                    mark.text = "✓"
                    mark.setTextColor(ContextCompat.getColor(this, R.color.ok))
                    status.setText(R.string.step_ok)
                    status.setTextColor(ContextCompat.getColor(this, R.color.ok))
                }
                AlkApi.StepState.FAIL -> {
                    mark.text = "✕"
                    mark.setTextColor(ContextCompat.getColor(this, R.color.err))
                    status.setText(R.string.step_fail)
                    status.setTextColor(ContextCompat.getColor(this, R.color.err))
                }
                AlkApi.StepState.SKIPPED -> {
                    mark.text = "–"
                    mark.setTextColor(ContextCompat.getColor(this, R.color.muted))
                    status.setText(R.string.step_skip)
                    status.setTextColor(ContextCompat.getColor(this, R.color.muted))
                }
            }
            container.addView(row)
        }
    }

    private fun stepTitleRes(id: AlkApi.StepId): Int = when (id) {
        AlkApi.StepId.LOGIN -> R.string.step_login
        AlkApi.StepId.SWITCH_CARD ->
            if (currentTarget == AlkApi.SimTarget.EXTERNAL) {
                R.string.step_switch_ext
            } else {
                R.string.step_switch_int
            }
        AlkApi.StepId.RF_OFF -> R.string.step_rf_off
        AlkApi.StepId.RF_ON -> R.string.step_rf_on
    }

    private fun appendLog(msg: String) {
        val idle = getString(R.string.log_idle)
        if (binding.logView.text.isNullOrEmpty() || binding.logView.text.toString() == idle) {
            binding.logView.text = msg
        } else {
            binding.logView.append("\n")
            binding.logView.append(msg)
        }
        binding.logScroll.post { binding.logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun startProbeLoop() {
        probeJob?.cancel()
        // Keep last OK/BAD across stop/start so resume does not flash the checking state.
        probeJob = lifecycleScope.launch {
            // Allow NetworkCallback.onAvailable to run before the first probe when
            // cellular is the default route and device WiFi is already connected.
            delay(300)
            while (isActive) {
                if (!running) refreshReachability()
                delay(4_000)
            }
        }
    }

    private suspend fun refreshReachability() {
        val gateway = currentGateway()
        val ok = if (gateway.isBlank()) {
            false
        } else {
            // Probe does not need a password.
            wifiBoundApi(gateway, "").probeReachable()
        }
        if (!isDestroyed) {
            deviceReachable = ok
            probeState = if (ok) ProbeState.OK else ProbeState.BAD
            renderWifiStatus()
            updateActionButtons()
            if (phase == UiPhase.IDLE) updateIdleCard()
        }
    }

    private fun renderWifiStatus() {
        val last = when (store.lastSimSlot) {
            0 -> getString(R.string.wifi_last_ext)
            1 -> getString(R.string.wifi_last_int)
            else -> ""
        }
        when (probeState) {
            ProbeState.CHECKING -> {
                binding.wifiCard.setCardBackgroundColor(
                    ContextCompat.getColor(this, R.color.wifi_check_bg)
                )
                binding.wifiStatus.setText(R.string.wifi_checking)
                binding.wifiStatus.setTextColor(ContextCompat.getColor(this, R.color.muted))
            }
            ProbeState.OK -> {
                binding.wifiCard.setCardBackgroundColor(
                    ContextCompat.getColor(this, R.color.wifi_ok_bg)
                )
                binding.wifiStatus.text = getString(R.string.wifi_ok) + last
                binding.wifiStatus.setTextColor(ContextCompat.getColor(this, R.color.ok))
            }
            ProbeState.BAD -> {
                binding.wifiCard.setCardBackgroundColor(
                    ContextCompat.getColor(this, R.color.wifi_bad_bg)
                )
                binding.wifiStatus.text = getString(R.string.wifi_bad) + last
                binding.wifiStatus.setTextColor(ContextCompat.getColor(this, R.color.err))
            }
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        // If WiFi is already the default network, seed the cache before the first probe.
        cm.activeNetwork?.let { active ->
            val caps = cm.getNetworkCapabilities(active)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                WifiNetwork.onAvailable(active)
            }
        }
        // Explicitly drop INTERNET/VALIDATED so a no-upstream device hotspot still matches.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                WifiNetwork.onAvailable(network)
                lifecycleScope.launch { if (!running) refreshReachability() }
            }

            override fun onLost(network: Network) {
                WifiNetwork.onLost(network)
                lifecycleScope.launch { if (!running) refreshReachability() }
            }
        }
        networkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(callback) }
        networkCallback = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
