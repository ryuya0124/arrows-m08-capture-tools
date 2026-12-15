package net.ryuya_dev.arrowscapture.hook

import java.lang.ref.WeakReference

/** 固定先の参照を失っても、同じ録画中に別の Activity は選ばない。 */
internal open class WindowPinState {
    var pinned = false
        private set
    var activityRef: WeakReference<Any>? = null
        private set
    var waiting = false
    var stopping = false
        private set

    fun activity(lookup: () -> Any?): Any? {
        if (stopping) return null
        val activity = if (pinned) activityRef?.get() else lookup()
        waiting = activity == null
        if (activity != null && !pinned) {
            activityRef = WeakReference(activity)
            pinned = true
        }
        return activity
    }

    fun mustStop(pin: Boolean) = pinned && !pin

    fun beginStop(): Boolean {
        if (stopping) return false
        stopping = true
        return true
    }
}
