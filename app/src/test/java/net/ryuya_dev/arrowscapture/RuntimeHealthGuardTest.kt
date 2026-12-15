package net.ryuya_dev.arrowscapture

import java.io.IOException
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard.Sample
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeHealthGuardTest {
    @get:Rule val folder = TemporaryFolder()
    private val normal = Sample(1024L * 1024, 90, 100, 100, 1000, 0.4)
    private val guard = RuntimeHealthGuard()

    @Test
    fun memoryAndSwapUseStrictThresholds() {
        guard.observe(normal.copy(availableKiB = 512 * 1024L, swapFreeKiB = 0), 0)
        assertFalse(guard.tripped)
        assertEquals(10L, guard.intervalSeconds)
        guard.observe(normal.copy(availableKiB = 256 * 1024L, swapFreeKiB = 15), 10)
        assertFalse(guard.tripped)
        assertEquals(2L, guard.intervalSeconds)
        guard.observe(normal.copy(availableKiB = 300 * 1024L, swapFreeKiB = 14), 20)
        assertTrue(guard.tripped)
        val critical = RuntimeHealthGuard()
        critical.observe(Sample(256 * 1024L - 1), 0)
        assertTrue(critical.tripped)
    }

    @Test
    fun descriptorJumpRequiresHighUsageOrIndependentHardLimit() {
        guard.observe(normal.copy(descriptors = 344), 0)
        guard.observe(normal.copy(descriptors = 600), 1)
        assertFalse(guard.tripped)
        guard.observe(normal.copy(descriptors = 800), 2)
        assertFalse(guard.tripped)
        guard.observe(normal.copy(descriptors = 801), 3)
        assertTrue(guard.tripped)
        val jump = RuntimeHealthGuard()
        jump.observe(normal.copy(descriptors = 345), 0)
        jump.observe(normal.copy(descriptors = 601), 1)
        assertTrue(jump.tripped)
    }

    @Test
    fun heapRequiresThreeConsecutiveSamples() {
        repeat(2) { guard.observe(normal.copy(heapRatio = 0.93), 0) }
        guard.observe(normal.copy(heapRatio = 0.92), 1)
        repeat(2) { guard.observe(normal.copy(heapRatio = 0.93), 2) }
        assertFalse(guard.tripped)
        guard.observe(normal.copy(heapRatio = 0.93), 3)
        assertTrue(guard.tripped)
    }

    @Test
    fun unknownValuesDoNotTripOrCountTowardsRecovery() {
        val missing = RuntimeHealthGuard.sample(folder.root)
        assertNull(missing.availableKiB)
        assertNull(missing.descriptors)
        guard.observe(missing, 0)
        assertFalse(guard.tripped)
        assertTrue(RuntimeHealthGuard.isExhausted(IOException("open", IOException("EMFILE"))))
        assertFalse(RuntimeHealthGuard.isExhausted(IOException("EACCES")))
        guard.observe(missing.copy(exhausted = true), 1)
        assertTrue(guard.tripped)
        guard.observe(normal, 2)
        guard.observe(normal.copy(limit = null), 29_999)
        guard.observe(normal, 30_000)
        guard.observe(normal, 59_999)
        assertTrue(guard.tripped)
        guard.observe(normal, 60_000)
        assertFalse(guard.tripped)
        assertEquals(10L, guard.intervalSeconds)
    }

    @Test
    fun readsOnlyAvailableProcValuesAndSoftLimit() {
        folder.newFile("meminfo").writeText(
            "MemAvailable:   777 kB\nSwapFree: 10 kB\nSwapTotal:  90 kB\n"
        )
        folder.newFolder("self", "fd")
        folder.newFile("self/fd/1")
        folder.newFile("self/limits").writeText("Max open files            1024     4096     files\n")
        val sample = RuntimeHealthGuard.sample(folder.root)
        assertEquals(777L, sample.availableKiB)
        assertEquals(10L, sample.swapFreeKiB)
        assertEquals(90L, sample.swapTotalKiB)
        assertEquals(1024L, sample.limit)
        assertEquals(1, sample.descriptors)
    }
}
