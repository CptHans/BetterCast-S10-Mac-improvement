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

/**
 * One decoder attempt: a ranked candidate with the setup style to try it with.
 *
 * `candidate == null` means "let MediaCodec pick the decoder by MIME type"
 * (`MediaCodec.createDecoderByType`), the last-resort step.
 */
data class DecoderAttempt(val candidate: DecoderCandidate?, val plain: Boolean)

/**
 * Expand ranked candidates into the exact fallback order the decoder walks.
 *
 * Hardware is exhausted before software is touched, and within each group the
 * tuned low-latency setup comes before the plain one. `preferPlain` skips every
 * tuned attempt (the tuned setup has already been refused once), leaving only
 * plain setups. The default decoder by MIME type is always the final attempt.
 */
fun buildDecoderAttemptOrder(
    rankedCandidates: List<DecoderCandidate>,
    preferPlain: Boolean = false
): List<DecoderAttempt> {
    val hardware = rankedCandidates.filterNot { it.softwareOnly }
    val software = rankedCandidates.filter { it.softwareOnly }
    val attempts = mutableListOf<DecoderAttempt>()
    if (!preferPlain) {
        hardware.forEach { attempts.add(DecoderAttempt(it, plain = false)) }
    }
    hardware.forEach { attempts.add(DecoderAttempt(it, plain = true)) }
    if (!preferPlain) {
        software.forEach { attempts.add(DecoderAttempt(it, plain = false)) }
    }
    software.forEach { attempts.add(DecoderAttempt(it, plain = true)) }
    attempts.add(DecoderAttempt(candidate = null, plain = true))
    return attempts
}
