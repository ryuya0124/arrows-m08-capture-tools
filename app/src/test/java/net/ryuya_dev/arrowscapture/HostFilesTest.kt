package net.ryuya_dev.arrowscapture

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.guard.HostFiles
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun concurrentWritersShareTheCanonicalLockAndCreateParents() {
        val file = folder.root.resolve("nested/state")
        val alias = folder.root.resolve("nested/./state")
        val threads = 6
        val rounds = 8
        val pool = Executors.newFixedThreadPool(threads)
        val barrier = CyclicBarrier(threads)
        try {
            val writes = List(threads) { index ->
                pool.submit {
                    barrier.await(10, TimeUnit.SECONDS)
                    repeat(rounds) {
                        HostFiles.update(if (index % 2 == 0) file else alias) { data ->
                            val count = data.getProperty("count", "0").toInt()
                            data.setProperty("count", (count + 1).toString())
                        }
                    }
                }
            }
            writes.forEach { it.get(30, TimeUnit.SECONDS) }
            assertEquals((threads * rounds).toString(), HostFiles.read(file).getProperty("count"))
            assertFalse(file.parentFile!!.listFiles()!!.any { it.extension == "tmp" })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun blankDirectoryDoesNotSelectARelativePath() {
        assertThrows(NoSuchElementException::class.java) { HostFiles("systemui", "  ") }
    }

    @Test
    fun failedUpdateReleasesBothLocksWithoutCommitting() {
        val file = folder.root.resolve("guard")
        HostFiles.update(file) { it["value"] = "original" }
        assertThrows(IllegalStateException::class.java) {
            HostFiles.update(file) {
                it["value"] = "failed"
                error("書き込み中断")
            }
        }
        assertEquals("original", HostFiles.update(file) { it.getProperty("value") })
    }
}
