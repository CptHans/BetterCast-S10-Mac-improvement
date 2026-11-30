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
}
