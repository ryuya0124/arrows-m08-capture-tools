package net.ryuya_dev.arrowscapture.hook

import java.lang.ref.WeakReference

/** 固定先の参照を失っても、同じ録画中に別の Activity は選ばない。 */
internal open class WindowPinState {
    var restricted = false
        private set
    var pinned = false
        private set
    var activityRef: WeakReference<Any>? = null
        private set
    var waiting = false
    var stopping = false
        private set

    /** 最初のウィンドウを待つ黒画面も対象限定中として扱う。 */
    fun restrict() {
        restricted = true
    }

    fun activity(lookup: () -> Any?): Any? {
        if (stopping) return null
        val activity = if (pinned) activityRef?.get() else lookup()
        waiting = activity == null
        if (activity != null && !pinned) {
            activityRef = WeakReference(activity)
            restrict()
            pinned = true
        }
        return activity
    }

    /** 空になった時点で一度隠し、有効なフレームに戻った時点で再表示する。 */
    fun needsRefresh(sameSurface: Boolean, available: Boolean, emptyFrame: Boolean) =
        if (waiting) available && !emptyFrame else !sameSurface || !available || emptyFrame

    fun mustStop(pin: Boolean) = restricted && (!pin || stopping)

    fun beginStop(): Boolean {
        if (stopping) return false
        stopping = true
        return true
    }
}
