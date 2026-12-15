package net.ryuya_dev.arrowscapture.ui

import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.GuardReport

internal enum class DiagnosticAction { AUTOMATIC, REFRESH, RELOAD, RESET }

internal object SettingsUiPolicy {
    fun buttonEnabled(
        action: DiagnosticAction,
        pending: DiagnosticAction?,
        actionsAllowed: Boolean,
        settingsAvailable: Boolean,
    ) = action != pending && when (action) {
        DiagnosticAction.REFRESH -> true
        DiagnosticAction.RELOAD -> actionsAllowed
        DiagnosticAction.RESET -> actionsAllowed && settingsAvailable
        DiagnosticAction.AUTOMATIC -> false
    }

    fun canToggle(option: Option, enabled: Boolean, rotation: Boolean) =
        when (option) {
            Option.ENABLED -> true
            Option.IGNORE_HALF_TURNS -> enabled && rotation
            else -> enabled
        }

    fun currentReport(
        stored: Map<String, *>, host: String, targetPid: Int?, currentVersion: Int,
        verifiedLoadedVersion: Long?,
    ): GuardReport? {
        // 旧版の欠損だけは、稼働中の同一プロセスについて Vector が確認した版で補う。
        val legacy = host == Settings.SYSTEM && "$host.version" !in stored &&
            verifiedLoadedVersion == currentVersion.toLong()
        val report = GuardReport.read(host) { key ->
            when {
                legacy && key == "version" -> currentVersion
                key == "epoch" && "$host.epoch" !in stored -> 0L
                else -> stored["$host.$key"]
            }
        } ?: return null
        return report.takeIf { matchesReport(targetPid, it.pid, it.version, currentVersion) }
    }

    fun matchesReport(targetPid: Int?, reportPid: Int, reportVersion: Int, version: Int) =
        targetPid != null && targetPid == reportPid && reportVersion == version
}
