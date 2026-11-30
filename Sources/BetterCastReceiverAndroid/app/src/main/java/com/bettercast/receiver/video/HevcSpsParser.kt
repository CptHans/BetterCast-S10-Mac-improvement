package com.bettercast.receiver.video

object HevcSpsParser {

    data class Info(
        val profileIdc: Int,
        val bitDepthLuma: Int,
        val bitDepthChroma: Int,
        val width: Int,
        val height: Int,
        val colorPrimaries: Int?,
        val transferCharacteristics: Int?,
        val matrixCoefficients: Int?,
        val fullRange: Boolean?
    ) {
        val isMain10: Boolean
            get() = profileIdc == 2 || bitDepthLuma >= 10 || bitDepthChroma >= 10

        val isHdr: Boolean
            get() = transferCharacteristics == 16 || transferCharacteristics == 18
    }

    fun parse(sps: ByteArray): Info? {
        if (sps.size < 3 || ((sps[0].toInt() and 0x7E) ushr 1) != 33) return null

        return try {
            val reader = BitReader(unescape(sps, 2))
            reader.skip(4)
            val maxSubLayersMinus1 = reader.u(3)
            reader.skip(1)

            reader.skip(2)
            reader.skip(1)
            val profileIdc = reader.u(5)
            reader.skip(32)
            reader.skip(48)
            reader.skip(8)

            val subLayerProfilePresent = BooleanArray(maxSubLayersMinus1)
            val subLayerLevelPresent = BooleanArray(maxSubLayersMinus1)
            for (i in 0 until maxSubLayersMinus1) {
                subLayerProfilePresent[i] = reader.u(1) == 1
                subLayerLevelPresent[i] = reader.u(1) == 1
            }
            if (maxSubLayersMinus1 > 0) {
                repeat(8 - maxSubLayersMinus1) { reader.skip(2) }
            }
            for (i in 0 until maxSubLayersMinus1) {
                if (subLayerProfilePresent[i]) reader.skip(2 + 1 + 5 + 32 + 48)
                if (subLayerLevelPresent[i]) reader.skip(8)
            }

            reader.ue()
            val chromaFormatIdc = reader.ue()
            val separateColourPlaneFlag = chromaFormatIdc == 3 && reader.u(1) == 1
            val picWidthInLumaSamples = reader.ue()
            val picHeightInLumaSamples = reader.ue()
            var confWinLeftOffset = 0
            var confWinRightOffset = 0
            var confWinTopOffset = 0
            var confWinBottomOffset = 0
            if (reader.u(1) == 1) {
                confWinLeftOffset = reader.ue()
                confWinRightOffset = reader.ue()
                confWinTopOffset = reader.ue()
                confWinBottomOffset = reader.ue()
            }
            val cropUnitWidth: Int
            val cropUnitHeight: Int
            if (separateColourPlaneFlag || chromaFormatIdc == 0) {
                cropUnitWidth = 1
                cropUnitHeight = 1
            } else {
                cropUnitWidth = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
                cropUnitHeight = if (chromaFormatIdc == 1) 2 else 1
            }
            val width = picWidthInLumaSamples -
                (confWinLeftOffset + confWinRightOffset) * cropUnitWidth
            val height = picHeightInLumaSamples -
                (confWinTopOffset + confWinBottomOffset) * cropUnitHeight
            require(width > 0 && height > 0)
            val bitDepthLuma = reader.ue() + 8
            val bitDepthChroma = reader.ue() + 8
            val log2MaxPicOrderCntLsbMinus4 = reader.ue()

            val subLayerOrderingInfoPresent = reader.u(1) == 1
            val orderingStart = if (subLayerOrderingInfoPresent) 0 else maxSubLayersMinus1
            for (i in orderingStart..maxSubLayersMinus1) {
                reader.ue()
                reader.ue()
                reader.ue()
            }

            reader.ue()
            reader.ue()
            reader.ue()
            reader.ue()
            reader.ue()
            reader.ue()
            val scalingListEnabled = reader.u(1) == 1
            if (scalingListEnabled && reader.u(1) == 1) skipScalingListData(reader)
            reader.skip(1)
            reader.skip(1)
            val pcmEnabled = reader.u(1) == 1
            if (pcmEnabled) {
                reader.skip(4)
                reader.skip(4)
                reader.ue()
                reader.ue()
                reader.skip(1)
            }

            val shortTermRefPicSets = reader.ue()
            val numDeltaPocs = IntArray(shortTermRefPicSets)
            for (i in 0 until shortTermRefPicSets) {
                numDeltaPocs[i] = skipShortTermRefPicSet(reader, i, shortTermRefPicSets, numDeltaPocs)
            }

            if (reader.u(1) == 1) {
                val count = reader.ue()
                repeat(count) {
                    reader.u(log2MaxPicOrderCntLsbMinus4 + 4)
                    reader.skip(1)
                }
            }
            reader.skip(1)
            reader.skip(1)

            val vuiPresent = reader.u(1) == 1
            var colorPrimaries: Int? = null
            var transferCharacteristics: Int? = null
            var matrixCoefficients: Int? = null
            var fullRange: Boolean? = null
            if (vuiPresent) {
                if (reader.u(1) == 1) {
                    val aspectRatioIdc = reader.u(8)
                    if (aspectRatioIdc == 255) reader.skip(32)
                }
                if (reader.u(1) == 1) reader.skip(1)
                if (reader.u(1) == 1) {
                    reader.skip(3)
                    fullRange = reader.u(1) == 1
                    if (reader.u(1) == 1) {
                        colorPrimaries = reader.u(8)
                        transferCharacteristics = reader.u(8)
                        matrixCoefficients = reader.u(8)
                    }
                }
            }

            Info(
                profileIdc = profileIdc,
                bitDepthLuma = bitDepthLuma,
                bitDepthChroma = bitDepthChroma,
                width = width,
                height = height,
                colorPrimaries = colorPrimaries,
                transferCharacteristics = transferCharacteristics,
                matrixCoefficients = matrixCoefficients,
                fullRange = fullRange
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun skipShortTermRefPicSet(
        reader: BitReader,
        index: Int,
        setCount: Int,
        previousNumDeltaPocs: IntArray
    ): Int {
        if (index != 0 && reader.u(1) == 1) {
            if (index == setCount) reader.ue()
            reader.skip(1)
            reader.ue()
            val referenceCount = previousNumDeltaPocs[index - 1]
            var count = 0
            repeat(referenceCount + 1) {
                val used = reader.u(1) == 1
                val useDelta = if (!used) reader.u(1) == 1 else false
                if (used || useDelta) count++
            }
            return count
        }

        val negative = reader.ue()
        val positive = reader.ue()
        repeat(negative) { reader.ue(); reader.skip(1) }
        repeat(positive) { reader.ue(); reader.skip(1) }
        return negative + positive
    }

    private fun skipScalingListData(reader: BitReader) {
        for (sizeId in 0..3) {
            val matrixCount = if (sizeId == 3) 2 else 6
            repeat(matrixCount) {
                if (reader.u(1) == 0) {
                    reader.ue()
                } else {
                    if (sizeId > 1) reader.se()
                    val coefficientCount = minOf(64, 1 shl (4 + (sizeId shl 1)))
                    repeat(coefficientCount) { reader.se() }
                }
            }
        }
    }

    private fun unescape(data: ByteArray, from: Int): ByteArray {
        val output = ByteArray(data.size - from)
        var outputSize = 0
        var zeroCount = 0
        var index = from
        while (index < data.size) {
            val value = data[index].toInt() and 0xFF
            if (zeroCount >= 2 && value == 0x03) {
                zeroCount = 0
                index++
                continue
            }
            output[outputSize++] = data[index]
            zeroCount = if (value == 0) zeroCount + 1 else 0
            index++
        }
        return output.copyOf(outputSize)
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPosition = 0

        fun u(bits: Int): Int {
            require(bits in 0..32)
            var value = 0
            repeat(bits) { value = (value shl 1) or readBit() }
            return value
        }

        fun skip(bits: Int) {
            repeat(bits) { readBit() }
        }

        fun ue(): Int {
            var leadingZeros = 0
            while (readBit() == 0) {
                leadingZeros++
                if (leadingZeros > 31) throw IllegalStateException("bad exp-golomb")
            }
            if (leadingZeros == 0) return 0
            return (1 shl leadingZeros) - 1 + u(leadingZeros)
        }

        fun se(): Int {
            val value = ue()
            return if (value and 1 == 0) -(value / 2) else (value + 1) / 2
        }

        private fun readBit(): Int {
            val byteIndex = bitPosition ushr 3
            if (byteIndex >= data.size) throw IndexOutOfBoundsException("SPS overrun at bit $bitPosition")
            val bit = (data[byteIndex].toInt() ushr (7 - (bitPosition and 7))) and 1
            bitPosition++
            return bit
        }
    }
}
