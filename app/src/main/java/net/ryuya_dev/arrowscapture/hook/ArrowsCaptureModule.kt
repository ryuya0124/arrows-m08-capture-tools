package net.ryuya_dev.arrowscapture.hook

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.FileDeoptCacheStore
import dev.ryuya.xposedkit.PendingOldHooks
import dev.ryuya.xposedkit.ProcessGuards
import dev.ryuya.xposedkit.UnlockGate
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.dex.DexFeatureCache
import net.ryuya_dev.arrowscapture.guard.CrashGuard
import net.ryuya_dev.arrowscapture.guard.GuardReport
import net.ryuya_dev.arrowscapture.guard.GuardStatusProvider
import net.ryuya_dev.arrowscapture.guard.HostFiles
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.guard.ServerGeneration
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate
import net.ryuya_dev.arrowscapture.guard.VectorSafetyState

/** Vector の各ホストで独立して初期化し、録画中の世代交代を避ける。 */
class ArrowsCaptureModule internal constructor(
    private val isIsolatedProcess: () -> Boolean,
) : XposedModule() {
    constructor() : this(ProcessGuards::isIsolatedProcess)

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
    private val health = RuntimeHealthGuard()
    private val safety = VectorSafetyGate()
    private val pendingOldHooks = PendingOldHooks(onError = ::warn)
    @Volatile private var channel: HostChannel? = null
    private var settings: Bundle? = null
    private val monitor = executor("ArrowsCapture-Health")
    private var prefs: SharedPreferences? = null
    private var previousAttempt: String? = null
    private var lastState = CrashGuard.State()
    private var lastSource = ""
    @Volatile private var runtime: HostRuntime? = null
    @Volatile private var hooks: HostHooks? = null
    private var bridge: TargetBridge? = null
    private var blocked = false
    private var healthy = false
    private var busy = false
    @Volatile private var retired = false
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
            enqueue {
                val target = host ?: return@enqueue
                val data = checkNotNull(prefs).snapshot()
                applySettings(target, data, key == VectorSafetyGate.KEY)
                channel?.update(data)
            }
        }

    private fun startChannel(target: Host) {
        // 接続を断念して初期化に進めないときも、旧フックを残さず再読込を可能にする。
        fun connectionFailed() {
            pendingOldHooks.unhookAll()
            synchronized(this) { if (settings == null) busy = false }
        }

        retry(worker, 0, { channel == null }, onExhausted = ::connectionFailed) {
            val context = checkNotNull(currentContext())
            if (!target.system && prefs == null) {
                val remote = getRemotePreferences(Settings.PREFS_GROUP)
                remote.registerOnSharedPreferenceChangeListener(listener)
                val keep = synchronized(this) {
                    if (!retired) prefs = remote
                    !retired
                }
                if (!keep) {
                    remote.unregisterOnSharedPreferenceChangeListener(listener)
                    return@retry
                }
            }
            val link = HostChannel(context, target.system) { data ->
                enqueue {
                    if (target.system) {
                        applySettings(target, checkNotNull(data), settings != null)
                    } else if (data == null) {
                        channel?.update(checkNotNull(prefs).snapshot())
                    } else {
                        val report = GuardReport.fromBundle(data) ?: return@enqueue
                        if (report.host != Settings.SYSTEM) return@enqueue
                        retry(reports, 0, { !health.tripped && !health.pressure }) { publish(report) }
                    }
                }
            }
            link.register()
            val keep = synchronized(this) {
                if (!retired) channel = link
                !retired
            }
            if (!keep) {
                link.close()
                return@retry
            }
            retry(worker, 0, { settings == null }, onExhausted = ::connectionFailed) {
                if (target.system) {
                    // 起動順序が逆でも、どちらかの登録時に必ず最新設定を要求する。
                    link.request()
                } else {
                    val data = checkNotNull(prefs).snapshot()
                    runCatching { link.update(data) }.onFailure(::warn)
                    applySettings(target, data, false)
                }
            }
        }
    }

    private fun applySettings(target: Host, data: Bundle, live: Boolean) {
        val previous = settings
        settings = data
        val server = ServerGeneration.current()
        val encoded = data.getString(VectorSafetyGate.KEY)
        if (encoded != null && encoded != previous?.getString(VectorSafetyGate.KEY)) {
            val inspection = VectorInspection.decode(encoded)
            if (live) {
                safety.observe(server, inspection)
            } else {
                safety.restore(inspection, VectorInspection.kernelBootId, SystemClock.elapsedRealtime())
                safety.observe(server)
            }
        }
        if (safety.result.state == VectorSafetyState.CONTAMINATED) {
            pendingOldHooks.unhookAll()
            return
        }
        val reset = previous?.getLong(Settings.RESET) != data.getLong(Settings.RESET)
        if (previous == null || (busy && runtime == null && permitsWork()) ||
            (reset && blocked && permitsWork())) {
            if (!health.tripped) initialize(target)
        } else if (Option.entries.any {
                previous.getBoolean(it.key) != data.getBoolean(it.key)
            }) {
            runtime?.runIfCurrent(cleanup = true) {
                runtime?.updateOptions(data)
                if (!health.tripped) hooks?.settingsChanged()
            }
        }
        if (target.system && previous != null && lastSource.isNotEmpty())
            reportLater(target, lastState, lastSource)
    }

    private fun permitsWork(): Boolean {
        safety.observe(ServerGeneration.current())
        return safety.permitsHostWork(health, SystemClock.elapsedRealtime())
    }

    @Synchronized
    private fun enqueue(action: () -> Unit) {
        if (!retired) worker.execute {
            if (!retired) runCatching(action).onFailure(::warn)
        }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        process = param.processName
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (isIsolatedProcess()) return
        if (process.isNotEmpty() && !ProcessGuards.isSystemProcess(process)) return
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
        val packageName = param.packageName
        if (packageName != Settings.SYSTEM_UI) return
        if (!ProcessGuards.isEligibleAppProcess(
                packageName, process, param.isFirstPackage,
                requireMainProcess = true, isolated = isIsolatedProcess(),
            )) return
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
    private fun start(target: Host): Boolean {
        if (retired || host != null) return false
        host = target
        busy = true
        try {
            monitor.execute { observe(target, first = true) }
        } catch (error: Throwable) {
            host = null
            busy = false
            pendingOldHooks.unhookAll()
            throw error
        }
        return true
    }

    private fun observe(target: Host, first: Boolean = false) {
        if (retired) return
        safety.observe(ServerGeneration.current())
        val stopped = health.tripped
        val paused = stopped || health.pressure
        runCatching {
            health.observe(RuntimeHealthGuard.sample(), SystemClock.elapsedRealtime())
        }.onFailure {
            if (it is OutOfMemoryError || RuntimeHealthGuard.isExhausted(it)) health.emergencyStop()
            else warn(it)
        }
        val justStopped = !stopped && health.tripped
        val recovered = stopped && !health.tripped
        val pause = health.tripped || health.pressure
        synchronized(this) {
            if (retired) return
            if (pause && !paused) {
                reportGeneration++
                reports.queue.clear()
            }
            monitor.schedule({ observe(target) }, health.intervalSeconds, TimeUnit.SECONDS)
        }
        // 初期化スレッドが外部サービスの返答を待っていても、停止処理を先に予約する。
        runCatching {
            runtime?.runIfCurrent(cleanup = true) {
                if (justStopped) hooks?.suspendHooks() else hooks?.maintain()
            }
        }.onFailure(::warn)
        if (!first && !justStopped && !recovered && !(paused && !pause)) return
        enqueue {
            if (justStopped) {
                bridge?.close()
                bridge = null
            }
            if (first) startChannel(target)
            if (recovered && settings != null) {
                if (busy || blocked) {
                    if (!health.tripped) initialize(target)
                    return@enqueue
                }
                runtime?.runIfCurrent {
                    runtime?.updateOptions(checkNotNull(settings))
                    hooks?.settingsChanged()
                    if (target.system) runtime?.let(::ensureBridgeRegistered)
                }
            }
            if (paused && !pause && lastSource.isNotEmpty()) reportLater(target, lastState, lastSource)
        }
    }

    private fun lastLowMemoryExit(): CrashGuard.LowMemoryExit? = runCatching {
        val manager = currentContext()?.getSystemService(ActivityManager::class.java)
        val exit = manager?.getHistoricalProcessExitReasons(Settings.SYSTEM_UI, 0, 16)
            ?.firstOrNull { it.processName == Settings.SYSTEM_UI } ?: return@runCatching null
        if (exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY)
            CrashGuard.LowMemoryExit(exit.pid, exit.timestamp) else null
    }.getOrNull()

    private fun initialize(target: Host) {
        synchronized(this) {
            if (retired || safety.result.state == VectorSafetyState.CONTAMINATED) {
                pendingOldHooks.unhookAll()
                return
            }
            if (runtime != null) return
            busy = true
            blocked = false
            healthy = false
            reportGeneration++
        }
        try {
            pendingOldHooks.unhookAfter { installHooks(target) }
        } finally {
            synchronized(this) { busy = false }
        }
    }

    private fun installHooks(target: Host) {
        var currentAttempt: CrashGuard.BeginResult? = null
        var currentFiles: HostFiles? = null
        var activated = false
        try {
            val preferences = checkNotNull(settings)
            val files = HostFiles(target.id, target.data)
            currentFiles = files
            val cache = DexFeatureCache(moduleApplicationInfo, files.cache, target.apk, target.splits)
            val attempt = CrashGuard.beginAttempt(
                files.guard, cache.signature, BuildConfig.VERSION_CODE,
                preferences.getLong(Settings.RESET, 0), previousAttempt,
                if (target.system) null else lastLowMemoryExit(), Process.myPid(),
            )
            currentAttempt = attempt
            previousAttempt = attempt.state.attemptId
            blocked = !attempt.allowed
            if (blocked) {
                reportLater(target, attempt.state, "blocked")
                return
            }
            // system_server では旧キャッシュの記述子も使わず、既知のシグネチャを反射で解決する。
            val hit = if (target.system) emptyMap() else cache.read(system = false)
            val bindings = hit ?: if (!permitsWork()) emptyMap() else
                runCatching { cache.resolveFeaturesBatch(target.system, ::permitsWork) }
                    .onFailure(::warn).getOrDefault(emptyMap())
            val candidates = if (bindings.isEmpty()) listOf(emptyMap()) else listOf(bindings, emptyMap())
            for (candidate in candidates) {
                val deoptSession = if (target.system) null else AutoDeoptSession(
                    module = this,
                    loader = target.loader,
                    moduleInfo = moduleApplicationInfo,
                    moduleVersion = BuildConfig.VERSION_CODE,
                    feature = "arrowscapture_sysui",
                    logTag = Settings.LOG_TAG,
                    cacheStore = files.guard.parentFile?.let {
                        FileDeoptCacheStore(it, "deopt_cache_systemui.properties")
                    },
                    onDiagnostic = { tag, msg -> log(Log.INFO, tag, "deopt: $msg") },
                    onError = { msg, err -> log(Log.WARN, Settings.LOG_TAG, "deopt: $msg", err) },
                )
                val rt = HostRuntime(this, health, ::permitsWork, deoptSession)
                val feature = runCatching {
                    rt.updateOptions(preferences)
                    val instance = if (target.system) RecordingHooks(rt) else AudioHooks(rt)
                    rt.addCleanup { instance.dispose() }
                    instance.install(Access(target.loader, candidate))
                    rt.activate()
                    activated = true
                    instance
                }.onFailure {
                    rt.rollback()
                    if (candidate.isNotEmpty()) cache.rejectBindings()
                    warn(it)
                }.getOrNull() ?: continue
                hooks = feature
                runtime = rt
                if (!target.system) {
                    runCatching {
                        currentContext()?.let { context ->
                            val wait = UnlockGate.whenUnlocked(context) {
                                rt.runIfCurrent { rt.scheduleCallGraph(context) }
                            }
                            rt.addRetireAction(wait)
                        }
                    }.onFailure(::warn)
                }
                val source = if (candidate.isEmpty()) "reflection" else if (hit == null) "scan" else "cache"
                reportLater(target, attempt.state, source)
                if (target.system) ensureBridgeRegistered(rt)
                retry(worker, 15, { runtime === rt && rt.ready && !healthy }) {
                    rt.runIfCurrent(cleanup = true) {
                        if (CrashGuard.markHealthy(files.guard, attempt.state)) {
                            healthy = true
                            reportLater(target, attempt.state, source)
                        }
                    }
                }
                return
            }
        } catch (error: Throwable) {
            warn(error)
        }

        // 全候補の失敗と初期化中の例外で、今回の仮加算だけを同じ手順で戻す。
        var state = currentAttempt?.state ?: CrashGuard.State()
        if (!activated && currentAttempt?.allowed == true && currentFiles != null) {
            val reverted = runCatching { CrashGuard.markFailed(currentFiles.guard, currentAttempt.state) }
                .onFailure(::warn).getOrDefault(false)
            if (reverted) {
                val remaining = state.strikes - if (state.counted) 1 else 0
                state = state.copy(
                    strikes = remaining.coerceAtLeast(0), disabled = false, counted = false, status = "failed",
                )
            }
        }
        reportLater(target, state, "failed")
    }

    /** 世代の照合と再予約だけをロック内で行い、外部サービスの応答はロック外で待つ。 */
    private fun retry(
        executor: ScheduledThreadPoolExecutor,
        delay: Long,
        current: () -> Boolean,
        attempt: Int = 1,
        onExhausted: () -> Unit = {},
        action: () -> Unit,
    ) {
        synchronized(this) {
            if (retired || !current()) return
            executor.schedule(
                {
                    if (synchronized(this) { retired || !current() }) return@schedule
                    runCatching(action).onFailure { error ->
                        if (attempt >= 12) {
                            onExhausted()
                            warn(error)
                        } else {
                            val next = when (attempt) {
                                1 -> 2L
                                2 -> 5L
                                3 -> 10L
                                4 -> 15L
                                else -> 30L
                            }
                            retry(executor, next, current, attempt + 1, onExhausted, action)
                        }
                    }
                },
                delay,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun ensureBridgeRegistered(rt: HostRuntime) {
        fun needed() = bridge == null && runtime === rt && rt.available()
        retry(worker, 0, ::needed) {
            val registered = TargetBridge(checkNotNull(currentContext()), rt, hooks as RecordingHooks)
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
        lastState = state
        lastSource = source
        val generation = ++reportGeneration
        fun current() = generation == reportGeneration && !health.tripped && !health.pressure
        if (retired || !current()) return
        val data = GuardReport(
            target.id, Process.myPid(), BuildConfig.VERSION_CODE, blocked,
            if (healthy) 0 else state.strikes, source, state.resetEpoch,
        )
        retry(reports, 0, ::current) {
            if (target.system) checkNotNull(channel).report(data) else publish(data)
        }
    }

    private fun publish(data: GuardReport) {
        if (host?.system != false || retired || health.tripped || health.pressure) return
        val context = checkNotNull(currentContext())
        checkNotNull(context.contentResolver.acquireUnstableContentProviderClient(
            GuardStatusProvider.uri()
        )).use { client ->
            if (!retired) checkNotNull(client.call(GuardStatusProvider.REPORT, null, data.toBundle()))
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // 停止中は要求の付加情報にも触れず、既存のフックをそのまま残す。
        if (health.tripped || health.pressure ||
            safety.result.state == VectorSafetyState.CONTAMINATED) return false
        if (!safety.onHotReloading(ServerGeneration.current(), health, SystemClock.elapsedRealtime(),
                param.extras?.getString(VectorSafetyGate.KEY))) return false
        val oldBridge: TargetBridge?
        synchronized(this) {
            val current = host ?: return false
            if (retired || busy || !permitsWork()) return false
            val savedState = arrayListOf(
                current.system,
                current.loader,
                current.apk,
                current.data,
                ArrayList(current.splits),
                previousAttempt.orEmpty(),
            )
            val rt = runtime
            if (rt != null) {
                val saved = rt.retireIfIdle({ hooks?.idleForHotReload() != false }) {
                    param.setSavedInstanceState(savedState)
                }
                if (!saved) return false
            } else {
                param.setSavedInstanceState(savedState)
            }
            retired = true
            monitor.shutdown()
            oldBridge = bridge
            bridge = null
            pendingOldHooks.unhookAll()
        }
        val closeResources: () -> Unit = {
            runCatching { channel?.close() }.onFailure(::warn)
            runCatching { prefs?.unregisterOnSharedPreferenceChangeListener(listener) }.onFailure(::warn)
            runCatching { oldBridge?.close() }.onFailure(::warn)
        }
        runCatching { worker.execute(closeResources) }.onFailure {
            warn(it)
            closeResources()
        }
        worker.shutdown()
        reports.shutdownNow()
        runCatching { hooks?.dispose() }.onFailure(::warn)
        clearAccessCaches()
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        pendingOldHooks.track(param.oldHookHandles)
        var started = false
        try {
            val saved = param.savedInstanceState as? List<*> ?: return
            if (saved.size < 5) return
            val splits = saved[4] as? List<*> ?: return
            val target = Host(
                saved[0] as? Boolean ?: return,
                saved[1] as? ClassLoader ?: return,
                saved[2] as? String ?: return,
                saved[3] as? String ?: return,
                splits.map { it as? String ?: return },
            )
            previousAttempt = if (saved.size < 6) null else saved[5] as? String ?: return
            safety.onHotReloading(ServerGeneration.current(), health, SystemClock.elapsedRealtime(),
                param.extras?.getString(VectorSafetyGate.KEY))
            if (safety.result.state == VectorSafetyState.CONTAMINATED) return
            started = start(target)
        } finally {
            if (!started) pendingOldHooks.unhookAll()
        }
    }

    private fun warn(error: Throwable) {
        Log.w(Settings.LOG_TAG, "ホストの初期化または状態報告に失敗しました", error)
    }
}
