package net.ryuya_dev.arrowscapture.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import net.ryuya_dev.arrowscapture.guard.GuardStatusProvider
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate

/** 強制指定は手動操作を表す。安全判定を上書きする権限は持たない。 */
internal fun permitsReload(force: Boolean, result: VectorInspection, now: Long): Boolean =
    force && result.isFresh(now)

/** 接続と切断は画面に通知するだけにし、再読込は管理画面の明示操作に限定する。 */
object VectorServiceHolder {
    fun interface Listener {
        fun onServiceStateChanged(service: XposedService?)
    }

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val currentService = AtomicReference<XposedService?>()

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    currentService.set(service)
                    notifyListeners()
                }

                override fun onServiceDied(service: XposedService) {
                    if (currentService.compareAndSet(service, null)) notifyListeners()
                }
            }
        )
    }

    fun getService(): XposedService? = currentService.get()

    fun addListener(listener: Listener) {
        listeners += listener
        listener.onServiceStateChanged(currentService.get())
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    /** 画面に表示中の結果は再利用せず、対象プロセスごとに直前の検査を要求する。 */
    internal fun inspectAndReload(context: Context, force: Boolean): VectorInspection {
        check(Looper.myLooper() != Looper.getMainLooper())
        val service = currentService.get()
        val reports = if (force) GuardStatusProvider.store(context).all else emptyMap<String, Any>()
        val targets = if (force) runCatching { service?.runningTargets }.getOrNull().orEmpty()
            .filter { it.processName in Settings.scopePackages &&
                it.state != HookedTarget.State.RELOADING &&
                (it.state == HookedTarget.State.STALE || it.state == HookedTarget.State.FAILED ||
                    it.loadedVersionCode != BuildConfig.VERSION_CODE.toLong() ||
                    SettingsUiPolicy.retryFailed(reports, it.processName, it.pid, BuildConfig.VERSION_CODE)) }
            else emptyList()
        var result = inspectAndPublish(context, service)
        for ((index, target) in targets.withIndex()) {
            if (index > 0) result = inspectAndPublish(context, service)
            if (service == null || currentService.get() !== service ||
                !permitsReload(force, result, SystemClock.elapsedRealtime())) break
            val extras = Bundle().apply { putString(VectorSafetyGate.KEY, result.encode()) }
            runCatching {
                service.hotReloadModule(target, extras) { _, response ->
                    val status = response?.status() ?: HotReloadResult.Status.FAILED
                    Log.i(Settings.LOG_TAG, "再読込 pid=${target.pid} status=$status")
                    mainHandler.postDelayed(::notifyListeners, 500L)
                }
            }.onFailure { Log.w(Settings.LOG_TAG, "再読込を要求できませんでした", it) }
        }
        return result
    }

    private fun inspectAndPublish(context: Context, service: XposedService?): VectorInspection {
        val result = VectorDiagnostics.inspect(context)
        if (service == null) return result
        val published = runCatching {
            service.getRemotePreferences(Settings.PREFS_GROUP).edit()
                .putString(VectorSafetyGate.KEY, result.encode()).commit()
        }.getOrDefault(false)
        return if (published || !result.allowsActions) result
            else VectorInspection.unknown
    }

    private fun notifyListeners() {
        mainHandler.post { listeners.forEach { it.onServiceStateChanged(currentService.get()) } }
    }
}
