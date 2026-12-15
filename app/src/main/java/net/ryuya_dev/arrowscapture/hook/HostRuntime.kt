package net.ryuya_dev.arrowscapture.hook

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.Settings

/** 同じ世代のフックをひとまとめにし、登録途中の失敗時にまとめて解除する。 */
class HostRuntime(val api: XposedInterface, val prefs: SharedPreferences) {
    private val handles = mutableListOf<XposedInterface.HookHandle>()
    @Volatile var ready = false

    fun value(option: Option) =
        runCatching { prefs.getBoolean(option.key, option.initial) }.getOrElse { fallbackFor(option) }

    fun active() = ready && value(Option.ENABLED)

    @Synchronized
    fun hook(target: Executable, strict: Boolean = false, callback: XposedInterface.Hooker) {
        val builder = api.hook(target)
        if (strict) builder.setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
        handles += builder.intercept(callback)
    }

    @Synchronized
    fun rollback() {
        ready = false
        handles.forEach { runCatching { it.unhook() } }
        handles.clear()
    }

    fun warn(error: Throwable) = Log.w(Settings.LOG_TAG, "録画機能の処理に失敗しました", error)
}

internal fun fallbackFor(option: Option) = if (option == Option.ENABLED) false else option.initial

interface HostHooks {
    fun install(access: Access)

    fun idleForHotReload(): Boolean

    fun settingsChanged()

    fun dispose() {}
}
