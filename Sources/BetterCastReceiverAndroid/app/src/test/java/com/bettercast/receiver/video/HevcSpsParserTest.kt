package com.bettercast.receiver.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HevcSpsParserTest {
    @Test
    fun parsesMain10DimensionsFromSps() {
        // x265 Main10, 1280x720, repeat-headers=1. The two-byte HEVC NAL header
        // is included because that is what the receiver passes to the parser.
        val sps = hex(
            "42010102200000030090000003000003005da00280802d1365959a4932bc05a02" +
                "20000003002000000303c1"
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(1280, info!!.width)
        assertEquals(720, info.height)
        assertEquals(10, info.bitDepthLuma)
        assertEquals(10, info.bitDepthChroma)
        assertTrue(info.isMain10)
    }

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
