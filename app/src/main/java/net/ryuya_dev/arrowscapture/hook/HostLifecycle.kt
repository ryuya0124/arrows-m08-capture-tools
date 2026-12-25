package net.ryuya_dev.arrowscapture.hook

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate

/** 解除を待つ側はホストのロックを持たない。割り込みでも解除の途中で承認しない。 */
internal fun closeAndShutdown(worker: ScheduledThreadPoolExecutor, closeResources: () -> Unit) {
    val completion = CompletableFuture<Unit>()
    val close = Runnable {
        try {
            try {
                closeResources()
            } finally {
                // Android では投入直後の shutdown で遅延ゼロの解除処理も消える。
                worker.shutdown()
            }
            completion.complete(Unit)
        } catch (error: Throwable) {
            completion.completeExceptionally(error)
        }
    }
    try {
        worker.execute(close)
    } catch (_: RuntimeException) {
        close.run()
    }
    completion.join()
}

internal fun retrySeconds(attempt: Int) = when (attempt) {
    1 -> 2L
    2 -> 5L
    3 -> 10L
    4 -> 15L
    else -> 30L
}

/** 初期化ワーカー上でのみ操作する。送信が成功しても、応答が来るまでは期限を更新する。 */
internal class SettingsRequest(
    private val worker: ScheduledThreadPoolExecutor,
    private val request: () -> Unit,
    private val exhausted: () -> Unit,
    private val warn: (Throwable) -> Unit,
    private val limit: Int = 12,
    private val delay: (Int) -> Long = ::retrySeconds,
) {
    private var timer: ScheduledFuture<*>? = null
    private var finished = false

    fun start() = send(1)

    private fun send(attempt: Int) {
        if (finished) return
        if (attempt > limit) {
            finish()
            exhausted()
            return
        }
        timer = worker.schedule({ send(attempt + 1) }, delay(attempt), TimeUnit.SECONDS)
        runCatching(request).onFailure(warn)
    }

    fun finish() {
        finished = true
        timer?.cancel(false)
        timer = null
    }
}

/** ローカルと中継の報告を独立に失効させる。 */
internal class ReportGenerations {
    private val latest = mutableMapOf<String, Long>()

    @Synchronized
    fun next(host: String): Long = ((latest[host] ?: 0L) + 1L).also { latest[host] = it }

    @Synchronized
    fun current(host: String, generation: Long) = latest[host] == generation

    @Synchronized
    fun invalidateAll() {
        latest.replaceAll { _, generation -> generation + 1 }
    }
}

internal enum class HostPhase {
    CONNECTING, WAITING, INSTALLING, ACTIVE, BLOCKED, FAILED;

    fun canRetry(resets: ResetEpochs, safety: VectorSafetyGate, health: RuntimeHealthGuard, now: Long) =
        (this == BLOCKED || this == FAILED) && resets.canApply(safety, health, now)
}

/** 受信した番号は、保護ファイルの更新が成功するまで消費しない。 */
internal class ResetEpochs {
    var received = 0L
        private set
    var applied = 0L
        private set
    private var deferred: VectorInspection? = null

    fun receive(epoch: Long, safety: VectorSafetyGate, health: RuntimeHealthGuard, now: Long) {
        if (epoch <= received) return
        received = epoch
        deferred = safety.result.takeIf { health.paused && it.isFresh(now) }
    }

    fun canApply(safety: VectorSafetyGate, health: RuntimeHealthGuard, now: Long) =
        received > applied && (safety.permitsHostWork(health, now) ||
            safety.acceptsDeferredReset(deferred, health))

    fun markApplied(epoch: Long) {
        applied = epoch
        if (received <= applied) deferred = null
    }
}
