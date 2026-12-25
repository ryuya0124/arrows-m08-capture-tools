package net.ryuya_dev.arrowscapture

import dev.ryuya.xposedkit.AutoDeoptSession
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.hook.HostRuntime
import org.junit.Assert.*
import org.junit.Test

class HostRuntimeTest {
    private abstract class Recorder {
        fun start() = prepare()
        private fun prepare() = Unit
        abstract fun pause()
        external fun stop()
    }

    private val host = HookTestHost()
    private val deoptimized = host.deoptimized
    private val api = host.api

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
    fun rollbackReleasesHooksAndCleanupsInReverseOrderAfterPartialInstallation() {
        var failDeoptimization = false
        val runtime = HostRuntime(api, RuntimeHealthGuard()) {
            check(!failDeoptimization) { "登録後の最適化解除に失敗" }
            false
        }
        val owner = Recorder::class.java
        runtime.addCleanup { host.releases += "first" }
        runtime.hook(owner.getDeclaredMethod("start")) { it.proceed() }
        runtime.addCleanup { host.releases += "second" }
        failDeoptimization = true
        assertThrows(IllegalStateException::class.java) {
            runtime.hook(owner.getDeclaredMethod("prepare")) { it.proceed() }
        }
        assertTrue(host.releases.isEmpty())
        runtime.rollback()
        runtime.rollback()
        assertFalse(runtime.ready)
        assertEquals(listOf("unhook:prepare", "second", "unhook:start", "first"), host.releases)
    }

    @Test
    fun emergencyStopProtectsActiveHooksUntilRetirement() {
        val health = RuntimeHealthGuard()
        val runtime = HostRuntime(api, health) { false }
        val owner = Recorder::class.java
        runtime.hook(owner.getDeclaredMethod("start"), onStop = { "protected" }) { "active" }
        runtime.hook(owner.getDeclaredMethod("prepare")) { "active" }
        assertEquals("original", host.invoke())
        runtime.activate()
        assertEquals("active", host.invoke())
        health.emergencyStop()
        assertEquals("protected", host.invoke())
        assertEquals("original", host.invoke(1))
        var cleanups = 0
        runtime.runIfCurrent { fail("停止中に通常処理が実行されました") }
        runtime.runIfCurrent(cleanup = true) {
            assertFalse(runtime.retireIfIdle { true })
            cleanups++
        }
        assertEquals(1, cleanups)
        assertTrue(runtime.retireIfIdle { true })
        assertEquals("original", host.invoke())
        runtime.runIfCurrent(cleanup = true) { fail("退避後に後処理が実行されました") }
    }

    @Test
    fun unreadablePreferencesDisableHooksAndKeepAudioRestricted() {
        for (option in Option.entries) {
            val fallback = option != Option.ENABLED && option.initial
            assertEquals(fallback, option.parse { error("読み取り失敗") })
            assertEquals(fallback, option.parse(mapOf(option.key to "不正")))
            assertEquals(fallback, option.parse(mapOf(option.key to null)))
            assertEquals(option.initial, option.parse(emptyMap<String, Any>()))
            assertEquals(!option.initial, option.parse(mapOf(option.key to !option.initial)))
        }
    }

    @Test
    fun aDeferredClassIsRetriedButACompletedClassIsNotEnumeratedAgain() {
        var checks = 0
        val runtime = HostRuntime(api, RuntimeHealthGuard()) { ++checks > 1 }
        val owner = Recorder::class.java
        runtime.deoptimizeClassIfSafe(owner)
        assertTrue(deoptimized.isEmpty())
        runtime.hook(owner.getDeclaredMethod("start")) { it.proceed() }
        runtime.hook(owner.getDeclaredMethod("prepare")) { it.proceed() }
        assertEquals(2, checks)
        assertEquals(3, deoptimized.size)
    }
}
