package net.ryuya_dev.arrowscapture

import android.view.WindowManager.LayoutParams.FLAG_SECURE

/** 純正録画に限り、保護されていないウィンドウだけを固定対象にできる。 */
object SecureCapturePolicy {
    fun ownsDisplay(owner: Any?) = owner == Settings.SYSTEM_UI

    fun canPin(flags: Int, attached: Boolean, valid: Boolean) =
        attached && valid && flags and FLAG_SECURE == 0
}
