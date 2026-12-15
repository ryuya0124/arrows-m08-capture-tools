package net.ryuya_dev.arrowscapture.guard

import java.io.File
import java.util.Properties

/** 起動直後の連続異常終了を検知し、次回起動からフックを停止する。 */
object CrashGuard {
    /** 連続失敗による自動セーフモード発動までの許容ストライク数 */
    const val MAX_STRIKES = 3

    /** 保存されたクラッシュガード状態。 */
    data class State(
        val moduleVersion: Int = 0,
        val hostSignature: String = "",
        val strikes: Int = 0,
        val disabled: Boolean = false,
        val resetEpoch: Long = 0L,
    )

    /** [beginAttempt] の評価結果。 */
    data class BeginResult(val allowed: Boolean, val state: State)

    /** 起動試行時の状態遷移を評価する。 バージョン・ホスト署名・リセットエポックのいずれかが変化していれば状態を初期化する。 */
    fun evaluateBegin(
        current: State,
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
    ): BeginResult {
        val versionChanged =
            current.moduleVersion != moduleVersion || current.hostSignature != hostSignature
        val epochReset = resetEpoch > 0L && current.resetEpoch != resetEpoch
        val base =
            if (versionChanged || epochReset) {
                State(
                    moduleVersion = moduleVersion,
                    hostSignature = hostSignature,
                    resetEpoch = resetEpoch,
                )
            } else {
                current
            }

        if (base.disabled || base.strikes >= MAX_STRIKES) {
            return BeginResult(allowed = false, state = base.copy(disabled = true))
        }

        val nextStrikes = base.strikes + 1
        val nextState =
            base.copy(
                moduleVersion = moduleVersion,
                hostSignature = hostSignature,
                strikes = nextStrikes,
                disabled = nextStrikes >= MAX_STRIKES,
                resetEpoch = if (resetEpoch > 0L) resetEpoch else base.resetEpoch,
            )
        return BeginResult(allowed = true, state = nextState)
    }

    /** 安定稼働確認後の正常状態を生成する。 */
    fun evaluateHealthy(moduleVersion: Int, hostSignature: String, resetEpoch: Long = 0L): State =
        State(
            moduleVersion = moduleVersion,
            hostSignature = hostSignature,
            strikes = 0,
            disabled = false,
            resetEpoch = resetEpoch,
        )

    private fun Properties.save(state: State) {
        setProperty("moduleVersion", state.moduleVersion.toString())
        setProperty("hostSignature", state.hostSignature)
        setProperty("strikes", state.strikes.toString())
        setProperty("disabled", state.disabled.toString())
        setProperty("resetEpoch", state.resetEpoch.toString())
    }

    @Synchronized
    fun beginAttempt(file: File, signature: String, version: Int, epoch: Long): BeginResult =
        HostFiles.update(file) { data ->
            val current =
                State(
                    data.getProperty("moduleVersion")?.toIntOrNull() ?: 0,
                    data.getProperty("hostSignature", ""),
                    data.getProperty("strikes")?.toIntOrNull() ?: 0,
                    data.getProperty("disabled").toBoolean(),
                    data.getProperty("resetEpoch")?.toLongOrNull() ?: 0L,
                )
            evaluateBegin(current, version, signature, epoch).also { data.save(it.state) }
        }

    @Synchronized
    fun markHealthy(file: File, attempt: State) {
        HostFiles.update(file) { data ->
            if (
                data.getProperty("hostSignature") == attempt.hostSignature &&
                    data.getProperty("moduleVersion") == attempt.moduleVersion.toString() &&
                    data.getProperty("resetEpoch") == attempt.resetEpoch.toString()
            )
                data.save(
                    evaluateHealthy(
                        attempt.moduleVersion,
                        attempt.hostSignature,
                        attempt.resetEpoch,
                    )
                )
        }
    }
}
