package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.ui.ConfirmedSettings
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
    fun everyButtonIsDisabledDuringManualAndAutomaticInspection() {
        val buttons = listOf(DiagnosticAction.REFRESH, DiagnosticAction.RELOAD, DiagnosticAction.RESET)
        for (pending in DiagnosticAction.entries) {
            for (button in buttons) {
                assertFalse(SettingsUiPolicy.buttonEnabled(button, pending, true, true))
                assertTrue(SettingsUiPolicy.buttonEnabled(button, null, true, true))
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

    @Test
    fun failedCommitRestoresConfirmedOptionsAndIgnoresPoisonedCacheUntilReconnect() {
        val snapshots = ConfirmedSettings()
        val service = Any()
        val values = mutableMapOf<String, Any>(Option.ENABLED.key to false)
        val initial = snapshots.read(service) { values }
        values[Option.ENABLED.key] = true
        assertEquals(initial, snapshots.complete(service, Option.ENABLED, true, false))
        assertFalse(snapshots.read(service) { error("未保存の値を再読込") }.getValue(Option.ENABLED))
        snapshots.complete(service, Option.ROTATION, false, true)
        val updated = snapshots.read(service) { error("別の設定の保存後も再読込しない") }
        assertFalse(updated.getValue(Option.ROTATION))
        assertFalse(updated.getValue(Option.ENABLED))
        val replacement = Any()
        assertTrue(snapshots.read(replacement) { values }.getValue(Option.ENABLED))
        assertNull(snapshots.complete(service, Option.ENABLED, false, true))
    }

    @Test
    fun retryRequiresMatchingFailedReportAndAudioFailureIsSeparate() {
        val failed = mapOf("system.pid" to 30, "system.version" to 8, "system.source" to "failed",
            "system.epoch" to 0L, "system.strikes" to 0, "system.blocked" to false)
        fun retry(fields: Map<String, *>) = SettingsUiPolicy.retryFailed(fields, "system_server", 30, 8)
        assertTrue(retry(failed))
        assertFalse(retry(failed + ("system.pid" to 31)))
        assertFalse(retry(failed + ("system.version" to 7)))
        assertFalse(retry(failed + ("system.blocked" to true)))
        val partial = failed + mapOf("system.source" to "reflection", "system.audioUnavailable" to true)
        assertFalse(retry(partial))
        assertTrue(SettingsUiPolicy.currentReport(partial, "system", 30, 8, 8L)!!.audioUnavailable)
    }
}
