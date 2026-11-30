package com.bettercast.receiver.input

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure two-finger gesture recognition for the CM native magnify/rotate contract
 * (docs/cm/CONTRACT.md §4).
 *
 * Feed it the two pointer positions for every touch sample. The first threshold to
 * be crossed owns the gesture until the fingers lift:
 *  - SCROLL: the centroid moved at least [scrollThresholdPx] from where it started
 *  - PINCH:  |span / initialSpan - 1| reached [pinchThreshold]
 *  - ROTATE: |accumulated angle| reached [rotateThresholdDegrees]
 *
 * No Android types are used, so the state machine is unit-testable on the JVM.
 */
class TwoFingerGestureRecognizer(
    private val listener: Listener,
    private val scrollScaleFactor: Double = 0.5,
    private val scrollThresholdPx: Double = 24.0,
    private val pinchThreshold: Double = 0.06,
    private val rotateThresholdDegrees: Double = 8.0
) {

    enum class Mode { NONE, SCROLL, PINCH, ROTATE }

    interface Listener {
        /** Two-finger scroll deltas, already scaled like the legacy scroll events. */
        fun onScroll(centroidX: Float, centroidY: Float, deltaX: Double, deltaY: Double)

        /** Magnify: [delta] is the scale step minus one (0 on began/ended). */
        fun onPinch(phase: Int, centroidX: Float, centroidY: Float, delta: Double)

        /** Rotate: [deltaDegrees] is counter-clockwise positive (0 on began/ended). */
        fun onRotate(phase: Int, centroidX: Float, centroidY: Float, deltaDegrees: Double)
    }

    companion object {
        const val PHASE_BEGAN = 1
        const val PHASE_CHANGED = 2
        const val PHASE_ENDED = 4
        const val PHASE_CANCELLED = 8

        private const val EPSILON = 1e-9
    }

    var mode: Mode = Mode.NONE
        private set

    var isTracking: Boolean = false
        private set

    private var initialCx = 0.0
    private var initialCy = 0.0
    private var initialSpan = 0.0
    private var previousSpan = 0.0
    private var previousAngle = 0.0
    private var accumulatedAngle = 0.0

    private var currentCx = 0.0
    private var currentCy = 0.0

    private var lastScrollCx = 0.0
    private var lastScrollCy = 0.0

    /** First sample with both fingers down. */
    fun start(x0: Float, y0: Float, x1: Float, y1: Float) {
        isTracking = true
        mode = Mode.NONE
        accumulatedAngle = 0.0

        initialCx = (x0.toDouble() + x1) / 2.0
        initialCy = (y0.toDouble() + y1) / 2.0
        currentCx = initialCx
        currentCy = initialCy
        lastScrollCx = initialCx
        lastScrollCy = initialCy

        initialSpan = span(x0, y0, x1, y1)
        previousSpan = initialSpan
        previousAngle = angle(x0, y0, x1, y1)
    }

    /** A move sample. Ignored until [start] and after [end]/[cancel]. */
    fun move(x0: Float, y0: Float, x1: Float, y1: Float) {
        if (!isTracking) return

        currentCx = (x0.toDouble() + x1) / 2.0
        currentCy = (y0.toDouble() + y1) / 2.0
        val currentSpan = span(x0, y0, x1, y1)
        val currentAngle = angle(x0, y0, x1, y1)
        val angleStep = wrapRadians(currentAngle - previousAngle)
        accumulatedAngle += angleStep
        previousAngle = currentAngle

        if (mode == Mode.NONE) {
            val moved = hypot(currentCx - initialCx, currentCy - initialCy)
            val pinchRatio =
                if (initialSpan > EPSILON) abs(currentSpan / initialSpan - 1.0) else 0.0
            val rotatedDegrees = abs(Math.toDegrees(accumulatedAngle))

            when {
                moved >= scrollThresholdPx -> lockScroll()
                pinchRatio >= pinchThreshold -> lockPinch()
                rotatedDegrees >= rotateThresholdDegrees -> lockRotate()
            }
        } else when (mode) {
            Mode.SCROLL -> emitScroll()
            Mode.PINCH -> {
                val delta = if (previousSpan > EPSILON) currentSpan / previousSpan - 1.0 else 0.0
                listener.onPinch(
                    PHASE_CHANGED,
                    currentCx.toFloat(),
                    currentCy.toFloat(),
                    delta
                )
            }
            Mode.ROTATE -> listener.onRotate(
                PHASE_CHANGED,
                currentCx.toFloat(),
                currentCy.toFloat(),
                Math.toDegrees(-angleStep)
            )
            Mode.NONE -> Unit
        }

        previousSpan = currentSpan
    }

    /** One finger lifted (or the gesture is over normally): emit `ended` if locked. */
    fun end() {
        if (!isTracking) return
        when (mode) {
            Mode.PINCH -> listener.onPinch(
                PHASE_ENDED,
                currentCx.toFloat(),
                currentCy.toFloat(),
                0.0
            )
            Mode.ROTATE -> listener.onRotate(
                PHASE_ENDED,
                currentCx.toFloat(),
                currentCy.toFloat(),
                0.0
            )
            Mode.SCROLL, Mode.NONE -> Unit
        }
        reset()
    }

    /** Gesture aborted (system cancel, third finger, pen): emit `cancelled` if locked. */
    fun cancel() {
        if (!isTracking) return
        when (mode) {
            Mode.PINCH -> listener.onPinch(
                PHASE_CANCELLED,
                currentCx.toFloat(),
                currentCy.toFloat(),
                0.0
            )
            Mode.ROTATE -> listener.onRotate(
                PHASE_CANCELLED,
                currentCx.toFloat(),
                currentCy.toFloat(),
                0.0
            )
            Mode.SCROLL, Mode.NONE -> Unit
        }
        reset()
    }

    private fun lockScroll() {
        mode = Mode.SCROLL
        // Do not lose the translation that crossed the threshold: emit it from the
        // gesture origin, then continue relative to the last emitted centroid.
        lastScrollCx = initialCx
        lastScrollCy = initialCy
        emitScroll()
    }

    private fun lockPinch() {
        mode = Mode.PINCH
        listener.onPinch(PHASE_BEGAN, currentCx.toFloat(), currentCy.toFloat(), 0.0)
    }

    private fun lockRotate() {
        mode = Mode.ROTATE
        listener.onRotate(PHASE_BEGAN, currentCx.toFloat(), currentCy.toFloat(), 0.0)
    }

    private fun emitScroll() {
        val dx = (currentCx - lastScrollCx) * scrollScaleFactor
        val dy = (currentCy - lastScrollCy) * scrollScaleFactor
        if (abs(dx) > 1.0 || abs(dy) > 1.0) {
            listener.onScroll(currentCx.toFloat(), currentCy.toFloat(), dx, dy)
            lastScrollCx = currentCx
            lastScrollCy = currentCy
        }
    }

    private fun reset() {
        isTracking = false
        mode = Mode.NONE
        accumulatedAngle = 0.0
    }

    private fun span(x0: Float, y0: Float, x1: Float, y1: Float): Double =
        hypot((x1 - x0).toDouble(), (y1 - y0).toDouble())

    private fun angle(x0: Float, y0: Float, x1: Float, y1: Float): Double =
        atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())

    /**
     * Screen y points down, so a visually counter-clockwise rotation decreases the
     * raw atan2 angle. Callers negate the wrapped step before reporting degrees.
     */
    private fun wrapRadians(delta: Double): Double = atan2(sin(delta), cos(delta))
}
