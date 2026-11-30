package com.bettercast.receiver.transport

/**
 * Wire format of the CM USB accessory tunnel (see docs/cm/AOA.md).
 *
 * Every bulk message is `[1 byte type][4 byte big-endian length][payload]`. DATA
 * payloads are split so that header + payload never exceeds the Android accessory
 * request size (16 384 bytes), and a write whose total length is an exact multiple
 * of the USB max packet size gets a padding PING appended (a bulk transfer of an
 * exact multiple of the packet size does not complete on the reading side until
 * more data arrives).
 *
 * The code here is pure Kotlin so the framing can be unit tested without a device.
 */
object AccessoryFraming {

    const val TYPE_OPEN = 0x01
    const val TYPE_DATA = 0x02
    const val TYPE_CLOSE = 0x03
    const val TYPE_PING = 0x04
    const val TYPE_PONG = 0x05

    /** type (1) + length (4). */
    const val HEADER_SIZE = 5

    /** Header + payload <= 16 384, the Android accessory request size. */
    const val MAX_PAYLOAD = 16_379

    /** USB 2.0 max packet size; a write of exactly this multiple needs padding. */
    const val PACKET_SIZE = 512

    /** PING/PONG carry the sender's monotonic nanoseconds. */
    const val PING_PAYLOAD_SIZE = 8

    private val EMPTY = ByteArray(0)

    /** Encodes one message. The returned array is one complete USB OUT transfer. */
    fun encode(type: Int, payload: ByteArray = EMPTY): ByteArray {
        require(type in 0..0xFF) { "type out of range: $type" }
        require(payload.size <= MAX_PAYLOAD) {
            "payload of ${payload.size} bytes exceeds $MAX_PAYLOAD"
        }
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = type.toByte()
        out[1] = (payload.size ushr 24).toByte()
        out[2] = (payload.size ushr 16).toByte()
        out[3] = (payload.size ushr 8).toByte()
        out[4] = payload.size.toByte()
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    /**
     * Splits [payload] into one or more DATA writes, each at most [MAX_PAYLOAD]
     * bytes and each padded if its encoded size is a multiple of [PACKET_SIZE].
     */
    fun encodeDataWrites(payload: ByteArray): List<ByteArray> {
        if (payload.isEmpty()) return emptyList()
        val writes = ArrayList<ByteArray>((payload.size + MAX_PAYLOAD - 1) / MAX_PAYLOAD)
        var offset = 0
        while (offset < payload.size) {
            val count = minOf(MAX_PAYLOAD, payload.size - offset)
            writes += pad(encode(TYPE_DATA, payload.copyOfRange(offset, offset + count)))
            offset += count
        }
        return writes
    }

    /**
     * Applies the padding rule to an already encoded write: if its length is an
     * exact multiple of [PACKET_SIZE], append one PING with an 8-byte payload.
     */
    fun pad(encoded: ByteArray): ByteArray {
        if (encoded.size % PACKET_SIZE != 0) return encoded
        val ping = encode(TYPE_PING, monotonicTimestamp())
        val out = ByteArray(encoded.size + ping.size)
        encoded.copyInto(out)
        ping.copyInto(out, encoded.size)
        return out
    }

    /** PING payload: the sender's monotonic nanoseconds, big-endian like the Mac side. */
    private fun monotonicTimestamp(): ByteArray {
        val now = System.nanoTime()
        return ByteArray(PING_PAYLOAD_SIZE) { index ->
            (now ushr (56 - index * 8)).toByte()
        }
    }
}

/** One decoded tunnel message. */
class AccessoryMessage(val type: Int, val payload: ByteArray) {
    override fun toString(): String = "AccessoryMessage(type=0x%02x, length=%d)".format(type, payload.size)
}

/**
 * Incremental frame decoder: accepts arbitrary byte chunks (a message may span
 * several reads, and one read may carry several messages) and emits whole
 * messages. Unknown types are passed through — the caller ignores them — but the
 * parser still advances by the encoded length.
 */
class AccessoryDecoder {

    private var buffer = ByteArray(0)

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): List<AccessoryMessage> {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "range $offset/$length outside ${bytes.size}-byte buffer"
        }
        if (length == 0) return emptyList()

        val previous = buffer.size
        if (previous == 0) {
            buffer = bytes.copyOfRange(offset, offset + length)
        } else {
            val combined = ByteArray(previous + length)
            buffer.copyInto(combined, 0, 0, previous)
            bytes.copyInto(combined, previous, offset, offset + length)
            buffer = combined
        }

        val messages = ArrayList<AccessoryMessage>()
        var position = 0
        while (buffer.size - position >= AccessoryFraming.HEADER_SIZE) {
            val type = buffer[position].toInt() and 0xFF
            val payloadLength = readLength(buffer, position + 1)
            if (payloadLength < 0 || payloadLength > AccessoryFraming.MAX_PAYLOAD) {
                // A length outside the contract means the byte stream is out of
                // sync; keeping the bytes would only produce garbage frames.
                buffer = ByteArray(0)
                throw IllegalArgumentException(
                    "invalid frame length $payloadLength for type 0x%02x".format(type)
                )
            }
            val end = position + AccessoryFraming.HEADER_SIZE + payloadLength
            if (end > buffer.size) break
            messages += AccessoryMessage(
                type,
                buffer.copyOfRange(position + AccessoryFraming.HEADER_SIZE, end)
            )
            position = end
        }

        if (position > 0) {
            buffer = if (position == buffer.size) ByteArray(0) else buffer.copyOfRange(position, buffer.size)
        }
        return messages
    }

    /** Drop any partial frame, e.g. after reconnecting to a fresh accessory. */
    fun reset() {
        buffer = ByteArray(0)
    }

    private fun readLength(from: ByteArray, offset: Int): Int =
        ((from[offset].toInt() and 0xFF) shl 24) or
            ((from[offset + 1].toInt() and 0xFF) shl 16) or
            ((from[offset + 2].toInt() and 0xFF) shl 8) or
            (from[offset + 3].toInt() and 0xFF)
}
