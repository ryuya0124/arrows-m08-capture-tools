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

/** 送信も待ち時間に含める。応答は呼び出し元のメッセージ処理を必要としない。 */
internal class AudioTargetRequest(private val worker: Executor, private val timeoutMs: Long = 900) {
    fun request(send: ((Int?) -> Unit) -> Unit): Int {
        val reply = CompletableFuture<Int?>()
        val uid = try {
            worker.execute {
                if (!reply.isDone) {
                    try {
                        send { reply.complete(it) }
                    } catch (error: Throwable) {
                        reply.completeExceptionally(error)
                    }
                }
            }
            reply.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw IOException("録音対象を確認できませんでした", error)
        } finally {
            reply.cancel(false)
        }
        return uid?.takeIf { it >= 0 } ?: throw IOException("録画対象のアプリを確認できませんでした")
    }
}
