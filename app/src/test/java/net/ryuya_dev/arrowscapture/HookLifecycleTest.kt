package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.hook.CallbackGate
import net.ryuya_dev.arrowscapture.hook.ListenerBinding
import net.ryuya_dev.arrowscapture.hook.OwnedMirror
import org.junit.Assert.*
import org.junit.Test

class HookLifecycleTest {
    @Test
    fun retirementCannotOvertakeActiveOrCompletedCallback() {
        val gate = CallbackGate()
        assertTrue(gate.enter())
        assertFalse(gate.retireIfIdle { true })
        gate.leave()
        assertFalse(gate.retireIfIdle {
            assertTrue(gate.enter())
            gate.leave()
            true
        })
        assertFalse(gate.retireIfIdle { false })
        assertTrue(gate.retireIfIdle { true })
        repeat(3) { assertFalse(gate.enter()) }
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
