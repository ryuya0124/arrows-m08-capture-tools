package net.ryuya_dev.arrowscapture.hook

import java.lang.ref.WeakReference

/** 純正リスナーはラッパー自身が保持する。管理側からビューやダイアログを延命しない。 */
internal class ListenerBinding<V : Any, L : Any>(
    view: V,
    original: L?,
    wrapper: L,
    private val read: (V) -> L?,
    private val write: (V, L?) -> Unit,
) {
    private val target = WeakReference(view)
    private val previous = WeakReference(original)
    private val installed = WeakReference(wrapper)

    fun isInstalled(): Boolean {
        val view = target.get() ?: return false
        val wrapper = installed.get() ?: return false
        return read(view) === wrapper
    }

    fun restore() {
        val view = target.get() ?: return
        val wrapper = installed.get() ?: return
        if (read(view) === wrapper) write(view, previous.get())
        installed.clear()
    }
}
