package com.bettercast.receiver.video

import org.junit.Assert.assertEquals
import org.junit.Test

class DecoderRankingTest {
    @Test fun dedicatedLowLatencyMtkWins() {
        val ranked = rankDecoderCandidates(listOf(
            DecoderCandidate("c2.mtk.avc.decoder", true, false, true, true),
            DecoderCandidate("c2.mtk.avc.decoder.lowlatency", true, false, true, true),
            DecoderCandidate("c2.android.avc.decoder", false, true, false, false)
        ))
        assertEquals("c2.mtk.avc.decoder.lowlatency", ranked.first().name)
    }

    @Test fun hardwareExcludesSoftwareWhenAvailable() {
        val ranked = rankDecoderCandidates(listOf(
            DecoderCandidate("c2.android.avc.decoder", false, true, false, true),
            DecoderCandidate("omx.vendor.avc.decoder", true, false, true, false)
        ))
        assertEquals("omx.vendor.avc.decoder", ranked.first().name)
    }

    @Test fun lowLatencyFeatureWinsWithoutDedicatedComponent() {
        val ranked = rankDecoderCandidates(listOf(
            DecoderCandidate("c2.vendor.avc.decoder", true, false, true, false),
            DecoderCandidate("c2.other.avc.decoder", true, false, true, true)
        ))
        assertEquals("c2.other.avc.decoder", ranked.first().name)
    }

    @Test fun softwareDecodersRankAfterHardwareAndSecureIsExcluded() {
        val ranked = rankDecoderCandidates(listOf(
            DecoderCandidate("c2.android.avc.decoder", false, true, false, false),
            DecoderCandidate("c2.vendor.avc.decoder.secure", true, false, true, true),
            DecoderCandidate("c2.vendor.avc.decoder", true, false, true, false)
        ))
        assertEquals(2, ranked.size)
        assertEquals("c2.vendor.avc.decoder", ranked.first().name)
        assertEquals("c2.android.avc.decoder", ranked.last().name)
    }

    @Test fun attemptOrderTriesHardwareTunedThenPlainBeforeSoftware() {
        val hardware = DecoderCandidate("omx.vendor.avc.decoder", true, false, true, false)
        val software = DecoderCandidate("c2.android.avc.decoder", false, true, false, false)
        val order = buildDecoderAttemptOrder(listOf(hardware, software))

        assertEquals(
            listOf(
                DecoderAttempt(hardware, false),
                DecoderAttempt(hardware, true),
                DecoderAttempt(software, false),
                DecoderAttempt(software, true),
                DecoderAttempt(null, true)
            ),
            order
        )
        assertEquals(DecoderAttempt(hardware, true), order[1])
        assertEquals(DecoderAttempt(software, false), order[2])
        assertEquals(DecoderAttempt(null, true), order.last())
    }

    @Test fun preferPlainSkipsTunedButKeepsHardwareBeforeSoftware() {
        val hardware = DecoderCandidate("omx.vendor.avc.decoder", true, false, true, false)
        val software = DecoderCandidate("c2.android.avc.decoder", false, true, false, false)
        val order = buildDecoderAttemptOrder(listOf(hardware, software), preferPlain = true)

        assertEquals(
            listOf(
                DecoderAttempt(hardware, true),
                DecoderAttempt(software, true),
                DecoderAttempt(null, true)
            ),
            order
        )
        assertEquals(DecoderAttempt(null, true), order.last())
    }
}
