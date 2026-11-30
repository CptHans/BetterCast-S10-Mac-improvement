package com.bettercast.receiver.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun cropsConformanceWindowFor420() {
        val sps = buildSps(
            width = 1928,
            height = 1092,
            conformanceWindow = ConformanceWindow(left = 2, right = 2, top = 2, bottom = 4)
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(1920, info!!.width)
        assertEquals(1080, info.height)
    }

    @Test
    fun parsesBt2020PqLimitedRangeVui() {
        val sps = buildSps(
            width = 3840,
            height = 2160,
            vui = Vui(
                colorPrimaries = 9,
                transferCharacteristics = 16,
                matrixCoefficients = 9,
                fullRange = false
            )
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(9, info!!.colorPrimaries)
        assertEquals(16, info.transferCharacteristics)
        assertEquals(9, info.matrixCoefficients)
        assertEquals(false, info.fullRange)
        assertTrue(info.isHdr)
    }

    @Test
    fun parsesBt2020PqFullRangeVui() {
        val sps = buildSps(
            width = 3840,
            height = 2160,
            vui = Vui(
                colorPrimaries = 9,
                transferCharacteristics = 16,
                matrixCoefficients = 9,
                fullRange = true
            )
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(9, info!!.colorPrimaries)
        assertEquals(16, info.transferCharacteristics)
        assertEquals(true, info.fullRange)
        assertTrue(info.isHdr)
    }

    @Test
    fun treatsHlgTransferAsHdr() {
        val sps = buildSps(
            width = 1920,
            height = 1080,
            vui = Vui(
                colorPrimaries = 9,
                transferCharacteristics = 18,
                matrixCoefficients = 9,
                fullRange = false
            )
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(18, info!!.transferCharacteristics)
        assertTrue(info.isHdr)
    }

    @Test
    fun treatsSdrVuiAsNonHdr() {
        val sps = buildSps(
            width = 1920,
            height = 1080,
            vui = Vui(
                colorPrimaries = 1,
                transferCharacteristics = 1,
                matrixCoefficients = 1,
                fullRange = false
            )
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(1, info!!.colorPrimaries)
        assertEquals(1, info.transferCharacteristics)
        assertFalse(info.isHdr)
    }

    @Test
    fun parsesPredictedRefPicSetsAndScalingListBeforeHdrVui() {
        val sps = buildSps(
            width = 3840,
            height = 2160,
            scalingList = true,
            shortTermRefPicSets = 2,
            vui = Vui(
                colorPrimaries = 9,
                transferCharacteristics = 16,
                matrixCoefficients = 9,
                fullRange = false
            )
        )

        val info = HevcSpsParser.parse(sps)

        assertNotNull(info)
        assertEquals(3840, info!!.width)
        assertEquals(2160, info.height)
        assertEquals(9, info.colorPrimaries)
        assertEquals(16, info.transferCharacteristics)
        assertTrue(info.isHdr)
    }

    private data class ConformanceWindow(
        val left: Int,
        val right: Int,
        val top: Int,
        val bottom: Int
    )

    private data class Vui(
        val colorPrimaries: Int,
        val transferCharacteristics: Int,
        val matrixCoefficients: Int,
        val fullRange: Boolean
    )

    private fun buildSps(
        width: Int,
        height: Int,
        chromaFormatIdc: Int = 1,
        bitDepthLumaMinus8: Int = 2,
        bitDepthChromaMinus8: Int = 2,
        conformanceWindow: ConformanceWindow? = null,
        scalingList: Boolean = false,
        shortTermRefPicSets: Int = 0,
        vui: Vui? = null
    ): ByteArray {
        val writer = SpsWriter()

        writer.writeBits(0, 4) // sps_video_parameter_set_id
        writer.writeBits(0, 3) // sps_max_sub_layers_minus1
        writer.writeBits(1, 1) // sps_temporal_id_nesting_flag

        // profile_tier_level(1, 0)
        writer.writeBits(0, 2) // general_profile_space
        writer.writeBits(0, 1) // general_tier_flag
        writer.writeBits(1, 5) // general_profile_idc
        writer.writeBits(0, 32) // general_profile_compatibility_flags
        writer.writeBits(0, 48) // constraint flags and reserved bits
        writer.writeBits(120, 8) // general_level_idc

        writer.ue(0) // sps_seq_parameter_set_id
        writer.ue(chromaFormatIdc)
        writer.ue(width) // pic_width_in_luma_samples
        writer.ue(height) // pic_height_in_luma_samples
        if (conformanceWindow == null) {
            writer.writeBits(0, 1)
        } else {
            writer.writeBits(1, 1) // conformance_window_flag
            writer.ue(conformanceWindow.left)
            writer.ue(conformanceWindow.right)
            writer.ue(conformanceWindow.top)
            writer.ue(conformanceWindow.bottom)
        }
        writer.ue(bitDepthLumaMinus8)
        writer.ue(bitDepthChromaMinus8)
        writer.ue(0) // log2_max_pic_order_cnt_lsb_minus4
        writer.writeBits(0, 1) // sps_sub_layer_ordering_info_present_flag
        writer.ue(0) // sps_max_dec_pic_buffering_minus1
        writer.ue(0) // sps_max_num_reorder_pics
        writer.ue(0) // sps_max_latency_increase_plus1
        writer.ue(0) // log2_min_luma_coding_block_size_minus3
        writer.ue(0) // log2_diff_max_min_luma_coding_block_size
        writer.ue(0) // log2_min_luma_transform_block_size_minus2
        writer.ue(0) // log2_diff_max_min_luma_transform_block_size
        writer.ue(0) // max_transform_hierarchy_depth_inter
        writer.ue(0) // max_transform_hierarchy_depth_intra
        if (scalingList) {
            writer.writeBits(1, 1) // scaling_list_enabled_flag
            writer.writeBits(1, 1) // sps_scaling_list_data_present_flag
            writeScalingListData(writer)
        } else {
            writer.writeBits(0, 1) // scaling_list_enabled_flag
        }
        writer.writeBits(0, 1) // amp_enabled_flag
        writer.writeBits(0, 1) // sample_adaptive_offset_enabled_flag
        writer.writeBits(0, 1) // pcm_enabled_flag
        writer.ue(shortTermRefPicSets)
        repeat(shortTermRefPicSets) { writeShortTermRefPicSet(writer, it) }
        writer.writeBits(0, 1) // long_term_ref_pics_present_flag
        writer.writeBits(0, 1) // sps_temporal_mvp_enabled_flag
        writer.writeBits(1, 1) // strong_intra_smoothing_enabled_flag
        if (vui == null) {
            writer.writeBits(0, 1)
        } else {
            writer.writeBits(1, 1) // vui_parameters_present_flag
            writer.writeBits(0, 1) // aspect_ratio_info_present_flag
            writer.writeBits(0, 1) // overscan_info_present_flag
            writer.writeBits(1, 1) // video_signal_type_present_flag
            writer.writeBits(0, 3) // video_format
            writer.writeBits(if (vui.fullRange) 1 else 0, 1) // video_full_range_flag
            writer.writeBits(1, 1) // colour_description_present_flag
            writer.writeBits(vui.colorPrimaries, 8)
            writer.writeBits(vui.transferCharacteristics, 8)
            writer.writeBits(vui.matrixCoefficients, 8)
        }

        writer.rbspTrailing()
        return writer.toByteArray()
    }

    private fun writeShortTermRefPicSet(writer: SpsWriter, index: Int) {
        if (index == 0) {
            writer.ue(1) // num_negative_pics
            writer.ue(0) // num_positive_pics
            writer.ue(0) // delta_poc_s0_minus1
            writer.writeBits(1, 1) // used_by_curr_pic_s0_flag
            return
        }

        writer.writeBits(1, 1) // inter_ref_pic_set_prediction_flag
        writer.writeBits(0, 1) // delta_rps_sign
        writer.ue(0) // abs_delta_rps_minus1
        // The previous set has one delta POC, so two flags are written here.
        writer.writeBits(1, 1) // used_by_curr_pic_flag[0]
        writer.writeBits(0, 1) // used_by_curr_pic_flag[1]
        writer.writeBits(0, 1) // use_delta_flag[1] = 0
    }

    private fun writeScalingListData(writer: SpsWriter) {
        for (sizeId in 0..3) {
            val matrixCount = if (sizeId == 3) 2 else 6
            repeat(matrixCount) { matrixId ->
                if (sizeId == 3 && matrixId == 0) {
                    writer.writeBits(1, 1) // scaling_list_pred_mode_flag
                    writer.se(0) // scaling_list_dc_coef_minus8
                    repeat(64) { writer.se(0) }
                } else {
                    writer.writeBits(0, 1) // scaling_list_pred_mode_flag
                    writer.ue(0) // scaling_list_pred_matrix_id_delta
                }
            }
        }
    }

    private class SpsWriter {
        private val bits = ArrayList<Int>()

        fun writeBits(value: Int, count: Int) {
            for (shift in count - 1 downTo 0) {
                bits.add((value ushr shift) and 1)
            }
        }

        fun ue(value: Int) {
            require(value >= 0) { "ue(v) requires a non-negative value" }
            val code = value + 1
            val bitLength = 32 - Integer.numberOfLeadingZeros(code)
            writeBits(0, bitLength - 1)
            writeBits(code, bitLength)
        }

        fun se(value: Int) {
            val code = if (value <= 0) -2 * value else 2 * value - 1
            ue(code)
        }

        fun rbspTrailing() {
            writeBits(1, 1)
            while (bits.size % 8 != 0) bits.add(0)
        }

        fun toByteArray(): ByteArray {
            val rbsp = ByteArray((bits.size + 7) / 8)
            for (index in bits.indices) {
                if (bits[index] == 0) continue
                val byteIndex = index ushr 3
                rbsp[byteIndex] = (rbsp[byteIndex].toInt() or (1 shl (7 - (index and 7)))).toByte()
            }

            val output = java.io.ByteArrayOutputStream()
            output.write(0x42) // HEVC NAL header, nal_unit_type = 33 (SPS)
            output.write(0x01)
            var zeroCount = 0
            for (byte in rbsp) {
                val value = byte.toInt() and 0xFF
                if (zeroCount >= 2 && value <= 0x03) {
                    output.write(0x03)
                    zeroCount = 0
                }
                output.write(value)
                zeroCount = if (value == 0) zeroCount + 1 else 0
            }
            return output.toByteArray()
        }
    }

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
