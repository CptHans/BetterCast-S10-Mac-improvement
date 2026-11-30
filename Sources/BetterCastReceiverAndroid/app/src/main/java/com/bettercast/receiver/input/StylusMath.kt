package com.bettercast.receiver.input

/**
 * Conversions between Android's [android.view.MotionEvent] stylus axes and the
 * CM wire contract (see docs/cm/CONTRACT.md §3).
 */
object StylusMath {
    private const val TWO_PI = 2.0 * Math.PI

    /** Android reports tilt away from the screen normal, the contract wants the angle to the surface. */
    fun altitudeFromTilt(tiltRad: Double): Double =
        if (!tiltRad.isFinite()) Math.PI / 2.0 else (Math.PI / 2.0) - tiltRad

    /**
     * Android's AXIS_ORIENTATION is 0 when the pen top points to the screen top;
     * the contract measures from +x toward +y with y pointing down.
     * Result is normalized to (-PI, PI].
     */
    fun azimuthFromOrientation(orientationRad: Double): Double {
        if (!orientationRad.isFinite()) return 0.0
        var azimuth = (orientationRad - Math.PI / 2.0) % TWO_PI
        if (azimuth <= -Math.PI) azimuth += TWO_PI
        if (azimuth > Math.PI) azimuth -= TWO_PI
        // Normalize -0.0 to 0.0 so callers/tests see a stable sign for due east.
        if (azimuth == 0.0) azimuth = 0.0
        return azimuth
    }

    /** Clamps MotionEvent pressure to 0..1; NaN (absent axis) becomes 0. */
    fun clampPressure(pressure: Float): Double =
        if (pressure.isNaN()) 0.0 else pressure.toDouble().coerceIn(0.0, 1.0)
}
