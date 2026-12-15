package net.ryuya_dev.arrowscapture

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import org.junit.Assert.*
import org.junit.Test

class SecureCapturePolicyTest {
    @Test
    fun onlyTheExactSystemUiPackageMatches() {
        assertTrue(SecureCapturePolicy.ownsDisplay("com.android.systemui"))
        assertFalse(SecureCapturePolicy.ownsDisplay("com.android.systemui.other"))
        assertFalse(SecureCapturePolicy.ownsDisplay("android"))
        assertFalse(SecureCapturePolicy.ownsDisplay(null))
    }

    @Test
    fun protectedOrDetachedWindowsAreNeverMirrored() {
        assertTrue(SecureCapturePolicy.canPin(0, true, true))
        assertFalse(SecureCapturePolicy.canPin(FLAG_SECURE or 1, true, true))
        assertFalse(SecureCapturePolicy.canPin(0, false, true))
        assertFalse(SecureCapturePolicy.canPin(0, true, false))
    }
}
