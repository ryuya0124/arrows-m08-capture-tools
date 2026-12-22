package net.ryuya_dev.arrowscapture.hook

import android.content.Context
import android.os.Bundle
import android.util.Log
import dev.ryuya.xposedkit.AutoDeoptSession
import dev.ryuya.xposedkit.InlineDeoptimizer
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard

/** 下位の実行数と上位の通過回数を一度に検査し、判定中に完了した処理も見逃さない。 */
internal class CallbackGate {
    private val state = AtomicLong()

    fun enter(): Boolean {
        if (state.getAndIncrement() >= 0) return true
        state.decrementAndGet()
        return false
    }

    fun leave() {
        state.addAndGet((1L shl 24) - 1)
    }

    fun retireIfIdle(idle: () -> Boolean): Boolean {
        val before = state.get()
        if (before < 0 || before and 0xffffffL != 0L || !idle()) return false
        return state.compareAndSet(before, Long.MIN_VALUE)
    }
}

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

    private val handles = mutableListOf<XposedInterface.HookHandle>()
    private val attemptedDeopt = ConcurrentHashMap.newKeySet<Executable>()
    private val gate = CallbackGate()
    @Volatile private var options = 0
    @Volatile var ready = false
        private set

    fun updateOptions(prefs: Bundle) {
        var bits = 0
        for (option in Option.entries) {
            if (runCatching { prefs.getBoolean(option.key, option.initial) }
                    .getOrElse { fallbackFor(option) }) bits = bits or (1 shl option.ordinal)
        }
        options = bits
    }

    fun value(option: Option) = options and (1 shl option.ordinal) != 0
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
        if (!permitsWork()) return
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
        ready = true
    }

    fun retireIfIdle(idle: () -> Boolean): Boolean {
        if (!gate.retireIfIdle(idle)) return false
        ready = false
        retireDeopt()
        return true
    }

    fun runIfCurrent(cleanup: Boolean = false, action: () -> Unit) {
        if (!ready || (!cleanup && health.tripped) || !gate.enter()) return
        try {
            if (ready && (cleanup || !health.tripped)) action()
        } finally {
            gate.leave()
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
        handles += builder.intercept { chain ->
            if (!ready || (health.tripped && onStop == null) || !gate.enter())
                return@intercept chain.proceed()
            try {
                if (!ready) chain.proceed()
                else if (health.tripped) {
                    if (onStop == null) chain.proceed() else onStop.intercept(chain)
                } else callback.intercept(chain)
            } finally {
                gate.leave()
            }
        }
        recordAndDeoptimizeLayer1(target)
    }

    fun rollback() {
        ready = false
        retireDeopt()
        handles.forEach { runCatching { it.unhook() }.onFailure(::warn) }
        handles.clear()
    }

    fun warn(error: Throwable) = Log.w(Settings.LOG_TAG, "録画機能の処理に失敗しました", error)
}

internal fun fallbackFor(option: Option) = if (option == Option.ENABLED) false else option.initial

interface HostHooks {
    fun install(access: Access)
    fun idleForHotReload(): Boolean
    fun settingsChanged()
    fun suspendHooks()
    fun maintain() {}
    fun dispose()
}
