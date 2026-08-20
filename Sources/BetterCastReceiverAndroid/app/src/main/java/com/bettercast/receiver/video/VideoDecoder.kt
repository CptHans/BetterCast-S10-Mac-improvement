package com.bettercast.receiver.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Low-latency HEVC decoder using ordered queue buffer (scrcpy-style).
 *
 * Network thread enqueues every frame — no encoded frames are ever dropped,
 * preserving the HEVC reference chain over bursty WiFi connections.
 * Decoder thread takes frames in order and feeds them to MediaCodec.
 * Output thread renders decoded frames immediately (latest wins at display).
 */
class VideoDecoder {

    companion object {
        private const val TAG = "VideoDecoder"
        private const val MIME_TYPE = "video/hevc"
        private const val INPUT_DEQUEUE_TIMEOUT_US = 8_000L
    }

    private data class FrameData(val annexB: ByteArray, val ptsUs: Long)

    @Volatile private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var isConfigured = false
    @Volatile private var isStarted = false
    @Volatile private var expectedFps = 120
    @Volatile private var activeCodecFps: Int? = null

    private var cachedVps: ByteArray? = null
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null

    private var framesDecoded: Long = 0
    private var framesRendered: Long = 0
    private var framesDropped: Long = 0
    private var framesFed: Long = 0
    private var framesDwellCount: Long = 0
    private var dwellTotalUs: Long = 0
    private var dwellMaxUs: Long = 0
    private var lastStatsTime: Long = 0

    var onKeyframeNeeded: (() -> Unit)? = null

    @Synchronized
    fun setExpectedFps(fps: Int) {
        expectedFps = fps
        val configuredFps = activeCodecFps
        if (configuredFps != null && configuredFps != fps && surface != null &&
            cachedVps != null && cachedSps != null && cachedPps != null) {
            Log.i(TAG, "Reconfiguring decoder from ${configuredFps}Hz to ${fps}Hz")
            stop()
            configureCodec(cachedVps!!, cachedSps!!, cachedPps!!)
            onKeyframeNeeded?.invoke()
        }
        Log.i(TAG, "Expected stream FPS set to ${fps}Hz")
    }

    private val frameQueue = LinkedBlockingQueue<FrameData>()
    private var decoderJob: Job? = null
    private var drainJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var lastRenderNs: Long = 0
    private val feedTimesNs = java.util.TreeMap<Long, Long>()
    private val feedTimesLock = Any()
    private var lastLoggedOutputFormat: String? = null

    fun setSurface(surface: Surface?) {
        val oldSurface = this.surface
        this.surface = surface
        if (surface != null && cachedVps != null && cachedSps != null && cachedPps != null && !isConfigured) {
            configureCodec(cachedVps!!, cachedSps!!, cachedPps!!)
            // IDR frame likely arrived before surface was ready — request new one
            onKeyframeNeeded?.invoke()
        } else if (surface != null && isConfigured && isStarted && codec != null && surface !== oldSurface) {
            // Surface changed (e.g. orientation flip) — switch codec output surface
            try {
                codec?.setOutputSurface(surface)
                Log.d(TAG, "Switched codec output to new surface")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch surface, resetting codec", e)
                stop()
                configureCodec(cachedVps!!, cachedSps!!, cachedPps!!)
                onKeyframeNeeded?.invoke()
            }
        }
    }

    private var receiveCount = 0L

    fun onFrameData(frameData: ByteArray) {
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

        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val frameNalus = mutableListOf<ByteArray>()

        for (nalu in nalus) {
            if (nalu.isEmpty()) continue
            val naluType = (nalu[0].toInt() and 0x7E) shr 1

            when (naluType) {
                32 -> { vps = nalu; cachedVps = nalu }
                33 -> { sps = nalu; cachedSps = nalu }
                34 -> { pps = nalu; cachedPps = nalu }
                in 0..31 -> { frameNalus.add(nalu) }
            }
        }

        if (!isConfigured && cachedVps != null && cachedSps != null && cachedPps != null && surface != null) {
            configureCodec(cachedVps!!, cachedSps!!, cachedPps!!)
        }

        if (isStarted && frameNalus.isNotEmpty()) {
            val isIrap = frameNalus.any { ((it[0].toInt() and 0x7E) shr 1) in 16..23 }
            val annexBData = toAnnexB(
                if (isIrap) vps ?: cachedVps else vps,
                if (isIrap) sps ?: cachedSps else sps,
                if (isIrap) pps ?: cachedPps else pps,
                frameNalus
            )
            frameQueue.put(FrameData(annexBData, ptsUs))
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

    private fun toAnnexB(vps: ByteArray?, sps: ByteArray?, pps: ByteArray?, frameNalus: List<ByteArray>): ByteArray {
        val startCode = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        var totalSize = 0

        if (vps != null) totalSize += 4 + vps.size
        if (sps != null) totalSize += 4 + sps.size
        if (pps != null) totalSize += 4 + pps.size
        for (nalu in frameNalus) totalSize += 4 + nalu.size

        val result = ByteArray(totalSize)
        var offset = 0

        if (vps != null) {
            System.arraycopy(startCode, 0, result, offset, 4); offset += 4
            System.arraycopy(vps, 0, result, offset, vps.size); offset += vps.size
        }
        if (sps != null) {
            System.arraycopy(startCode, 0, result, offset, 4); offset += 4
            System.arraycopy(sps, 0, result, offset, sps.size); offset += sps.size
        }
        if (pps != null) {
            System.arraycopy(startCode, 0, result, offset, 4); offset += 4
            System.arraycopy(pps, 0, result, offset, pps.size); offset += pps.size
        }
        for (nalu in frameNalus) {
            System.arraycopy(startCode, 0, result, offset, 4); offset += 4
            System.arraycopy(nalu, 0, result, offset, nalu.size); offset += nalu.size
        }

        return result
    }

    @Synchronized
    private fun configureCodec(vps: ByteArray, sps: ByteArray, pps: ByteArray) {
        try {
            val format = MediaFormat.createVideoFormat(MIME_TYPE, 2880, 1800)

            val startCode = byteArrayOf(0x00, 0x00, 0x00, 0x01)
            val csd0 = ByteBuffer.allocate(12 + vps.size + sps.size + pps.size)
            csd0.put(startCode); csd0.put(vps)
            csd0.put(startCode); csd0.put(sps)
            csd0.put(startCode); csd0.put(pps)
            csd0.flip()
            format.setByteBuffer("csd-0", csd0)

            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8 * 1024 * 1024)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            val configuredFps = expectedFps.toFloat()
            format.setFloat(MediaFormat.KEY_OPERATING_RATE, configuredFps)
            format.setFloat(MediaFormat.KEY_FRAME_RATE, configuredFps)

            val selected = chooseDecoder()
            val decoder = if (selected == null) MediaCodec.createDecoderByType(MIME_TYPE)
            else MediaCodec.createByCodecName(selected.info.name)
            if (selected?.lowLatencyFeature == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency, true)
            }
            decoder.configure(format, surface, null, 0)
            decoder.start()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    decoder.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1)
                    })
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Codec does not accept runtime low-latency parameter", e)
                } catch (e: MediaCodec.CodecException) {
                    Log.w(TAG, "Codec rejected runtime low-latency parameter", e)
                }
            }

            codec = decoder
            isConfigured = true
            isStarted = true
            activeCodecFps = expectedFps
            lastRenderNs = 0

            Log.d(TAG, "Codec configured and started: ${selected?.info?.name ?: "default"} at ${configuredFps}Hz")
            startDecoderLoop()
            startDrainLoop()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure codec", e)
            isConfigured = false
            isStarted = false
        }
    }

    private data class SelectedCodec(val info: MediaCodecInfo, val lowLatencyFeature: Boolean)

    private fun chooseDecoder(): SelectedCodec? {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { type -> type.equals(MIME_TYPE, true) } }
            .filterNot { it.name.contains("secure", true) }
            .mapNotNull { info ->
                val caps = try { info.getCapabilitiesForType(MIME_TYPE) } catch (_: Exception) { return@mapNotNull null }
                val low = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                DecoderCandidate(info.name, isHardware(info), isSoftware(info), isVendor(info), low)
                    .let { it to info }
            }
        val ranked = rankDecoderCandidates(candidates.map { it.first })
        val winner = ranked.firstOrNull { it.name.equals("c2.mtk.hevc.decoder.lowlatency", true) }
            ?: ranked.firstOrNull() ?: return null
        Log.i(TAG, "Selected codec=${winner.name} hardware=${winner.hardwareAccelerated} software=${winner.softwareOnly} vendor=${winner.vendor} lowLatencyFeature=${winner.lowLatencyFeature}")
        return SelectedCodec(candidates.first { it.first.name == winner.name }.second, winner.lowLatencyFeature)
    }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isHardwareAccelerated ||
            (!info.name.startsWith("c2.android.") && !info.name.startsWith("omx.google."))
    private fun isSoftware(info: MediaCodecInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isSoftwareOnly ||
            info.name.startsWith("c2.android.") || info.name.startsWith("omx.google.")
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
        lastStatsTime = System.currentTimeMillis()
        framesDecoded = 0
        framesFed = 0
        framesRendered = 0
        framesDropped = 0
        framesDwellCount = 0
        dwellTotalUs = 0
        dwellMaxUs = 0
        synchronized(feedTimesLock) { feedTimesNs.clear() }

        val decoder = codec ?: return

        // Output thread: renders decoded frames immediately
        drainJob = scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isActive && isStarted && codec === decoder) {
                try {
                    val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 8_000)
                    when {
                        outputIndex >= 0 -> {
                            val outputPts = bufferInfo.presentationTimeUs
                            val feedNs = synchronized(feedTimesLock) { feedTimesNs.remove(outputPts) }
                            if (feedNs != null) {
                                val dwellUs = (System.nanoTime() - feedNs) / 1000
                                framesDwellCount++
                                dwellTotalUs += dwellUs
                                dwellMaxUs = maxOf(dwellMaxUs, dwellUs)
                            }
                            decoder.releaseOutputBuffer(outputIndex, true)
                            framesRendered++
                            lastRenderNs = System.nanoTime()
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outputMediaFormat = decoder.outputFormat
                            val outputFormat = outputMediaFormat.toString()
                            if (outputFormat != lastLoggedOutputFormat) {
                                val colorStandard = if (outputMediaFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                    outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                                } else null
                                val colorTransfer = if (outputMediaFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                                    outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                                } else null
                                val colorRange = if (outputMediaFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                                    outputMediaFormat.getInteger(MediaFormat.KEY_COLOR_RANGE)
                                } else null
                                val isWideGamut = colorStandard == MediaFormat.COLOR_STANDARD_BT2020
                                val isHdr = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                                    colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
                                Log.d(
                                    TAG,
                                    "Output format changed: color-standard=${colorStandard ?: "unset"} " +
                                        "transfer=${colorTransfer ?: "unset"} range=${colorRange ?: "unset"} " +
                                        "android-wide-gamut=$isWideGamut hdr=$isHdr"
                                )
                                lastLoggedOutputFormat = outputFormat
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastStatsTime >= 5000) {
                        val avg = if (framesDwellCount == 0L) 0 else dwellTotalUs / framesDwellCount
                        Log.d(TAG, "Stats: fed=$framesFed rendered=$framesRendered dropped=$framesDropped queued=${frameQueue.size} dwellAvgUs=$avg dwellMaxUs=$dwellMaxUs")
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

    private fun feedDataToDecoder(decoder: MediaCodec, data: ByteArray, ptsUs: Long) {
        var inputIndex: Int
        do {
            if (!isStarted || codec !== decoder) return
            inputIndex = decoder.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
        } while (inputIndex < 0 && isStarted && codec === decoder)
        if (!isStarted || codec !== decoder) return
        if (inputIndex >= 0) {
            val inputBuffer = decoder.getInputBuffer(inputIndex) ?: return
            inputBuffer.clear()

            if (data.size > inputBuffer.capacity()) {
                Log.w(TAG, "Frame too large: ${data.size} > ${inputBuffer.capacity()}")
                decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                framesDropped++
                requestKeyframeIfNeeded()
                return
            }

            inputBuffer.put(data)
            decoder.queueInputBuffer(inputIndex, 0, data.size, ptsUs, 0)
            framesDecoded++
            framesFed++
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
        Log.d(TAG, "Resetting codec")
        stop()
        isConfigured = false
        cachedVps = null
        cachedSps = null
        cachedPps = null
        onKeyframeNeeded?.invoke()
    }

    fun stop() {
        isStarted = false
        isConfigured = false
        activeCodecFps = null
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
