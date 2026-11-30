package com.bettercast.receiver.bench

import android.app.Activity
import android.graphics.Color
import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bettercast.receiver.video.DecoderCandidate
import com.bettercast.receiver.video.FrameDump
import com.bettercast.receiver.video.HevcSpsParser
import com.bettercast.receiver.video.SpsParser
import com.bettercast.receiver.video.rankDecoderCandidates
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Replays a capture made by [FrameDump] through the same decoder the live path picks,
 * to answer one question: is the ~9.3 ms queueInputBuffer -> dequeueOutputBuffer dwell
 * on `c2.mtk.hevc.decoder.lowlatency` decode time, or time spent waiting for output
 * buffers that the display still holds?
 *
 * Four passes over the whole dump, each with a fresh codec:
 *
 *  - A: ByteBuffer output (`surface = null`), paced at 120 fps. No display consumer at
 *       all, so a dequeue can only be waiting on the codec itself.
 *  - B: same as A, unpaced. Also gives the decoder's raw throughput.
 *  - C: Surface output to a PRIVATE ImageReader drained on a handler thread, paced at
 *       120 fps. Buffers are closed as soon as they arrive, so this is close to A but
 *       goes through SurfaceFlinger-free surface plumbing.
 *  - D: Surface output to the full-screen SurfaceView below, paced at 120 fps, with
 *       Surface.setFrameRate(120). This is the live configuration: buffers come back
 *       only after the display has presented them, so dwell includes display hold time.
 *
 * Comparing D with A separates decode time from display wait.
 *
 * Debug builds only. Run:
 *   adb shell am start -n com.bettercast.receiver.cm/com.bettercast.receiver.bench.DecodeBenchActivity
 */
class DecodeBenchActivity : Activity() {

    companion object {
        private const val TAG = "BCBench"
        private const val MIME_HEVC = "video/hevc"
        private const val MIME_AVC = "video/avc"
        private const val LOWLATENCY_NAME = "c2.mtk.hevc.decoder.lowlatency"
        private const val DUMP_FILE = "dump.bin"
        private const val RESULT_FILE = "bench.txt"
        private const val PACED_FRAME_NS = 8_333_333L
        private const val INPUT_DEQUEUE_TIMEOUT_US = 8_000L
        private const val DRAIN_TIMEOUT_US = 5_000L
        private const val SURFACE_WAIT_SECONDS = 15L
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var statusView: TextView
    private val surfaceReady = CountDownLatch(1)

    @Volatile private var benchSurface: Surface? = null

    private val lines = ArrayList<String>()
    private val linesLock = Any()
    private val results = LinkedHashMap<String, Result>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Same switch the debug FilesDirProvider sets, repeated here so the bench also
        // knows where the dump and bench.txt live.
        FrameDump.dir = filesDir

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xB0000000.toInt())
            textSize = 13f
            setPadding(24, 24, 24, 24)
            text = "BC bench: waiting for dump.bin"
        }
        val scroll = ScrollView(this).apply {
            addView(statusView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
            setBackgroundColor(0x40000000)
        }
        root.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                720,
                Gravity.BOTTOM
            )
        )
        setContentView(root)

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                benchSurface = holder.surface
                surfaceReady.countDown()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                benchSurface = null
            }
        })

        Thread({ runAll() }, "bc-bench").apply { start() }
    }

    // ---- orchestration ------------------------------------------------------

    private fun runAll() {
        try {
            val dumpFile = File(filesDir, DUMP_FILE)
            if (!dumpFile.exists()) {
                finishWithError("no ${dumpFile.absolutePath}; create bc_dump and stream first")
                return
            }

            val dump = readDump(dumpFile)
            val params = scanParams(dump.records)
            if (dump.records.isEmpty() || params == null) {
                finishWithError("dump.bin has ${dump.records.size} records but no decodable access unit")
                return
            }

            val mime = if (params.hevc) MIME_HEVC else MIME_AVC
            val selected = pickDecoder(mime, params.hevc)
            val decoderName = selected.name ?: "MediaCodec default ($mime)"

            clearResultFile()
            emit(
                "decoder=$decoderName lowLatencyFeature=${selected.lowLatencyFeature} " +
                    "dumpFrames=${dump.records.size} dumpBytes=${dump.bytes} " +
                    "size=${params.width}x${params.height} paced=120fps"
            )
            Log.i(TAG, "decoder=$decoderName dumpFrames=${dump.records.size} " +
                "size=${params.width}x${params.height}")

            runModeSafe("A", selected, null, paced = true, dump = dump, params = params)
            runModeSafe("B", selected, null, paced = false, dump = dump, params = params)

            runImageReaderMode(dump, params, selected)

            if (!surfaceReady.await(SURFACE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                emit("mode=D error=no SurfaceView after ${SURFACE_WAIT_SECONDS}s")
                return
            }
            val surface = benchSurface ?: run {
                emit("mode=D error=surface is null")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    surface.setFrameRate(
                        120f,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "setFrameRate(120) failed", e)
                }
            }
            runModeSafe("D", selected, surface, paced = true, dump = dump, params = params)

            emit("note A=bytebuffer(no display consumer) C=imagereader D=onscreen-SurfaceView")

            // The split this bench exists for: A sees only the codec, D is the live
            // configuration where the display holds output buffers until it presents them.
            val plainResult = results["A"]
            val liveResult = results["D"]
            if (plainResult != null && liveResult != null) {
                val holdMs = liveResult.p50 - plainResult.p50
                emit(
                    "split pureDecodeP50=${ms(plainResult.p50)}ms " +
                        "liveSurfaceP50=${ms(liveResult.p50)}ms " +
                        "displayHoldP50=${ms(holdMs)}ms"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "bench failed", e)
            finishWithError("bench failed: ${e.message}")
        }
    }

    private fun runModeSafe(
        label: String,
        selected: Selected,
        surface: Surface?,
        paced: Boolean,
        dump: Dump,
        params: Params
    ) {
        val result = try {
            runMode(label, selected, surface, paced, dump, params)
        } catch (e: Exception) {
            Log.e(TAG, "mode $label failed", e)
            emit("mode=$label error=${e.javaClass.simpleName}: ${e.message}")
            return
        }
        results[label] = result
        val line = formatResult(result)
        emit(line)
        Log.i(TAG, line)
    }

    private fun runImageReaderMode(dump: Dump, params: Params, selected: Selected) {
        var reader: ImageReader? = null
        var thread: HandlerThread? = null
        try {
            reader = ImageReader.newInstance(params.width, params.height, ImageFormat.PRIVATE, 3)
            thread = HandlerThread("bc-imagereader").apply { start() }
            reader.setOnImageAvailableListener({ r ->
                // The whole point: make the buffer available again immediately, so the
                // codec is never waiting on a consumer that is slow or holding frames.
                try {
                    r.acquireLatestImage()?.close()
                } catch (_: Exception) {
                }
            }, Handler(thread.looper))

            runModeSafe("C", selected, reader.surface, paced = true, dump = dump, params = params)
        } catch (e: Exception) {
            Log.e(TAG, "mode C failed", e)
            emit("mode=C error=${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { reader?.close() } catch (_: Exception) {}
            thread?.quitSafely()
        }
    }

    // ---- one mode -----------------------------------------------------------

    private fun runMode(
        label: String,
        selected: Selected,
        outputSurface: Surface?,
        paced: Boolean,
        dump: Dump,
        params: Params
    ): Result {
        val mime = if (params.hevc) MIME_HEVC else MIME_AVC
        val render = outputSurface != null

        var codec: MediaCodec? = null
        var plain = false

        fun open(setupPlain: Boolean) {
            val instance = if (selected.name != null) {
                MediaCodec.createByCodecName(selected.name)
            } else {
                MediaCodec.createDecoderByType(mime)
            }
            try {
                instance.configure(
                    buildFormat(mime, params, setupPlain, selected.lowLatencyFeature),
                    outputSurface,
                    null,
                    0
                )
                instance.start()
            } catch (e: Exception) {
                try { instance.release() } catch (_: Exception) {}
                throw e
            }
            codec = instance
            plain = setupPlain
        }

        try {
            open(false)
        } catch (e: Exception) {
            Log.w(TAG, "mode $label: tuned setup refused, retrying plain", e)
            open(true)
        }

        val decoder = codec ?: throw IllegalStateException("codec is null")
        if (!plain && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                decoder.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1)
                })
            } catch (e: Exception) {
                Log.w(TAG, "mode $label: runtime low-latency parameter rejected", e)
            }
        }

        val feedNs = ConcurrentHashMap<Long, Long>()
        val dwells = ArrayList<Long>(dump.records.size)
        val outputs = AtomicInteger(0)
        val lastOutputNs = AtomicLong(0)
        val running = AtomicBoolean(true)
        val bufferInfo = MediaCodec.BufferInfo()

        val drainThread = Thread({
            while (running.get()) {
                val index = try {
                    decoder.dequeueOutputBuffer(bufferInfo, DRAIN_TIMEOUT_US)
                } catch (e: Exception) {
                    if (running.get()) Log.w(TAG, "mode $label: drain failed", e)
                    break
                }
                if (index >= 0) {
                    val queuedNs = feedNs.remove(bufferInfo.presentationTimeUs)
                    if (queuedNs != null) {
                        val dwellUs = (System.nanoTime() - queuedNs) / 1000
                        synchronized(dwells) { dwells.add(dwellUs) }
                    }
                    try {
                        decoder.releaseOutputBuffer(index, render)
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "mode $label: release failed", e)
                        break
                    }
                    lastOutputNs.set(System.nanoTime())
                    outputs.incrementAndGet()
                }
            }
        }, "bc-drain-$label")
        drainThread.start()

        var fed = 0
        val builder = AuBuilder(params.hevc)
        val startNs = System.nanoTime()
        var nextNs = startNs

        try {
            for (frame in dump.records) {
                if (!running.get()) break
                val annexB = builder.build(frame) ?: continue
                if (paced) {
                    nextNs += PACED_FRAME_NS
                    sleepUntil(nextNs)
                }
                val ptsUs = ByteBuffer.wrap(frame, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long / 1000
                val inputIndex = dequeueInput(decoder, running)
                if (inputIndex < 0) break
                val input = decoder.getInputBuffer(inputIndex)
                if (input == null) {
                    decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    continue
                }
                input.clear()
                if (annexB.size > input.capacity()) {
                    Log.w(TAG, "mode $label: frame ${annexB.size}B > input ${input.capacity()}B, skipped")
                    decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    continue
                }
                input.put(annexB)
                decoder.queueInputBuffer(inputIndex, 0, annexB.size, ptsUs, 0)
                feedNs[ptsUs] = System.nanoTime()
                fed++
            }

            // Let the tail drain so every queued frame gets its dequeue timestamp.
            val deadline = System.nanoTime() + 3_000_000_000L
            while (fed > 0 && outputs.get() < fed && System.nanoTime() < deadline) {
                Thread.sleep(2)
            }
        } finally {
            running.set(false)
            drainThread.join(2_000)
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
        }

        val endNs = if (lastOutputNs.get() > startNs) lastOutputNs.get() else System.nanoTime()
        val seconds = maxOf((endNs - startNs).toDouble() / 1e9, 0.000001)
        val snapshot = synchronized(dwells) { dwells.toLongArray() }
        snapshot.sort()

        return Result(
            mode = label,
            frames = snapshot.size,
            p50 = percentileMs(snapshot, 50.0),
            p90 = percentileMs(snapshot, 90.0),
            p99 = percentileMs(snapshot, 99.0),
            max = percentileMs(snapshot, 100.0),
            throughput = if (!paced && snapshot.isNotEmpty()) fed / seconds else null
        )
    }

    private fun dequeueInput(codec: MediaCodec, running: AtomicBoolean): Int {
        var attempts = 0
        while (running.get() && attempts < 1000) {
            attempts++
            val index = codec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
            if (index >= 0) return index
        }
        return -1
    }

    private fun sleepUntil(targetNs: Long) {
        while (true) {
            val remaining = targetNs - System.nanoTime()
            if (remaining <= 0) return
            try {
                Thread.sleep(remaining / 1_000_000, (remaining % 1_000_000).toInt())
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    // ---- format, copied key for key from VideoDecoder.buildFormat ------------

    private fun buildFormat(
        mime: String,
        params: Params,
        plain: Boolean,
        lowLatencyFeature: Boolean
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, params.width, params.height)
        val startCode = byteArrayOf(0x00, 0x00, 0x00, 0x01)

        if (params.hevc) {
            val vps = params.vps ?: throw IllegalStateException("HEVC VPS missing")
            val csd = ByteBuffer.allocate(12 + vps.size + params.sps.size + params.pps.size)
            if (vps.isNotEmpty()) { csd.put(startCode); csd.put(vps) }
            csd.put(startCode); csd.put(params.sps)
            csd.put(startCode); csd.put(params.pps)
            csd.flip()
            format.setByteBuffer("csd-0", csd)
            configureHevcFormat(format, params.sps)
        } else {
            val csd0 = ByteBuffer.allocate(4 + params.sps.size)
            csd0.put(startCode); csd0.put(params.sps); csd0.flip()
            format.setByteBuffer("csd-0", csd0)

            val csd1 = ByteBuffer.allocate(4 + params.pps.size)
            csd1.put(startCode); csd1.put(params.pps); csd1.flip()
            format.setByteBuffer("csd-1", csd1)
        }

        format.setInteger(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            maxOf(1_000_000, params.width * params.height / 2)
        )
        if (plain) return format

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger("vendor.low-latency.enable", 1)
        format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
        format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
        format.setFloat(MediaFormat.KEY_OPERATING_RATE, 120f)
        format.setFloat(MediaFormat.KEY_FRAME_RATE, 120f)
        if (lowLatencyFeature && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency, true)
        }
        return format
    }

    private fun configureHevcFormat(format: MediaFormat, sps: ByteArray) {
        val info = HevcSpsParser.parse(sps) ?: return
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

    // ---- decoder selection, same ranking as the live path -------------------

    private data class Selected(val name: String?, val lowLatencyFeature: Boolean)

    private fun pickDecoder(mime: String, hevc: Boolean): Selected {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
            .filterNot { it.name.contains(".secure", ignoreCase = true) }

        val candidates = ArrayList<Pair<DecoderCandidate, MediaCodecInfo>>()
        for (info in infos) {
            val capabilities = try {
                info.getCapabilitiesForType(mime)
            } catch (_: Exception) {
                continue
            }
            val candidate = DecoderCandidate(
                name = info.name,
                hardwareAccelerated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !info.name.startsWith("c2.android.", true) &&
                        !info.name.startsWith("omx.google.", true)
                },
                softwareOnly = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("c2.android.", true) ||
                        info.name.startsWith("omx.google.", true)
                },
                vendor = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isVendor,
                lowLatencyFeature = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            )
            candidates.add(candidate to info)
        }

        val ranked = rankDecoderCandidates(candidates.map { it.first })
        val preferred = if (hevc) {
            ranked.firstOrNull { it.name.equals(LOWLATENCY_NAME, ignoreCase = true) }
        } else {
            null
        }
        val winner = preferred ?: ranked.firstOrNull { !it.softwareOnly }
        Log.i(
            TAG,
            "ranked=${ranked.map { it.name }} picked=${winner?.name ?: "default"}" +
                if (preferred != null) " (lowlatency)" else ""
        )
        return if (winner == null) {
            Selected(null, false)
        } else {
            Selected(winner.name, winner.lowLatencyFeature)
        }
    }

    // ---- dump parsing, mirroring VideoDecoder.parseNalus/processNaluData ----

    private class Dump(val records: List<ByteArray>, val bytes: Long)

    private class Params(
        val hevc: Boolean,
        val vps: ByteArray?,
        val sps: ByteArray,
        val pps: ByteArray,
        val width: Int,
        val height: Int
    )

    private fun readDump(file: File): Dump {
        val records = ArrayList<ByteArray>()
        var total = 0L
        DataInputStream(BufferedInputStream(FileInputStream(file), 256 * 1024)).use { input ->
            while (true) {
                val length = try {
                    input.readInt()
                } catch (_: EOFException) {
                    break
                }
                if (length <= 0 || length > 32 * 1024 * 1024) break
                val frame = ByteArray(length)
                try {
                    input.readFully(frame)
                } catch (_: EOFException) {
                    break // the writer may still have been mid-record
                }
                records.add(frame)
                total += length
            }
        }
        return Dump(records, total)
    }

    /**
     * Find the parameter sets and the first IRAP access unit, exactly the way the live
     * decoder classifies NAL units, then take VPS/SPS/PPS from that access unit's prefix.
     */
    private fun scanParams(records: List<ByteArray>): Params? {
        var hevc: Boolean? = null
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null

        for (frame in records) {
            if (frame.size < 12) continue
            val nalus = parseNalus(frame)
            if (nalus.isEmpty()) continue

            detectHevc(nalus)?.let { hevc = it }
            val isHevc = hevc ?: continue

            var irap = false
            for (nalu in nalus) {
                if (nalu.isEmpty()) continue
                if (isHevc) {
                    when (val type = (nalu[0].toInt() shr 1) and 0x3F) {
                        32 -> vps = nalu
                        33 -> sps = nalu
                        34 -> pps = nalu
                        in 0..31 -> if (type in 16..23) irap = true
                    }
                } else {
                    when (nalu[0].toInt() and 0x1F) {
                        7 -> sps = nalu
                        8 -> pps = nalu
                        5 -> irap = true
                    }
                }
            }

            if (irap && sps != null && pps != null && (!isHevc || vps != null)) {
                val spsNalu = sps
                val ppsNalu = pps
                val dimensions = if (isHevc) {
                    HevcSpsParser.parse(spsNalu)?.let { SpsParser.Dimensions(it.width, it.height) }
                } else {
                    SpsParser.parse(spsNalu)
                }
                val width = dimensions?.width ?: 1920
                val height = dimensions?.height ?: 1080
                return Params(isHevc, vps, spsNalu, ppsNalu, width, height)
            }
        }
        return null
    }

    private fun detectHevc(nalus: List<ByteArray>): Boolean? {
        for (nalu in nalus) {
            if (nalu.isEmpty()) continue
            val header = nalu[0].toInt() and 0xFF
            val hevcType = (header shr 1) and 0x3F
            val avcType = header and 0x1F
            if (header == 0x40) return true
            if (avcType == 7 && hevcType !in 32..34) return false
        }
        return null
    }

    /**
     * One access unit of Annex-B, built the way the live path builds it: parameter sets
     * are prefixed on keyframes from the cached set, and otherwise only those carried in
     * this frame. Frames before the first keyframe are dropped, as the live decoder does
     * while it waits for an IDR.
     */
    private class AuBuilder(private val hevc: Boolean) {
        private var vps: ByteArray? = null
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var awaitingKeyframe = true

        fun build(frame: ByteArray): ByteArray? {
            if (frame.size < 12) return null
            val nalus = parseNalus(frame)
            if (nalus.isEmpty()) return null

            var frameVps: ByteArray? = null
            var frameSps: ByteArray? = null
            var framePps: ByteArray? = null
            val frameNalus = ArrayList<ByteArray>()

            for (nalu in nalus) {
                if (nalu.isEmpty()) continue
                if (hevc) {
                    when (val type = (nalu[0].toInt() shr 1) and 0x3F) {
                        32 -> { frameVps = nalu; vps = nalu }
                        33 -> { frameSps = nalu; sps = nalu }
                        34 -> { framePps = nalu; pps = nalu }
                        else -> if (type <= 31) frameNalus.add(nalu)
                    }
                } else {
                    when (nalu[0].toInt() and 0x1F) {
                        7 -> { frameSps = nalu; sps = nalu }
                        8 -> { framePps = nalu; pps = nalu }
                        5 -> frameNalus.add(nalu)
                        in 1..3 -> frameNalus.add(nalu)
                    }
                }
            }
            if (frameNalus.isEmpty()) return null

            val keyframe = if (hevc) {
                frameNalus.any { (((it[0].toInt() and 0x7E) ushr 1) in 16..23) }
            } else {
                frameNalus.any { (it[0].toInt() and 0x1F) == 5 }
            }
            if (awaitingKeyframe && !keyframe) return null
            if (keyframe) awaitingKeyframe = false

            val prefix = if (keyframe) {
                listOfNotNull(vps, sps, pps)
            } else {
                listOfNotNull(frameVps, frameSps, framePps)
            }
            return toAnnexB(prefix, frameNalus)
        }
    }

    // ---- results ------------------------------------------------------------

    private data class Result(
        val mode: String,
        val frames: Int,
        val p50: Double,
        val p90: Double,
        val p99: Double,
        val max: Double,
        val throughput: Double?
    )

    private fun formatResult(result: Result): String {
        val text = StringBuilder()
            .append("mode=").append(result.mode)
            .append(" frames=").append(result.frames)
            .append(" p50=").append(ms(result.p50)).append("ms")
            .append(" p90=").append(ms(result.p90)).append("ms")
            .append(" p99=").append(ms(result.p99)).append("ms")
            .append(" max=").append(ms(result.max)).append("ms")
        result.throughput?.let {
            text.append(" throughput=").append(dec(it)).append("fps")
        }
        return text.toString()
    }

    /** Nearest-rank percentile over an ascending array, returned in milliseconds. */
    private fun percentileMs(sorted: LongArray, percent: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val rank = Math.ceil(percent / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1].toDouble() / 1000.0
    }

    private fun ms(value: Double): String = String.format(Locale.US, "%.2f", value)

    private fun dec(value: Double): String = String.format(Locale.US, "%.1f", value)

    // ---- output -------------------------------------------------------------

    private fun emit(line: String) {
        synchronized(linesLock) {
            lines.add(line)
            val all = lines.joinToString("\n")
            try {
                runOnUiThread { statusView.text = all }
            } catch (_: Exception) {
            }
        }
        try {
            FileOutputStream(File(filesDir, RESULT_FILE), true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not append to $RESULT_FILE", e)
        }
    }

    private fun clearResultFile() {
        try {
            File(filesDir, RESULT_FILE).writeText("")
        } catch (e: Exception) {
            Log.w(TAG, "could not reset $RESULT_FILE", e)
        }
    }

    private fun finishWithError(message: String) {
        Log.e(TAG, message)
        emit("error=$message")
    }
}

// ---- shared NAL helpers, byte-for-byte the live path's format ---------------

private fun parseNalus(frame: ByteArray): List<ByteArray> {
    val nalus = ArrayList<ByteArray>()
    var offset = 8 // skip the 8-byte little-endian PTS header

    while (offset + 4 <= frame.size) {
        val length = ByteBuffer.wrap(frame, offset, 4).order(ByteOrder.BIG_ENDIAN).int
        offset += 4
        if (length <= 0 || offset + length > frame.size) break
        nalus.add(frame.copyOfRange(offset, offset + length))
        offset += length
    }
    return nalus
}

private fun toAnnexB(prefix: List<ByteArray>, frameNalus: List<ByteArray>): ByteArray {
    val startCode = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    var totalSize = 0
    for (nalu in prefix) totalSize += 4 + nalu.size
    for (nalu in frameNalus) totalSize += 4 + nalu.size

    val result = ByteArray(totalSize)
    var offset = 0
    for (nalu in prefix + frameNalus) {
        System.arraycopy(startCode, 0, result, offset, 4); offset += 4
        System.arraycopy(nalu, 0, result, offset, nalu.size); offset += nalu.size
    }
    return result
}
