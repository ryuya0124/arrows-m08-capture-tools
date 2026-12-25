package net.ryuya_dev.arrowscapture.hook

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.AudioSelection

internal data class RecordingId(val display: Int, val task: Int)

internal data class AudioTarget(val id: RecordingId, val content: Int, val owner: Int, val uid: Int) {
    fun resolve(request: RecordingId, caller: Int): Int? =
        if (id.display > 0 && id == request) AudioSelection.allowedUid(content, owner, caller, uid)
        else null
}

/** ブリッジのスレッドだけで扱い、同じタスクでもセッションが交代したら読み直す。 */
internal class AudioTargetCache {
    private var token: Any? = null
    private var cached: AudioTarget? = null

    fun current(session: Any?, read: (Any) -> AudioTarget?): AudioTarget? {
        if (token !== session) {
            token = session
            cached = null
        }
        if (session == null) return null
        return cached ?: read(session)?.also { cached = it }
    }
}

/** １回の録画開始にだけ紐付け、仮想ディスプレイの生成から応答までを同じ期限で扱う。 */
internal class AudioTargetRequest(
    private val worker: Executor,
    timeoutMs: Long = 900,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    private class Pending(val id: RecordingId?, val started: Long) {
        val reply = CompletableFuture<Int?>()
    }
    private var pending: Pending? = null

    fun prefetch(id: RecordingId, send: ((Int?) -> Unit) -> Unit) {
        if (pending?.id == id) return
        cancel()
        pending = dispatch(id, send)
    }

    fun cancel() {
        pending?.reply?.cancel(false)
        pending = null
    }

    private fun dispatch(id: RecordingId?, send: ((Int?) -> Unit) -> Unit): Pending {
        val task = Pending(id, clockNanos())
        try {
            worker.execute {
                if (!task.reply.isDone) {
                    try {
                        send { task.reply.complete(it) }
                    } catch (error: Throwable) {
                        task.reply.completeExceptionally(error)
                    }
                }
            }
        } catch (error: RuntimeException) {
            task.reply.completeExceptionally(error)
        }
        return task
    }

    fun request(id: RecordingId? = null, send: ((Int?) -> Unit) -> Unit): Int {
        val early = pending
        pending = null
        // 生成直後にまだ対象が未確定なら、録音時の実際のディスプレイで再照合する。
        val task = if (early != null && early.id == id &&
            clockNanos() - early.started < timeoutNanos &&
            (!early.reply.isDone || !early.reply.isCompletedExceptionally && early.reply.getNow(null) != null)
        ) early else {
            early?.reply?.cancel(false)
            dispatch(id, send)
        }
        val uid = try {
            val remaining = timeoutNanos - (clockNanos() - task.started)
            if (remaining <= 0) throw java.util.concurrent.TimeoutException()
            task.reply.get(remaining, TimeUnit.NANOSECONDS)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw IOException("録音対象を確認できませんでした", error)
        } finally {
            task.reply.cancel(false)
        }
        return uid?.takeIf { it >= 0 } ?: throw IOException("録画対象のアプリを確認できませんでした")
    }
}
