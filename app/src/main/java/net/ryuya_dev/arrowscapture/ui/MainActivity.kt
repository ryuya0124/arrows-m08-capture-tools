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

class MainActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout
    private lateinit var connection: TextView
    private lateinit var targets: TextView
    private lateinit var diagnostics: TextView
    private lateinit var reset: MaterialButton
    private val switches = mutableMapOf<Option, Pair<LinearLayout, MaterialSwitch>>()
    private var prefs: SharedPreferences? = null
    private var binding = false
    private val reports by lazy { GuardStatusProvider.store(this) }
    private val listener = VectorServiceHolder.Listener(::render)
    private val changed =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            list.removeCallbacks(refresh)
            list.postDelayed(refresh, 100)
        }
    private val refresh = Runnable { render(VectorServiceHolder.getService()) }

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
            button(R.string.refresh) {
                VectorServiceHolder.triggerAutoHotReloadIfStale(force = true)
                refresh.run()
            }
        }
        card {
            label(R.string.health, 18)
            diagnostics = label()
            reset =
                button(R.string.reset) {
                    if (save { putLong(Settings.RESET, System.currentTimeMillis()) }) {
                        Snackbar.make(list, R.string.reset_sent, Snackbar.LENGTH_LONG).show()
                    }
                }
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
    }

    override fun onStart() {
        super.onStart()
        reports.registerOnSharedPreferenceChangeListener(changed)
        VectorServiceHolder.addListener(listener)
    }

    override fun onStop() {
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
                setOnCheckedChangeListener { _, checked ->
                    if (!binding) save { putBoolean(option.key, checked) }
                }
            }
        row.addView(switch, -1, -2)
        row.label(hint).setOnClickListener { if (switch.isEnabled) switch.toggle() }
        addView(row, -1, -2)
        switches[option] = row to switch
    }

    private fun save(change: SharedPreferences.Editor.() -> Unit): Boolean {
        val saved =
            runCatching { check(checkNotNull(prefs).edit().apply(change).commit()) }
                .onFailure {
                    Snackbar.make(list, R.string.save_failed, Snackbar.LENGTH_LONG).show()
                }
        refresh.run()
        return saved.isSuccess
    }

    private fun render(service: XposedService?) {
        if (isFinishing || isDestroyed) return
        prefs = runCatching { service?.getRemotePreferences(Settings.PREFS_GROUP) }.getOrNull()
        val running = runCatching { service?.runningTargets }.getOrNull().orEmpty()
        val hosts =
            listOf(
                Triple(
                    "system",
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
                prefs == null -> R.string.no_settings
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
        diagnostics.text =
            hosts.joinToString("\n") { (host, name, target) ->
                if (
                    !SettingsUiPolicy.matchesReport(
                        target?.pid,
                        reports.getInt("$host.pid", -1),
                        reports.getInt("$host.version", -1),
                        BuildConfig.VERSION_CODE,
                    )
                ) return@joinToString getString(R.string.waiting, name)
                val status =
                    when {
                        reports.getBoolean("$host.blocked", false) -> R.string.blocked
                        reports.getString("$host.source", "") == "failed" -> R.string.failed
                        reports.getInt("$host.strikes", 0) > 0 -> R.string.checking
                        else -> R.string.healthy
                    }
                val source =
                    when (reports.getString("$host.source", "")) {
                        "cache" -> R.string.cache
                        "scan" -> R.string.scan
                        "reflection" -> R.string.fallback
                        else -> R.string.unavailable
                    }
                getString(
                    R.string.diagnostic,
                    name,
                    getString(status),
                    reports.getInt("$host.strikes", 0),
                    getString(source),
                )
            }
        reset.isEnabled = prefs != null
        binding = true
        try {
            val values = runCatching { prefs?.all }.getOrNull()
            val enabled = values?.get(Option.ENABLED.key) as? Boolean ?: Option.ENABLED.initial
            val rotation = values?.get(Option.ROTATION.key) as? Boolean ?: Option.ROTATION.initial
            switches.forEach { (option, views) ->
                val (row, switch) = views
                switch.isChecked = values?.get(option.key) as? Boolean ?: option.initial
                switch.isEnabled =
                    values != null && SettingsUiPolicy.canToggle(option, enabled, rotation)
                row.alpha = if (switch.isEnabled) 1f else .45f
            }
        } finally {
            binding = false
        }
    }
}
