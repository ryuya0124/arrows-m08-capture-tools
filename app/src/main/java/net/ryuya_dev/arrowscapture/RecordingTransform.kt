package net.ryuya_dev.arrowscapture

import kotlin.jvm.JvmStatic
import kotlin.math.min

/** SurfaceControl の引数順に合わせたアフィン変換。 */
object RecordingTransform {
    @JvmStatic
    fun fit(
        width: Int,
        height: Int,
        outputWidth: Int,
        outputHeight: Int,
        quarterTurns: Int,
    ): Transform {
        require(!(width <= 0 || height <= 0 || outputWidth <= 0 || outputHeight <= 0)) {
            "録画領域が空です"
        }
        val q = Math.floorMod(quarterTurns, 4)
        val rw: Int = if (q % 2 == 0) width else height
        val rh: Int = if (q % 2 == 0) height else width
        val s = min(outputWidth.toFloat() / rw, outputHeight.toFloat() / rh)
        val x: Float = (outputWidth - rw * s) / 2
        val y: Float = (outputHeight - rh * s) / 2
        return when (q) {
            1 -> Transform(0f, s, -s, 0f, x + height * s, y)
            2 -> Transform(-s, 0f, 0f, -s, x + width * s, y + height * s)
            3 -> Transform(0f, -s, s, 0f, x, y + width * s)
            else -> Transform(s, 0f, 0f, s, x, y)
        }
    }

    data class Transform(
        val a: Float,
        val b: Float,
        val c: Float,
        val d: Float,
        val x: Float,
        val y: Float,
    ) {
        fun mapX(x: Float, y: Float): Float {
            return a * x + c * y + this.x
        }

        fun mapY(x: Float, y: Float): Float {
            return b * x + d * y + this.y
        }
    }
}
