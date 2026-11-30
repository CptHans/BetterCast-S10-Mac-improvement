package com.bettercast.receiver.input

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputEventTest {
    private val baseKeys = setOf(
        "type", "x", "y", "keyCode", "deltaX", "deltaY", "eventId"
    )
    private val stylusKeys = setOf(
        "pressure", "altitude", "azimuth", "inRange", "eraser", "clickCount"
    )

    private fun encode(event: InputEvent): Map<String, kotlinx.serialization.json.JsonElement> =
        InputEvent.wireJson.parseToJsonElement(
            InputEvent.wireJson.encodeToString(event)
        ).jsonObject

    @Test
    fun fingerEventsOmitEveryStylusField() {
        for (event in listOf(
            InputEvent.leftMouseDown(10.0, 20.0),
            InputEvent.mouseMove(11.0, 21.0)
        )) {
            val json = encode(event)
            assertEquals(baseKeys, json.keys)
            assertTrue((json.keys intersect stylusKeys).isEmpty())
        }
    }

    @Test
    fun stylusEventCarriesAllStylusFields() {
        val event = InputEvent.stylus(
            type = InputEvent.TYPE_LEFT_MOUSE_DOWN,
            x = 12.0,
            y = 34.0,
            pressure = 0.5,
            altitude = 1.25,
            azimuth = -0.75,
            inRange = true,
            eraser = false,
            clickCount = 2
        )

        val json = encode(event)
        assertEquals(baseKeys + stylusKeys, json.keys)
        assertEquals(0.5, json.getValue("pressure").jsonPrimitive.double, 0.0)
        assertEquals(1.25, json.getValue("altitude").jsonPrimitive.double, 0.0)
        assertEquals(-0.75, json.getValue("azimuth").jsonPrimitive.double, 0.0)
        assertTrue(json.getValue("inRange").jsonPrimitive.boolean)
        assertFalse(json.getValue("eraser").jsonPrimitive.boolean)
        assertEquals(2, json.getValue("clickCount").jsonPrimitive.int)
        assertEquals(InputEvent.TYPE_LEFT_MOUSE_DOWN, json.getValue("type").jsonPrimitive.int)
    }

    @Test
    fun hoverExitSendsPressureAndInRangeOnly() {
        val event = InputEvent.stylus(
            type = InputEvent.TYPE_MOUSE_MOVE,
            x = 5.0,
            y = 6.0,
            pressure = 0.0,
            inRange = false
        )

        val json = encode(event)
        assertEquals(baseKeys + setOf("pressure", "inRange"), json.keys)
        assertEquals(0.0, json.getValue("pressure").jsonPrimitive.double, 0.0)
        assertFalse(json.getValue("inRange").jsonPrimitive.boolean)
    }

    @Test
    fun explicitDefaultsAreStillOmitted() {
        val event = InputEvent(
            type = InputEvent.TYPE_MOUSE_MOVE,
            x = 0.0,
            y = 0.0,
            keyCode = 0,
            deltaX = 0.0,
            deltaY = 0.0,
            eventId = 1L
        )

        assertEquals(baseKeys, encode(event).keys)
    }
}
