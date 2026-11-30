package com.bettercast.receiver.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessoryFramingTest {

    @Test
    fun headerIsTypeThenBigEndianLength() {
        val encoded = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            byteArrayOf(0x11, 0x22, 0x33)
        )

        assertEquals(5 + 3, encoded.size)
        assertEquals(AccessoryFraming.TYPE_DATA, encoded[0].toInt() and 0xFF)
        assertEquals(0x00, encoded[1].toInt() and 0xFF)
        assertEquals(0x00, encoded[2].toInt() and 0xFF)
        assertEquals(0x00, encoded[3].toInt() and 0xFF)
        assertEquals(0x03, encoded[4].toInt() and 0xFF)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), encoded.copyOfRange(5, 8))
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
    }

    @Test
    fun severalMessagesInOneRead() {
        val open = AccessoryFraming.encode(AccessoryFraming.TYPE_OPEN)
        val data = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            "hello".toByteArray()
        )
        val close = AccessoryFraming.encode(AccessoryFraming.TYPE_CLOSE)
        val decoder = AccessoryDecoder()

        val messages = decoder.feed(open + data + close)

        assertEquals(3, messages.size)
        assertEquals(AccessoryFraming.TYPE_OPEN, messages[0].type)
        assertEquals(0, messages[0].payload.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[1].type)
        assertArrayEquals("hello".toByteArray(), messages[1].payload)
        assertEquals(AccessoryFraming.TYPE_CLOSE, messages[2].type)
        assertEquals(0, messages[2].payload.size)
    }

    @Test
    fun largeDataIsSplitAtMaxPayload() {
        val payload = ByteArray(AccessoryFraming.MAX_PAYLOAD * 2 + 100) { (it * 31).toByte() }

        val writes = AccessoryFraming.encodeDataWrites(payload)

        assertEquals(3, writes.size)
        // 16 379 payload + 5 header = 16 384 = 32 * 512, so the first two writes
        // each carry the 13-byte padding PING as well.
        assertEquals(16_397, writes[0].size)
        assertEquals(16_397, writes[1].size)
        assertEquals(105, writes[2].size)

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
    }

    @Test
    fun writeMultipleOf512GetsPaddingPing() {
        // 507 payload + 5 header = 512, an exact packet multiple.
        val writes = AccessoryFraming.encodeDataWrites(ByteArray(507))

        assertEquals(1, writes.size)
        // The 512-byte write is followed by a 13-byte PING in the same transfer.
        assertEquals(512 + 13, writes[0].size)

        val messages = AccessoryDecoder().feed(writes[0])
        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertEquals(507, messages[0].payload.size)
        assertEquals(AccessoryFraming.TYPE_PING, messages[1].type)
        assertEquals(AccessoryFraming.PING_PAYLOAD_SIZE, messages[1].payload.size)
    }

    @Test
    fun writeNotMultipleOf512IsNotPadded() {
        // 506 payload + 5 header = 511, so no padding.
        val writes = AccessoryFraming.encodeDataWrites(ByteArray(506))

        assertEquals(1, writes.size)
        assertEquals(511, writes[0].size)
        assertEquals(1, AccessoryDecoder().feed(writes[0]).size)
    }

    @Test
    fun paddingIsAppliedToEverySplitChunk() {
        val writes = AccessoryFraming.encodeDataWrites(ByteArray(AccessoryFraming.MAX_PAYLOAD))

        assertEquals(1, writes.size)
        // 16 379 + 5 = 16 384, exactly 32 packets: one PING follows in the same write.
        assertEquals(16_384 + 13, writes[0].size)
        val messages = AccessoryDecoder().feed(writes[0])
        assertEquals(2, messages.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[0].type)
        assertEquals(AccessoryFraming.TYPE_PING, messages[1].type)
    }

    @Test
    fun unknownTypeIsSkippedByItsLength() {
        val unknown = AccessoryFraming.encode(0x42, ByteArray(300) { 0x5A })
        val data = AccessoryFraming.encode(
            AccessoryFraming.TYPE_DATA,
            "after".toByteArray()
        )
        val decoder = AccessoryDecoder()

        val messages = decoder.feed(unknown + data)

        assertEquals(2, messages.size)
        assertEquals(0x42, messages[0].type)
        assertEquals(300, messages[0].payload.size)
        assertEquals(AccessoryFraming.TYPE_DATA, messages[1].type)
        assertArrayEquals("after".toByteArray(), messages[1].payload)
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
    }
}
