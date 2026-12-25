package net.ryuya_dev.arrowscapture

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.guard.DaemonGeneration
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.guard.ServerGeneration
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate
import net.ryuya_dev.arrowscapture.guard.VectorSafetyState
import net.ryuya_dev.arrowscapture.hook.HostPhase
import net.ryuya_dev.arrowscapture.hook.ReportGenerations
import net.ryuya_dev.arrowscapture.hook.ResetEpochs
import net.ryuya_dev.arrowscapture.hook.SettingsRequest
import net.ryuya_dev.arrowscapture.hook.closeAndShutdown
import net.ryuya_dev.arrowscapture.hook.retrySeconds
import org.junit.Assert.*
import org.junit.Test

class HostLifecycleTest {
    @Test(timeout = 5000)
    fun reloadWaitsForQueuedCleanupBeforeShutdown() {
        val submitted = CountDownLatch(2)
        val worker = object : ScheduledThreadPoolExecutor(1) {
            override fun execute(command: Runnable) {
                super.execute(command)
                submitted.countDown()
            }
        }.apply { setExecuteExistingDelayedTasksAfterShutdownPolicy(false) }
        val release = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        worker.execute { release.await() }
        val approved = CompletableFuture.supplyAsync {
            closeAndShutdown(worker) {
                assertFalse(worker.isShutdown)
                closing.countDown()
                finish.await()
            }
            worker.isShutdown
        }
        try {
            assertTrue(submitted.await(2, TimeUnit.SECONDS))
            assertFalse(worker.isShutdown)
            release.countDown()
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            assertFalse(approved.isDone)
            finish.countDown()
            assertTrue(approved.get(2, TimeUnit.SECONDS))
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            finish.countDown()
            worker.shutdownNow()
        }
    }

    @Test(timeout = 5000)
    fun cleanupErrorIsReportedAfterShutdownAndCanBeRetried() {
        val worker = ScheduledThreadPoolExecutor(1)
        val failure = assertThrows(CompletionException::class.java) {
            closeAndShutdown(worker) { error("解除失敗") }
        }
        assertEquals("解除失敗", failure.cause?.message)
        assertTrue(worker.isShutdown)
        var closed = false
        closeAndShutdown(worker) { closed = true }
        assertTrue(closed)
    }

    @Test
    fun rejectedCleanupClosesSynchronouslyExactlyOnce() {
        val worker = ScheduledThreadPoolExecutor(1)
        worker.shutdown()
        val caller = Thread.currentThread()
        var calls = 0
        closeAndShutdown(worker) {
            assertSame(caller, Thread.currentThread())
            calls++
        }
        assertEquals(1, calls)
    }

    @Test(timeout = 5000)
    fun successfulDispatchWithoutReplyExhaustsTheBoundedRequests() {
        val worker = ScheduledThreadPoolExecutor(1)
        val exhausted = CountDownLatch(1)
        var sends = 0
        val delays = mutableListOf<Long>()
        val requests = SettingsRequest(worker, { sends++ }, exhausted::countDown, { throw it }) {
            delays += retrySeconds(it)
            0L
        }
        try {
            worker.execute(requests::start)
            assertTrue(exhausted.await(2, TimeUnit.SECONDS))
            assertEquals(12, sends)
            assertEquals(listOf(2L, 5L, 10L, 15L) + List(8) { 30L }, delays)
            assertTrue(worker.queue.isEmpty())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test(timeout = 5000)
    fun replyCancelsTimerAfterTransientDispatchError() {
        val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        var failures = 0
        var sends = 0
        val done = CountDownLatch(1)
        lateinit var requests: SettingsRequest
        requests = SettingsRequest(worker, {
            if (++sends == 1) error("送信失敗")
            requests.finish()
            done.countDown()
        }, { fail("応答後に期限切れ") }, { failures++ }) { if (it == 1) 0L else 30L }
        try {
            worker.execute(requests::start)
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(1, failures)
            assertEquals(2, sends)
            assertTrue(worker.queue.isEmpty())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun lateSystemRelayCannotReplaceHealthyReportOrInvalidateLocalHost() {
        val reports = ReportGenerations()
        val pending = reports.next(Settings.SYSTEM)
        val local = reports.next("systemui")
        val healthy = reports.next(Settings.SYSTEM)
        assertFalse(reports.current(Settings.SYSTEM, pending))
        assertTrue(reports.current(Settings.SYSTEM, healthy))
        assertTrue(reports.current("systemui", local))
        reports.invalidateAll()
        assertFalse(reports.current("systemui", local))
        assertFalse(reports.current(Settings.SYSTEM, healthy))
        assertTrue(reports.next(Settings.SYSTEM) > healthy)
    }

    private val server = ServerGeneration(1, 500)
    private val proof = VectorInspection(
        VectorSafetyState.HEALTHY, DaemonGeneration("boot", 11, 22), server, 1_000L,
    )
    private val safety = VectorSafetyGate().apply { observe(server, proof) }
    private val health = RuntimeHealthGuard()
    private val resets = ResetEpochs()

    @Test
    fun pressureDefersLatestEpochUntilItIsPersistedForBlockedOrFailedHost() {
        health.observe(RuntimeHealthGuard.Sample(availableKiB = 400_000), 1_000L)
        resets.markApplied(8L)
        for (epoch in listOf(9L, 11L, 10L, 0L)) resets.receive(epoch, safety, health, 1_000L)
        assertEquals(11L, resets.received)
        assertEquals(8L, resets.applied)
        assertFalse(HostPhase.BLOCKED.canRetry(resets, safety, health, 1_000L))
        health.observe(RuntimeHealthGuard.Sample(availableKiB = 2_000_000), 3_000L)
        for (phase in HostPhase.entries) {
            assertEquals(phase == HostPhase.BLOCKED || phase == HostPhase.FAILED,
                phase.canRetry(resets, safety, health, 3_000L))
        }
        resets.markApplied(11L)
        resets.receive(11L, safety, health, 4_000L)
        assertFalse(HostPhase.FAILED.canRetry(resets, safety, health, 4_000L))
    }

    @Test
    fun emergencyRecoveryRetainsOnlyTheAcceptedResetAndNeverExtendsHostProof() {
        health.emergencyStop()
        resets.receive(12, safety, health, 1_001)
        val ok = RuntimeHealthGuard.Sample(2_000_000, descriptors = 10, limit = 1000, heapRatio = .2)
        health.observe(ok, 2_000)
        assertFalse(resets.canApply(safety, health, 2_000))
        health.observe(ok, 32_000)
        assertTrue(resets.canApply(safety, health, 32_000))
        assertFalse(safety.permitsHostWork(health, 32_000))
        safety.observe(server.copy(count = 2))
        assertFalse(resets.canApply(safety, health, 32_001))
        safety.observe(server, proof.copy(state = VectorSafetyState.CONTAMINATED))
        assertFalse(resets.canApply(safety, health, 32_002))
    }
}
