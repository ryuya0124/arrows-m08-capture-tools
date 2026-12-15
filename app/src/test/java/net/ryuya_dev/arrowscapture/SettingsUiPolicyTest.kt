package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.guard.GuardReport
import net.ryuya_dev.arrowscapture.ui.DiagnosticAction
import net.ryuya_dev.arrowscapture.ui.SettingsUiPolicy
import org.junit.Assert.*
import org.junit.Test

class SettingsUiPolicyTest {
    @Test
    fun halfTurnsRequireBothSwitches() {
        for (enabled in listOf(false, true)) {
            for (rotation in listOf(false, true)) {
                assertEquals(
                    enabled && rotation,
                    SettingsUiPolicy.canToggle(Option.IGNORE_HALF_TURNS, enabled, rotation),
                )
                assertEquals(enabled, SettingsUiPolicy.canToggle(Option.ROTATION, enabled, rotation))
                assertTrue(SettingsUiPolicy.canToggle(Option.ENABLED, enabled, rotation))
            }
        }
    }

    @Test
    fun reportsMustMatchTheRunningProcessAndCurrentVersion() {
        assertTrue(SettingsUiPolicy.matchesReport(42, 42, 2, 2))
        assertFalse(SettingsUiPolicy.matchesReport(null, 42, 2, 2))
        assertFalse(SettingsUiPolicy.matchesReport(43, 42, 2, 2))
        assertFalse(SettingsUiPolicy.matchesReport(42, 42, 1, 2))
        assertFalse(SettingsUiPolicy.matchesReport(42, 42, -1, 2))
    }

    @Test
    fun onlyPressedButtonChangesDuringInspection() {
        val buttons = listOf(DiagnosticAction.REFRESH, DiagnosticAction.RELOAD, DiagnosticAction.RESET)
        for (pending in buttons) {
            for (button in buttons) {
                assertEquals(button != pending,
                    SettingsUiPolicy.buttonEnabled(button, pending, true, true))
            }
        }
        assertFalse(SettingsUiPolicy.buttonEnabled(DiagnosticAction.RESET, null, true, false))
        assertFalse(SettingsUiPolicy.buttonEnabled(DiagnosticAction.RELOAD, null, false, true))
        assertTrue(SettingsUiPolicy.buttonEnabled(DiagnosticAction.REFRESH, null, false, false))
    }

    @Test
    fun completeSystemReportPreservesHostVersionAndStatusThroughRelay() {
        val fields = mapOf("pid" to 19414, "version" to 2, "source" to "cache",
            "epoch" to 123L, "strikes" to 0, "blocked" to false)
        val report = GuardReport.read(Settings.SYSTEM, fields::get)
        assertEquals(GuardReport("system", 19414, 2, false, 0, "cache", 123L), report)
        val stored = fields.mapKeys { "system.${it.key}" }
        assertEquals(report, SettingsUiPolicy.currentReport(stored, "system", 19414, 2, null))
        assertNull(SettingsUiPolicy.currentReport(stored, "system", 19414, 3, 3L))
        for (key in fields.keys) {
            assertNull(GuardReport.read(Settings.SYSTEM, (fields - key)::get))
        }
    }

    @Test
    fun missingSystemVersionRequiresMatchingLiveHostAndCompleteStatus() {
        val stored = mapOf("system.pid" to 19414, "system.source" to "cache",
            "system.strikes" to 0, "system.blocked" to false)
        fun display(pid: Int?, loaded: Long?) =
            SettingsUiPolicy.currentReport(stored, "system", pid, 1, loaded)
        assertEquals(GuardReport("system", 19414, 1, false, 0, "cache", 0L), display(19414, 1L))
        assertNull(display(19414, null))
        assertNull(display(19414, 2L))
        assertNull(display(12102, 1L))
        val ui = stored.mapKeys { it.key.replace("system.", "systemui.") } + ("systemui.version" to 1)
        assertNotNull(SettingsUiPolicy.currentReport(ui, "systemui", 19414, 1, 1L))
        assertNull(SettingsUiPolicy.currentReport(ui - "systemui.version", "systemui", 19414, 1, 1L))
        assertNull(SettingsUiPolicy.currentReport(stored - "system.blocked", "system", 19414, 1, 1L))
    }
}
