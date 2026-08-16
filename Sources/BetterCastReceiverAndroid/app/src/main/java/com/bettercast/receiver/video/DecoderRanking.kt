package com.bettercast.receiver.video

/** Small, Android-free part of codec selection so ranking can be tested without a device. */
data class DecoderCandidate(
    val name: String,
    val hardwareAccelerated: Boolean,
    val softwareOnly: Boolean,
    val vendor: Boolean,
    val lowLatencyFeature: Boolean
)

fun rankDecoderCandidates(candidates: List<DecoderCandidate>): List<DecoderCandidate> {
    val usable = candidates.filter { it.hardwareAccelerated || !it.softwareOnly }
        .filterNot { it.name.contains(".secure", ignoreCase = true) }
    val hardware = usable.filter { it.hardwareAccelerated && !it.softwareOnly }
    val pool = if (hardware.isNotEmpty()) hardware else usable
    return pool.sortedWith(compareByDescending<DecoderCandidate> {
        it.name.endsWith(".lowlatency", ignoreCase = true) ||
            it.name.endsWith(".low_latency", ignoreCase = true)
    }.thenByDescending {
        it.name.contains("mtk", ignoreCase = true)
    }.thenByDescending { it.lowLatencyFeature }
        .thenByDescending { it.vendor }
        .thenBy { it.name })
}
