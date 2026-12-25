package net.ryuya_dev.arrowscapture.hook

import android.content.Context
import android.os.Bundle
import android.util.Log
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.InlineDeoptimizer
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.parse
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard

/** 設定の読み取りは初期化スレッドだけで行う。登録をやり直す場合も世代は再利用しない。 */
class HostRuntime internal constructor(
    val api: XposedInterface,
    private val health: RuntimeHealthGuard,
    private val permitsWork: () -> Boolean,
    private val deoptSession: AutoDeoptSession? = null,
) {
    // 作業可否の判定を末尾のラムダ式で渡す呼び出しにも対応する。
    internal constructor(api: XposedInterface, health: RuntimeHealthGuard, permitsWork: () -> Boolean) :
        this(api, health, permitsWork, null)

    private object NotIdle : RuntimeException(null, null, false, false)

    private val gate = HotReloadGate(onError = ::warn).apply { track() }
    private val transaction = HookTransaction(onError = ::warn)
    private val deoptimizedClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val attemptedDeopt = ConcurrentHashMap.newKeySet<Executable>()
    @Volatile private var options = 0
    @Volatile var ready = false
        private set

    init {
        deoptSession?.let { session -> gate.addRetireAction { session.retire() } }
    }

    internal fun addCleanup(handle: CancelHandle): CancelHandle = transaction.addCleanup(handle)
    internal fun addRetireAction(handle: CancelHandle): CancelHandle = gate.addRetireAction(handle)

    @Suppress("DEPRECATION")
    fun updateOptions(prefs: Bundle): Int {
        var bits = 0
        for (option in Option.entries) {
            if (option.parse { if (prefs.containsKey(option.key)) prefs.get(option.key) else option.initial })
                bits = bits or option.mask
        }
        val changed = bits xor options
        options = bits
        return changed
    }

    fun value(option: Option) = options and option.mask != 0
    fun available() = ready && !health.tripped
    fun active() = available() && value(Option.ENABLED)

    private fun recordAndDeoptimizeLayer1(target: Executable) {
        if (target is Method) deoptSession?.record(target)
        val owner = target.declaringClass
        if (isFrameworkClass(owner)) deoptimizeIfSafe(target) else deoptimizeClassIfSafe(owner)
    }

    private fun isFrameworkClass(type: Class<*>) =
        type.name.startsWith("android.") || type.name.startsWith("java.") || type.name.startsWith("javax.")

    internal fun deoptimizeClassIfSafe(owner: Class<*>) {
        if (owner in deoptimizedClasses || !permitsWork() || !deoptimizedClasses.add(owner)) return
        deoptSession?.deoptimizeClassesSync(owner) ?: InlineDeoptimizer.deoptimizeClasses(
            api, owner, attempted = attemptedDeopt, onError = { _, err -> warn(err) },
        )
    }

    internal fun deoptimizeIfSafe(target: Executable) {
        if (!permitsWork()) return
        deoptSession?.deoptimizeSync(listOf(target)) ?: InlineDeoptimizer.deoptimizeExecutables(
            api, listOf(target), attempted = attemptedDeopt, onError = { _, err -> warn(err) },
        )
    }

    internal fun scheduleCallGraph(context: Context) {
        if (permitsWork()) deoptSession?.scheduleCallGraph(context)
    }

    internal fun retireDeopt() {
        deoptSession?.retire()
    }

    fun activate() {
        transaction.commit()
        ready = true
    }

    // 末尾のラムダ式だけを渡した場合は、従来どおりアイドル判定として扱う。
    fun retireIfIdle(idle: () -> Boolean): Boolean = retireIfIdle(idle, {})

    fun retireIfIdle(idle: () -> Boolean, onRetire: () -> Unit = {}): Boolean {
        return try {
            gate.tryRetire {
                if (!idle()) throw NotIdle
                onRetire()
                ready = false
            }
        } catch (_: NotIdle) {
            false
        }
    }

    fun runIfCurrent(cleanup: Boolean = false, action: () -> Unit) {
        if (!ready || (!cleanup && health.tripped)) return
        gate.runOrBypass(bypass = {}) {
            if (ready && (cleanup || !health.tripped)) action()
        }
    }

    fun hook(
        target: Executable,
        strict: Boolean = false,
        onStop: XposedInterface.Hooker? = null,
        callback: XposedInterface.Hooker,
    ) {
        val builder = api.hook(target)
        if (strict) builder.setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
        val handle = builder.intercept { chain ->
            if (!ready || (health.tripped && onStop == null)) return@intercept chain.proceed()
            gate.invoke(chain) {
                if (!ready) chain.proceed()
                else if (health.tripped) {
                    if (onStop == null) chain.proceed() else onStop.intercept(chain)
                } else callback.intercept(chain)
            }
        }
        transaction.addHook(handle)
        recordAndDeoptimizeLayer1(target)
    }

    fun rollback() {
        ready = false
        retireDeopt()
        transaction.rollback()
    }

    fun warn(error: Throwable) {
        Log.w(Settings.LOG_TAG, "録画機能の処理に失敗しました", error)
    }
}

internal val Option.mask get() = 1 shl ordinal

interface HostHooks {
    fun install(access: Access)
    fun idleForHotReload(): Boolean
    fun settingsChanged(changed: Int = -1)
    fun suspendHooks()
    fun maintain() {}
    fun dispose()
}
