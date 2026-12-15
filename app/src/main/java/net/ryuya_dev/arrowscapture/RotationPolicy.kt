package net.ryuya_dev.arrowscapture

/** 録画開始時を基準に、直交軸は最初に回した向きにそろえる。 */
class RotationPolicy(
    private val initial: Int,
    private val fill: Boolean,
    private val ignoreHalfTurns: Boolean,
) {
    private var firstOrthogonal = 0

    fun update(rotation: Int): Int {
        val turns = resolve(initial, rotation, fill, ignoreHalfTurns, firstOrthogonal)
        if (turns % 2 == 1 && firstOrthogonal == 0) firstOrthogonal = turns
        return turns
    }

    companion object {
        fun resolve(
            initial: Int,
            rotation: Int,
            fill: Boolean,
            ignoreHalfTurns: Boolean,
            firstOrthogonal: Int,
        ): Int {
            if (!fill) return 0
            val delta = Math.floorMod(rotation - initial, 4)
            if (!ignoreHalfTurns) return delta
            if (delta % 2 == 0) return 0
            return if (firstOrthogonal == 0) delta else firstOrthogonal
        }
    }
}
