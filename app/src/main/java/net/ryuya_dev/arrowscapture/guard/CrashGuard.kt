package net.ryuya_dev.arrowscapture.guard

import java.io.File
import java.util.Properties
import java.util.UUID

/** 起動直後の連続異常終了を検知し、次回起動からフックを停止する。 */
object CrashGuard {
    const val MAX_STRIKES = 3

    data class State(
        val moduleVersion: Int = 0,
        val hostSignature: String = "",
        val strikes: Int = 0,
        val disabled: Boolean = false,
        val resetEpoch: Long = 0L,
        val attemptId: String = "",
        val status: String = "pending",
        val pid: Int = 0,
        val startedAt: Long = 0,
        val counted: Boolean = false,
    )

    data class BeginResult(val allowed: Boolean, val state: State)
    data class LowMemoryExit(val pid: Int, val timestamp: Long)

    fun evaluateBegin(
        current: State,
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
        previousAttempt: String? = null,
        lowMemoryExit: LowMemoryExit? = null,
        pid: Int = 0,
    ): BeginResult {
        val changed = current.moduleVersion != moduleVersion || current.hostSignature != hostSignature ||
            (resetEpoch > 0L && current.resetEpoch != resetEpoch)
        val base = if (changed) State(moduleVersion, hostSignature, resetEpoch = resetEpoch) else current
        val reload = base.attemptId.isNotEmpty() && previousAttempt == base.attemptId &&
            base.pid == pid && base.status != "blocked"
        val killed = !reload && base.counted && base.status == "pending" &&
            lowMemoryExit != null && base.pid > 0 && base.pid == lowMemoryExit.pid &&
            lowMemoryExit.timestamp >= base.startedAt
        val strikes = (base.strikes - if (killed) 1 else 0).coerceAtLeast(0)
        if (!reload && ((!killed && base.disabled) || strikes >= MAX_STRIKES)) {
            return BeginResult(false, base.copy(disabled = true, status = "blocked", counted = false))
        }
        val next = strikes + if (reload) 0 else 1
        return BeginResult(
            true,
            base.copy(
                strikes = next,
                disabled = next >= MAX_STRIKES,
                attemptId = UUID.randomUUID().toString(),
                status = "pending",
                pid = pid,
                startedAt = System.currentTimeMillis(),
                counted = !reload || base.counted,
            ),
        )
    }

    private fun Properties.state() = State(
        getProperty("moduleVersion")?.toIntOrNull() ?: 0,
        getProperty("hostSignature", ""),
        getProperty("strikes")?.toIntOrNull() ?: 0,
        getProperty("disabled").toBoolean(),
        getProperty("resetEpoch")?.toLongOrNull() ?: 0L,
        getProperty("attemptId", ""),
        getProperty("status", "pending"),
        getProperty("pid")?.toIntOrNull() ?: 0,
        getProperty("startedAt")?.toLongOrNull() ?: 0,
        getProperty("counted").toBoolean(),
    )

    private fun Properties.save(state: State) {
        setProperty("moduleVersion", state.moduleVersion.toString())
        setProperty("hostSignature", state.hostSignature)
        setProperty("strikes", state.strikes.toString())
        setProperty("disabled", state.disabled.toString())
        setProperty("resetEpoch", state.resetEpoch.toString())
        setProperty("attemptId", state.attemptId)
        setProperty("status", state.status)
        setProperty("pid", state.pid.toString())
        setProperty("startedAt", state.startedAt.toString())
        setProperty("counted", state.counted.toString())
    }

    fun beginAttempt(
        file: File, signature: String, version: Int, epoch: Long,
        previousAttempt: String? = null, lowMemoryExit: LowMemoryExit? = null, pid: Int = 0,
    ): BeginResult =
        HostFiles.update(file) { data ->
            evaluateBegin(data.state(), version, signature, epoch, previousAttempt, lowMemoryExit, pid)
                .also { data.save(it.state) }
        }

    fun markHealthy(file: File, attempt: State) = finish(file, attempt, true)

    /** 解決失敗は今回の仮加算だけを戻し、過去の異常終了は消さない。 */
    fun markFailed(file: File, attempt: State) = finish(file, attempt, false)

    private fun finish(file: File, attempt: State, healthy: Boolean): Boolean =
        HostFiles.update(file) { data ->
            val current = data.state()
            if (attempt.attemptId.isEmpty() || current != attempt || current.status != "pending")
                return@update false
            val strikes = if (healthy) 0 else (current.strikes - if (current.counted) 1 else 0)
            data.save(current.copy(
                strikes = strikes.coerceAtLeast(0), disabled = false, counted = false,
                status = if (healthy) "healthy" else "failed",
            ))
            true
        }
}
