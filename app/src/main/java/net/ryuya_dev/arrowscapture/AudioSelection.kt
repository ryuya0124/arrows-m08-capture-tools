package net.ryuya_dev.arrowscapture

/** 録画開始時に一度だけ消費する。起動用トークンとタスクの両方を照合する。 */
class AudioSelection(private val clock: () -> Long) {
    data class Target(val cookie: Any, val taskId: Int)

    private data class Choice(val only: Boolean, val expires: Long)

    private val choices = linkedMapOf<Target, Choice>()

    @Synchronized
    fun remember(target: Target, only: Boolean) {
        prune()
        choices.remove(target)
        if (choices.size >= MAX_CHOICES) choices.remove(choices.keys.first())
        choices[target] = Choice(only, clock() + TTL)
    }

    @Synchronized
    fun take(target: Target?, fallback: Boolean): Boolean {
        prune()
        if (target == null) return false
        return choices.remove(target)?.only ?: fallback
    }

    @Synchronized
    fun prune(): Boolean {
        val now = clock()
        choices.values.removeAll { it.expires <= now }
        return choices.isEmpty()
    }

    @Synchronized
    fun delayUntilExpiry(): Long? {
        prune()
        return choices.values.firstOrNull()?.let { (it.expires - clock()).coerceAtLeast(0) }
    }

    @Synchronized fun clear() = choices.clear()

    companion object {
        const val MAX_CHOICES = 64
        const val TTL = 60_000L

        fun playback(source: String?) = source == "INTERNAL" || source == "MIC_AND_INTERNAL"

        fun canSelectScope(
            audioSwitchChecked: Boolean,
            sourceVisible: Boolean,
            sourceEnabled: Boolean,
            sourceName: String?,
        ) = audioSwitchChecked && sourceVisible && sourceEnabled && playback(sourceName)

        fun allowedUid(content: Int, owner: Int, caller: Int, target: Int) =
            target.takeIf { content == 1 && caller >= 0 && caller == owner && target >= 0 }
    }
}
