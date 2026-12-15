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
    private var reportGeneration = 0L
    private val worker = executor("ArrowsCapture-Init")
    // 報告先の応答が遅れてもブリッジの登録と正常稼働の判定を進める。
    private val reports = executor("ArrowsCapture-Report")

    private fun executor(name: String) =
        ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, name).apply { isDaemon = true }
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
        blocked = false
        healthy = false
        reportGeneration++
        runCatching {
                runCatching { runtime?.prefs?.unregisterOnSharedPreferenceChangeListener(listener) }
                runtime = null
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
                val hit = cache.read(target.system)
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
        if (retired) {
            busy = false
            return
        }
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
                        if (source == "cache" && candidate.isNotEmpty()) {
                            runCatching { check(files.cache.delete() || !files.cache.exists()) }
                                .onFailure(::warn)
                        }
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
            if (target.system) ensureBridgeRegistered(rt)
            retry(worker, 15, { runtime === rt && rt.ready && !healthy }) {
                synchronized(this) {
                    if (!retired && runtime === rt) {
                        CrashGuard.markHealthy(files.guard, attempt)
                        healthy = true
                        reportLater(target, attempt, result)
                    }
                }
            }
        } else {
            // 解決失敗自体はホストのクラッシュとして数えない。
            runCatching { CrashGuard.markHealthy(files.guard, attempt) }.onFailure(::warn)
        }
    }

    /** 世代の照合と再予約だけをロック内で行い、外部サービスの応答はロック外で待つ。 */
    private fun retry(
        executor: ScheduledThreadPoolExecutor,
        delay: Long,
        current: () -> Boolean,
        attempt: Int = 1,
        action: () -> Unit,
    ) {
        synchronized(this) {
            if (retired || !current()) return
            executor.schedule(
                {
                    if (synchronized(this) { retired || !current() }) return@schedule
                    runCatching(action).onFailure { error ->
                        if (attempt >= 12) warn(error)
                        else {
                            val next = when (attempt) {
                                1 -> 2L
                                2 -> 5L
                                3 -> 10L
                                4 -> 15L
                                else -> 30L
                            }
                            retry(executor, next, current, attempt + 1, action)
                        }
                    }
                },
                delay,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun ensureBridgeRegistered(rt: HostRuntime) {
        fun needed() = bridge == null && runtime === rt && rt.ready
        retry(worker, 0, ::needed) {
            val registered = TargetBridge(checkNotNull(currentContext()), rt)
            registered.register()
            val keep = synchronized(this) {
                if (retired || !needed()) false
                else {
                    bridge = registered
                    true
                }
            }
            if (!keep) registered.close()
        }
    }

    @Synchronized
    private fun reportLater(target: Host, state: CrashGuard.State, source: String) {
        val generation = ++reportGeneration
        val data =
            Bundle().apply {
                putString("host", target.id)
                putBoolean("blocked", blocked)
                putInt("strikes", if (healthy || source == "failed") 0 else state.strikes)
                putLong("epoch", state.resetEpoch)
                putString("source", source)
                putInt("version", BuildConfig.VERSION_CODE)
            }
        retry(reports, 2, { generation == reportGeneration }) {
            val context = checkNotNull(currentContext())
            checkNotNull(
                context.contentResolver.call(
                    GuardStatusProvider.uri(),
                    GuardStatusProvider.REPORT,
                    null,
                    data,
                )
            )
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val oldBridge: TargetBridge?
        synchronized(this) {
            val current = host ?: return false
            if (retired || busy || hooks?.idleForHotReload() == false) return false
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
            runtime?.ready = false
            oldBridge = bridge
            bridge = null
            worker.shutdown()
            reports.shutdown()
        }
        runCatching { runtime?.prefs?.unregisterOnSharedPreferenceChangeListener(listener) }
            .onFailure(::warn)
        runCatching { hooks?.dispose() }.onFailure(::warn)
        oldBridge?.close()
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
        val saved = param.savedInstanceState as? List<*> ?: return
        if (saved.size < 5) return
        val splits = saved[4] as? List<*> ?: return
        start(
            Host(
                saved[0] as? Boolean ?: return,
                saved[1] as? ClassLoader ?: return,
                saved[2] as? String ?: return,
                saved[3] as? String ?: return,
                splits.map { it as? String ?: return },
            )
        )
    }

    private fun warn(error: Throwable) {
        Log.w(Settings.LOG_TAG, "ホストの初期化または状態報告に失敗しました", error)
    }
}
