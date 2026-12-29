package net.ryuya_dev.arrowscapture.ui

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.R as Material
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.R
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.GuardStatusProvider
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyState

class MainActivity : AppCompatActivity() {
    private companion object {
        // 画面が再生成されても、同じ接続の保存失敗を忘れない。
        val confirmed = ConfirmedSettings()
    }

    private lateinit var list: LinearLayout
    private lateinit var connection: TextView
    private lateinit var targets: TextView
    private lateinit var diagnostics: TextView
    private lateinit var reset: MaterialButton
    private val switches = mutableMapOf<Option, Pair<LinearLayout, MaterialSwitch>>()
    private lateinit var vector: TextView
    private lateinit var inspect: MaterialButton
    private lateinit var reload: MaterialButton
    private var inspection = VectorInspection.unknown
    private var pending: DiagnosticAction? = null
    private val checking get() = pending != null
    private var settingsAvailable = false
    private var started = false
    private var sessionId = 0
    private var revision = 0
    private var inspectedService: XposedService? = null
    private var binding = false
    private val reports by lazy { GuardStatusProvider.store(this) }
    private val listener = VectorServiceHolder.Listener { service ->
        if (service !== inspectedService || !checking && inspection == VectorInspection.unknown) {
            inspectedService = service
            diagnose()
        } else refresh.run()
    }
    private val changed =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            if (!started) return@OnSharedPreferenceChangeListener
            list.removeCallbacks(refresh)
            list.postDelayed(refresh, 100)
        }
    private val refresh = Runnable { refreshSettings() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        list = column()
        val scroll =
            ScrollView(this).apply {
                addView(list)
                clipToPadding = false
            }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
            view.setPadding(
                bars.left + dp(16),
                bars.top + dp(18),
                bars.right + dp(16),
                bars.bottom + dp(24),
            )
            insets
        }
        setContentView(scroll)
        list.label(R.string.app_name, 26)
        list.label(R.string.module_description)
        card {
            connection = label(R.string.disconnected, 18)
            targets = label()
            inspect = button(R.string.refresh) { diagnose(DiagnosticAction.REFRESH) }
        }
        card {
            label(R.string.health, 18)
            vector = label()
            diagnostics = label()
            reload = button(R.string.reload) { diagnose(DiagnosticAction.RELOAD) }
            reset = button(R.string.reset) { diagnose(DiagnosticAction.RESET) }
            controls()
        }
        card { toggle(Option.ENABLED, R.string.enabled, R.string.enabled_hint) }
        section(R.string.video)
        card {
            toggle(Option.ROTATION, R.string.rotation, R.string.rotation_hint)
            toggle(Option.IGNORE_HALF_TURNS, R.string.half, R.string.half_hint)
            toggle(Option.SINGLE_WINDOW, R.string.single, R.string.single_hint)
        }
        section(R.string.audio)
        card { toggle(Option.APP_AUDIO_ONLY, R.string.app_audio, R.string.app_audio_hint) }
        section(R.string.protection)
        card { label(R.string.protection_hint) }
        list.label().apply {
            text = getString(R.string.version, BuildConfig.VERSION_NAME)
            textAlignment = View.TEXT_ALIGNMENT_CENTER
        }
        list.addView(
            MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                setText(R.string.open_source_licenses)
                setOnClickListener { LicenseDialog().show(supportFragmentManager, "licenses") }
            },
            -1, -2,
        )
    }

    override fun onStart() {
        super.onStart()
        started = true
        reports.registerOnSharedPreferenceChangeListener(changed)
        VectorServiceHolder.addListener(listener)
    }

    override fun onStop() {
        started = false
        sessionId++
        revision++
        pending = null
        settingsAvailable = false
        inspectedService = null
        inspection = VectorInspection.unknown
        reports.unregisterOnSharedPreferenceChangeListener(changed)
        VectorServiceHolder.removeListener(listener)
        list.removeCallbacks(refresh)
        super.onStop()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun section(title: Int) {
        list.label(title, 16).apply {
            setPadding(dp(4), dp(20), 0, 0)
            setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
        }
    }

    private fun card(content: LinearLayout.() -> Unit) {
        val card =
            MaterialCardView(this).apply {
                radius = dp(22).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(
                    MaterialColors.getColor(this, Material.attr.colorSurfaceContainer)
                )
                addView(
                    column().apply {
                        setPadding(dp(16), dp(10), dp(16), dp(10))
                        content()
                    }
                )
            }
        list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }

    private fun LinearLayout.label(res: Int = 0, size: Int = 14): TextView =
        TextView(context).also {
            if (res != 0) it.setText(res)
            it.textSize = size.toFloat()
            it.setTextColor(
                MaterialColors.getColor(
                    this,
                    if (size > 14) Material.attr.colorOnSurface
                    else Material.attr.colorOnSurfaceVariant,
                )
            )
            it.setPadding(0, dp(4), 0, dp(4))
            if (size > 14) ViewCompat.setAccessibilityHeading(it, true)
            addView(it, -1, -2)
        }

    private fun LinearLayout.button(title: Int, action: () -> Unit) =
        MaterialButton(context).also {
            it.setText(title)
            it.setOnClickListener { action() }
            addView(it, -2, -2)
        }

    private fun LinearLayout.toggle(option: Option, title: Int, hint: Int) {
        val row = column().apply { setPadding(0, dp(4), 0, dp(10)) }
        val switch =
            MaterialSwitch(context).apply {
                setText(title)
                textSize = 16f
                minHeight = dp(48)
                isEnabled = false
                setOnCheckedChangeListener { _, checked ->
                    if (!binding && isEnabled) save(option, checked)
                }
            }
        row.addView(switch, -1, -2)
        row.label(hint).setOnClickListener { if (switch.isEnabled) switch.toggle() }
        addView(row, -1, -2)
        switches[option] = row to switch
    }

    private fun controls() {
        val healthy = inspection.state == VectorSafetyState.HEALTHY
        val contaminated = inspection.state == VectorSafetyState.CONTAMINATED
        val connected = VectorServiceHolder.getService() != null
        fun enabled(action: DiagnosticAction) = SettingsUiPolicy.buttonEnabled(
            action, pending, inspection.allowsActions && connected, settingsAvailable,
        )
        inspect.isEnabled = enabled(DiagnosticAction.REFRESH)
        reload.isEnabled = enabled(DiagnosticAction.RELOAD)
        reset.isEnabled = enabled(DiagnosticAction.RESET)
        if (!settingsAvailable || contaminated) switches.values.forEach { it.second.isEnabled = false }
        vector.setTextColor(
            if (contaminated || inspection.state == VectorSafetyState.RESTARTED) android.graphics.Color.rgb(220, 35, 35)
            else MaterialColors.getColor(vector, Material.attr.colorOnSurface)
        )
        vector.setText(when {
            contaminated -> R.string.vector_contaminated
            pending == DiagnosticAction.AUTOMATIC -> R.string.vector_checking
            healthy -> R.string.vector_healthy
            inspection.state == VectorSafetyState.NO_ROOT -> R.string.vector_no_root
            inspection.state == VectorSafetyState.RESTARTED -> R.string.vector_restarted
            else -> R.string.vector_unknown
        })
    }

    private fun diagnose(action: DiagnosticAction = DiagnosticAction.AUTOMATIC) {
        if (!started) return
        val service = VectorServiceHolder.getService()
        if (action == DiagnosticAction.AUTOMATIC) settingsAvailable = false
        else if (!SettingsUiPolicy.buttonEnabled(
                action, pending, inspection.allowsActions && service != null, settingsAvailable,
            )) return
        val ticket = ++revision
        pending = action
        controls()
        val context = applicationContext
        VectorDiagnostics.submit {
            val result = runCatching {
                VectorServiceHolder.inspectAndReload(context, action == DiagnosticAction.RELOAD)
            }.getOrDefault(VectorInspection.unknown)
            runOnUiThread {
                if (!started || isFinishing || isDestroyed || ticket != revision) return@runOnUiThread
                inspection = result
                if (action == DiagnosticAction.RESET && result.isFresh(android.os.SystemClock.elapsedRealtime()) &&
                    service != null && service === VectorServiceHolder.getService()) {
                    save(resetTicket = ticket)
                } else {
                    pending = null
                    controls()
                    refreshSettings()
                }
            }
        }
    }

    private fun save(option: Option? = null, checked: Boolean = false, resetTicket: Int? = null) {
        val resetGuard = resetTicket != null
        if (inspection.state == VectorSafetyState.CONTAMINATED) {
            if (resetGuard && resetTicket == revision) {
                pending = null
                controls()
            }
            return
        }
        val currentSession = sessionId
        val service = VectorServiceHolder.getService()
        VectorDiagnostics.submit {
            val saved = runCatching {
                check(VectorDiagnostics.canSave(resetGuard))
                check(service != null && service === VectorServiceHolder.getService())
                val editor = service.getRemotePreferences(Settings.PREFS_GROUP).edit()
                if (resetGuard) editor.putLong(Settings.RESET, System.currentTimeMillis())
                else editor.putBoolean(checkNotNull(option).key, checked)
                editor.commit()
            }.getOrDefault(false)
            val snapshot = confirmed.complete(service, option, checked, saved)
            runOnUiThread {
                if (!started || isFinishing || isDestroyed || currentSession != sessionId) return@runOnUiThread
                if (resetGuard) {
                    if (resetTicket != revision) return@runOnUiThread
                    pending = null
                    controls()
                }
                if (!saved && service === VectorServiceHolder.getService()) {
                    renderOptions(snapshot)
                }
                if (list.isAttachedToWindow && (!saved || resetGuard)) {
                    val message = if (saved) R.string.reset_sent else R.string.save_failed
                    Snackbar.make(list, message, Snackbar.LENGTH_LONG).show()
                }
                if (saved || snapshot == null) refreshSettings()
            }
        }
    }

    private fun refreshSettings() {
        if (!started || checking) return
        val service = VectorServiceHolder.getService()
        val ticket = ++revision
        VectorDiagnostics.submit {
            val values = service?.let {
                runCatching { confirmed.read(it) { it.getRemotePreferences(Settings.PREFS_GROUP).all } }
                    .getOrNull()
            }
            val running = runCatching { service?.runningTargets?.toList() }.getOrNull().orEmpty()
            runOnUiThread {
                if (!started || isFinishing || isDestroyed || ticket != revision) return@runOnUiThread
                render(service, running, values)
            }
        }
    }

    private fun render(service: XposedService?, running: List<HookedTarget>, values: Map<Option, Boolean>?) {
        val hosts =
            listOf(
                Triple(
                    Settings.SYSTEM,
                    "system_server",
                    running.firstOrNull {
                        it.processName in Settings.scopePackages &&
                            it.processName != Settings.SYSTEM_UI
                    },
                ),
                Triple(
                    "systemui",
                    "SystemUI",
                    running.firstOrNull { it.processName == Settings.SYSTEM_UI },
                ),
            )
        connection.setText(
            when {
                service == null -> R.string.disconnected
                values == null -> R.string.no_settings
                else -> R.string.connected
            }
        )
        targets.text =
            hosts.joinToString("\n") { (_, name, target) ->
                if (target == null) getString(R.string.waiting, name)
                else
                    getString(
                        R.string.process,
                        name,
                        target.pid,
                        getString(
                            when (target.state) {
                                HookedTarget.State.UP_TO_DATE -> R.string.active
                                HookedTarget.State.RELOADING -> R.string.reloading
                                HookedTarget.State.STALE -> R.string.stale
                                else -> R.string.failed
                            }
                        ),
                    )
            }
        val stored = reports.all
        diagnostics.text =
            hosts.joinToString("\n") { (host, name, target) ->
                val report = SettingsUiPolicy.currentReport(
                    stored, host, target?.pid, BuildConfig.VERSION_CODE,
                    target?.takeIf { it.state == HookedTarget.State.UP_TO_DATE }?.loadedVersionCode,
                ) ?: return@joinToString getString(R.string.waiting, name)
                val status =
                    when {
                        report.blocked -> R.string.blocked
                        report.source == "failed" -> R.string.failed
                        report.strikes > 0 -> R.string.checking
                        else -> R.string.healthy
                    }
                val source =
                    when (report.source) {
                        "cache" -> R.string.cache
                        "scan" -> R.string.scan
                        "reflection" -> R.string.fallback
                        else -> R.string.unavailable
                    }
                val summary = getString(
                    R.string.diagnostic,
                    name,
                    getString(status),
                    report.strikes,
                    getString(source),
                )
                if (report.audioUnavailable) "$summary\n${getString(R.string.audio_unavailable)}" else summary
            }
        settingsAvailable = values != null
        controls()
        renderOptions(values)
    }

    private fun renderOptions(values: Map<Option, Boolean>?) {
        binding = true
        try {
            val enabled = values?.get(Option.ENABLED) ?: Option.ENABLED.initial
            val rotation = values?.get(Option.ROTATION) ?: Option.ROTATION.initial
            switches.forEach { (option, views) ->
                val (row, switch) = views
                switch.isChecked = values?.get(option) ?: option.initial
                switch.isEnabled =
                    values != null && inspection.state != VectorSafetyState.CONTAMINATED &&
                        SettingsUiPolicy.canToggle(option, enabled, rotation)
                row.alpha = if (switch.isEnabled) 1f else .45f
            }
        } finally {
            binding = false
        }
    }
}
