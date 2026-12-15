package net.ryuya_dev.arrowscapture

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
}
