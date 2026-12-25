package net.ryuya_dev.arrowscapture

import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import net.ryuya_dev.arrowscapture.hook.AudioTarget
import net.ryuya_dev.arrowscapture.hook.AudioTargetCache
import net.ryuya_dev.arrowscapture.hook.AudioTargetRequest
import net.ryuya_dev.arrowscapture.hook.RecordingId
import org.junit.Assert.*
import org.junit.Test

class AudioTargetRequestTest {
    private val id = RecordingId(31, 74)
    private val target = AudioTarget(id, 1, 10001, 12500)

    @Test
    fun mainThreadCanWaitForAppOnlyAudioWithoutPumpingItsQueue() {
        val main = Executors.newSingleThreadExecutor { Thread(it, "main") }
        val sender = Executors.newSingleThreadExecutor()
        val bridge = Executors.newSingleThreadExecutor()
        val sendingThread = AtomicReference<Thread>()
        try {
            val result = main.submit<Int> {
                val caller = Thread.currentThread()
                val uid = AudioTargetRequest(sender).request { reply ->
                    sendingThread.set(Thread.currentThread())
                    bridge.execute { reply(target.resolve(id, 10001)) }
                }
                assertNotSame(caller, sendingThread.get())
                uid
            }
            assertEquals(12500, result.get(2, TimeUnit.SECONDS))
        } finally {
            main.shutdownNow()
            sender.shutdownNow()
            bridge.shutdownNow()
        }
    }

    @Test
    fun prefetchAndColdLookupShareOnlyTheCurrentSession() {
        val cache = AudioTargetCache()
        val first = Any()
        val second = Any()
        assertNull(cache.current(first) { null })
        assertSame(target, cache.current(first) { target })
        assertSame(target, cache.current(first) { error("解決済み") })
        assertNull(cache.current(second) { null })
        val changed = target.copy(uid = 12501)
        assertSame(changed, cache.current(second) { changed })
        assertNull(cache.current(null) { error("録画終了") })
        assertNull(cache.current(second) { null })
    }

    @Test
    fun staleSessionWrongOwnerOrMissingTargetCannotStartAudio() {
        val request = AudioTargetRequest(Executor { it.run() })
        for (uid in listOf(
            target.resolve(id.copy(display = 32), 10001),
            target.resolve(id.copy(task = 75), 10001),
            target.resolve(id, 10002),
            target.copy(content = 0).resolve(id, 10001),
            target.copy(uid = -2).resolve(id, 10001),
            -1,
        )) {
            assertThrows(IOException::class.java) { request.request { reply -> reply(uid) } }
        }
        assertThrows(IOException::class.java) { request.request { error("送信失敗") } }
    }

    @Test
    fun timeoutIncludesDispatchAndLateReplyCannotSatisfyNextRequest() {
        var late: ((Int?) -> Unit)? = null
        val request = AudioTargetRequest(Executor { it.run() }, 20)
        assertThrows(IOException::class.java) { request.request { late = it } }
        assertEquals(12500, request.request { reply ->
            checkNotNull(late)(13333)
            reply(12500)
        })
        val stalled = AudioTargetRequest(Executor { }, 20)
        assertThrows(IOException::class.java) { stalled.request { it(12500) } }
    }

    @Test
    fun prefetchStartsBeforeConstructionAndCanOnlyBeConsumedOnce() {
        val request = AudioTargetRequest(Executor { it.run() })
        var sent = 0
        request.prefetch(id) { reply ->
            sent++
            reply(12500)
        }
        assertEquals(1, sent)
        request.prefetch(id) { error("重複送信") }
        assertEquals(12500, request.request(id) { error("取得済み") })
        assertEquals(12501, request.request(id) { it(12501) })
    }

    @Test
    fun prefetchNeverCrossesTaskDisplayOrAbortedStart() {
        val request = AudioTargetRequest(Executor { it.run() })
        for (other in listOf(id.copy(task = 72), id.copy(display = 30))) {
            request.prefetch(other) { it(13001) }
            assertEquals(12500, request.request(id) { it(12500) })
        }
        request.prefetch(id) { it(13001) }
        request.cancel()
        assertThrows(IOException::class.java) { request.request(id) { it(null) } }
        request.prefetch(id) { it(null) }
        assertThrows(IOException::class.java) { request.request(id) { it(null) } }
    }

    @Test
    fun expiredOrUnresolvedPrefetchRequiresFreshVerification() {
        var now = 0L
        val request = AudioTargetRequest(Executor { it.run() }, 10) { now }
        request.prefetch(id) { it(13001) }
        now += TimeUnit.MILLISECONDS.toNanos(10)
        assertEquals(12500, request.request(id) { it(12500) })
        request.prefetch(id) { it(null) }
        assertEquals(12501, request.request(id) { it(12501) })
        request.prefetch(id) { error("先行送信失敗") }
        assertThrows(IOException::class.java) { request.request(id) { it(null) } }
    }
}
