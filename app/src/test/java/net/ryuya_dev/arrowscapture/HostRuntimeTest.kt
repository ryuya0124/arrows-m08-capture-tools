package net.ryuya_dev.arrowscapture

import dev.ryuya.xposedkit.AutoDeoptSession
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.hook.HostRuntime
import net.ryuya_dev.arrowscapture.hook.fallbackFor
import org.junit.Assert.*
import org.junit.Test

class HostRuntimeTest {
    private abstract class Recorder {
        fun start() = prepare()
        private fun prepare() = Unit
        abstract fun pause()
        external fun stop()
    }

    private val deoptimized = mutableListOf<Executable>()
    private val api = Proxy.newProxyInstance(
        XposedInterface::class.java.classLoader,
        arrayOf(
            XposedInterface::class.java,
            XposedInterface.HookBuilder::class.java,
            XposedInterface.HookHandle::class.java,
        ),
    ) { proxy, method, args ->
        when (method.name) {
            "hook", "intercept" -> proxy
            "deoptimize" -> deoptimized.add(args!!.single() as Executable)
            "unhook" -> null
            else -> error("想定外の呼び出しです: ${method.name}")
        }
    } as XposedInterface

    @Test
    fun systemServerHookDeoptimizesEachConcreteExecutableOnce() {
        val runtime = HostRuntime(api, RuntimeHealthGuard()) { true }
        val owner = Recorder::class.java
        val start = owner.getDeclaredMethod("start")
        val prepare = owner.getDeclaredMethod("prepare")
        val expected = setOf(owner.getDeclaredConstructor(), start, prepare)

        runtime.hook(start) { it.proceed() }
        assertEquals(expected, deoptimized.toSet())
        runtime.hook(prepare) { it.proceed() }
        runtime.deoptimizeClassIfSafe(owner)
        runtime.deoptimizeIfSafe(start)
        assertEquals(expected.size, deoptimized.size)
    }

    @Test
    fun frameworkHookDeoptimizesOnlyItsTargetWhenPermitted() {
        var permitted = false
        val runtime = HostRuntime(api, RuntimeHealthGuard()) { permitted }
        val target = String::class.java.getDeclaredMethod("length")
        runtime.hook(target) { it.proceed() }
        assertTrue(deoptimized.isEmpty())
        permitted = true
        runtime.hook(target) { it.proceed() }
        assertEquals(listOf(target), deoptimized)
    }

    @Test
    fun systemUiRecordsMethodsAndRetiresOnlyAfterIdle() {
        val session = AutoDeoptSession(api, javaClass.classLoader!!)
        val runtime = HostRuntime(api, RuntimeHealthGuard(), { true }, session)
        val owner = Recorder::class.java
        val start = owner.getDeclaredMethod("start")
        val constructor = owner.getDeclaredConstructor()
        runtime.hook(start) { it.proceed() }
        runtime.hook(constructor) { it.proceed() }
        runtime.deoptimizeIfSafe(constructor)
        assertEquals(1, session.recordedMethodCount)
        assertEquals(3, session.deoptimizedCount)
        assertEquals(3, deoptimized.size)

        runtime.activate()
        assertFalse(runtime.retireIfIdle { false })
        session.record(owner.getDeclaredMethod("prepare"))
        assertEquals(2, session.recordedMethodCount)
        assertTrue(runtime.retireIfIdle { true })
        session.record(String::class.java.getDeclaredMethod("length"))
        assertEquals(2, session.recordedMethodCount)
    }

    @Test
    fun rollbackRetiresSystemUiSessionEvenBeforeActivation() {
        val session = AutoDeoptSession(api, javaClass.classLoader!!)
        val runtime = HostRuntime(api, RuntimeHealthGuard(), { false }, session)
        runtime.hook(Recorder::class.java.getDeclaredMethod("start")) { it.proceed() }
        assertEquals(1, session.recordedMethodCount)
        assertTrue(deoptimized.isEmpty())
        runtime.rollback()
        session.record(Recorder::class.java.getDeclaredMethod("prepare"))
        assertEquals(1, session.recordedMethodCount)
    }

    @Test
    fun unreadablePreferencesDisableHooksAndKeepAudioRestricted() {
        assertFalse(fallbackFor(Option.ENABLED))
        assertTrue(fallbackFor(Option.APP_AUDIO_ONLY))
        for (option in Option.entries.filterNot { it == Option.ENABLED }) {
            assertEquals(option.initial, fallbackFor(option))
        }
    }
}
