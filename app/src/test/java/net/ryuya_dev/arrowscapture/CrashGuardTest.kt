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
        CrashGuard.markHealthy(file, first.state)
        assertEquals(2, CrashGuard.beginAttempt(file, "a", 1, 2).state.strikes)
        CrashGuard.markHealthy(file, second.state)
        assertEquals(1, CrashGuard.beginAttempt(file, "a", 1, 2).state.strikes)
        assertFalse(folder.root.listFiles()!!.any { it.extension == "tmp" })
    }
}
