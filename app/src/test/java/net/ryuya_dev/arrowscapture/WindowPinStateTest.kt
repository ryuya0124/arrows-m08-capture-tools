package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.hook.mask
import net.ryuya_dev.arrowscapture.hook.videoOptionsChanged
import net.ryuya_dev.arrowscapture.hook.WindowPinState
import org.junit.Assert.*
import org.junit.Test

class WindowPinStateTest {
    @Test
    fun waitsForTheFirstActivityAndNeverSwitchesAfterLoss() {
        val state = WindowPinState()
        assertNull(state.activity { null })
        assertTrue(state.waiting)
        assertFalse(state.pinned)
        assertFalse(state.mustStop(pin = false))

        val first = Any()
        assertSame(first, state.activity { first })
        assertFalse(state.waiting)
        assertTrue(state.pinned)
        assertFalse(state.mustStop(pin = true))
        assertSame(first, state.activity { error("別の Activity が検索されました") })

        // GC の実行タイミングに依存せず固定先の消失を再現する。
        state.activityRef!!.clear()
        repeat(2) {
            assertNull(state.activity { error("固定先の喪失後に再検索されました") })
            assertTrue(state.pinned)
            assertTrue(state.waiting)
        }
        assertTrue(state.mustStop(pin = false))
        assertTrue(state.beginStop())
        assertTrue(state.stopping)
        assertFalse(state.beginStop())
    }

    @Test
    fun disablingPinningWhileTheActivityIsAliveStopsOnlyOnce() {
        val state = WindowPinState()
        val first = Any()
        state.activity { first }
        assertTrue(state.mustStop(pin = false))
        assertTrue(state.beginStop())
        assertNull(state.activity { Any() })
        assertFalse(state.beginStop())
    }

    @Test
    fun restrictedWaitAndStopNeverReopenTheFullTask() {
        val state = WindowPinState()
        state.restrict()
        assertNull(state.activity { null })
        assertTrue(state.mustStop(pin = false))
        assertTrue(state.beginStop())
        assertTrue(state.mustStop(pin = true))
        assertNull(state.activity { error("停止中に対象を選び直しました") })
    }

    @Test
    fun emptyFrameHidesPinnedWindowOnceAndRefreshesWhenTheFrameReturns() {
        val state = WindowPinState()
        state.activity { Any() }
        assertFalse(state.needsRefresh(true, true, false))
        assertTrue(state.needsRefresh(true, true, true))
        assertTrue(state.needsRefresh(false, true, false))
        state.waiting = true
        assertFalse(state.needsRefresh(true, true, true))
        assertFalse(state.needsRefresh(true, false, false))
        assertTrue(state.needsRefresh(true, true, false))
    }

    @Test
    fun audioChangesAloneDoNotScheduleVideoUpdates() {
        assertFalse(videoOptionsChanged(0))
        assertFalse(videoOptionsChanged(Option.APP_AUDIO_ONLY.mask))
        for (option in Option.entries.filterNot { it == Option.APP_AUDIO_ONLY }) {
            assertTrue(videoOptionsChanged(option.mask))
            assertTrue(videoOptionsChanged(Option.APP_AUDIO_ONLY.mask or option.mask))
        }
    }
}
