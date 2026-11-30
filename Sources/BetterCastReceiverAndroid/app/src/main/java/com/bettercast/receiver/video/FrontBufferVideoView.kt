package com.bettercast.receiver.video

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.graphics.lowlatency.BufferInfo
import androidx.graphics.lowlatency.GLFrontBufferedRenderer
import androidx.graphics.opengl.GLRenderer
import androidx.graphics.opengl.egl.EGLManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency video output that draws decoded frames straight into a
 * [HardwareBuffer.USAGE_FRONT_BUFFER] layer through [GLFrontBufferedRenderer].
 *
 * The decoder still writes into a [Surface] backed by a [SurfaceTexture]; this view owns
 * both the texture and the SurfaceTexture, and renders the latest frame into the front
 * buffered layer on the renderer's GL thread. That avoids the extra composition latency
 * of the normal SurfaceView -> SurfaceFlinger path.
 *
 * The whole class is API 29+, matching [GLFrontBufferedRenderer]. Callers must check the
 * opt-in flag and the SDK level before constructing it; the existing SurfaceView path is
 * the fallback.
 *
 * Touch handling is attached to [surfaceView], which fills this view. Compose sizes this
 * view to the stream's aspect ratio exactly like it sized the old SurfaceView, so the
 * video rect still covers the whole view and touch coordinates are unchanged.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class FrontBufferVideoView(context: Context) : FrameLayout(context) {

    companion object {
        private const val TAG = "BCFront"
        private const val COMMIT_INTERVAL_NS = 1_000_000_000L
        private const val FINISH_SAMPLE_EVERY = 60
        private const val DEFAULT_START_OFFSET_NS = 300_000L

        private val VERTEX_SHADER = """
            uniform mat4 uMvp;
            uniform mat4 uTexMatrix;
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvp * vec4(aPosition, 0.0, 1.0);
                // Front-buffer space runs top-down like the view; the texture's origin is
                // bottom-left (GL), so flip V or the picture is upside down.
                vTexCoord = (uTexMatrix * vec4(aTexCoord.x, 1.0 - aTexCoord.y, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        private val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """.trimIndent()
    }

    val surfaceView = SurfaceView(context)

    private val glRenderer = GLRenderer().apply { start() }

    private val _decoderSurface = MutableStateFlow<Surface?>(null)

    /** Surface the decoder should render into. Recreated if the GL context is recreated. */
    val decoderSurface: StateFlow<Surface?> = _decoderSurface.asStateFlow()

    /** Called on the main thread with every new decoder surface, and with null on release. */
    var onDecoderSurfaceChanged: ((Surface?) -> Unit)? = null
        set(value) {
            field = value
            value?.invoke(_decoderSurface.value)
        }

    /**
     * Mirrors the SurfaceView's surfaceCreated/surfaceChanged: used by the caller to push
     * the stream frame rate and keep touch mapping in sync with the view size.
     */
    var onSurfaceSizeChanged: ((SurfaceView, Int, Int) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) {
                val width = surfaceView.width
                val height = surfaceView.height
                if (width > 0 && height > 0) value(surfaceView, width, height)
            }
        }

    private val mainHandler = Handler(Looper.getMainLooper())

    // Guarded by the GL thread.
    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurfaceObj: Surface? = null
    private var textureId = 0
    private var program = 0
    private var aPosition = -1
    private var aTexCoord = -1
    private var uMvp = -1
    private var uTexMatrix = -1
    private var uTexture = -1

    private val mvp = FloatArray(16)
    private val ortho = FloatArray(16)
    private val texMatrix = FloatArray(16)

    private val quadPositions: FloatBuffer =
        ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    private val quadTexCoords: FloatBuffer =
        ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    @Volatile
    private var released = false

    // Set from the main thread once the SurfaceView has a valid drawing surface and the
    // renderer has attached its front/multi buffered targets.
    @Volatile
    private var surfaceReady = false

    // Set on the main thread by start(), read on the GL thread when the context is created.
    @Volatile
    private var started = false

    // Only touched on the GL thread.
    private var finishCounter = 0
    private var drawnFrames = 0
    private var latencySamples = 0
    private var latencySumUs = 0L
    private var latencyMaxUs = 0L
    private var lastLogNs = SystemClock.elapsedRealtimeNanos()

    private val frameAvailableNs = AtomicLong(0L)
    private val lastCommitNs = AtomicLong(0L)
    private val surfaceGeneration = AtomicInteger(0)

    private val callback = object : GLFrontBufferedRenderer.Callback<Unit> {
        override fun onDrawFrontBufferedLayer(
            eglManager: EGLManager,
            width: Int,
            height: Int,
            bufferInfo: BufferInfo,
            transform: FloatArray,
            param: Unit
        ) {
            val availableNs = frameAvailableNs.getAndSet(0L)
            drawLatest(bufferInfo, width, height, transform, clear = false)
            if (availableNs != 0L) recordLatency(availableNs)
        }

        override fun onDrawMultiBufferedLayer(
            eglManager: EGLManager,
            width: Int,
            height: Int,
            bufferInfo: BufferInfo,
            transform: FloatArray,
            params: Collection<Unit>
        ) {
            // Keep the committed layer showing the most recent frame, so returning from
            // PiP or a visibility change does not reveal a stale picture.
            drawLatest(bufferInfo, width, height, transform, clear = true)
        }
    }

    private val renderer = GLFrontBufferedRenderer(surfaceView, callback, glRenderer)

    private val eglContextCallback = object : GLRenderer.EGLContextCallback {
        override fun onEGLContextCreated(eglManager: EGLManager) {
            // Initial context creation happens before start(); surface creation is posted
            // by start(). A later recreation (new context) must rebuild the texture and
            // SurfaceTexture because the old ones belong to the destroyed context.
            if (started && !released) {
                renderer.execute { ensureSurfaceTexture() }
            }
        }

        override fun onEGLContextDestroyed(eglManager: EGLManager) {
            // Tell the decoder before its backing SurfaceTexture disappears.
            if (!released) publishSurface(null)
            releaseGlObjects()
        }
    }

    private val holderCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            markSurfaceReady()
            notifySurfaceSize()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            markSurfaceReady()
            onSurfaceSizeChanged?.invoke(surfaceView, width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            // The front/multi buffered targets are detached by GLFrontBufferedRenderer's
            // own callback. The SurfaceTexture and decoder surface stay alive so the
            // stream can resume into the same texture when the view is reattached.
            surfaceReady = false
        }
    }

    private fun markSurfaceReady() {
        if (surfaceReady) return
        surfaceReady = true
        // Delay the first multi-buffered commit by one interval so startup frames go
        // straight to the front layer instead of waiting on a commit.
        lastCommitNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
    }

    init {
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(holderCallback)
        glRenderer.registerEGLContextCallback(eglContextCallback)
    }

    /**
     * Creates the texture and decoder surface on the GL thread. Call once the caller has
     * installed [onDecoderSurfaceChanged].
     */
    fun start() {
        if (started || released) return
        started = true
        renderer.execute { ensureSurfaceTexture() }
    }

    fun release() {
        if (released) return
        released = true

        surfaceView.holder.removeCallback(holderCallback)

        // Stop the decoder targeting this surface before its SurfaceTexture goes away.
        // Deliver this synchronously: publishSurface()'s main-thread post would run only
        // after release() returns, leaving a window where the decoder still renders into
        // a surface that is being torn down.
        _decoderSurface.value = null
        surfaceGeneration.incrementAndGet()
        onDecoderSurfaceChanged?.invoke(null)

        renderer.release(false)
        // renderer.release() detaches its own targets but, because the GLRenderer was
        // supplied by us, does not stop it. Queue our GL cleanup first, then stop so the
        // queued work still runs.
        glRenderer.execute { releaseGlObjects() }
        glRenderer.stop(false)
    }

    private fun notifySurfaceSize() {
        val width = surfaceView.width
        val height = surfaceView.height
        if (width > 0 && height > 0) {
            onSurfaceSizeChanged?.invoke(surfaceView, width, height)
        }
    }

    private fun publishSurface(surface: Surface?) {
        _decoderSurface.value = surface
        // Surface recreation is rare; deliver it on the main thread like the old
        // SurfaceHolder callback did. The generation check drops stale deliveries.
        val generation = surfaceGeneration.incrementAndGet()
        mainHandler.post {
            if (generation == surfaceGeneration.get()) {
                onDecoderSurfaceChanged?.invoke(surface)
            }
        }
    }

    /** Runs on the GL thread. */
    private fun ensureSurfaceTexture() {
        if (released || surfaceTexture != null) return

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        if (tex[0] == 0) {
            Log.e(TAG, "could not allocate external texture")
            return
        }
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )

        val texture = SurfaceTexture(textureId)
        val surface = Surface(texture)
        // Deliver on the GL thread's Looper, never the UI thread: frames must not wait
        // for Compose. SurfaceTexture's one-argument overload leaves the thread
        // unspecified on some releases, so name the looper explicitly.
        val glLooper = Looper.myLooper()
        if (glLooper != null) {
            texture.setOnFrameAvailableListener({ onFrameAvailable() }, Handler(glLooper))
        } else {
            texture.setOnFrameAvailableListener { onFrameAvailable() }
        }

        surfaceTexture = texture
        decoderSurfaceObj = surface
        publishSurface(surface)
        Log.i(TAG, "decoder surface created")
    }

    /** Runs on the GL thread (frame-available callbacks are delivered on its Looper). */
    private fun onFrameAvailable() {
        if (released) return
        val now = SystemClock.elapsedRealtimeNanos()
        frameAvailableNs.set(now)

        // A fresh multi-buffered copy about once a second keeps the committed layer valid
        // for visibility changes without committing (and hiding the front layer) per frame.
        if (surfaceReady) {
            val previousCommit = lastCommitNs.get()
            if (now - previousCommit >= COMMIT_INTERVAL_NS &&
                lastCommitNs.compareAndSet(previousCommit, now)
            ) {
                renderer.commit()
            }
        }

        if (vsyncAligned) scheduleAlignedDraw() else renderer.renderFrontBufferedLayer(Unit)
    }

    // ---- refresh-aligned drawing ("beam racing") ------------------------------------
    // Drawing into the front buffer while the panel scans it out tears when the scan line
    // passes the region being drawn. The panel scans top→bottom over one refresh (8.3 ms at
    // 120 Hz) and the GPU draws the whole frame in ~3 ms, so a draw that starts just after a
    // refresh begins stays ahead of the scan line: every refresh shows one whole frame.
    private val vsyncAligned: Boolean
        get() = alignedFlagCache.get()
    private val alignedFlagCache = object {
        @Volatile var value = false
        @Volatile var checkedNs = 0L
        fun get(): Boolean {
            val now = SystemClock.elapsedRealtimeNanos()
            if (now - checkedNs > 1_000_000_000L) {
                checkedNs = now
                val dir = com.bettercast.receiver.video.FrameDump.dir
                // Default OFF: tried on the Tab S10 Ultra (2026-12-01) it still tore (Mali draws in
                // tiles, and refresh timestamps are only ~ms precise) and coalescing frames made
                // motion feel below 120 Hz. Debug opt-in: files/bc_fb_vsync_on; start offset
                // (µs after the refresh begins) in files/bc_fb_offset_us.
                value = dir != null && java.io.File(dir, "bc_fb_vsync_on").exists()
                offsetNs = dir?.let { java.io.File(it, "bc_fb_offset_us") }
                    ?.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()?.times(1000)
                    ?: DEFAULT_START_OFFSET_NS
            }
            return value
        }
    }
    @Volatile private var offsetNs = DEFAULT_START_OFFSET_NS
    private var choreographer: android.view.Choreographer? = null
    private var glHandler: Handler? = null
    private val alignedPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val drawRunnable = Runnable {
        alignedPending.set(false)
        if (!released) renderer.renderFrontBufferedLayer(Unit)
    }

    /** Runs on the GL thread (it has a Looper). Coalesces frames that arrive in one refresh. */
    private fun scheduleAlignedDraw() {
        if (!alignedPending.compareAndSet(false, true)) return
        val c = choreographer ?: android.view.Choreographer.getInstance().also { choreographer = it }
        val h = glHandler ?: Handler(Looper.myLooper() ?: Looper.getMainLooper()).also { glHandler = it }
        c.postFrameCallback { vsyncNs ->
            val period = refreshPeriodNs()
            val now = System.nanoTime()
            // Next hardware refresh start at or after now, plus a small offset.
            var target = vsyncNs + offsetNs
            while (target < now) target += period
            val delayMs = (target - now) / 1_000_000.0
            if (delayMs < 0.5) drawRunnable.run()
            else h.postAtTime(drawRunnable, SystemClock.uptimeMillis() + kotlin.math.ceil(delayMs).toLong()) // never early: early = tearing
        }
    }

    private fun refreshPeriodNs(): Long {
        val rate = surfaceView.display?.refreshRate ?: 120f
        return (1_000_000_000.0 / rate).toLong()
    }

    /** Runs on the GL thread, with the destination frame buffer already bound. */
    private fun drawLatest(
        bufferInfo: BufferInfo,
        width: Int,
        height: Int,
        transform: FloatArray,
        clear: Boolean
    ) {
        val texture = surfaceTexture
        GLES20.glViewport(0, 0, bufferInfo.width, bufferInfo.height)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        // Never clear the front buffer: the panel may be scanning it out right now, and a
        // clear-then-draw shows as black bands. The quad covers the whole surface anyway.
        if (clear) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }

        if (texture == null || textureId == 0) return

        try {
            texture.updateTexImage()
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed", e)
            return
        }
        texture.getTransformMatrix(texMatrix)

        ensureProgram()
        if (program == 0) return

        // Vertices are a unit quad scaled to the logical video rect. The callback
        // transform pre-rotates them into the destination buffer, and the ortho
        // projection is over the buffer's dimensions, matching the library contract.
        Matrix.orthoM(
            ortho, 0,
            0f, bufferInfo.width.toFloat(),
            0f, bufferInfo.height.toFloat(),
            -1f, 1f
        )
        Matrix.multiplyMM(mvp, 0, ortho, 0, transform, 0)
        Matrix.scaleM(mvp, 0, width.toFloat(), height.toFloat(), 1f)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)

        quadPositions.position(0)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, quadPositions)

        quadTexCoords.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        drawnFrames++
        finishCounter++
        // Never stall every frame: sample completion occasionally for honest timings.
        if (finishCounter % FINISH_SAMPLE_EVERY == 0) {
            GLES20.glFinish()
            finishCounter = 0
        }
    }

    private fun recordLatency(availableNs: Long) {
        val finishedNs = SystemClock.elapsedRealtimeNanos()
        val latencyUs = (finishedNs - availableNs) / 1000L
        if (latencyUs < 0) return
        latencySamples++
        latencySumUs += latencyUs
        if (latencyUs > latencyMaxUs) latencyMaxUs = latencyUs

        val now = SystemClock.elapsedRealtimeNanos()
        if (now - lastLogNs >= 1_000_000_000L) {
            val averageUs = if (latencySamples > 0) latencySumUs / latencySamples else 0L
            Log.i(
                TAG,
                "frames=$drawnFrames samples=$latencySamples " +
                    "avg=${averageUs}us max=${latencyMaxUs}us"
            )
            drawnFrames = 0
            latencySamples = 0
            latencySumUs = 0L
            latencyMaxUs = 0L
            lastLogNs = now
        }
    }

    private fun ensureProgram() {
        if (program != 0) return

        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertexShader == 0 || fragmentShader == 0) {
            if (vertexShader != 0) GLES20.glDeleteShader(vertexShader)
            if (fragmentShader != 0) GLES20.glDeleteShader(fragmentShader)
            return
        }

        val created = GLES20.glCreateProgram()
        GLES20.glAttachShader(created, vertexShader)
        GLES20.glAttachShader(created, fragmentShader)
        GLES20.glLinkProgram(created)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)

        val status = IntArray(1)
        GLES20.glGetProgramiv(created, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "program link failed: ${GLES20.glGetProgramInfoLog(created)}")
            GLES20.glDeleteProgram(created)
            return
        }

        program = created
        aPosition = GLES20.glGetAttribLocation(created, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(created, "aTexCoord")
        uMvp = GLES20.glGetUniformLocation(created, "uMvp")
        uTexMatrix = GLES20.glGetUniformLocation(created, "uTexMatrix")
        uTexture = GLES20.glGetUniformLocation(created, "uTexture")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /** Runs on the GL thread, or on teardown before the context is destroyed. */
    private fun releaseGlObjects() {
        val texture = surfaceTexture
        val surface = decoderSurfaceObj
        surfaceTexture = null
        decoderSurfaceObj = null

        texture?.setOnFrameAvailableListener(null)
        if (texture != null) {
            texture.release()
        }
        surface?.release()

        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
    }
}
