package net.ryuya_dev.arrowscapture.guard

import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import java.io.File
import java.util.Properties
import java.util.UUID

/** 起動直後の連続異常終了を検知し、次回起動からフックを停止する。 */
object CrashGuard {
    const val MAX_STRIKES = CrashGuardPolicy.DEFAULT_MAX_STRIKES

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

    private fun State.withPolicy(policy: CrashGuardState) = copy(
        moduleVersion = policy.moduleVersion,
        hostSignature = policy.scopeSignature,
        strikes = policy.strikes,
        disabled = policy.disabled,
        resetEpoch = policy.resetEpoch,
    )

    fun evaluateBegin(
        current: State,
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
        previousAttempt: String? = null,
        lowMemoryExit: LowMemoryExit? = null,
        pid: Int = 0,
    ): BeginResult {
        val nowMs = System.currentTimeMillis()
        val changed = current.moduleVersion != moduleVersion || current.hostSignature != hostSignature ||
            (resetEpoch > 0L && current.resetEpoch != resetEpoch)
        val base = if (changed) {
            State().withPolicy(CrashGuardPolicy.evaluateHealthy(moduleVersion, hostSignature, resetEpoch))
        } else current
        val reload = base.attemptId.isNotEmpty() && previousAttempt == base.attemptId &&
            base.pid == pid && base.status != "blocked"
        val killed = !reload && base.counted && base.status == "pending" &&
            lowMemoryExit != null && base.pid > 0 && base.pid == lowMemoryExit.pid &&
            lowMemoryExit.timestamp >= base.startedAt
        val next = if (reload) {
            base.copy(disabled = base.strikes >= MAX_STRIKES)
        } else {
            val kitInput = CrashGuardState(
                moduleVersion = base.moduleVersion,
                scopeSignature = base.hostSignature,
                strikes = (base.strikes - if (killed) 1 else 0).coerceAtLeast(0),
                disabled = if (killed) false else base.disabled,
                resetEpoch = base.resetEpoch,
                // 起動間隔による失効を防ぎ、正常稼働を確認するまで過去の異常終了を引き継ぐ。
                lastAttemptAtMs = nowMs,
                windowStartAtMs = nowMs,
            )
            val (allowed, nextKit) = CrashGuardPolicy.evaluateBegin(
                current = kitInput,
                moduleVersion = moduleVersion,
                scopeSignature = hostSignature,
                resetEpoch = resetEpoch,
                nowMs = nowMs,
                maxStrikes = MAX_STRIKES,
            )
            if (!allowed) {
                return BeginResult(false, base.copy(disabled = true, status = "blocked", counted = false))
            }
            base.withPolicy(nextKit)
        }
        return BeginResult(
            true,
            next.copy(
                attemptId = UUID.randomUUID().toString(),
                status = "pending",
                pid = pid,
                startedAt = nowMs,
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

    /** 稼働中のリセットでは新たな試行を作らず、今回の起動確認だけを残す。 */
    internal fun resetActive(file: File, attempt: State, epoch: Long): State? =
        HostFiles.update(file) { data ->
            val current = data.state()
            if (attempt.attemptId.isEmpty() || current.attemptId != attempt.attemptId ||
                current.status !in setOf("pending", "healthy") || epoch <= current.resetEpoch)
                return@update null
            current.copy(
                resetEpoch = epoch, strikes = if (current.counted) 1 else 0, disabled = false,
            ).also { data.save(it) }
        }

    fun markHealthy(file: File, attempt: State) = finish(file, attempt, true)

    /** 解決失敗は今回の仮加算だけを戻し、過去の異常終了は消さない。 */
    fun markFailed(file: File, attempt: State) = finish(file, attempt, false)

    private fun finish(file: File, attempt: State, healthy: Boolean): Boolean =
        HostFiles.update(file) { data ->
            val current = data.state()
            if (attempt.attemptId.isEmpty() || current != attempt || current.status != "pending")
                return@update false
            val next = if (healthy) {
                current.withPolicy(CrashGuardPolicy.evaluateHealthy(
                    current.moduleVersion, current.hostSignature, current.resetEpoch,
                ))
            } else {
                val strikes = current.strikes - if (current.counted) 1 else 0
                current.copy(strikes = strikes.coerceAtLeast(0), disabled = false)
            }
            data.save(next.copy(counted = false, status = if (healthy) "healthy" else "failed"))
            true
        }
}
