package net.ryuya_dev.arrowscapture.ui

import java.lang.ref.WeakReference
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.parse
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.GuardReport

internal enum class DiagnosticAction { AUTOMATIC, REFRESH, RELOAD, RESET }

internal object SettingsUiPolicy {
    fun buttonEnabled(
        action: DiagnosticAction,
        pending: DiagnosticAction?,
        actionsAllowed: Boolean,
        settingsAvailable: Boolean,
    ) = pending == null && when (action) {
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

    fun retryFailed(stored: Map<String, *>, process: String, pid: Int, version: Int): Boolean {
        val host = if (process == Settings.SYSTEM_UI) "systemui" else Settings.SYSTEM
        val report = currentReport(stored, host, pid, version, null) ?: return false
        return !report.blocked && report.source == "failed"
    }

    fun matchesReport(targetPid: Int?, reportPid: Int, reportVersion: Int, version: Int) =
        targetPid != null && targetPid == reportPid && reportVersion == version
}

/** 診断ワーカーで直列に扱う。保存に失敗した接続ではローカルキャッシュを信用しない。 */
internal class ConfirmedSettings {
    private var connection = WeakReference<Any>(null)
    private var confirmed: Map<Option, Boolean>? = null
    private var failed = false

    fun read(service: Any, load: () -> Map<String, *>): Map<Option, Boolean> {
        if (connection.get() !== service) {
            connection = WeakReference(service)
            confirmed = null
            failed = false
        }
        if (failed) return checkNotNull(confirmed)
        val values = load()
        return Option.entries.associateWith { it.parse(values) }.also { confirmed = it }
    }

    fun complete(service: Any?, option: Option?, checked: Boolean, saved: Boolean): Map<Option, Boolean>? {
        if (service == null || connection.get() !== service) return null
        val previous = confirmed ?: return null
        if (!saved) failed = true
        else if (option != null) confirmed = previous + (option to checked)
        return confirmed
    }
}
