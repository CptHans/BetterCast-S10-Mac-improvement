package com.bettercast.receiver.input

import org.junit.Assert.assertEquals
import org.junit.Test

class StylusMathTest {
    private val eps = 1e-9

    @Test
    fun altitudeFromTiltSubtractsFromRightAngle() {
        assertEquals(Math.PI / 2.0, StylusMath.altitudeFromTilt(0.0), 0.0)
        assertEquals(Math.PI / 4.0, StylusMath.altitudeFromTilt(Math.PI / 4.0), eps)
        assertEquals(0.0, StylusMath.altitudeFromTilt(Math.PI / 2.0), eps)
        assertEquals(Math.PI / 2.0 + 0.3, StylusMath.altitudeFromTilt(-0.3), eps)
    }

    @Test
    fun azimuthFromOrientationConvertsAndNormalizes() {
        // Due east (0) and the boundaries that must stay inside (-PI, PI].
        assertEquals(-Math.PI / 2.0, StylusMath.azimuthFromOrientation(0.0), 0.0)
        assertEquals(0.0, StylusMath.azimuthFromOrientation(Math.PI / 2.0), 0.0)
        assertEquals(Math.PI, StylusMath.azimuthFromOrientation(-Math.PI / 2.0), 0.0)
        assertEquals(Math.PI, StylusMath.azimuthFromOrientation(3.0 * Math.PI / 2.0), 0.0)
    }

    @Test
    fun azimuthFromOrientationWrapsLargeAngles() {
        assertEquals(Math.PI / 2.0, StylusMath.azimuthFromOrientation(Math.PI), eps)
        assertEquals(-Math.PI / 2.0, StylusMath.azimuthFromOrientation(2.0 * Math.PI), 0.0)
        assertEquals(0.0, StylusMath.azimuthFromOrientation(5.0 * Math.PI / 2.0), 0.0)
        assertEquals(Math.PI, StylusMath.azimuthFromOrientation(-5.0 * Math.PI / 2.0), 0.0)
    }

    @Test
    fun azimuthFromOrientationNormalizesNegativeZero() {
        // -3PI/2 leaves a raw -0.0 after the modulo; the conversion must return +0.0.
        val result = StylusMath.azimuthFromOrientation(-3.0 * Math.PI / 2.0)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(result))
    }

    @Test
    fun altitudeFromTiltFallsBackToPerpendicularForNonFiniteInput() {
        assertEquals(Math.PI / 2.0, StylusMath.altitudeFromTilt(Double.NaN), 0.0)
        assertEquals(Math.PI / 2.0, StylusMath.altitudeFromTilt(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(Math.PI / 2.0, StylusMath.altitudeFromTilt(Double.NEGATIVE_INFINITY), 0.0)
    }

    @Test
    fun azimuthFromOrientationFallsBackToZeroForNonFiniteInput() {
        assertEquals(0.0, StylusMath.azimuthFromOrientation(Double.NaN), 0.0)
        assertEquals(0.0, StylusMath.azimuthFromOrientation(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, StylusMath.azimuthFromOrientation(Double.NEGATIVE_INFINITY), 0.0)
    }

    @Test
    fun clampPressureBoundsAndHandlesNaN() {
        assertEquals(0.0, StylusMath.clampPressure(-0.5f), 0.0)
        assertEquals(0.0, StylusMath.clampPressure(0.0f), 0.0)
        assertEquals(0.37, StylusMath.clampPressure(0.37f), 1e-6)
        assertEquals(1.0, StylusMath.clampPressure(1.0f), 0.0)
        assertEquals(1.0, StylusMath.clampPressure(4.2f), 0.0)
        assertEquals(0.0, StylusMath.clampPressure(Float.NaN), 0.0)
    }
}
