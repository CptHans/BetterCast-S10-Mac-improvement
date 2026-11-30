package com.bettercast.receiver.video

import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Diagnostic capture of the raw frames handed to [VideoDecoder.onFrameData].
 *
 * Inert unless a file named [ENABLE_FILE] exists in [dir]. That file is the switch, so a
 * build carrying this class never writes anything until someone deliberately creates it
 * (see the adb recipe in the commit message). When it is there at the start of a stream,
 * every frame is appended to [DUMP_FILE] as `4-byte big-endian length + bytes`, then the
 * switch file is deleted so a later run does not overwrite the dump by accident.
 *
 * The capture is bounded (1500 frames or 64 MB) and the writing happens on one background
 * thread: the network thread only copies the byte array (it owns the buffer for one call
 * only) and enqueues it. The dump is meant to be pulled apart by
 * `com.bettercast.receiver.bench.DecodeBenchActivity` in the debug source set.
 */
object FrameDump {

    private const val TAG = "FrameDump"
    private const val ENABLE_FILE = "bc_dump"
    private const val DUMP_FILE = "dump.bin"
    private const val MAX_FRAMES = 1500
    private const val MAX_BYTES = 64L * 1024 * 1024
    private const val PROBE_INTERVAL_MS = 2_000L
    private const val IDLE_FINISH_MS = 15_000L // pauses in a desktop stream are normal; only a long silence ends the capture

    /**
     * Where [ENABLE_FILE] and [DUMP_FILE] live — normally the app's `filesDir`.
     *
     * Set from a debug-only content provider (and by the bench activity) so the decoder
     * constructor does not need a Context. Null means capture is off.
     */
    @Volatile var dir: File? = null

    private val enabled = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val pending = LinkedBlockingQueue<ByteArray>()

    @Volatile private var lastProbeMs = 0L
    @Volatile private var writerStarted = false

    /** True while a capture is running, for callers that want to log or wait. */
    val isCapturing: Boolean get() = enabled.get() && !finished.get()

    /**
     * Called on the network thread for every frame. Returns immediately unless capture is
     * on; the bytes are copied because the caller's array is not ours to keep.
     */
    @JvmStatic
    fun record(frameData: ByteArray) {
        val base = dir ?: return
        if (finished.get()) return

        if (!enabled.get()) {
            if (!tryEnable(base)) return
        }

        if (finished.get() || !enabled.get()) return
        pending.offer(frameData.copyOf())
    }

    /** Look for the switch file, at most every [PROBE_INTERVAL_MS] while disabled. */
    private fun tryEnable(base: File): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastProbeMs < PROBE_INTERVAL_MS) return false
        lastProbeMs = now
        val marker = File(base, ENABLE_FILE)
        if (!marker.exists()) return false
        if (!enabled.compareAndSet(false, true)) return false
        ensureWriter(base)
        Log.i(TAG, "capture enabled, writing ${File(base, DUMP_FILE).absolutePath}")
        return true
    }

    private fun ensureWriter(base: File) {
        if (writerStarted) return
        synchronized(this) {
            if (writerStarted) return
            writerStarted = true
        }
        Thread({ writeLoop(base) }, "FrameDump-writer").apply {
            isDaemon = true
            start()
        }
    }

    private fun writeLoop(base: File) {
        val marker = File(base, ENABLE_FILE)
        val outFile = File(base, DUMP_FILE)
        var frames = 0
        var bytes = 0L
        var idleMs = 0L
        try {
            BufferedOutputStream(FileOutputStream(outFile, false), 256 * 1024).use { out ->
                while (true) {
                    val frame = pending.poll(250, TimeUnit.MILLISECONDS)
                    if (frame == null) {
                        // No signal marks the end of a stream, so a sustained idle queue
                        // after at least one frame is taken as the end; short WiFi stalls
                        // are absorbed. A live 120 Hz stream hits the frame cap first.
                        idleMs += 250
                        if (frames > 0 && idleMs >= IDLE_FINISH_MS) break
                        if (finished.get() || !enabled.get()) break
                        continue
                    }
                    idleMs = 0
                    if (frames >= MAX_FRAMES || bytes + 4 + frame.size > MAX_BYTES) break

                    out.write(frame.size ushr 24)
                    out.write(frame.size ushr 16)
                    out.write(frame.size ushr 8)
                    out.write(frame.size)
                    out.write(frame)
                    frames++
                    bytes += 4L + frame.size
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "capture failed after $frames frames", e)
        } finally {
            finished.set(true)
            enabled.set(false)
            pending.clear()
            try {
                if (marker.exists() && !marker.delete()) {
                    Log.w(TAG, "could not delete ${marker.absolutePath}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not delete ${marker.absolutePath}", e)
            }
            Log.i(TAG, "wrote $frames frames ($bytes bytes) to ${outFile.absolutePath}")
        }
    }
}
