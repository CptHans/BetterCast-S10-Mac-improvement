package com.bettercast.receiver.transport

/**
 * Wire format of the CM USB accessory tunnel, v2 (see docs/cm/AOA.md).
 *
 * Every bulk message is `[0xBC magic][1 byte type][4 byte big-endian length][payload]`.
 * DATA payloads are split so that header + payload never exceeds the Android
 * accessory request size (16 384 bytes), and a write whose total length is an
 * exact multiple of the USB max packet size gets a padding PING appended (a bulk
 * transfer of an exact multiple of the packet size does not complete on the
 * reading side until more data arrives).
 *
 * The decoder never fails on framing errors: a header that breaks the validity
 * rules below is skipped one byte at a time until the stream lines up again.
 * This is what lets the Tab recover when it starts reading in the middle of a
 * message the Mac sent before the accessory was opened.
 *
 * The code here is pure Kotlin so the framing can be unit tested without a device.
 */
object AccessoryFraming {

    /** First header byte; distinguishes a real header from a mid-message position. */
    const val MAGIC = 0xBC

    const val TYPE_OPEN = 0x01
    const val TYPE_DATA = 0x02
    const val TYPE_CLOSE = 0x03
    const val TYPE_PING = 0x04
    const val TYPE_PONG = 0x05

    /** Tab -> Mac announcement; the Mac sends nothing but PINGs until it arrives. */
    const val TYPE_HELLO = 0x06

    /** magic (1) + type (1) + length (4). */
    const val HEADER_SIZE = 6

    /** Header + payload <= 16 384, the Android accessory request size. */
    const val MAX_PAYLOAD = 16_378

    /** USB 2.0 max packet size; a write of exactly this multiple needs padding. */
    const val PACKET_SIZE = 512

    /** PING/PONG carry the sender's monotonic nanoseconds. */
    const val PING_PAYLOAD_SIZE = 8

    private val EMPTY = ByteArray(0)

    /**
     * True when [type] and [length] form a header the v2 contract accepts.
     *
     * OPEN/CLOSE/HELLO carry no payload, PING/PONG carry exactly 8 bytes, and
     * DATA carries 1..[MAX_PAYLOAD]. Any other type is not part of v2.
     */
    fun isValidHeader(type: Int, length: Int): Boolean = when (type) {
        TYPE_OPEN, TYPE_CLOSE, TYPE_HELLO -> length == 0
        TYPE_PING, TYPE_PONG -> length == PING_PAYLOAD_SIZE
        TYPE_DATA -> length in 1..MAX_PAYLOAD
        else -> false
    }

    /** Encodes one message. The returned array is one complete USB OUT transfer. */
    fun encode(type: Int, payload: ByteArray = EMPTY): ByteArray {
        require(isValidHeader(type, payload.size)) {
            "invalid $type frame with ${payload.size} payload bytes"
        }
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = MAGIC.toByte()
        out[1] = type.toByte()
        out[2] = (payload.size ushr 24).toByte()
        out[3] = (payload.size ushr 16).toByte()
        out[4] = (payload.size ushr 8).toByte()
        out[5] = payload.size.toByte()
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
     * exact multiple of [PACKET_SIZE], append one PING (now 14 bytes) with an
     * 8-byte payload.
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
 * Incremental, self-synchronising frame decoder.
 *
 * Accepts arbitrary byte chunks (a message may span several reads, and one read
 * may carry several messages) and emits whole messages. A position only counts
 * as a header when the magic byte, the type and the per-type length all match
 * the v2 contract; otherwise one byte is dropped and the scan restarts there.
 * Framing errors never throw — [skippedBytes] counts what was dropped and
 * [onResync] fires once per resync episode (a run of dropped bytes that ends
 * when a valid header is found).
 */
class AccessoryDecoder {

    /**
     * Total bytes dropped as out of sync since this decoder was created. Unlike
     * the per-episode count passed to [onResync] this is cumulative.
     */
    var skippedBytes: Int = 0
        private set

    /**
     * Called once when the stream is back in sync, with the number of bytes
     * dropped in that episode. Runs on the thread calling [feed].
     */
    var onResync: ((skipped: Int) -> Unit)? = null

    private var buffer = ByteArray(0)

    /** Bytes dropped since the last accepted header. */
    private var episodeSkipped = 0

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
        while (position < buffer.size) {
            val magic = buffer[position].toInt() and 0xFF
            if (magic != AccessoryFraming.MAGIC) {
                position++
                dropByte()
                continue
            }
            if (buffer.size - position < AccessoryFraming.HEADER_SIZE) {
                // A possible header whose tail has not arrived yet: wait for more
                // bytes instead of counting the magic as skipped.
                break
            }
            val type = buffer[position + 1].toInt() and 0xFF
            val payloadLength = readLength(buffer, position + 2)
            if (!AccessoryFraming.isValidHeader(type, payloadLength)) {
                // Not a header after all: drop just the magic byte and rescan,
                // the next byte may itself start a header.
                position++
                dropByte()
                continue
            }

            // Header is valid: the stream is in sync again. Report a resync
            // episode as soon as the sync point is found, even if its payload
            // still has to arrive.
            if (episodeSkipped > 0) {
                val skipped = episodeSkipped
                episodeSkipped = 0
                onResync?.invoke(skipped)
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
        episodeSkipped = 0
    }

    private fun dropByte() {
        skippedBytes++
        episodeSkipped++
    }

    private fun readLength(from: ByteArray, offset: Int): Int =
        ((from[offset].toInt() and 0xFF) shl 24) or
            ((from[offset + 1].toInt() and 0xFF) shl 16) or
            ((from[offset + 2].toInt() and 0xFF) shl 8) or
            (from[offset + 3].toInt() and 0xFF)
}
