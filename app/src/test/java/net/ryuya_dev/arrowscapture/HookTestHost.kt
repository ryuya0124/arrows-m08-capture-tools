package net.ryuya_dev.arrowscapture

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Proxy

internal inline fun <reified T : Any> testProxy(
    crossinline call: (String, Array<out Any?>) -> Any?,
): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
    call(method.name, args.orEmpty())
} as T

/** 登録されたフックをそのまま呼び出し、元の処理への通過と解除順を観測する。 */
internal class HookTestHost {
    val deoptimized = mutableListOf<Executable>()
    val releases = mutableListOf<String>()
    private val callbacks = mutableListOf<XposedInterface.Hooker>()

    val api = testProxy<XposedInterface> { method, args ->
        when (method) {
            "hook" -> builder(args.single() as Executable)
            "deoptimize" -> deoptimized.add(args.single() as Executable)
            else -> error("想定外の呼び出しです: $method")
        }
    }

    private fun builder(target: Executable) = testProxy<XposedInterface.HookBuilder> { method, args ->
        check(method == "intercept")
        callbacks += args.single() as XposedInterface.Hooker
        testProxy<XposedInterface.HookHandle> { action, _ ->
            check(action == "unhook")
            releases += "unhook:${target.name}"
            null
        }
    }

    fun invoke(index: Int = 0): Any? = callbacks[index].intercept(
        testProxy<XposedInterface.Chain> { method, _ ->
            check(method == "proceed")
            "original"
        }
    )
}
