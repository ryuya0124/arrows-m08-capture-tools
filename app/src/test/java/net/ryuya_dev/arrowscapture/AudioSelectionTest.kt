package net.ryuya_dev.arrowscapture

import org.junit.Assert.*
import org.junit.Test

class AudioSelectionTest {
    private var now = 0L
    private val choices = AudioSelection { now }
    private val target = AudioSelection.Target(Any(), 12)

    @Test
    fun consumesOnlyTheMatchingPairOnce() {
        choices.remember(target, true)
        assertFalse(choices.take(target.copy(taskId = 15), false))
        assertFalse(choices.take(target.copy(cookie = Any()), false))
        assertTrue(choices.take(target, false))
        assertFalse(choices.take(target, false))
    }

    @Test
    fun expiresAfterOneMinute() {
        choices.remember(target, false)
        now = 59_999
        assertFalse(choices.prune())
        now++
        assertTrue(choices.take(target, true))
        assertTrue(choices.prune())
    }

    @Test
    fun fullScreenDoesNotUseTheSingleAppDefault() {
        assertFalse(choices.take(null, true))
        choices.remember(target, true)
        choices.clear()
        assertFalse(choices.take(target, false))
    }

    @Test
    fun onlyPlaybackModesEnableTheRow() {
        assertTrue(AudioSelection.playback("MIC_AND_INTERNAL"))
        assertTrue(AudioSelection.playback("INTERNAL"))
        assertFalse(AudioSelection.playback("NONE"))
        assertFalse(AudioSelection.playback("MIC"))
        assertFalse(AudioSelection.playback(null))
    }

    @Test
    fun scopeRequiresRecordingAndAVisibleEnabledPlaybackSource() {
        for (source in listOf("INTERNAL", "MIC_AND_INTERNAL")) {
            assertTrue(AudioSelection.canSelectScope(true, true, true, source))
            assertFalse(AudioSelection.canSelectScope(false, true, true, source))
            assertFalse(AudioSelection.canSelectScope(true, false, true, source))
            assertFalse(AudioSelection.canSelectScope(true, true, false, source))
        }
        for (source in listOf("NONE", "MIC", null)) {
            assertFalse(AudioSelection.canSelectScope(true, true, true, source))
        }
    }

    @Test
    fun requiresAnOwnedAppSessionAndValidUid() {
        assertEquals(12500, AudioSelection.allowedUid(1, 10001, 10001, 12500))
        assertNull(AudioSelection.allowedUid(0, 10001, 10001, 12500))
        assertNull(AudioSelection.allowedUid(1, 10001, 10002, 12500))
        assertNull(AudioSelection.allowedUid(1, -1, -1, 12500))
        assertNull(AudioSelection.allowedUid(1, 10001, 10001, -2))
    }

    @Test
    fun oldestChoiceIsEvictedAndNextExpiryTracksRenewals() {
        val targets = List(65) { AudioSelection.Target(Any(), it) }
        targets.take(64).forEach { choices.remember(it, true) }
        now += 10
        choices.remember(targets[0], true)
        choices.remember(targets.last(), true)
        assertFalse(choices.take(targets[1], false))
        assertEquals(AudioSelection.TTL - 10, choices.delayUntilExpiry())
        now = AudioSelection.TTL
        assertEquals(10L, choices.delayUntilExpiry())
        assertTrue(choices.take(targets.first(), false))
        assertTrue(choices.take(targets.last(), false))
        assertNull(choices.delayUntilExpiry())
    }
}
