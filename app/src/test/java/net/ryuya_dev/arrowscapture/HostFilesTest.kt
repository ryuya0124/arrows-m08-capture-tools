package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.guard.CrashGuard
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

    @Test
    fun unreadableExistingGuardIsNeverReplaced() {
        val file = folder.newFile("guard")
        file.writeText("strikes=3\ndisabled=true\nbad=\\uXXXX\n")
        val before = file.readBytes()
        assertThrows(IllegalArgumentException::class.java) {
            HostFiles.update(file) { fail("読み取りに失敗した状態で更新を実行しました") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            CrashGuard.beginAttempt(file, "rom", 8, 1)
        }
        assertArrayEquals(before, file.readBytes())
        assertThrows(java.io.IOException::class.java) { HostFiles.read(folder.newFolder("directory")) }
    }

    @Test
    fun unchangedDataKeepsOriginalBytesAndMissingFileStaysAbsent() {
        val file = folder.root.resolve("guard")
        assertTrue(HostFiles.update(file) { it.isEmpty() })
        assertFalse(file.exists())
        file.writeText("# original\nstrikes=2\n")
        val before = file.readBytes()
        assertEquals("2", HostFiles.update(file) { it.setProperty("strikes", "2") })
        assertArrayEquals(before, file.readBytes())
        assertFalse(CrashGuard.markHealthy(file, CrashGuard.State()))
        assertArrayEquals(before, file.readBytes())
    }
}
