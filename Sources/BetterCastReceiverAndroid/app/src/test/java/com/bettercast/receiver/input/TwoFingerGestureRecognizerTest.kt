package com.bettercast.receiver.input

import kotlin.math.cos
import kotlin.math.sin
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoFingerGestureRecognizerTest {

    private sealed class Event {
        data class Scroll(
            val centroidX: Float,
            val centroidY: Float,
            val deltaX: Double,
            val deltaY: Double
        ) : Event()

        data class Pinch(
            val phase: Int,
            val centroidX: Float,
            val centroidY: Float,
            val delta: Double
        ) : Event()

        data class Rotate(
            val phase: Int,
            val centroidX: Float,
            val centroidY: Float,
            val deltaDegrees: Double
        ) : Event()
    }

    private class Recorder : TwoFingerGestureRecognizer.Listener {
        val events = mutableListOf<Event>()

        override fun onScroll(
            centroidX: Float,
            centroidY: Float,
            deltaX: Double,
            deltaY: Double
        ) {
            events += Event.Scroll(centroidX, centroidY, deltaX, deltaY)
        }

        override fun onPinch(
            phase: Int,
            centroidX: Float,
            centroidY: Float,
            delta: Double
        ) {
            events += Event.Pinch(phase, centroidX, centroidY, delta)
        }

        override fun onRotate(
            phase: Int,
            centroidX: Float,
            centroidY: Float,
            deltaDegrees: Double
        ) {
            events += Event.Rotate(phase, centroidX, centroidY, deltaDegrees)
        }
    }

    private val eps = 1e-6

    @Test
    fun scrollFirstStaysScrollEvenIfFingersLaterSpread() {
        val recorder = Recorder()
        val recognizer = TwoFingerGestureRecognizer(recorder)

        recognizer.start(0f, 0f, 100f, 0f)
        recognizer.move(30f, 0f, 130f, 0f) // centroid +30 px: scroll wins
        assertEquals(TwoFingerGestureRecognizer.Mode.SCROLL, recognizer.mode)

        recognizer.move(30f, 0f, 230f, 0f) // span doubles, must stay scroll
        assertEquals(TwoFingerGestureRecognizer.Mode.SCROLL, recognizer.mode)
        recognizer.end()

        assertEquals(2, recorder.events.size)
        val first = recorder.events[0] as Event.Scroll
        val second = recorder.events[1] as Event.Scroll
        assertEquals(15.0, first.deltaX, eps) // 30 px * 0.5
        assertEquals(0.0, first.deltaY, eps)
        assertEquals(80.0, first.centroidX.toDouble(), eps)
        assertEquals(25.0, second.deltaX, eps) // centroid 80 -> 130 = 50 px * 0.5
        assertTrue(recorder.events.none { it is Event.Pinch || it is Event.Rotate })
    }

    @Test
    fun pinchEmitsBeganChangedAndEndedWithStepDeltas() {
        val recorder = Recorder()
        val recognizer = TwoFingerGestureRecognizer(recorder)

        recognizer.start(0f, 0f, 100f, 0f)
        recognizer.move(0f, 0f, 110f, 0f) // +10 %, crosses 6 %
        assertEquals(TwoFingerGestureRecognizer.Mode.PINCH, recognizer.mode)

        recognizer.move(0f, 0f, 121f, 0f) // next step: 121 / 110 - 1 = 0.1
        recognizer.move(0f, 0f, 110f, 0f) // next step: 110 / 121 - 1
        recognizer.end()

        val pinches = recorder.events.filterIsInstance<Event.Pinch>()
        assertEquals(4, pinches.size)
        assertEquals(
            listOf(
                TwoFingerGestureRecognizer.PHASE_BEGAN,
                TwoFingerGestureRecognizer.PHASE_CHANGED,
                TwoFingerGestureRecognizer.PHASE_CHANGED,
                TwoFingerGestureRecognizer.PHASE_ENDED
            ),
            pinches.map { it.phase }
        )
        assertEquals(0.0, pinches[0].delta, eps)
        assertEquals(0.1, pinches[1].delta, eps)
        assertEquals(110.0 / 121.0 - 1.0, pinches[2].delta, eps)
        assertEquals(0.0, pinches[3].delta, eps)
    }

    @Test
    fun rotationIsCounterClockwisePositiveOnScreen() {
        val recorder = Recorder()
        val recognizer = TwoFingerGestureRecognizer(recorder)

        // Two opposite fingers around (200, 200). Screen y points down, so a
        // counter-clockwise visual rotation decreases the raw atan2 angle.
        val start = 0.0
        val first = circlePoint(start)
        val second = circlePoint(start + 180.0)
        recognizer.start(first.first, first.second, second.first, second.second)

        val moved = circlePoint(start - 10.0) // 10 degrees counter-clockwise
        val opposite = circlePoint(start + 170.0)
        recognizer.move(moved.first, moved.second, opposite.first, opposite.second)
        assertEquals(TwoFingerGestureRecognizer.Mode.ROTATE, recognizer.mode)

        val more = circlePoint(start - 15.0)
        val moreOpposite = circlePoint(start + 165.0)
        recognizer.move(more.first, more.second, moreOpposite.first, moreOpposite.second)
        recognizer.end()

        val rotates = recorder.events.filterIsInstance<Event.Rotate>()
        assertEquals(
            listOf(
                TwoFingerGestureRecognizer.PHASE_BEGAN,
                TwoFingerGestureRecognizer.PHASE_CHANGED,
                TwoFingerGestureRecognizer.PHASE_ENDED
            ),
            rotates.map { it.phase }
        )
        // The second move added another 5 degrees of counter-clockwise rotation.
        assertEquals(5.0, rotates[1].deltaDegrees, 1e-4)
        assertTrue(rotates[1].deltaDegrees > 0.0)
    }

    @Test
    fun rotationWrapsAcrossPlusMinus180Degrees() {
        val recorder = Recorder()
        val recognizer = TwoFingerGestureRecognizer(recorder)

        // Start just below +180 degrees, with the vector finger0 -> finger1 at
        // +174.27 degrees (inside the wrap boundary).
        val start = 180.0 - 5.729578 // 180 - 0.1 rad, in degrees
        val first = circlePoint(start + 180.0)
        val second = circlePoint(start)
        recognizer.start(first.first, first.second, second.first, second.second)

        // Clockwise on screen by 0.2 rad crosses +180 -> -180 and locks rotation
        // (11.46 degrees accumulated).
        val crossed = circlePoint(start + 191.459156)
        val crossedOpposite = circlePoint(start + 11.459156)
        recognizer.move(crossed.first, crossed.second, crossedOpposite.first, crossedOpposite.second)
        assertEquals(TwoFingerGestureRecognizer.Mode.ROTATE, recognizer.mode)

        // Rotate back counter-clockwise across the same boundary (-0.15 rad).
        // The step must wrap to +8.59 degrees, not jump by a full turn.
        val back = circlePoint(start + 191.459156 - 8.594367)
        val backOpposite = circlePoint(start + 11.459156 - 8.594367)
        recognizer.move(back.first, back.second, backOpposite.first, backOpposite.second)
        recognizer.end()

        val changed = recorder.events.filterIsInstance<Event.Rotate>()
            .first { it.phase == TwoFingerGestureRecognizer.PHASE_CHANGED }
        assertEquals(8.594367, changed.deltaDegrees, 1e-4)
    }

    @Test
    fun cancelEmitsPhase8ForLockedGesture() {
        val recorder = Recorder()
        val recognizer = TwoFingerGestureRecognizer(recorder)

        recognizer.start(0f, 0f, 100f, 0f)
        recognizer.move(0f, 0f, 110f, 0f) // locks pinch
        recognizer.cancel() // as when a third finger lands or the pen arrives

        val pinches = recorder.events.filterIsInstance<Event.Pinch>()
        assertEquals(
            listOf(
                TwoFingerGestureRecognizer.PHASE_BEGAN,
                TwoFingerGestureRecognizer.PHASE_CANCELLED
            ),
            pinches.map { it.phase }
        )
        assertEquals(0.0, pinches.last().delta, eps)
        assertEquals(TwoFingerGestureRecognizer.Mode.NONE, recognizer.mode)
        assertTrue(!recognizer.isTracking)
    }

    @Test
    fun phaseIsSerializedOnlyForNativeGestures() {
        val legacy = InputEvent.scroll(0.5, 0.5, 3.0, -4.0)
        val legacyJson = InputEvent.wireJson.parseToJsonElement(
            InputEvent.wireJson.encodeToString(legacy)
        ).jsonObject
        assertFalse(legacyJson.containsKey("phase"))

        val magnify = InputEvent.scrollGesture(
            keyCode = 1,
            x = 0.25,
            y = 0.75,
            deltaX = 0.0,
            deltaY = 0.02,
            phase = TwoFingerGestureRecognizer.PHASE_CHANGED
        )
        val gestureJson = InputEvent.wireJson.parseToJsonElement(
            InputEvent.wireJson.encodeToString(magnify)
        ).jsonObject
        assertEquals(
            TwoFingerGestureRecognizer.PHASE_CHANGED,
            gestureJson.getValue("phase").jsonPrimitive.int
        )
        assertEquals(1, gestureJson.getValue("keyCode").jsonPrimitive.int)
    }

    private fun circlePoint(degrees: Double): Pair<Float, Float> {
        val radians = Math.toRadians(degrees)
        return Pair(
            (CENTER_X + RADIUS * cos(radians)).toFloat(),
            (CENTER_Y + RADIUS * sin(radians)).toFloat()
        )
    }

    private companion object {
        const val CENTER_X = 200.0
        const val CENTER_Y = 200.0
        const val RADIUS = 50.0
    }
}
