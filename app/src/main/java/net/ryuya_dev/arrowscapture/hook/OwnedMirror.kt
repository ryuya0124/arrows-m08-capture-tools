package net.ryuya_dev.arrowscapture.hook

/** 生成関数の戻り値だけが所有対象。公開に至らなければ例外時も必ず返却する。 */
internal class OwnedMirror<T : Any>(private val release: (T) -> Unit) {
    var current: T? = null
        private set

    fun prepare(create: () -> T, use: (T, () -> Unit) -> Unit) {
        val next = create()
        var adopted = false
        try {
            use(next) {
                check(!adopted)
                val previous = current
                current = next
                adopted = true
                if (previous != null && previous !== next) release(previous)
            }
        } finally {
            if (!adopted) release(next)
        }
    }

    /** 純正側がミラーを外した後も、固定するウィンドウの情報はセッションに残す。 */
    fun clearIfDetached(recorded: T?) {
        if (current !== recorded) clear()
    }

    fun clear() {
        val previous = current ?: return
        current = null
        release(previous)
    }
}
