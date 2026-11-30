package com.bettercast.receiver.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessoryFramingTest {

    @Test
    fun headerIsMagicTypeThenBigEndianLength() {
        val encoded = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            byteArrayOf(0x11, 0x22, 0x33)
        )

        assertEquals(6 + 3, encoded.size)
        assertEquals(AccessoryFraming.MAGIC, encoded[0].toInt() and 0xFF)
        assertEquals(AccessoryFraming.TYPE_DATA, encoded[1].toInt() and 0xFF)
        assertEquals(0x00, encoded[2].toInt() and 0xFF)
        assertEquals(0x00, encoded[3].toInt() and 0xFF)
        assertEquals(0x00, encoded[4].toInt() and 0xFF)
        assertEquals(0x03, encoded[5].toInt() and 0xFF)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), encoded.copyOfRange(6, 9))
    }

    @Test
    fun helloIsAZeroLengthFrameWithItsOwnType() {
        val encoded = AccessoryFraming.encode(AccessoryFraming.TYPE_HELLO)

        assertEquals(6, encoded.size)
        assertEquals(0xBC, encoded[0].toInt() and 0xFF)
        assertEquals(0x06, encoded[1].toInt() and 0xFF)
        for (index in 2..5) {
            assertEquals(0, encoded[index].toInt() and 0xFF)
        }

        val messages = AccessoryDecoder().feed(encoded)
        assertEquals(1, messages.size)
        assertEquals(AccessoryFraming.TYPE_HELLO, messages[0].type)
        assertEquals(0, messages[0].payload.size)
    }

    @Test
    fun headerValidityFollowsTheContract() {
        for (type in listOf(
            AccessoryFraming.TYPE_OPEN,
            AccessoryFraming.TYPE_CLOSE,
            AccessoryFraming.TYPE_HELLO
        )) {
            assertTrue("type $type with length 0", AccessoryFraming.isValidHeader(type, 0))
            assertTrue("type $type with length 1", !AccessoryFraming.isValidHeader(type, 1))
        }
        for (type in listOf(AccessoryFraming.TYPE_PING, AccessoryFraming.TYPE_PONG)) {
            assertTrue("type $type pings", AccessoryFraming.isValidHeader(type, 8))
            assertTrue("type $type short", !AccessoryFraming.isValidHeader(type, 7))
            assertTrue("type $type long", !AccessoryFraming.isValidHeader(type, 9))
        }
        assertTrue(AccessoryFraming.isValidHeader(AccessoryFraming.TYPE_DATA, 1))
        assertTrue(AccessoryFraming.isValidHeader(AccessoryFraming.TYPE_DATA, AccessoryFraming.MAX_PAYLOAD))
        assertTrue(!AccessoryFraming.isValidHeader(AccessoryFraming.TYPE_DATA, 0))
        assertTrue(!AccessoryFraming.isValidHeader(AccessoryFraming.TYPE_DATA, AccessoryFraming.MAX_PAYLOAD + 1))
        assertTrue(!AccessoryFraming.isValidHeader(0x00, 0))
        assertTrue(!AccessoryFraming.isValidHeader(0x07, 0))
    }

    @Test
    fun encodeRejectsShapesOutsideTheContract() {
        assertThrows(IllegalArgumentException::class.java) {
            AccessoryFraming.encode(AccessoryFraming.TYPE_DATA, ByteArray(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AccessoryFraming.encode(
                AccessoryFraming.TYPE_DATA,
                ByteArray(AccessoryFraming.MAX_PAYLOAD + 1)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            AccessoryFraming.encode(AccessoryFraming.TYPE_PING, ByteArray(7))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AccessoryFraming.encode(0x42)
        }
    }

    @Test
    fun messageJoinsAcrossReadBoundaries() {
        val wire = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            ByteArray(20) { it.toByte() }
        )
        val decoder = AccessoryDecoder()

        assertTrue(decoder.feed(wire, 0, 1).isEmpty())
        assertTrue(decoder.feed(wire, 1, 3).isEmpty())
        assertTrue(decoder.feed(wire, 4, 7).isEmpty())
        val messages = decoder.feed(wire, 11, wire.size - 11)

        assertEquals(1, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertArrayEquals(ByteArray(20) { it.toByte() }, messages[0].payload)
        assertEquals(0, decoder.skippedBytes)
    }

    @Test
    fun headerSplitAcrossChunksWaitsForPayload() {
        val wire = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            ByteArray(300) { (it + 1).toByte() }
        )
        val decoder = AccessoryDecoder()

        assertTrue(decoder.feed(wire, 0, 1).isEmpty()) // magic only
        assertTrue(decoder.feed(wire, 1, 2).isEmpty()) // magic + type + length high
        assertTrue(decoder.feed(wire, 3, 2).isEmpty()) // five of six header bytes
        assertTrue(decoder.feed(wire, 5, 1).isEmpty()) // header complete, payload absent

        val messages = decoder.feed(wire, 6, wire.size - 6)
        assertEquals(1, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertArrayEquals(ByteArray(300) { (it + 1).toByte() }, messages[0].payload)
        assertEquals(0, decoder.skippedBytes)
    }

    @Test
    fun decoderAcceptsMessageOneByteAtATime() {
        val wire = AccessoryFraming.encode(
            AccessoryFraming.TYPE_PING,
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        )
        val decoder = AccessoryDecoder()
        val received = ArrayList<AccessoryMessage>()

        for (byte in wire) {
            received += decoder.feed(byteArrayOf(byte))
        }

        assertEquals(1, received.size)
        assertEquals(AccessoryFraming.TYPE_PING, received[0].type)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), received[0].payload)
        assertEquals(0, decoder.skippedBytes)
    }

    @Test
    fun severalMessagesInOneRead() {
        val open = AccessoryFraming.encode(AccessoryFraming.TYPE_OPEN)
        val data = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            "hello".toByteArray()
        )
        val close = AccessoryFraming.encode(AccessoryFraming.TYPE_CLOSE)
        val hello = AccessoryFraming.encode(AccessoryFraming.TYPE_HELLO)
        val decoder = AccessoryDecoder()

        val messages = decoder.feed(open + data + close + hello)

        assertEquals(4, messages.size)
        assertEquals(AccessoryFraming.TYPE_OPEN, messages[0].type)
        assertEquals(0, messages[0].payload.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[1].type)
        assertArrayEquals("hello".toByteArray(), messages[1].payload)
        assertEquals(AccessoryFraming.TYPE_CLOSE, messages[2].type)
        assertEquals(0, messages[2].payload.size)
        assertEquals(AccessoryFraming.TYPE_HELLO, messages[3].type)
    }

    @Test
    fun largeDataIsSplitAtMaxPayload() {
        val payload = ByteArray(AccessoryFraming.MAX_PAYLOAD * 2 + 100) { (it * 31).toByte() }

        val writes = AccessoryFraming.encodeDataWrites(payload)

        assertEquals(3, writes.size)
        // 16 378 payload + 6 header = 16 384 = 32 * 512, so the first two writes
        // each carry the 14-byte padding PING as well.
        assertEquals(16_398, writes[0].size)
        assertEquals(16_398, writes[1].size)
        assertEquals(106, writes[2].size)
        assertEquals(14, writes[0].size - 16_384)

        val decoder = AccessoryDecoder()
        val data = ArrayList<Byte>()
        for (write in writes) {
            for (message in decoder.feed(write)) {
                if (message.type == AccessoryFraming.TYPE_DATA) {
                    assertTrue(
                        "each DATA frame stays within the request size",
                        message.payload.size <= AccessoryFraming.MAX_PAYLOAD
                    )
                    message.payload.forEach { data += it }
                } else {
                    assertEquals(AccessoryFraming.TYPE_PING, message.type)
                    assertEquals(8, message.payload.size)
                }
            }
        }
        assertArrayEquals(payload, data.toByteArray())
        assertEquals(0, decoder.skippedBytes)
    }

    @Test
    fun writeMultipleOf512GetsPaddingPing() {
        // 506 payload + 6 header = 512, an exact packet multiple.
        val writes = AccessoryFraming.encodeDataWrites(ByteArray(506))

        assertEquals(1, writes.size)
        // The 512-byte write is followed by a 14-byte PING in the same transfer.
        assertEquals(512 + 14, writes[0].size)

        val messages = AccessoryDecoder().feed(writes[0])
        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertEquals(506, messages[0].payload.size)
        assertEquals(AccessoryFraming.TYPE_PING, messages[1].type)
        assertEquals(AccessoryFraming.PING_PAYLOAD_SIZE, messages[1].payload.size)
        assertEquals(14, writes[0].size - 512)
    }

    @Test
    fun writeNotMultipleOf512IsNotPadded() {
        // 505 payload + 6 header = 511, so no padding.
        val writes = AccessoryFraming.encodeDataWrites(ByteArray(505))

        assertEquals(1, writes.size)
        assertEquals(511, writes[0].size)
        assertEquals(1, AccessoryDecoder().feed(writes[0]).size)
    }

    @Test
    fun paddingIsAppliedToEverySplitChunk() {
        val writes = AccessoryFraming.encodeDataWrites(ByteArray(AccessoryFraming.MAX_PAYLOAD))

        assertEquals(1, writes.size)
        // 16 378 + 6 = 16 384, exactly 32 packets: one PING follows in the same write.
        assertEquals(16_384 + 14, writes[0].size)
        val messages = AccessoryDecoder().feed(writes[0])
        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertEquals(AccessoryFraming.TYPE_PING, messages[1].type)
    }

    @Test
    fun pingAndPongKeepTheirEightBytePayload() {
        val stamp = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

        val ping = AccessoryFraming.encode(AccessoryFraming.TYPE_PING, stamp)
        val pong = AccessoryFraming.encode(AccessoryFraming.TYPE_PONG, stamp)

        val messages = AccessoryDecoder().feed(ping + pong)
        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_PING, messages[0].type)
        assertEquals(AccessoryFraming.TYPE_PONG, messages[1].type)
        assertArrayEquals(stamp, messages[1].payload)
    }

    @Test
    fun decoderRestartsCleanlyAfterReset() {
        val wire = AccessoryFraming.encode(AccessoryFraming.TYPE_DATA, ByteArray(10))
        val decoder = AccessoryDecoder()

        assertTrue(decoder.feed(wire, 0, 7).isEmpty())
        decoder.reset()
        val messages = decoder.feed(wire)

        assertEquals(1, messages.size)
        assertEquals(10, messages[0].payload.size)
        assertEquals(0, decoder.skippedBytes)
    }

    @Test
    fun garbagePrefixThenValidFramesResyncs() {
        val garbage = ByteArray(11) { (0x30 + it).toByte() }
        val hello = AccessoryFraming.encode(AccessoryFraming.TYPE_HELLO)
        val data = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            "hi".toByteArray()
        )
        val decoder = AccessoryDecoder()
        val episodes = ArrayList<Int>()
        decoder.onResync = { episodes += it }

        val messages = decoder.feed(garbage + hello + data)

        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_HELLO, messages[0].type)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[1].type)
        assertArrayEquals("hi".toByteArray(), messages[1].payload)
        assertEquals(11, decoder.skippedBytes)
        assertEquals(listOf(11), episodes)
    }

    @Test
    fun badMagicMidStreamThenValidFramesResyncs() {
        // A leftover v1 frame (type + length, no magic) in the middle of the stream.
        val staleV1 = byteArrayOf(0x02, 0, 0, 0, 5) + "hello".toByteArray()
        val hello = AccessoryFraming.encode(AccessoryFraming.TYPE_HELLO)
        val data = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            "after".toByteArray()
        )
        val decoder = AccessoryDecoder()

        val messages = decoder.feed(hello + staleV1 + data)

        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_HELLO, messages[0].type)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[1].type)
        assertArrayEquals("after".toByteArray(), messages[1].payload)
        assertEquals(staleV1.size, decoder.skippedBytes)
    }

    /**
     * The real-world failure from the first hardware run: the Tab opened the
     * accessory while the Mac was streaming and started reading 7 bytes into a
     * DATA frame. The first frame is unrecoverable, the next two are not.
     */
    @Test
    fun recoversSecondAndThirdFrameWhenStartingInsideFirst() {
        val firstPayload = ByteArray(20) { 0x41 }
        val secondPayload = ByteArray(30) { 0x42 }
        val thirdPayload = ByteArray(10) { 0x43 }
        val first = AccessoryFraming.encode(AccessoryFraming.TYPE_DATA, firstPayload)
        val second = AccessoryFraming.encode(AccessoryFraming.TYPE_DATA, secondPayload)
        val third = AccessoryFraming.encode(AccessoryFraming.TYPE_DATA, thirdPayload)
        val stream = first + second + third
        val decoder = AccessoryDecoder()
        val episodes = ArrayList<Int>()
        decoder.onResync = { episodes += it }

        val messages = decoder.feed(stream, 7, stream.size - 7)

        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertArrayEquals(secondPayload, messages[0].payload)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[1].type)
        assertArrayEquals(thirdPayload, messages[1].payload)
        assertEquals(first.size - 7, decoder.skippedBytes)
        assertEquals(listOf(first.size - 7), episodes)
    }

    @Test
    fun invalidLengthsPerTypeAreSkipped() {
        val cases = listOf(
            "OPEN with a payload" to raw(0x01, 1, byteArrayOf(0x41)),
            "CLOSE with a payload" to raw(0x03, 4, byteArrayOf(1, 2, 3, 4)),
            "HELLO with a payload" to raw(0x06, 1, byteArrayOf(0x00)),
            "PING too short" to raw(0x04, 7, ByteArray(7) { 0x55 }),
            "PONG too long" to raw(0x05, 9, ByteArray(9) { 0x55 }),
            "DATA zero length" to raw(0x02, 0),
            "DATA over the request size" to
                raw(0x02, AccessoryFraming.MAX_PAYLOAD + 1),
            "type zero" to raw(0x00, 0),
            "unknown type" to raw(0x07, 0)
        )
        val hello = AccessoryFraming.encode(AccessoryFraming.TYPE_HELLO)

        for ((name, bad) in cases) {
            val decoder = AccessoryDecoder()
            val messages = decoder.feed(bad + hello)

            assertEquals(name, 1, messages.size)
            assertEquals(name, AccessoryFraming.TYPE_HELLO, messages[0].type)
            assertEquals(name, bad.size, decoder.skippedBytes)
        }
    }

    @Test
    fun resyncIsReportedOncePerEpisodeAndCountsAccumulate() {
        val garbage = ByteArray(9) { (0x30 + it).toByte() }
        val hello = AccessoryFraming.encode(AccessoryFraming.TYPE_HELLO)
        val decoder = AccessoryDecoder()
        val episodes = ArrayList<Int>()
        decoder.onResync = { episodes += it }

        val messages = decoder.feed(garbage + hello + garbage + hello)

        assertEquals(2, messages.size)
        assertEquals(listOf(9, 9), episodes)
        assertEquals(18, decoder.skippedBytes)
    }

    @Test
    fun decoderNeverThrowsOnGarbage() {
        val garbage = ByteArray(97) { (it % 0x3F).toByte() } // never 0xBC
        val decoder = AccessoryDecoder()
        var total = 0

        repeat(100) { round ->
            val offset = round % 7
            val length = garbage.size - offset
            total += length
            assertTrue(decoder.feed(garbage, offset, length).isEmpty())
        }

        assertEquals(total, decoder.skippedBytes)
    }

    /** Builds deliberate invalid frames the encoder refuses to produce. */
    private fun raw(type: Int, length: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(6 + payload.size)
        out[0] = 0xBC.toByte()
        out[1] = type.toByte()
        out[2] = (length ushr 24).toByte()
        out[3] = (length ushr 16).toByte()
        out[4] = (length ushr 8).toByte()
        out[5] = length.toByte()
        payload.copyInto(out, 6)
        return out
    }
}
