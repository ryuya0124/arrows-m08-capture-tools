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
    private var bridgeFailed = false
    @Volatile private var phase = HostPhase.CONNECTING
    private val blocked get() = phase == HostPhase.BLOCKED
    private val resets = ResetEpochs()
    private var settingsRequest: SettingsRequest? = null
    private var healthy = false
    private val busy get() = phase == HostPhase.CONNECTING || phase == HostPhase.INSTALLING
    @Volatile private var retired = false
    private var cleanupFailed = false
    private val generations = ReportGenerations()
    private val worker = executor("ArrowsCapture-Init")
    // 報告先の応答が遅れてもブリッジの登録と正常稼働の判定を進める。
    private val reports = executor("ArrowsCapture-Report")

    private fun executor(name: String) =
        ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, name).apply { isDaemon = true }
            }
            .apply {
                setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
                removeOnCancelPolicy = true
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
            synchronized(this) {
                if (settings != null || retired) return
                phase = HostPhase.FAILED
                if (!target.system || channel != null) reportLater(target, lastState, "failed")
            }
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
                        if (data == null || !data.containsKey(Option.ENABLED.key)) return@enqueue
                        settingsRequest?.finish()
                        settingsRequest = null
                        applySettings(target, data, settings != null)
                    } else if (data == null) {
                        channel?.update(checkNotNull(prefs).snapshot())
                    } else {
                        val report = GuardReport.fromBundle(data) ?: return@enqueue
                        if (report.host != Settings.SYSTEM) return@enqueue
                        val generation = generations.next(report.host)
                        retry(reports, 0, {
                            generations.current(report.host, generation) && !health.paused
                        }) { publish(report) }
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
            if (target.system) {
                settingsRequest = SettingsRequest(worker, link::request, ::connectionFailed, ::warn)
                settingsRequest?.start()
            } else retry(worker, 0, { settings == null }, onExhausted = ::connectionFailed) {
                val data = checkNotNull(prefs).snapshot()
                runCatching { link.update(data) }.onFailure(::warn)
                applySettings(target, data, false)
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
        if (previous == null) phase = HostPhase.WAITING
        if (safety.result.state == VectorSafetyState.CONTAMINATED) {
            pendingOldHooks.unhookAll()
            return
        }
        resets.receive(data.getLong(Settings.RESET), safety, health, SystemClock.elapsedRealtime())
        if (runtime == null) {
            resumeInitialization(target)
        } else {
            runtime?.runIfCurrent(cleanup = true) {
                val changed = runtime?.updateOptions(data) ?: 0
                if (!health.tripped && changed != 0) hooks?.settingsChanged(changed)
                applyActiveReset(target)
            }
        }
        if (target.system && previous != null && lastSource.isNotEmpty())
            reportLater(target, lastState, lastSource)
    }

    private fun applyActiveReset(target: Host) {
        if (!resets.canApply(safety, health, SystemClock.elapsedRealtime())) return
        val state = CrashGuard.resetActive(
            HostFiles(target.id, target.data).guard, lastState, resets.received,
        ) ?: return
        resets.markApplied(state.resetEpoch)
        reportLater(target, state, lastSource)
    }

    private fun resumeInitialization(target: Host) {
        if (health.paused || settings == null || runtime != null || retired) return
        safety.observe(ServerGeneration.current())
        if (phase == HostPhase.WAITING || phase.canRetry(resets, safety, health, SystemClock.elapsedRealtime()))
            initialize(target)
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
        phase = HostPhase.CONNECTING
        try {
            monitor.execute { observe(target, first = true) }
        } catch (error: Throwable) {
            host = null
            phase = HostPhase.FAILED
            pendingOldHooks.unhookAll()
            throw error
        }
        return true
    }

    private fun observe(target: Host, first: Boolean = false) {
        if (retired) return
        safety.observe(ServerGeneration.current())
        val stopped = health.tripped
        val paused = health.paused
        runCatching {
            health.observe(RuntimeHealthGuard.sample(), SystemClock.elapsedRealtime())
        }.onFailure {
            if (it is OutOfMemoryError || RuntimeHealthGuard.isExhausted(it)) health.emergencyStop()
            else warn(it)
        }
        val justStopped = !stopped && health.tripped
        val recovered = stopped && !health.tripped
        val pause = health.paused
        synchronized(this) {
            if (retired) return
            if (pause && !paused) {
                generations.invalidateAll()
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
                runCatching { bridge?.close() }.onFailure(::warn)
                bridge = null
            }
            if (first) startChannel(target)
            if (paused && !pause) {
                if (runtime == null) resumeInitialization(target)
                else runtime?.runIfCurrent { applyActiveReset(target) }
            }
            if (recovered && settings != null) {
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
            if (runtime != null || health.paused) return
            phase = HostPhase.INSTALLING
            healthy = false
            generations.next(target.id)
        }
        try {
            pendingOldHooks.unhookAfter { installHooks(target) }
        } finally {
            synchronized(this) {
                if (phase == HostPhase.INSTALLING) phase = HostPhase.FAILED
            }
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
                resets.received, previousAttempt,
                if (target.system) null else lastLowMemoryExit(), Process.myPid(),
            )
            currentAttempt = attempt
            previousAttempt = attempt.state.attemptId
            resets.markApplied(attempt.state.resetEpoch)
            if (!attempt.allowed) {
                phase = HostPhase.BLOCKED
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
                    cache.installCandidate(candidate, cached = hit != null) {
                        rt.updateOptions(preferences)
                        val instance = if (target.system) RecordingHooks(rt) else AudioHooks(rt)
                        rt.addCleanup { instance.dispose() }
                        instance.install(Access(target.loader, candidate))
                        rt.activate()
                        activated = true
                        instance
                    }
                }.onFailure {
                    rt.rollback()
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
                        if (CrashGuard.markHealthy(files.guard, lastState)) {
                            healthy = true
                            reportLater(target, lastState, source)
                        }
                    }
                }
                phase = HostPhase.ACTIVE
                return
            }
        } catch (error: Throwable) {
            warn(error)
            if (activated) {
                phase = HostPhase.ACTIVE
                return
            }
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
        phase = HostPhase.FAILED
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
                            val next = retrySeconds(attempt)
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
        retry(worker, 0, ::needed, onExhausted = {
            bridgeFailed = true
            reportLater(checkNotNull(host), lastState, lastSource)
        }) {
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
            else if (bridgeFailed) {
                bridgeFailed = false
                reportLater(checkNotNull(host), lastState, lastSource)
            }
        }
    }

    @Synchronized
    private fun reportLater(target: Host, state: CrashGuard.State, source: String) {
        lastState = state
        lastSource = source
        val generation = generations.next(target.id)
        fun current() = generations.current(target.id, generation) && !health.paused
        if (retired || !current()) return
        val data = GuardReport(
            target.id, Process.myPid(), BuildConfig.VERSION_CODE, blocked,
            if (healthy) 0 else state.strikes, source, state.resetEpoch,
            target.system && hooks is RecordingHooks &&
                (bridgeFailed || (hooks as? RecordingHooks)?.audioAccess == null),
        )
        retry(reports, 0, ::current) {
            if (target.system) checkNotNull(channel).report(data) else publish(data)
        }
    }

    private fun publish(data: GuardReport) {
        if (host?.system != false || retired || health.paused) return
        val context = checkNotNull(currentContext())
        checkNotNull(context.contentResolver.acquireUnstableContentProviderClient(
            GuardStatusProvider.uri()
        )).use { client ->
            if (!retired) checkNotNull(client.call(GuardStatusProvider.REPORT, null, data.toBundle()))
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // 停止中は要求の付加情報にも触れず、既存のフックをそのまま残す。
        if (health.paused || safety.result.state == VectorSafetyState.CONTAMINATED) return false
        if (!safety.onHotReloading(ServerGeneration.current(), health, SystemClock.elapsedRealtime(),
                param.extras?.getString(VectorSafetyGate.KEY))) return false
        synchronized(this) {
            val current = host ?: return false
            if ((retired && !cleanupFailed) || busy || !permitsWork()) return false
            val savedState = arrayListOf(
                current.system,
                current.loader,
                current.apk,
                current.data,
                ArrayList(current.splits),
                previousAttempt.orEmpty(),
            )
            val rt = runtime
            if (!retired && rt != null) {
                val saved = rt.retireIfIdle({ hooks?.idleForHotReload() != false }) {
                    param.setSavedInstanceState(savedState)
                }
                if (!saved) return false
            } else {
                param.setSavedInstanceState(savedState)
            }
            retired = true
            cleanupFailed = false
            monitor.shutdown()
            pendingOldHooks.unhookAll()
        }
        reports.shutdownNow()
        // 解除に失敗した場合は承認せず、次の要求で未解除の資源だけを再試行する。
        val closed = runCatching { closeAndShutdown(worker, ::closeResources) }
            .onFailure(::warn).isSuccess
        runCatching { hooks?.dispose() }.onFailure(::warn)
        hooks = null
        clearAccessCaches()
        synchronized(this) { cleanupFailed = !closed }
        return closed
    }

    private fun closeResources() {
        settingsRequest?.finish()
        settingsRequest = null
        runCatching { channel?.close() }.onSuccess { channel = null }.onFailure(::warn)
        runCatching { prefs?.unregisterOnSharedPreferenceChangeListener(listener) }
            .onSuccess { prefs = null }.onFailure(::warn)
        runCatching { bridge?.close() }.onSuccess { bridge = null }.onFailure(::warn)
        check(channel == null && prefs == null && bridge == null) { "ホストの解除が完了していません" }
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
