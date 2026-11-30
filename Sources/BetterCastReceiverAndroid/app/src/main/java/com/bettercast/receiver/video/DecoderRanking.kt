package com.bettercast.receiver.video

data class DecoderCandidate(
    val name: String,
    val hardwareAccelerated: Boolean,
    val softwareOnly: Boolean,
    val vendor: Boolean,
    val lowLatencyFeature: Boolean
)

fun rankDecoderCandidates(candidates: List<DecoderCandidate>): List<DecoderCandidate> {
    return candidates
        .filterNot { it.name.contains(".secure", ignoreCase = true) }
        .sortedWith(
            compareByDescending<DecoderCandidate> { it.hardwareAccelerated && !it.softwareOnly }
                .thenByDescending { !it.softwareOnly }
                .thenByDescending {
                    it.name.endsWith(".lowlatency", ignoreCase = true) ||
                        it.name.endsWith(".low_latency", ignoreCase = true)
                }
                .thenByDescending { it.name.contains("mtk", ignoreCase = true) }
                .thenByDescending { it.lowLatencyFeature }
                .thenByDescending { it.vendor }
                .thenBy { it.name }
        )
}
