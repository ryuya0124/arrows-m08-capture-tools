package net.ryuya_dev.arrowscapture

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.hook.HostRuntime
import net.ryuya_dev.arrowscapture.hook.ListenerBinding
import net.ryuya_dev.arrowscapture.hook.OwnedMirror
import org.junit.Assert.*
import org.junit.Test

class HookLifecycleTest {
    private val host = HookTestHost()
    private val runtime = HostRuntime(host.api, RuntimeHealthGuard()) { false }
    private val target = String::class.java.getDeclaredMethod("length")

    @Test(timeout = 5000)
    fun activeCallbackRejectsRetirementWithoutWaitingOrSaving() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.hook(target) {
            entered.countDown()
            release.await()
            "active"
        }
        runtime.activate()
        val result = CompletableFuture.supplyAsync { host.invoke() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(runtime.retireIfIdle({ error("実行中にアイドル判定が呼ばれました") }) {
                fail("実行中に状態が保存されました")
            })
            assertTrue(runtime.ready)
        } finally {
            release.countDown()
        }
        assertEquals("active", result.get(2, TimeUnit.SECONDS))
        assertTrue(runtime.retireIfIdle { true })
    }

    @Test
    fun busyHostRejectsRetirementAndKeepsHookActive() {
        runtime.hook(target) { "active" }
        runtime.activate()
        assertFalse(runtime.retireIfIdle({ false }) { fail("録画中に状態が保存されました") })
        assertTrue(runtime.ready)
        assertEquals("active", host.invoke())
        assertTrue(runtime.retireIfIdle { true })
    }

    @Test
    fun retirementSavesBeforeReverseCleanupAndBypassesSubsequentCalls() {
        val events = mutableListOf<String>()
        runtime.hook(target) { "active" }
        runtime.addRetireAction { events += "first" }
        runtime.addRetireAction { events += "second" }
        runtime.activate()
        assertEquals("active", host.invoke())
        assertTrue(runtime.retireIfIdle({ true }) {
            assertTrue(runtime.ready)
            events += "save"
        })
        assertFalse(runtime.ready)
        assertEquals(listOf("save", "second", "first"), events)
        repeat(3) { assertEquals("original", host.invoke()) }
    }

    @Test
    fun failedSaveLeavesHookAndRetireActionsIntact() {
        var released = false
        runtime.hook(target) { "active" }
        runtime.addRetireAction { released = true }
        runtime.activate()
        assertThrows(IllegalStateException::class.java) {
            runtime.retireIfIdle({ true }) { error("状態の保存に失敗") }
        }
        assertTrue(runtime.ready)
        assertFalse(released)
        assertEquals("active", host.invoke())
        assertTrue(runtime.retireIfIdle { true })
        assertTrue(released)
    }

    @Test
    fun releaseOnlyGeneratedMirrorsOnAbortReplacementAndRemoval() {
        val released = mutableListOf<Any>()
        val slot = OwnedMirror<Any> { released += it }
        val source = Any()
        val systemMirror = Any()
        val first = Any()
        val aborted = Any()
        val invalid = Any()
        val replacement = Any()
        slot.prepare({ first }) { _, adopt -> adopt() }
        assertThrows(IllegalStateException::class.java) {
            slot.prepare({ invalid }) { _, _ -> error("生成後に失敗") }
        }
        slot.prepare({ aborted }) { _, _ -> }
        assertSame(first, slot.current)
        assertThrows(IllegalStateException::class.java) {
            slot.prepare({ replacement }) { _, adopt ->
                adopt()
                error("公開済み")
            }
        }
        assertSame(replacement, slot.current)
        slot.clear()
        slot.clear()
        assertEquals(listOf(invalid, aborted, first, replacement), released)
        assertFalse(released.contains(source))
        assertFalse(released.contains(systemMirror))
    }

    @Test
    fun pauseStopAndSessionReplacementReleaseOnlyDetachedOwnedMirrorsOnce() {
        val released = mutableListOf<Any>()
        val slot = OwnedMirror<Any> { released += it }
        val first = Any()
        val resumed = Any()
        val systemMirror = Any()
        slot.prepare({ first }) { _, adopt -> adopt() }
        slot.clearIfDetached(first)
        assertSame(first, slot.current)
        slot.clearIfDetached(null)
        slot.clearIfDetached(null)
        assertNull(slot.current)
        slot.prepare({ resumed }) { _, adopt -> adopt() }
        slot.clearIfDetached(systemMirror)
        slot.clear()
        assertEquals(listOf(first, resumed), released)
    }

    @Test
    fun removalDuringPreparationDoesNotLoseEitherMirror() {
        val released = mutableListOf<Any>()
        val slot = OwnedMirror<Any> { released += it }
        val first = Any()
        val pending = Any()
        slot.prepare({ first }) { _, adopt -> adopt() }
        slot.prepare({ pending }) { _, _ -> slot.clear() }
        assertNull(slot.current)
        assertEquals(listOf(first, pending), released)
    }

    private class FakeView(var listener: Any?)

    @Test
    fun listenerRestorationIsIdempotentAndPreservesLaterSystemChanges() {
        val original = Any()
        val view = FakeView(original)
        fun wrap(): ListenerBinding<FakeView, Any> {
            val wrapper = Any()
            val binding = ListenerBinding(view, view.listener, wrapper,
                { it.listener }, { target, value -> target.listener = value })
            view.listener = wrapper
            return binding
        }
        val binding = wrap()
        binding.restore()
        binding.restore()
        assertSame(original, view.listener)
        val newBinding = wrap()
        val replacement = Any()
        view.listener = replacement
        newBinding.restore()
        assertSame(replacement, view.listener)
        view.listener = null
        wrap().restore()
        assertNull(view.listener)
    }
}
