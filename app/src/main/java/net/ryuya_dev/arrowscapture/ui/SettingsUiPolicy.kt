package net.ryuya_dev.arrowscapture.ui

import net.ryuya_dev.arrowscapture.Option

internal object SettingsUiPolicy {
    fun canToggle(option: Option, enabled: Boolean, rotation: Boolean) =
        when (option) {
            Option.ENABLED -> true
            Option.IGNORE_HALF_TURNS -> enabled && rotation
            else -> enabled
        }

    fun matchesReport(targetPid: Int?, reportPid: Int, reportVersion: Int, version: Int) =
        targetPid != null && targetPid == reportPid && reportVersion == version
}
