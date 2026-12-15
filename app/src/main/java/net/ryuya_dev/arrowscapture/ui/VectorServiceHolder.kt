package net.ryuya_dev.arrowscapture.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Settings

/**
 * Vector（libxposed service）から提供される [XposedService] をアプリ全体で保持・配信し、 モジュール更新後に STALE
 * 状態の対象プロセスを検知した場合は自動でホットリロードを発動するホルダー。
 */
object VectorServiceHolder {
    /** XposedService の接続状態変化または自動ホットリロード完了を受け取るリスナー。 */
    fun interface Listener {
        fun onServiceStateChanged(service: XposedService?)
    }

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    /** 同一プロセス・同一旧バージョンへの重複自動ホットリロードを防ぐ試行記録 */
    private val attemptedAutoReloadKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var currentService: XposedService? = null

    /** XposedServiceHelper にグローバルリスナーを登録する（複数回呼んでも 1 回のみ実行）。 */
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    currentService = service
                    triggerAutoHotReloadIfStale(service)
                    notifyListeners(service)
                }

                override fun onServiceDied(service: XposedService) {
                    if (currentService === service) {
                        currentService = null
                        attemptedAutoReloadKeys.clear()
                    }
                    notifyListeners(null)
                }
            }
        )
    }

    /** 現在接続中の [XposedService] を返す（未接続時は null）。 */
    fun getService(): XposedService? = currentService

    /** 接続状態リスナーを登録し、現在の状態を即時通知する。 */
    fun addListener(listener: Listener) {
        listeners += listener
        listener.onServiceStateChanged(currentService)
    }

    /** 接続状態リスナーを解除する。 */
    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    /**
     * 稼働中の対象プロセスが旧バージョン（STALE）であれば、自動でホットリロードを発動する。 `module.prop` の `autoHotReload=true` による Vector
     * デーモン側の自動実行に加えて、 更新直後やサービス再接続時にも取りこぼしなく無停止更新を補完する。
     */
    fun triggerAutoHotReloadIfStale(
        service: XposedService? = currentService,
        force: Boolean = false,
    ) {
        if (force) attemptedAutoReloadKeys.clear()
        val activeService = service ?: return
        val targets = runCatching { activeService.runningTargets }.getOrNull() ?: return
        for (target in targets) {
            if (target.processName !in Settings.scopePackages) continue
            val isStale =
                target.state == HookedTarget.State.STALE ||
                    (target.state != HookedTarget.State.RELOADING &&
                        target.loadedVersionCode != BuildConfig.VERSION_CODE.toLong())
            if (!isStale) continue

            val attemptKey =
                "${target.pid}:${target.loadedVersionCode}->${BuildConfig.VERSION_CODE}"
            if (!attemptedAutoReloadKeys.add(attemptKey)) continue

            runCatching {
                    activeService.hotReloadModule(target, Bundle()) { _, result ->
                        val status = result?.status() ?: HotReloadResult.Status.FAILED
                        Log.i(
                            Settings.LOG_TAG,
                            "AUTO_HOT_RELOAD pid=${target.pid} status=$status msg=${result?.message().orEmpty()}",
                        )
                        if (status == HotReloadResult.Status.SUCCEEDED) {
                            mainHandler.postDelayed({ notifyListeners(currentService) }, 500L)
                        } else {
                            attemptedAutoReloadKeys.remove(attemptKey)
                        }
                    }
                }
                .onFailure { error ->
                    attemptedAutoReloadKeys.remove(attemptKey)
                    Log.w(Settings.LOG_TAG, "AUTO_HOT_RELOAD_REQUEST_FAILED", error)
                }
        }
    }

    private fun notifyListeners(service: XposedService?) {
        mainHandler.post {
            for (listener in listeners) {
                listener.onServiceStateChanged(service)
            }
        }
    }
}
