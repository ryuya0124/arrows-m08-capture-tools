package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.guard.CrashGuard
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashGuardTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun thirdCrashBlocksTheNextAttempt() {
        val file = folder.root.resolve("guard_system")
        for (strike in 1..3) {
            val result = CrashGuard.beginAttempt(file, "rom", 1, 0)
            assertTrue(result.allowed)
            assertEquals(strike, result.state.strikes)
        }
        assertFalse(CrashGuard.beginAttempt(file, "rom", 1, 0).allowed)
        assertTrue(CrashGuard.beginAttempt(file, "rom", 1, 25).allowed)
    }

    @Test
    fun versionsAreIndependent() {
        val blocked = CrashGuard.State(1, "a", 3, true, 10)
        assertFalse(CrashGuard.evaluateBegin(blocked, 1, "a", 10).allowed)
        assertFalse(CrashGuard.evaluateBegin(blocked, 1, "a", 0).allowed)
        assertTrue(CrashGuard.evaluateBegin(blocked, 1, "b", 10).allowed)
        assertTrue(CrashGuard.evaluateBegin(blocked, 2, "a", 10).allowed)
    }

    @Test
    fun healthyAttemptResetsOnlyTheCurrentGeneration() {
        val file = folder.root.resolve("guard_systemui")
        val first = CrashGuard.beginAttempt(file, "a", 1, 1)
        val second = CrashGuard.beginAttempt(file, "a", 1, 2)
        assertFalse(CrashGuard.markHealthy(file, first.state))
        val third = CrashGuard.beginAttempt(file, "a", 1, 2)
        assertEquals(2, third.state.strikes)
        assertNotEquals(second.state.attemptId, third.state.attemptId)
        assertFalse(CrashGuard.markHealthy(file, second.state))
        assertTrue(CrashGuard.markHealthy(file, third.state))
        assertFalse(CrashGuard.markHealthy(file, third.state))
        assertEquals(1, CrashGuard.beginAttempt(file, "a", 1, 2).state.strikes)
        assertFalse(folder.root.listFiles()!!.any { it.extension == "tmp" })
    }

    @Test
    fun reloadTransfersPendingStrikeWithoutReusingAttemptId() {
        val file = folder.root.resolve("guard_system")
        var state = CrashGuard.beginAttempt(file, "rom", 1, 0, pid = 21).state
        repeat(5) {
            val reload = CrashGuard.beginAttempt(file, "rom", 1, 0, state.attemptId, pid = 21)
            assertTrue(reload.allowed)
            assertEquals(1, reload.state.strikes)
            assertFalse(CrashGuard.markHealthy(file, state))
            state = reload.state
        }
        assertTrue(CrashGuard.markHealthy(file, state))
        val healthyReload = CrashGuard.beginAttempt(file, "rom", 1, 0, state.attemptId, pid = 21)
        assertEquals(0, healthyReload.state.strikes)
        assertEquals(1, CrashGuard.beginAttempt(file, "rom", 1, 0,
            healthyReload.state.attemptId, pid = 22).state.strikes)
    }

    @Test
    fun lowMemoryExitMustMatchLastProcessAndTime() {
        val file = folder.root.resolve("guard_systemui")
        repeat(2) { CrashGuard.beginAttempt(file, "rom", 1, 0) }
        val third = CrashGuard.beginAttempt(file, "rom", 1, 0, pid = 43).state
        fun next(pid: Int, time: Long) = CrashGuard.evaluateBegin(
            third, 1, "rom", lowMemoryExit = CrashGuard.LowMemoryExit(pid, time),
        )
        assertFalse(next(42, third.startedAt).allowed)
        assertFalse(next(43, third.startedAt - 1).allowed)
        assertTrue(next(43, third.startedAt).allowed)
        assertEquals(3, next(43, third.startedAt).state.strikes)
        assertTrue(CrashGuard.evaluateBegin(third, 1, "rom",
            previousAttempt = third.attemptId, pid = 43).allowed)
    }

    @Test
    fun failedResolutionKeepsPreviousCrashesAndRejectsLateHealthyCallback() {
        val file = folder.root.resolve("guard_system")
        CrashGuard.beginAttempt(file, "rom", 1, 0)
        val state = CrashGuard.beginAttempt(file, "rom", 1, 0).state
        assertTrue(CrashGuard.markFailed(file, state))
        assertFalse(CrashGuard.markHealthy(file, state))
        val props = net.ryuya_dev.arrowscapture.guard.HostFiles.read(file)
        assertEquals("failed", props["status"])
        assertEquals("1", props["strikes"])
        assertEquals(2, CrashGuard.beginAttempt(file, "rom", 1, 0).state.strikes)
    }

    @Test
    fun resettingAnActiveAttemptKeepsItsHealthCheckAndRejectsAnOldAttempt() {
        val file = folder.root.resolve("guard")
        val old = CrashGuard.beginAttempt(file, "rom", 8, 0).state
        val current = CrashGuard.beginAttempt(file, "rom", 8, 0).state
        assertNull(CrashGuard.resetActive(file, old, 1))
        val reset = checkNotNull(CrashGuard.resetActive(file, current, 2))
        assertEquals(1, reset.strikes)
        assertEquals(2L, reset.resetEpoch)
        assertTrue(CrashGuard.markHealthy(file, reset))
        assertEquals(0, CrashGuard.resetActive(file, reset, 3)?.strikes)
        assertNull(CrashGuard.resetActive(file, reset, 2))
    }
}
