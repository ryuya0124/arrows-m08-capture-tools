package net.ryuya_dev.arrowscapture.ui

import android.app.Application
import android.util.Log
import com.google.android.material.color.DynamicColors
import net.ryuya_dev.arrowscapture.Settings

/**
 * Arrows Capture Tools の Application クラス。 Material 3 Dynamic Color の適用と libxposed XposedService
 * の監視初期化を行う。
 */
class CaptureToolsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        VectorDiagnostics.submit {
            runCatching { VectorServiceHolder.initialize() }
                .onFailure { Log.w(Settings.LOG_TAG, "Vector サービスの初期化に失敗しました", it) }
        }
    }
}
