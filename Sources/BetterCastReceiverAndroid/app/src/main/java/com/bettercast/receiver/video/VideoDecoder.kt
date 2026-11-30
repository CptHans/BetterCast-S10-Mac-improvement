package com.bettercast.receiver.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency H.264 decoder using ordered queue buffer (scrcpy-style).
 *
 * Network thread enqueues every frame — no encoded frames are ever dropped,
 * preserving the H.264 reference chain over bursty WiFi connections.
 * Decoder thread takes frames in order and feeds them to MediaCodec.
 * Output thread renders decoded frames immediately (latest wins at display).
 */
class VideoDecoder {

    companion object {
        private const val TAG = "VideoDecoder"
        private const val MIME_AVC = "video/avc"
        private const val MIME_HEVC = "video/hevc"
        private const val INPUT_DEQUEUE_TIMEOUT_US = 8_000L
    }

    private data class FrameData(val annexB: ByteArray, val ptsUs: Long)

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var surface: Surface? = null
    private var isConfigured = false
    @Volatile private var isStarted = false
    @Volatile private var expectedFps = 120
    @Volatile private var activeCodecFps: Int? = null
    @Volatile private var awaitingKeyframe = true

    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    /// HEVC only — no H.264 equivalent.
    private var cachedVps: ByteArray? = null
    // Written under the decoder lock, read by the drain loop without it.
    @Volatile private var hevcSpsInfo: HevcSpsParser.Info? = null

    /**
     * Which codec the sender is using, sniffed from the stream.
     *
     * Deliberately detected rather than negotiated, so an older sender keeps working and
     * no handshake change is needed. HEVC's VPS (type 32) has no H.264 counterpart, and
     * the two type encodings — (b >> 1) & 0x3F for HEVC, b & 0x1F for H.264 — do not
     * collide across the parameter-set values we test.
     */
    private var streamIsHevc: Boolean? = null

    private val framesFed = AtomicLong(0)
    private val framesRendered = AtomicLong(0)
    private val framesDropped = AtomicLong(0)

    // Decoder dwell measurement: time from queueInputBuffer to dequeueOutputBuffer per PTS.
    // This is the number that tells us whether low-latency mode is actually working.
    private val feedTimesNs = java.util.TreeMap<Long, Long>()
    private val feedTimesLock = Any()
    @Volatile private var lastLoggedOutputFormat: String? = null

    var onKeyframeNeeded: (() -> Unit)? = null

    private val _hdrActive = MutableStateFlow(false)
    val hdrActive: StateFlow<Boolean> = _hdrActive.asStateFlow()

    /**
     * Decoded picture size, published once the codec reports its output format.
     *
     * The UI needs this to size the surface to the stream's aspect ratio. Without it
     * the surface is whatever shape the phone is and MediaCodec stretches the picture
     * to fit, so a 16:10 Mac desktop arrives distorted on a 20:9 panel.
     */
    private val _videoSize = MutableStateFlow<Pair<Int, Int>?>(null)
    val videoSize: StateFlow<Pair<Int, Int>?> = _videoSize.asStateFlow()

    private val frameQueue = LinkedBlockingQueue<FrameData>()
    private var decoderJob: Job? = null
    private var drainJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var lastRenderNs: Long = 0

    fun setExpectedFps(fps: Int) {
        var requestKeyframe = false
        synchronized(this) {
            if (fps !in setOf(30, 60, 120)) return
            expectedFps = fps
            val configuredFps = activeCodecFps
            if (configuredFps != null && configuredFps != fps && hasCachedParameters() && surface != null) {
                Log.i(TAG, "Reconfiguring decoder from ${configuredFps}Hz to ${fps}Hz")
                stop()
                configureCachedCodec()
                requestKeyframe = true
            }
            Log.i(TAG, "Expected stream FPS set to ${fps}Hz")
        }
        // Never invoke the callback while holding the lock: it reaches back into the
        // network layer, which may itself call setSurface/setExpectedFps.
        if (requestKeyframe) onKeyframeNeeded?.invoke()
    }

    fun setSurface(surface: Surface?) {
        var requestKeyframe = false
        synchronized(this) {
            val oldSurface = this.surface
            this.surface = surface
            if (surface == null) {
                // The screen showing the stream is gone: the app was closed with the session
                // kept alive, or sent to the background without PiP. Rendering on into the
                // abandoned surface only burns power and invites codec errors, so stop the
                // codec. The parameter sets stay cached, and frames are dropped until a new
                // surface arrives, at which point the branch below rebuilds the codec and
                // asks the sender for a keyframe.
                if (isConfigured || isStarted) {
                    stop()
                    Log.d(TAG, "Surface released, decoder paused until a new one arrives")
                }
            } else if (hasCachedParameters() && !isConfigured) {
                configureCachedCodec()
                // IDR frame likely arrived before surface was ready — request new one
                requestKeyframe = true
            } else if (isConfigured && isStarted && codec != null && surface !== oldSurface) {
                // Surface changed (e.g. orientation flip) — switch codec output surface
                try {
                    codec?.setOutputSurface(surface)
                    // The new surface starts empty, and P-frames alone cannot paint it —
                    // without this the picture stays black until the encoder happens to emit
                    // an IDR. PiP transitions recreate the surface, so they land here too.
                    requestKeyframe = true
                    Log.d(TAG, "Switched codec output to new surface")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to switch surface, resetting codec", e)
                    stop()
                    configureCachedCodec()
                    requestKeyframe = true
                }
            }
        }
        if (requestKeyframe) onKeyframeNeeded?.invoke()
    }

    private var receiveCount = 0L

    fun onFrameData(frameData: ByteArray) {
        FrameDump.record(frameData)
        receiveCount++
        if (frameData.size < 12) {
            Log.w(TAG, "Frame too small: ${frameData.size} bytes")
            return
        }

        if (receiveCount <= 5 || receiveCount % 300 == 0L) {
            Log.i(TAG, "onFrameData #$receiveCount: ${frameData.size} bytes, configured=$isConfigured started=$isStarted surface=${surface != null}")
        }

        val ptsNs = ByteBuffer.wrap(frameData, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
        val ptsUs = ptsNs / 1000

        val naluData = frameData.copyOfRange(8, frameData.size)
        processNaluData(naluData, ptsUs)
    }

    private fun processNaluData(data: ByteArray, ptsUs: Long) {
        val nalus = parseNalus(data)
        if (nalus.isEmpty()) return

        // Parameter-set/codec-detection state and the queue publish are shared between
        // the network thread and configure/stop paths, so guard them with the same lock.
        // frameQueue.put is unbounded and never blocks, so holding `this` across it is
        // safe; onKeyframeNeeded is deliberately never invoked from inside this block.
        synchronized(this) {
            // Sniff the codec from any parameter set in this frame — every time, not once.
            // This decision used to be cached for the life of the process, so a receiver that
            // had already shown an H.264 session kept parsing a later H.265 one with H.264
            // rules: NAL types misread, nothing recognised as a parameter set, garbage fed to
            // an AVC decoder. It presents as a black screen with "fed=1093 rendered=0" — the
            // decoder accepting input and emitting nothing.
            var detected: Boolean? = null
            for (n in nalus) {
                if (n.isEmpty()) continue
                val header = n[0].toInt() and 0xFF
                val hevcType = (header shr 1) and 0x3F
                val avcType = header and 0x1F
                // Key on bytes that exist in only one codec. 0x40 is an HEVC VPS and means
                // nothing in H.264. Do NOT treat HEVC types 33/34 as proof by themselves:
                // an ordinary H.264 P-slice with header 0x41 reads as HEVC type 32 under
                // the HEVC rule, and detecting on it would flap the codec mid-stream.
                if (header == 0x40) { detected = true; break }
                if (avcType == 7 && hevcType !in 32..34) { detected = false; break }
            }
            if (detected != null && detected != streamIsHevc) {
                if (streamIsHevc == null) {
                    Log.i(TAG, "Stream codec detected: ${if (detected) "H.265" else "H.264"}")
                } else {
                    Log.i(TAG, "Stream codec changed to ${if (detected) "H.265" else "H.264"} — reconfiguring")
                    stop()
                    cachedVps = null
                    cachedSps = null
                    cachedPps = null
                    hevcSpsInfo = null
                    _hdrActive.value = false
                }
                streamIsHevc = detected
            }

            // Nothing decodable until a parameter set has identified the codec.
            val hevc = streamIsHevc ?: return

            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var vps: ByteArray? = null
            val frameNalus = mutableListOf<ByteArray>()

            for (nalu in nalus) {
                if (nalu.isEmpty()) continue
                if (hevc) {
                    when (val t = (nalu[0].toInt() shr 1) and 0x3F) {
                        32 -> { vps = nalu; cachedVps = nalu }
                        33 -> {
                            sps = nalu
                            // The output format is the decoder's own, authoritative verdict
                            // on HDR. Once it has been seen, a repeated identical SPS must
                            // not overwrite what inspectOutputFormat decided.
                            val spsChanged = !cachedSps.contentEquals(nalu)
                            if (spsChanged || lastLoggedOutputFormat == null) {
                                cachedSps = nalu
                                hevcSpsInfo = HevcSpsParser.parse(nalu)
                                _hdrActive.value = hevcSpsInfo?.isHdr == true
                            }
                        }
                        34 -> { pps = nalu; cachedPps = nalu }
                        else -> if (t <= 31) frameNalus.add(nalu)   // VCL NAL units
                    }
                } else {
                    when (nalu[0].toInt() and 0x1F) {
                        7 -> {
                            sps = nalu
                            if (!cachedSps.contentEquals(nalu) || lastLoggedOutputFormat == null) {
                                cachedSps = nalu
                                _hdrActive.value = false
                            }
                        }
                        8 -> { pps = nalu; cachedPps = nalu }
                        5 -> frameNalus.add(nalu)
                        in 1..3 -> frameNalus.add(nalu)
                    }
                }
            }

            val haveParams = cachedSps != null && cachedPps != null && (!hevc || cachedVps != null)
            if (!isConfigured && haveParams && surface != null) {
                configureCachedCodec()
            }

            if (isStarted && frameNalus.isNotEmpty()) {
                val isKeyframe = if (hevc) {
                    frameNalus.any { ((it[0].toInt() and 0x7E) ushr 1) in 16..23 }
                } else {
                    frameNalus.any { (it[0].toInt() and 0x1F) == 5 }
                }
                if (awaitingKeyframe && !isKeyframe) {
                    framesDropped.incrementAndGet()
                    return
                }
                if (isKeyframe) awaitingKeyframe = false

                val prefix = if (isKeyframe) {
                    listOfNotNull(vps ?: cachedVps, sps ?: cachedSps, pps ?: cachedPps)
                } else {
                    listOfNotNull(vps, sps, pps)
                }
                frameQueue.put(FrameData(toAnnexB(prefix, frameNalus), ptsUs))
            }
        }
    }

    private fun parseNalus(data: ByteArray): List<ByteArray> {
        val nalus = mutableListOf<ByteArray>()
        var offset = 0

        while (offset + 4 <= data.size) {
            val length = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int
            offset += 4
            if (length <= 0 || offset + length > data.size) break
            val nalu = data.copyOfRange(offset, offset + length)
            nalus.add(nalu)
            offset += length
        }

        return nalus
    }

    /** Prefix NALs (parameter sets, when present on this frame) then the picture NALs. */
    private fun toAnnexB(prefix: List<ByteArray>, frameNalus: List<ByteArray>): ByteArray {
        val startCode = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        var totalSize = 0
        for (n in prefix) totalSize += 4 + n.size
        for (n in frameNalus) totalSize += 4 + n.size

        val result = ByteArray(totalSize)
        var offset = 0
        for (n in prefix + frameNalus) {
            System.arraycopy(startCode, 0, result, offset, 4); offset += 4
            System.arraycopy(n, 0, result, offset, n.size); offset += n.size
        }
        return result
    }

    private fun hasCachedParameters(): Boolean =
        cachedSps != null && cachedPps != null && (streamIsHevc != true || cachedVps != null)

    @Synchronized
    private fun configureCachedCodec() {
        if (isConfigured) return
        if (!hasCachedParameters() || surface == null) return
        val sps = cachedSps ?: return
        val pps = cachedPps ?: return
        if (streamIsHevc == true && cachedVps == null) return
        configureCodec(sps, pps)
    }

    @Synchronized
    private fun configureCodec(sps: ByteArray, pps: ByteArray) {
        val outputSurface = surface ?: return
        // Release any previous instance first. Reconfiguring without this leaks one
        // MediaCodec per attempt, and the codec pool is small — a handful of
        // reconnects or surface changes exhausts it and start() then fails with
        // NO_MEMORY, leaving the decoder permanently unable to come up.
        stop()

        try {
            // Size the format from the stream's own SPS. A fixed 1920x1080 here is what
            // made anything larger fail to come up at all — the Windows sender captures
            // the monitor or virtual display at its native size, so 1440p and 4K are
            // routine, while the Mac sender happened to stay at or below 1080p.
            val hevc = streamIsHevc == true
            val mime = if (hevc) MIME_HEVC else MIME_AVC
            // SpsParser reads H.264 only. HEVC's SPS is a different structure, so use the
            // dimensions HevcSpsParser recovered, then the last known picture size (or
            // 1080p) and let the codec correct itself from csd-0 — MediaCodec reports the
            // real size in its output format, which publishVideoSize already picks up.
            val dims = if (hevc) {
                hevcSpsInfo?.let { SpsParser.Dimensions(it.width, it.height) }
                    ?: _videoSize.value?.let { SpsParser.Dimensions(it.first, it.second) }
            } else {
                SpsParser.parse(sps)
            }
            val codedWidth = dims?.width ?: 1920
            val codedHeight = dims?.height ?: 1080
            if (dims == null) {
                Log.w(TAG, "Could not read size from SPS; assuming ${codedWidth}x$codedHeight")
            } else {
                Log.i(TAG, "SPS reports ${codedWidth}x$codedHeight")
            }
            // Walk the ranked fallback order: hardware before software, tuned before plain,
            // and MediaCodec's MIME default as the very last resort. The tuned path is built
            // around Qualcomm (its vendor keys, an unthrottled operating rate, the dedicated
            // .low_latency decoder), and a chip that refuses any of it makes configure() or
            // start() throw. Once the plain setup is the one that works, later rebuilds skip
            // every tuned step (issue #63, a Kirin tablet).
            val ranked = chooseDecoders(mime)
            val attempts = buildDecoderAttemptOrder(ranked.map { it.candidate }, preferPlainDecoder)
            for (attempt in attempts) {
                val candidate = attempt.candidate
                val selected = candidate?.let { wanted ->
                    ranked.firstOrNull { it.candidate.name == wanted.name }
                }
                if (candidate != null && selected == null) continue
                val setup = if (attempt.plain) "plain" else "tuned"
                val kind = when {
                    candidate == null -> "default"
                    candidate.softwareOnly -> "software"
                    else -> "hardware"
                }
                val componentName = candidate?.name ?: "default"
                Log.i(TAG, "Trying decoder $componentName ($kind, $setup setup)")
                val decoder = startDecoder(
                    mime, hevc, sps, pps, codedWidth, codedHeight, outputSurface, attempt.plain, selected
                )
                if (decoder != null) {
                    codec = decoder
                    isConfigured = true
                    isStarted = true
                    activeCodecFps = expectedFps
                    _hdrActive.value = hevcSpsInfo?.isHdr == true
                    lastRenderNs = 0
                    lastLoggedOutputFormat = null
                    if (attempt.plain && !preferPlainDecoder) {
                        Log.w(TAG, "Tuned decoder setup refused; running with the plain one")
                        preferPlainDecoder = true
                    }
                    Log.d(
                        TAG,
                        "Decoder started: component=$componentName kind=$kind setup=$setup " +
                            "at ${expectedFps}Hz"
                    )
                    startDecoderLoop()
                    startDrainLoop()
                    return
                }
            }
            codec = null
            isConfigured = false
            isStarted = false
            activeCodecFps = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare codec", e)
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            codec = null
            isConfigured = false
            isStarted = false
            activeCodecFps = null
        }
    }

    /**
     * Set after the tuned setup has been refused once, so reconnects and surface changes
     * do not pay for a failing attempt every time. Lives as long as the decoder.
     */
    @Volatile private var preferPlainDecoder = false

    /**
     * Create, configure and start one decoder attempt.
     *
     * The instance is released here when any step throws, so a failed candidate never
     * consumes a codec slot.
     */
    private fun startDecoder(
        mime: String, hevc: Boolean, sps: ByteArray, pps: ByteArray,
        codedWidth: Int, codedHeight: Int, outputSurface: Surface,
        plain: Boolean, selected: SelectedCodec?
    ): MediaCodec? {
        var created: MediaCodec? = null
        return try {
            val format = buildFormat(mime, codedWidth, codedHeight, hevc, sps, pps, plain, selected)
            val decoder = if (selected != null) {
                MediaCodec.createByCodecName(selected.info.name)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            created = decoder
            // Vendor tuning keys differ per chip family (QTI, MediaTek, Exynos), and a
            // key the codec doesn't know is silently ignored. Log what this codec
            // actually accepts so tuning is based on the device, not on guesses.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    Log.i(TAG, "Vendor params of ${decoder.name}: ${decoder.supportedVendorParameters.sorted()}")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not list vendor params of ${decoder.name}", e)
                }
            }
            decoder.configure(format, outputSurface, null, 0)
            decoder.start()
            if (!plain && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    decoder.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1)
                    })
                } catch (e: Exception) {
                    Log.w(TAG, "Codec rejected runtime low-latency parameter", e)
                }
            }
            decoder
        } catch (e: Exception) {
            Log.e(
                TAG,
                "Failed to configure codec${if (plain) " (plain setup)" else " (tuned setup)"}" +
                    (selected?.let { " ${it.info.name}" } ?: ""),
                e
            )
            // The instance exists even when configure/start throws. Without releasing
            // it here, every failure permanently consumes a codec slot — which is how
            // a single bad attempt snowballs into NO_MEMORY on all later ones.
            try { created?.stop() } catch (_: Exception) {}
            try { created?.release() } catch (_: Exception) {}
            null
        }
    }

    private fun buildFormat(
        mime: String, codedWidth: Int, codedHeight: Int,
        hevc: Boolean, sps: ByteArray, pps: ByteArray, plain: Boolean,
        selected: SelectedCodec?
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, codedWidth, codedHeight)

        val startCode = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        if (hevc) {
            // HEVC wants one csd-0 holding VPS, SPS and PPS back to back — not the
            // csd-0/csd-1 split H.264 uses. Getting this wrong is a silent failure:
            // configure() succeeds and no picture ever appears.
            val vps = cachedVps ?: throw IllegalStateException("HEVC VPS missing")
            val csd = ByteBuffer.allocate(12 + vps.size + sps.size + pps.size)
            if (vps.isNotEmpty()) { csd.put(startCode); csd.put(vps) }
            csd.put(startCode); csd.put(sps)
            csd.put(startCode); csd.put(pps)
            csd.flip()
            format.setByteBuffer("csd-0", csd)
            configureHevcFormat(format)
        } else {
            val csd0 = ByteBuffer.allocate(4 + sps.size)
            csd0.put(startCode); csd0.put(sps); csd0.flip()
            format.setByteBuffer("csd-0", csd0)

            val csd1 = ByteBuffer.allocate(4 + pps.size)
            csd1.put(startCode); csd1.put(pps); csd1.flip()
            format.setByteBuffer("csd-1", csd1)
        }

        // Keyframes scale with resolution, and a frame larger than the input buffer
        // is dropped outright in feedDataToDecoder — at 1440p/4K a fixed 1MB ceiling
        // throws away exactly the IDR the decoder is waiting for, so the picture
        // never starts. Half a luma plane is comfortably above any real keyframe.
        // Kept in the plain setup too: it is a standard key, and without it a large
        // keyframe is lost whichever decoder is running.
        format.setInteger(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            maxOf(1_000_000, codedWidth * codedHeight / 2)
        )
        if (plain) return format

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger("vendor.low-latency.enable", 1)
        // Qualcomm's actual vendor key (the generic one above is a no-op on QTI parts).
        // Same set Moonlight uses for game-streaming latency.
        format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
        // Output frames in DECODE order, skipping the H.264 reorder buffer. Our encoder
        // sends no B-frames, but the SPS doesn't advertise zero reordering, so the
        // decoder reserves ~4 frames of DPB "just in case" — measured as ~130ms dwell.
        // Decode order == display order for this stream. Same key Moonlight uses.
        format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
        // Hint the codec to run at the stream's rate instead of pacing to a nominal
        // frame rate. Cloud-gaming/RTC apps use this to shave decoder dwell time.
        format.setFloat(MediaFormat.KEY_OPERATING_RATE, expectedFps.toFloat())
        format.setFloat(MediaFormat.KEY_FRAME_RATE, expectedFps.toFloat())
        if (selected?.lowLatencyFeature == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency, true)
        }
        return format
    }

    private fun configureHevcFormat(format: MediaFormat) {
        val info = hevcSpsInfo ?: return
        if (info.isMain10) {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            format.setInteger("bit-depth", info.bitDepthLuma)
        }
        info.colorPrimaries?.let { primaries ->
            when {
                primaries == 9 || primaries == 10 ->
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                primaries == 1 ->
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            }
        }
        info.transferCharacteristics?.let { transfer ->
            when (transfer) {
                16 -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                18 -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                1, 6, 13 -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
        info.fullRange?.let { fullRange ->
            format.setInteger(
                MediaFormat.KEY_COLOR_RANGE,
                if (fullRange) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED
            )
        }
    }

    private data class SelectedCodec(
        val info: MediaCodecInfo,
        val candidate: DecoderCandidate
    ) {
        val lowLatencyFeature: Boolean get() = candidate.lowLatencyFeature
    }

    private fun chooseDecoders(mime: String): List<SelectedCodec> {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, ignoreCase = true) } }
            .filterNot { it.name.contains(".secure", ignoreCase = true) }
            .mapNotNull { info ->
                val capabilities = try {
                    info.getCapabilitiesForType(mime)
                } catch (_: Exception) {
                    return@mapNotNull null
                }
                val candidate = DecoderCandidate(
                    name = info.name,
                    hardwareAccelerated = isHardware(info),
                    softwareOnly = isSoftware(info),
                    vendor = isVendor(info),
                    lowLatencyFeature = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                )
                candidate to info
            }
        return rankDecoderCandidates(candidates.map { it.first }).mapNotNull { winner ->
            candidates.firstOrNull { it.first.name == winner.name }?.let { (_, info) ->
                SelectedCodec(info, winner)
            }
        }
    }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            !info.name.startsWith("c2.android.", ignoreCase = true) &&
                !info.name.startsWith("omx.google.", ignoreCase = true)
        }

    private fun isSoftware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isSoftwareOnly
        } else {
            info.name.startsWith("c2.android.", ignoreCase = true) ||
                info.name.startsWith("omx.google.", ignoreCase = true)
        }

    private fun isVendor(info: MediaCodecInfo): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isVendor

    private fun startDecoderLoop() {
        decoderJob?.cancel()
        val decoder = codec ?: return

        // Input thread: takes frames in order from queue and feeds to MediaCodec.
        // Blocking take() means no polling, no dropped frames — matches scrcpy's approach.
        decoderJob = scope.launch(Dispatchers.IO) {
            while (isActive && isStarted && codec === decoder) {
                val frame = frameQueue.poll(10, TimeUnit.MILLISECONDS) ?: continue
                try {
                    feedDataToDecoder(decoder, frame.annexB, frame.ptsUs)
                } catch (e: Exception) {
                    if (!isActive || !isStarted || codec !== decoder) break
                    Log.e(TAG, "Decoder loop error", e)
                }
            }
        }
    }

    private fun startDrainLoop() {
        drainJob?.cancel()
        framesFed.set(0)
        framesRendered.set(0)
        framesDropped.set(0)
        synchronized(feedTimesLock) { feedTimesNs.clear() }

        val decoder = codec ?: return

        // Output thread: renders decoded frames immediately
        drainJob = scope.launch {
            // Dwell accumulators belong to this coroutine alone — nothing else reads or
            // writes them, so they don't need to be shared fields.
            var framesDwellCount = 0L
            var dwellTotalUs = 0L
            var dwellMaxUs = 0L
            var lastStatsTime = System.currentTimeMillis()
            val bufferInfo = MediaCodec.BufferInfo()
            while (isActive && isStarted && codec === decoder) {
                try {
                    val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 8_000)
                    when {
                        outputIndex >= 0 -> {
                            val feedNs = synchronized(feedTimesLock) {
                                feedTimesNs.remove(bufferInfo.presentationTimeUs)
                            }
                            if (feedNs != null) {
                                val dwellUs = (System.nanoTime() - feedNs) / 1000
                                framesDwellCount++
                                dwellTotalUs += dwellUs
                                dwellMaxUs = maxOf(dwellMaxUs, dwellUs)
                            }
                            // An explicit "now" present time instead of the default (frame PTS):
                            // measured on the Tab S10 Ultra, decoded→on-screen median 21.0 vs 22.2 ms
                            // with the same p90 and frame rate. Small, but free.
                            decoder.releaseOutputBuffer(outputIndex, System.nanoTime())
                            framesRendered.incrementAndGet()
                            lastRenderNs = System.nanoTime()
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outputFormat = decoder.outputFormat
                            inspectOutputFormat(outputFormat)
                            publishVideoSize(outputFormat)
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastStatsTime >= 1000) {
                        val dwellAvgUs = if (framesDwellCount > 0) dwellTotalUs / framesDwellCount else 0
                        Log.d("BCStats", "Stats: fed=${framesFed.get()} rendered=${framesRendered.get()} dropped=${framesDropped.get()} queued=${frameQueue.size} dwellAvgUs=$dwellAvgUs dwellMaxUs=$dwellMaxUs")
                        framesDwellCount = 0
                        dwellTotalUs = 0
                        dwellMaxUs = 0
                        lastStatsTime = now
                    }
                } catch (e: MediaCodec.CodecException) {
                    if (!isActive || !isStarted || codec !== decoder) break
                    Log.e(TAG, "Codec error in drain loop", e)
                    if (!e.isRecoverable) { resetCodec(); break }
                } catch (e: Exception) {
                    if (!isActive || !isStarted || codec !== decoder) break
                    Log.e(TAG, "Drain loop error", e)
                }
            }
        }
    }

    /**
     * Read HDR signalling out of the codec's output format.
     *
     * The output format is the decoder's own verdict on what it is producing, so it can
     * override the SPS-based guess (the SPS may have no VUI at all). An explicit SDR
     * transfer wins over a stale HEVC SPS flag after a codec switch.
     */
    private fun inspectOutputFormat(format: MediaFormat) {
        val outputFormat = format.toString()
        if (outputFormat == lastLoggedOutputFormat) return
        val colorStandard = formatInt(format, MediaFormat.KEY_COLOR_STANDARD)
        val colorTransfer = formatInt(format, MediaFormat.KEY_COLOR_TRANSFER)
        val colorRange = formatInt(format, MediaFormat.KEY_COLOR_RANGE)
        val hasStaticHdr = try {
            format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO) &&
                (format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.remaining() ?: 0) > 0
        } catch (_: Exception) {
            false
        }
        val hasHdrTransfer = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
            colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
        val hasExplicitSdrTransfer = colorTransfer != null && colorTransfer != 0 && !hasHdrTransfer
        _hdrActive.value = if (hasExplicitSdrTransfer) {
            false
        } else {
            hasStaticHdr || hasHdrTransfer || hevcSpsInfo?.isHdr == true
        }
        Log.d(
            TAG,
            "Output format changed: color-standard=${colorStandard ?: "unset"} " +
                "transfer=${colorTransfer ?: "unset"} range=${colorRange ?: "unset"} " +
                "main10=${hevcSpsInfo?.isMain10 == true} hdr=${_hdrActive.value}"
        )
        lastLoggedOutputFormat = outputFormat
    }

    private fun formatInt(format: MediaFormat, key: String): Int? = try {
        if (format.containsKey(key)) format.getInteger(key) else null
    } catch (_: Exception) {
        null
    }

    /**
     * Read the real picture size out of the output format.
     *
     * KEY_WIDTH/KEY_HEIGHT are the padded, macroblock-aligned buffer dimensions —
     * 1080 rounds up to 1088 on plenty of decoders. The crop rectangle is the part
     * that is actually meant to be shown, so prefer it when present, or the aspect
     * ratio comes out slightly wrong and the picture sits a few pixels off.
     */
    private fun publishVideoSize(format: MediaFormat) {
        try {
            val hasCrop = format.containsKey("crop-left") && format.containsKey("crop-right") &&
                    format.containsKey("crop-top") && format.containsKey("crop-bottom")
            val width = if (hasCrop) {
                format.getInteger("crop-right") - format.getInteger("crop-left") + 1
            } else {
                format.getInteger(MediaFormat.KEY_WIDTH)
            }
            val height = if (hasCrop) {
                format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
            } else {
                format.getInteger(MediaFormat.KEY_HEIGHT)
            }
            if (width > 0 && height > 0) {
                _videoSize.value = width to height
                Log.i(TAG, "Video size ${width}x$height")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read video size from output format", e)
        }
    }

    private fun feedDataToDecoder(decoder: MediaCodec, data: ByteArray, ptsUs: Long) {
        var inputIndex: Int
        do {
            if (!isStarted || codec !== decoder) return
            inputIndex = decoder.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
        } while (inputIndex < 0 && isStarted && codec === decoder)
        if (!isStarted || codec !== decoder) return
        if (inputIndex >= 0) {
            val inputBuffer = decoder.getInputBuffer(inputIndex) ?: run {
                framesDropped.incrementAndGet()
                awaitingKeyframe = true
                requestKeyframeIfNeeded()
                return
            }
            inputBuffer.clear()

            if (data.size > inputBuffer.capacity()) {
                Log.w(TAG, "Frame too large: ${data.size} > ${inputBuffer.capacity()}")
                framesDropped.incrementAndGet()
                awaitingKeyframe = true
                try {
                    decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                } catch (e: Exception) {
                    requestKeyframeIfNeeded()
                    throw e
                }
                requestKeyframeIfNeeded()
                return
            }

            inputBuffer.put(data)
            try {
                decoder.queueInputBuffer(inputIndex, 0, data.size, ptsUs, 0)
            } catch (e: Exception) {
                framesDropped.incrementAndGet()
                awaitingKeyframe = true
                requestKeyframeIfNeeded()
                throw e
            }
            framesFed.incrementAndGet()
            synchronized(feedTimesLock) {
                feedTimesNs[ptsUs] = System.nanoTime()
                while (feedTimesNs.size > 2048) feedTimesNs.pollFirstEntry()
            }
        }
    }

    private var lastKeyframeRequestTime: Long = 0

    fun requestKeyframeIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestTime > 500) {
            lastKeyframeRequestTime = now
            onKeyframeNeeded?.invoke()
        }
    }

    private fun resetCodec() {
        synchronized(this) {
            resetCodecLocked()
        }
        onKeyframeNeeded?.invoke()
    }

    private fun resetCodecLocked() {
        Log.d(TAG, "Resetting codec")
        stop()
        isConfigured = false
        cachedSps = null
        cachedPps = null
        cachedVps = null
        hevcSpsInfo = null
        streamIsHevc = null
        _hdrActive.value = false
    }

    @Synchronized
    fun stop() {
        isStarted = false
        isConfigured = false
        activeCodecFps = null
        awaitingKeyframe = true
        _hdrActive.value = false
        val decoder = codec
        codec = null
        decoderJob?.cancel()
        decoderJob = null
        drainJob?.cancel()
        drainJob = null
        frameQueue.clear()
        synchronized(feedTimesLock) { feedTimesNs.clear() }

        try {
            decoder?.stop()
            decoder?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping codec", e)
        }
        lastRenderNs = 0
    }

    fun destroy() {
        stop()
        scope.cancel()
    }
}
