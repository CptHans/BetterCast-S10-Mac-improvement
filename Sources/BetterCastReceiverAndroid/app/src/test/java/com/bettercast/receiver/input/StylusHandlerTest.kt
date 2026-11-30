package com.bettercast.receiver.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class StylusHandlerTest {
    private val eps = 1e-6
    private val doubleTapTimeoutMs = 300L
    private val doubleTapSlopPx = 8f

    /** Video rect occupies the whole 100 x 100 test surface. */
    private fun normalizeInRect(x: Float, y: Float): Pair<Double, Double>? =
        if (x < 0f || x > 100f || y < 0f || y > 100f) {
            null
        } else {
            Pair((x / 100f).toDouble(), (y / 100f).toDouble())
        }

    private fun clampToRect(x: Float, y: Float): Pair<Double, Double> = Pair(
        (x / 100f).toDouble().coerceIn(0.0, 1.0),
        (y / 100f).toDouble().coerceIn(0.0, 1.0)
    )

    private fun machine(): StylusStateMachine = StylusStateMachine(
        doubleTapTimeoutMs = doubleTapTimeoutMs,
        doubleTapSlopPx = doubleTapSlopPx,
        normalizeInRect = ::normalizeInRect,
        clampToRect = ::clampToRect
    )

    private fun sample(
        x: Float,
        y: Float,
        pressure: Float,
        eventTimeMs: Long,
        tiltRad: Double = 0.0,
        orientationRad: Double = 0.0
    ): StylusSample = StylusSample(
        x = x,
        y = y,
        pressure = pressure,
        tiltRad = tiltRad,
        orientationRad = orientationRad,
        eventTimeMs = eventTimeMs
    )

    private fun assertEvent(
        event: InputEvent,
        type: Int,
        x: Double,
        y: Double,
        pressure: Double?,
        inRange: Boolean,
        eraser: Boolean? = null,
        clickCount: Int? = null
    ) {
        assertEquals(type, event.type)
        assertEquals(x, event.x, eps)
        assertEquals(y, event.y, eps)
        if (pressure == null) {
            assertNull(event.pressure)
        } else {
            assertNotNull(event.pressure)
            assertEquals(pressure, event.pressure!!, 1e-6)
        }
        assertEquals(inRange, event.inRange)
        assertEquals(eraser, event.eraser)
        assertEquals(clickCount, event.clickCount)
    }

    private fun assertTilt(event: InputEvent, tiltRad: Double, orientationRad: Double) {
        assertNotNull(event.altitude)
        assertNotNull(event.azimuth)
        assertEquals(PI / 2.0 - tiltRad, event.altitude!!, eps)
        assertEquals(orientationRad - PI / 2.0, event.azimuth!!, eps)
    }

    @Test
    fun hoverDownMoveUpExitProducesContractSequence() {
        val machine = machine()
        val events = mutableListOf<InputEvent>()

        // 1. Hover enter.
        events += machine.processStylus(
            StylusAction.HOVER_ENTER,
            PointerTool.STYLUS,
            buttonStatePrimary = false,
            samples = listOf(sample(10f, 10f, 0f, 1_000L, tiltRad = 0.2, orientationRad = 0.4))
        )

        // 2. Tip down.
        events += machine.processStylus(
            StylusAction.DOWN,
            PointerTool.STYLUS,
            buttonStatePrimary = false,
            samples = listOf(sample(11f, 12f, 0.42f, 1_010L, tiltRad = 0.3, orientationRad = 0.5))
        )

        // 3. Contact move: three historical samples plus the current one.
        events += machine.processStylus(
            StylusAction.MOVE,
            PointerTool.STYLUS,
            buttonStatePrimary = false,
            samples = listOf(
                sample(12f, 13f, 0.5f, 1_020L, tiltRad = 0.3, orientationRad = 0.5),
                sample(13f, 14f, 0.4f, 1_030L, tiltRad = 0.3, orientationRad = 0.5),
                sample(14f, 15f, 0.3f, 1_040L, tiltRad = 0.3, orientationRad = 0.5),
                sample(15f, 16f, 0.2f, 1_050L, tiltRad = 0.3, orientationRad = 0.5)
            )
        )

        // 4. Tip up.
        events += machine.processStylus(
            StylusAction.UP,
            PointerTool.STYLUS,
            buttonStatePrimary = false,
            samples = listOf(sample(16f, 17f, 0.1f, 1_060L, tiltRad = 0.3, orientationRad = 0.5))
        )

        // 5. Hover exit.
        events += machine.processStylus(
            StylusAction.HOVER_EXIT,
            PointerTool.STYLUS,
            buttonStatePrimary = false,
            samples = listOf(sample(16f, 17f, 0f, 1_200L))
        )

        assertEquals(8, events.size)

        assertEvent(events[0], InputEvent.TYPE_MOUSE_MOVE, 0.10, 0.10, 0.0, inRange = true)
        assertTilt(events[0], 0.2, 0.4)

        assertEvent(events[1], InputEvent.TYPE_LEFT_MOUSE_DOWN, 0.11, 0.12, 0.42, inRange = true)
        assertTilt(events[1], 0.3, 0.5)

        val movePressures = listOf(0.5, 0.4, 0.3, 0.2)
        for (i in 0 until 4) {
            assertEvent(
                events[2 + i],
                InputEvent.TYPE_MOUSE_MOVE,
                (12 + i) / 100.0,
                (13 + i) / 100.0,
                movePressures[i],
                inRange = true
            )
            assertTilt(events[2 + i], 0.3, 0.5)
        }

        assertEvent(events[6], InputEvent.TYPE_LEFT_MOUSE_UP, 0.16, 0.17, 0.0, inRange = true)
        assertTilt(events[6], 0.3, 0.5)

        assertEvent(events[7], InputEvent.TYPE_MOUSE_MOVE, 0.16, 0.17, 0.0, inRange = false)
        assertNull(events[7].altitude)
        assertNull(events[7].azimuth)
    }

    @Test
    fun sideButtonStrokeUsesRightMouseDownAndUp() {
        val machine = machine()

        val down = machine.processStylus(
            StylusAction.DOWN,
            PointerTool.STYLUS,
            buttonStatePrimary = true,
            samples = listOf(sample(20f, 20f, 0.6f, 1_000L))
        ).single()
        assertEquals(InputEvent.TYPE_RIGHT_MOUSE_DOWN, down.type)

        val up = machine.processStylus(
            StylusAction.UP,
            PointerTool.STYLUS,
            buttonStatePrimary = true,
            samples = listOf(sample(20f, 20f, 0f, 1_100L))
        ).single()
        assertEquals(InputEvent.TYPE_RIGHT_MOUSE_UP, up.type)
    }

    @Test
    fun eraserToolSetsEraserAndStylusOmitsIt() {
        val eraserMachine = machine()
        val down = eraserMachine.processStylus(
            StylusAction.DOWN,
            PointerTool.ERASER,
            buttonStatePrimary = false,
            samples = listOf(sample(20f, 20f, 0.5f, 1_000L))
        ).single()
        assertEquals(true, down.eraser)

        val up = eraserMachine.processStylus(
            StylusAction.UP,
            PointerTool.ERASER,
            buttonStatePrimary = false,
            samples = listOf(sample(20f, 20f, 0f, 1_100L))
        ).single()
        assertEquals(true, up.eraser)

        val stylusMachine = machine()
        val stylusDown = stylusMachine.processStylus(
            StylusAction.DOWN,
            PointerTool.STYLUS,
            buttonStatePrimary = false,
            samples = listOf(sample(20f, 20f, 0.5f, 1_000L))
        ).single()
        assertNull(stylusDown.eraser)
    }

    @Test
    fun doubleTapWithinTimeoutAndSlopSetsClickCountTwo() {
        val machine = machine()

        val firstDown = machine.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0.5f, 1_000L))
        ).single()
        assertNull(firstDown.clickCount)
        val firstUp = machine.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0f, 1_050L))
        ).single()
        assertNull(firstUp.clickCount)

        val secondDown = machine.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(33f, 34f, 0.5f, 1_100L))
        ).single()
        assertEquals(2, secondDown.clickCount)
        val secondUp = machine.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(33f, 34f, 0f, 1_150L))
        ).single()
        assertEquals(2, secondUp.clickCount)

        // Once a pair is consumed, the next tap starts a fresh one.
        val thirdDown = machine.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(33f, 34f, 0.5f, 1_200L))
        ).single()
        assertNull(thirdDown.clickCount)
    }

    @Test
    fun tapsOutsideTimeoutOrSlopOmitClickCount() {
        val outsideTimeout = machine()
        outsideTimeout.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0.5f, 1_000L))
        )
        outsideTimeout.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0f, 1_050L))
        )
        val lateDown = outsideTimeout.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0.5f, 1_000L + doubleTapTimeoutMs + 1))
        ).single()
        assertNull(lateDown.clickCount)

        val outsideSlop = machine()
        outsideSlop.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0.5f, 1_000L))
        )
        outsideSlop.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(30f, 30f, 0f, 1_050L))
        )
        val farDown = outsideSlop.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(30f + doubleTapSlopPx + 1f, 30f, 0.5f, 1_100L))
        ).single()
        assertNull(farDown.clickCount)
    }

    @Test
    fun outOfRectSamplesAreDroppedButUpIsClamped() {
        val machine = machine()

        assertTrue(
            machine.processStylus(
                StylusAction.HOVER_ENTER, PointerTool.STYLUS, false,
                listOf(sample(150f, 50f, 0f, 1_000L))
            ).isEmpty()
        )
        assertTrue(
            machine.processStylus(
                StylusAction.DOWN, PointerTool.STYLUS, false,
                listOf(sample(150f, 50f, 0.5f, 1_010L))
            ).isEmpty()
        )
        // The rejected down did not start a stroke.
        assertTrue(
            machine.processStylus(
                StylusAction.MOVE, PointerTool.STYLUS, false,
                listOf(sample(30f, 30f, 0.5f, 1_020L))
            ).isEmpty()
        )

        val down = machine.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(20f, 20f, 0.5f, 1_100L))
        ).single()
        assertEvent(down, InputEvent.TYPE_LEFT_MOUSE_DOWN, 0.20, 0.20, 0.5, inRange = true)

        // Historical sample outside the rect is dropped, the inside one is emitted.
        val moves = machine.processStylus(
            StylusAction.MOVE, PointerTool.STYLUS, false,
            listOf(
                sample(150f, 50f, 0.4f, 1_110L),
                sample(25f, 25f, 0.4f, 1_120L)
            )
        )
        assertEquals(1, moves.size)
        assertEvent(moves[0], InputEvent.TYPE_MOUSE_MOVE, 0.25, 0.25, 0.4, inRange = true)

        val up = machine.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(150f, 50f, 0f, 1_200L))
        ).single()
        assertEvent(up, InputEvent.TYPE_LEFT_MOUSE_UP, 1.0, 0.5, 0.0, inRange = true)

        // Hover exit outside the rect is still reported, clamped to the edge.
        val hoverExitMachine = machine()
        hoverExitMachine.processStylus(
            StylusAction.HOVER_ENTER, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 1_000L))
        )
        val exit = hoverExitMachine.processStylus(
            StylusAction.HOVER_EXIT, PointerTool.STYLUS, false,
            listOf(sample(150f, 50f, 0f, 1_100L))
        ).single()
        assertEvent(exit, InputEvent.TYPE_MOUSE_MOVE, 1.0, 0.5, 0.0, inRange = false)
    }

    @Test
    fun palmRejectionTracksHoverContactAndGracePeriod() {
        val hovering = machine()
        assertFalse(hovering.isPalmSuppressed(0L))
        hovering.processStylus(
            StylusAction.HOVER_ENTER, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 1_000L))
        )
        assertTrue(hovering.isPalmSuppressed(1_000L))

        hovering.processStylus(
            StylusAction.HOVER_EXIT, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 1_500L))
        )
        assertTrue(hovering.isPalmSuppressed(1_500L + 299L))
        assertFalse(hovering.isPalmSuppressed(1_500L + 300L))

        // Up without a preceding hover exit starts the same grace period.
        val contact = machine()
        contact.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0.5f, 2_000L))
        )
        assertTrue(contact.isPalmSuppressed(5_000L))

        contact.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 2_000L + 100L))
        )
        assertTrue(contact.isPalmSuppressed(2_100L + 299L))
        assertFalse(contact.isPalmSuppressed(2_100L + 300L))

        // While still hovering after the tip lifts, palms stay suppressed indefinitely.
        val backToHover = machine()
        backToHover.processStylus(
            StylusAction.HOVER_ENTER, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 3_000L))
        )
        backToHover.processStylus(
            StylusAction.DOWN, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0.5f, 3_100L))
        )
        backToHover.processStylus(
            StylusAction.UP, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 3_200L))
        )
        assertTrue(backToHover.isPalmSuppressed(30_000L))

        backToHover.processStylus(
            StylusAction.HOVER_EXIT, PointerTool.STYLUS, false,
            listOf(sample(10f, 10f, 0f, 3_300L))
        )
        assertTrue(backToHover.isPalmSuppressed(3_300L + 299L))
        assertFalse(backToHover.isPalmSuppressed(3_300L + 300L))
    }
}
