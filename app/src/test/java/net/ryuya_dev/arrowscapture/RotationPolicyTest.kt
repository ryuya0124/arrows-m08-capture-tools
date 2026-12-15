package net.ryuya_dev.arrowscapture

import org.junit.Assert.*
import org.junit.Test

class RotationPolicyTest {
    @Test
    fun portraitStartKeepsOppositeLandscapeTurnsIdentical() {
        val p = RotationPolicy(0, true, true)
        assertEquals(0, p.update(0))
        assertEquals(1, p.update(1))
        assertEquals(1, p.update(3))
        assertEquals(0, p.update(2))
        assertEquals(0, p.update(0))
    }

    @Test
    fun firstCounterclockwiseTurnIsKeptAcrossHalfTurns() {
        val p = RotationPolicy(0, true, true)
        assertEquals(3, p.update(3))
        assertEquals(3, p.update(1))
        assertEquals(0, p.update(0))
        assertEquals(3, p.update(1))
    }

    @Test
    fun landscapeStartKeepsOppositePortraitTurnsIdentical() {
        val p = RotationPolicy(1, true, true)
        assertEquals(0, p.update(3))
        assertEquals(3, p.update(0))
        assertEquals(3, p.update(2))
        assertEquals(0, p.update(1))
    }

    @Test
    fun landscapeStartSuppressionAlsoWorksWithoutBlackBarCorrection() {
        val p = RotationPolicy(1, false, true)
        for (r in intArrayOf(1, 3, 0, 2, 3, 1)) assertEquals(0, p.update(r))
    }

    @Test
    fun disablingSuppressionPreservesAllFourDirections() {
        for (initial in 0..3) {
            val p = RotationPolicy(initial, true, false)
            for (r in 0..3) assertEquals(Math.floorMod(r - initial, 4), p.update(r))
        }
    }
}
