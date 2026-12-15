package net.ryuya_dev.arrowscapture.hook

import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.dex.DexFeatureCache
import net.ryuya_dev.arrowscapture.guard.CrashGuard
import net.ryuya_dev.arrowscapture.guard.GuardStatusProvider
import net.ryuya_dev.arrowscapture.guard.HostFiles

/** Vector の各ホストで独立して初期化し、録画中の世代交代を避ける。 */
class ArrowsCaptureModule : XposedModule() {
    private data class Host(
        val system: Boolean,
        val loader: ClassLoader,
        val apk: String,
        val data: String,
        val splits: List<String>,
    ) {
        val id = if (system) Settings.SYSTEM else "systemui"
    }

    private var process = ""
    private var host: Host? = null
    private var runtime: HostRuntime? = null
    private var hooks: HostHooks? = null
    private var bridge: TargetBridge? = null
    private var blocked = false
    private var healthy = false
    private var busy = false
    private var retired = false
    private val worker =
        ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "ArrowsCapture-Init").apply { isDaemon = true }
            }
            .apply {
                setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
                setKeepAliveTime(30, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }

    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            synchronized(this) {
                if (!retired) {
                    if (key == Settings.RESET && blocked && !busy) {
                        host?.let { initialize(it) }
                    } else if (key != Settings.RESET) {
                        runCatching { hooks?.settingsChanged() }.onFailure(::warn)
                    }
                }
            }
        }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        process = param.processName
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        start(
            Host(
                true,
                param.classLoader,
                "/system/framework/services.jar",
                "/data/user_de/0/android",
                emptyList(),
            )
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != Settings.SYSTEM_UI || process != Settings.SYSTEM_UI) return
        val info = param.applicationInfo ?: return
        start(
            Host(
                false,
                param.classLoader,
                info.sourceDir,
                info.deviceProtectedDataDir ?: return,
                info.splitSourceDirs?.toList().orEmpty(),
            )
        )
    }

    @Synchronized
    private fun start(target: Host) {
        if (host != null) return
        host = target
        initialize(target)
    }

    private fun initialize(target: Host) {
        busy = true
        healthy = false
        runCatching {
                val prefs = getRemotePreferences(Settings.PREFS_GROUP)
                val rt = HostRuntime(this, prefs)
                runtime = rt
                prefs.registerOnSharedPreferenceChangeListener(listener)
                val files = HostFiles(target.id, target.data)
                val cache =
                    DexFeatureCache(moduleApplicationInfo, files.cache, target.apk, target.splits)
                val attempt =
                    CrashGuard.beginAttempt(
                        files.guard,
                        cache.signature,
                        BuildConfig.VERSION_CODE,
                        prefs.getLong(Settings.RESET, 0),
                    )
                blocked = !attempt.allowed
                if (blocked) {
                    busy = false
                    reportLater(target, attempt.state, "blocked")
                    return
                }
                val hit = cache.read()
                if (hit != null) {
                    install(target, rt, hit, "cache", files, attempt.state)
                } else {
                    worker.execute {
                        val bindings =
                            runCatching { cache.resolveFeaturesBatch(target.system) }
                                .onFailure(::warn)
                                .getOrDefault(emptyMap())
                        install(target, rt, bindings, "scan", files, attempt.state)
                    }
                }
            }
            .onFailure {
                busy = false
                warn(it)
                reportLater(target, CrashGuard.State(), "failed")
            }
    }

    @Synchronized
    private fun install(
        target: Host,
        rt: HostRuntime,
        bindings: Map<String, String>,
        source: String,
        files: HostFiles,
        attempt: CrashGuard.State,
    ) {
        if (retired) return
        var result = "failed"
        val candidates =
            if (bindings.isEmpty()) listOf(emptyMap()) else listOf(bindings, emptyMap())
        for (candidate in candidates) {
            val installed =
                runCatching {
                        val feature = if (target.system) RecordingHooks(rt) else AudioHooks(rt)
                        feature.install(Access(target.loader, candidate))
                        hooks = feature
                        rt.ready = true
                    }
                    .onFailure {
                        rt.rollback()
                        warn(it)
                    }
            if (installed.isSuccess) {
                result = if (candidate.isEmpty()) "reflection" else source
                break
            }
        }
        busy = false
        reportLater(target, attempt, result)
        if (rt.ready) {
            worker.schedule(
                {
                    synchronized(this) {
                        if (!retired)
                            runCatching {
                                    CrashGuard.markHealthy(files.guard, attempt)
                                    healthy = true
                                    report(target, attempt, result)
                                }
                                .onFailure(::warn)
                    }
                },
                15,
                TimeUnit.SECONDS,
            )
        } else {
            // 解決失敗自体はホストのクラッシュとして数えない。
            runCatching { CrashGuard.markHealthy(files.guard, attempt) }.onFailure(::warn)
        }
    }

    private fun reportLater(target: Host, state: CrashGuard.State, source: String, retry: Int = 0) {
        worker.schedule(
            {
                synchronized(this) {
                    if (!retired && blocked == (source == "blocked")) {
                        runCatching { report(target, state, source) }
                            .onFailure {
                                if (retry < 8) reportLater(target, state, source, retry + 1)
                                else warn(it)
                            }
                    }
                }
            },
            if (retry == 0) 2L else 5L,
            TimeUnit.SECONDS,
        )
    }

    private fun report(target: Host, state: CrashGuard.State, source: String) {
        val context = checkNotNull(currentContext())
        if (target.system && bridge == null && runtime?.ready == true) {
            bridge = TargetBridge(context, checkNotNull(runtime)).also { it.register() }
        }
        val data =
            Bundle().apply {
                putString("host", target.id)
                putBoolean("blocked", blocked)
                putInt("strikes", if (healthy || source == "failed") 0 else state.strikes)
                putLong("epoch", state.resetEpoch)
                putString("source", source)
            }
        checkNotNull(
            context.contentResolver.call(
                GuardStatusProvider.uri(),
                GuardStatusProvider.REPORT,
                null,
                data,
            )
        )
    }

    @Synchronized
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val current = host ?: return false
        if (busy || hooks?.idleForHotReload() == false) return false
        param.setSavedInstanceState(
            arrayListOf(
                current.system,
                current.loader,
                current.apk,
                current.data,
                ArrayList(current.splits),
            )
        )
        retired = true
        runtime?.let {
            it.ready = false
            runCatching { it.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        bridge?.close()
        worker.shutdown()
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
        val saved = param.savedInstanceState as? List<*> ?: return
        start(
            Host(
                saved[0] as Boolean,
                saved[1] as ClassLoader,
                saved[2] as String,
                saved[3] as String,
                (saved[4] as List<*>).filterIsInstance<String>(),
            )
        )
    }

    private fun warn(error: Throwable) {
        Log.w(Settings.LOG_TAG, "ホストの初期化または状態報告に失敗しました", error)
    }
}
