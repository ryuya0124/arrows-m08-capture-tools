package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.hook.fallbackFor
import org.junit.Assert.*
import org.junit.Test

class HostRuntimeTest {
    @Test
    fun unreadablePreferencesDisableHooksAndKeepAudioRestricted() {
        assertFalse(fallbackFor(Option.ENABLED))
        assertTrue(fallbackFor(Option.APP_AUDIO_ONLY))
        for (option in Option.entries.filterNot { it == Option.ENABLED }) {
            assertEquals(option.initial, fallbackFor(option))
        }
    }
}
