package net.ryuya_dev.arrowscapture.ui

import android.app.Application
import com.google.android.material.color.DynamicColors

/**
 * Arrows Capture Tools の Application クラス。 Material 3 Dynamic Color の適用と libxposed XposedService
 * の監視初期化を行う。
 */
class CaptureToolsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        VectorDiagnostics.submit { VectorServiceHolder.initialize() }
    }
}
