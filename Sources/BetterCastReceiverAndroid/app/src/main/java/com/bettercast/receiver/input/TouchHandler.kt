package com.bettercast.receiver.input

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

class TouchHandler(
    private val view: View,
    private val onInputEvent: (InputEvent) -> Unit
) {

    companion object {
        private const val TAG = "TouchHandler"
        private const val TAP_DELAY_MS = 50L

        /** Matches `cursorSensitivity` in the iOS renderer, so both feel the same. */
        private const val CURSOR_SENSITIVITY = 1.5
    }

    /**
     * Trackpad mode.
     *
     * In touch mode a tap lands where the finger lands, and dragging does not move the
     * Mac pointer at all. In cursor mode the screen behaves like a trackpad: dragging
     * pushes a pointer around relatively and every click happens wherever that pointer
     * is, which is the only way to hit small targets on a 1920px desktop shown at phone
     * size. Same split as `InputMode` on iOS.
     */
    var cursorMode: Boolean = false

    /** Normalised pointer position, reported so the UI can draw it. */
    private var cursorX = 0.5
    private var cursorY = 0.5

    var onCursorMoved: ((Float, Float) -> Unit)? = null

    private fun moveCursor(dx: Float, dy: Float) {
        val w = if (videoWidth > 0) videoWidth else view.width.toFloat()
        val h = if (videoHeight > 0) videoHeight else view.height.toFloat()
        if (w <= 0 || h <= 0) return
        cursorX = (cursorX + dx / w * CURSOR_SENSITIVITY).coerceIn(0.0, 1.0)
        cursorY = (cursorY + dy / h * CURSOR_SENSITIVITY).coerceIn(0.0, 1.0)
        onCursorMoved?.invoke(cursorX.toFloat(), cursorY.toFloat())
    }

    /**
     * Where an action should land: under the pointer in cursor mode, under the finger
     * in touch mode.
     */
    private fun actionPoint(x: Float, y: Float): Pair<Double, Double> =
        if (cursorMode) Pair(cursorX, cursorY) else normalizePoint(x, y)

    // Video dimensions within the view (accounting for letterboxing)
    private var videoLeft = 0f
    private var videoTop = 0f
    private var videoWidth = 0f
    private var videoHeight = 0f
    private var hasVideoRect = false

    private val handler = Handler(Looper.getMainLooper())

    private val stylusHandler = StylusHandler(
        view = view,
        normalizeInRect = ::normalizeStylusPoint,
        clampToRect = ::clampStylusPoint,
        onInputEvent = onInputEvent
    )

    /**
     * Three fingers down reveals the on-screen controls, matching the iOS receiver.
     *
     * Every other touch is forwarded to the Mac, so there is no spare single-tap to
     * spend on showing a menu. Three fingers is something no desktop gesture uses.
     */
    var onThreeFingerTap: (() -> Unit)? = null

    private var lastTwoFingerScrollY = 0f
    private var lastTwoFingerScrollX = 0f
    private var isTwoFingerDragging = false
    private var isLongPressDragging = false
    private var lastDragX = 0f
    private var lastDragY = 0f

    /**
     * True while the gesture detectors have an unfinished gesture. Stays set across
     * `ACTION_UP` because `onSingleTapConfirmed` is posted after the finger lifts.
     */
    private var fingerDetectorsActive = false

    private val gestureDetector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {

        override fun onDown(e: MotionEvent): Boolean {
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val (nx, ny) = actionPoint(e.x, e.y)
            if (nx < 0) return false

            // Left click: down + delay + up
            val downEvent = InputEvent.leftMouseDown(nx, ny)
            val upEvent = InputEvent.leftMouseUp(nx, ny)
            onInputEvent(downEvent)
            handler.postDelayed({ onInputEvent(upEvent) }, TAP_DELAY_MS)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val (nx, ny) = actionPoint(e.x, e.y)
            if (nx < 0) return false

            // Double click: two down+up sequences
            val down1 = InputEvent.leftMouseDown(nx, ny)
            val up1 = InputEvent.leftMouseUp(nx, ny)
            val down2 = InputEvent.leftMouseDown(nx, ny)
            val up2 = InputEvent.leftMouseUp(nx, ny)

            onInputEvent(down1)
            handler.postDelayed({
                onInputEvent(up1)
                handler.postDelayed({
                    onInputEvent(down2)
                    handler.postDelayed({ onInputEvent(up2) }, TAP_DELAY_MS)
                }, TAP_DELAY_MS)
            }, TAP_DELAY_MS)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val (nx, ny) = actionPoint(e.x, e.y)
            if (nx < 0) return

            // Start drag (left mouse down, then track moves)
            isLongPressDragging = true
            lastDragX = e.x
            lastDragY = e.y
            onInputEvent(InputEvent.leftMouseDown(nx, ny))
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (isTwoFingerDragging || isLongPressDragging) return false

            if (cursorMode) {
                // Trackpad: push the pointer by the drag delta. distanceX/Y are
                // previous-minus-current, so negate them to get travel direction.
                moveCursor(-distanceX, -distanceY)
                onInputEvent(InputEvent.mouseMove(cursorX, cursorY))
                return true
            }

            // Touch mode: single finger drag = mouse move to the finger
            val (nx, ny) = normalizePoint(e2.x, e2.y)
            if (nx < 0) return false

            onInputEvent(InputEvent.mouseMove(nx, ny))
            return true
        }
    })

    /**
     * Native trackpad gestures (CONTRACT.md §4): the first of scroll/magnify/rotate
     * to cross its threshold owns the gesture until both fingers lift.
     */
    private val twoFingerGesture = TwoFingerGestureRecognizer(
        object : TwoFingerGestureRecognizer.Listener {
            override fun onScroll(
                centroidX: Float,
                centroidY: Float,
                deltaX: Double,
                deltaY: Double
            ) {
                lastTwoFingerScrollX = centroidX
                lastTwoFingerScrollY = centroidY
                val (nx, ny) = actionPoint(centroidX, centroidY)
                if (nx < 0) return
                onInputEvent(InputEvent.scroll(nx, ny, deltaX, deltaY))
            }

            override fun onPinch(
                phase: Int,
                centroidX: Float,
                centroidY: Float,
                delta: Double
            ) {
                // keyCode 1 + phase = magnify (deltaY is the per-step magnification).
                val (nx, ny) = actionPoint(centroidX, centroidY)
                if (nx < 0) return
                onInputEvent(
                    InputEvent.scrollGesture(1, nx, ny, 0.0, delta, phase)
                )
            }

            override fun onRotate(
                phase: Int,
                centroidX: Float,
                centroidY: Float,
                deltaDegrees: Double
            ) {
                // keyCode 2 + phase = rotate, counter-clockwise positive (deltaX).
                val (nx, ny) = actionPoint(centroidX, centroidY)
                if (nx < 0) return
                onInputEvent(
                    InputEvent.scrollGesture(2, nx, ny, deltaDegrees, 0.0, phase)
                )
            }
        }
    )

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            view.isAutoHandwritingEnabled = false
        }
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.setOnTouchListener { _, event -> handleTouch(event) }
        view.setOnGenericMotionListener { _, event -> handleGenericMotion(event) }
    }

    fun updateVideoRect(left: Float, top: Float, width: Float, height: Float) {
        videoLeft = left
        videoTop = top
        videoWidth = width
        videoHeight = height
        hasVideoRect = width > 0 && height > 0
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        // The pen is always absolute, never a trackpad drag, and it must not collide
        // with an in-flight finger gesture. Route by tool type per pointer: a stylus
        // that arrives while a finger is already down may not be pointer 0.
        val stylusIndex = findStylusPointerIndex(event)
        if (stylusIndex != null) {
            cancelActiveFingerGestures(
                event.getX(stylusIndex),
                event.getY(stylusIndex),
                event.eventTime
            )
            return stylusHandler.handleTouchEvent(event)
        }

        // Palm rejection: after the pen was seen, palms and fingers are swallowed
        // until the pen has been out of range for the grace period.
        if (stylusHandler.isPalmSuppressed(event.eventTime) &&
            (0 until event.pointerCount).any {
                val pointerTool = event.getToolType(it)
                pointerTool == MotionEvent.TOOL_TYPE_FINGER || pointerTool == ANDROID_TOOL_TYPE_PALM
            }
        ) {
            cancelActiveFingerGestures(event.x, event.y, event.eventTime)
            return true
        }

        // Swallow three-finger gestures before the detectors see them, so revealing
        // the controls never also fires a click or a scroll at the Mac. Any drag in
        // progress is released first, otherwise the button stays stuck down there.
        if (event.pointerCount >= 3) {
            cancelActiveFingerGestures(event.x, event.y, event.eventTime)
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                onThreeFingerTap?.invoke()
            }
            return true
        }

        // Android batches touch input to the display refresh, so a finger move waited up
        // to one frame (8 ms at 120 Hz) before we saw it. The pen already opts out; do the
        // same for fingers for the rest of this gesture.
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        ) {
            view.requestUnbufferedDispatch(event)
        }

        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            fingerDetectorsActive = false
        } else {
            fingerDetectorsActive = true
        }
        gestureDetector.onTouchEvent(event)

        val pointerCount = event.pointerCount

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (pointerCount == 2) {
                    isTwoFingerDragging = true
                    lastTwoFingerScrollX = (event.getX(0) + event.getX(1)) / 2
                    lastTwoFingerScrollY = (event.getY(0) + event.getY(1)) / 2
                    twoFingerGesture.start(
                        event.getX(0),
                        event.getY(0),
                        event.getX(1),
                        event.getY(1)
                    )
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isTwoFingerDragging && pointerCount >= 2) {
                    twoFingerGesture.move(
                        event.getX(0),
                        event.getY(0),
                        event.getX(1),
                        event.getY(1)
                    )
                } else if (isLongPressDragging && pointerCount == 1) {
                    if (cursorMode) {
                        // Long-press drag has no translation of its own, so track the
                        // delta between moves the way the iOS handler does.
                        moveCursor(event.x - lastDragX, event.y - lastDragY)
                        lastDragX = event.x
                        lastDragY = event.y
                        onInputEvent(InputEvent.mouseMove(cursorX, cursorY))
                    } else {
                        val (nx, ny) = normalizePoint(event.x, event.y)
                        if (nx >= 0) {
                            onInputEvent(InputEvent.mouseMove(nx, ny))
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (pointerCount == 2) {
                    // Two-finger tap detection: if minimal movement, it's a right-click.
                    // A locked scroll/pinch/rotate is a gesture, not a tap.
                    if (isTwoFingerDragging) {
                        val totalMove = abs(event.getX(0) - lastTwoFingerScrollX) +
                                abs(event.getY(0) - lastTwoFingerScrollY)
                        if (twoFingerGesture.mode == TwoFingerGestureRecognizer.Mode.NONE &&
                            totalMove < 30
                        ) {
                            // Two-finger tap = right click
                            val midX = (event.getX(0) + event.getX(1)) / 2
                            val midY = (event.getY(0) + event.getY(1)) / 2
                            val (nx, ny) = actionPoint(midX, midY)
                            if (nx >= 0) {
                                onInputEvent(InputEvent.rightMouseDown(nx, ny))
                                handler.postDelayed({
                                    onInputEvent(InputEvent.rightMouseUp(nx, ny))
                                }, TAP_DELAY_MS)
                            }
                        }
                        twoFingerGesture.end()
                    }
                    isTwoFingerDragging = false
                }
            }

            MotionEvent.ACTION_UP -> {
                if (isLongPressDragging) {
                    val (nx, ny) = actionPoint(event.x, event.y)
                    if (nx >= 0) {
                        onInputEvent(InputEvent.leftMouseUp(nx, ny))
                    }
                    isLongPressDragging = false
                }
                if (isTwoFingerDragging) {
                    twoFingerGesture.end()
                }
                isTwoFingerDragging = false
            }

            MotionEvent.ACTION_CANCEL -> {
                if (isLongPressDragging) {
                    val (nx, ny) = actionPoint(event.x, event.y)
                    if (nx >= 0) {
                        onInputEvent(InputEvent.leftMouseUp(nx, ny))
                    }
                    isLongPressDragging = false
                }
                twoFingerGesture.cancel()
                isTwoFingerDragging = false
            }
        }

        return true
    }

    private fun handleGenericMotion(event: MotionEvent): Boolean {
        val stylusIndex = findStylusPointerIndex(event) ?: return false
        val isStylusHover = when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_EXIT -> true
            else -> false
        }
        if (!isStylusHover) return false

        cancelActiveFingerGestures(
            event.getX(stylusIndex),
            event.getY(stylusIndex),
            event.eventTime
        )
        return stylusHandler.handleGenericMotionEvent(event)
    }

    /** First stylus or eraser pointer in the event, or null when every pointer is a finger/palm. */
    private fun findStylusPointerIndex(event: MotionEvent): Int? {
        for (index in 0 until event.pointerCount) {
            val toolType = event.getToolType(index)
            if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
                return index
            }
        }
        return null
    }

    /** Releases a long-press drag and stops two-finger scrolling before pen input resumes. */
    private fun cancelActiveFingerGestures(
        x: Float,
        y: Float,
        eventTime: Long = SystemClock.uptimeMillis()
    ) {
        if (isLongPressDragging) {
            val (nx, ny) = actionPoint(x, y)
            if (nx >= 0) onInputEvent(InputEvent.leftMouseUp(nx, ny))
            isLongPressDragging = false
        }
        // A locked magnify/rotate must be closed with phase 8 before pen input resumes.
        twoFingerGesture.cancel()
        isTwoFingerDragging = false

        // Tell the detector the gesture is dead, otherwise a pending long-press or
        // single-tap confirmation timer can still fire after pen input takes over.
        if (fingerDetectorsActive) {
            val cancelEvent = MotionEvent.obtain(
                eventTime,
                eventTime,
                MotionEvent.ACTION_CANCEL,
                x,
                y,
                0
            )
            try {
                gestureDetector.onTouchEvent(cancelEvent)
            } finally {
                cancelEvent.recycle()
            }
            fingerDetectorsActive = false
        }
    }

    /**
     * Stylus positions are absolute: they ignore [cursorMode] entirely. A sample
     * outside the video rect (or outside the view before a rect is known) returns
     * null so the pen does not draw in the letterbox.
     */
    private fun normalizeStylusPoint(x: Float, y: Float): Pair<Double, Double>? {
        if (!hasVideoRect) {
            val width = view.width.toFloat()
            val height = view.height.toFloat()
            if (width <= 0f || height <= 0f) return null
            if (x < 0f || y < 0f || x > width || y > height) return null
            return Pair(
                (x / width).toDouble().coerceIn(0.0, 1.0),
                (y / height).toDouble().coerceIn(0.0, 1.0)
            )
        }

        val relX = x - videoLeft
        val relY = y - videoTop
        if (relX < 0f || relX > videoWidth || relY < 0f || relY > videoHeight) return null

        return Pair(
            (relX / videoWidth).toDouble().coerceIn(0.0, 1.0),
            (relY / videoHeight).toDouble().coerceIn(0.0, 1.0)
        )
    }

    private fun clampStylusPoint(x: Float, y: Float): Pair<Double, Double> {
        if (!hasVideoRect) {
            val width = view.width.toFloat()
            val height = view.height.toFloat()
            if (width <= 0f || height <= 0f) return Pair(0.0, 0.0)
            return Pair(
                (x / width).toDouble().coerceIn(0.0, 1.0),
                (y / height).toDouble().coerceIn(0.0, 1.0)
            )
        }

        return Pair(
            ((x - videoLeft) / videoWidth).toDouble().coerceIn(0.0, 1.0),
            ((y - videoTop) / videoHeight).toDouble().coerceIn(0.0, 1.0)
        )
    }

    private fun normalizePoint(x: Float, y: Float): Pair<Double, Double> {
        if (!hasVideoRect) {
            // Fallback: normalize to full view
            val nx = (x / view.width.toFloat()).toDouble().coerceIn(0.0, 1.0)
            val ny = (y / view.height.toFloat()).toDouble().coerceIn(0.0, 1.0)
            return Pair(nx, ny)
        }

        // Account for letterboxing
        val relX = x - videoLeft
        val relY = y - videoTop

        if (relX < 0 || relX > videoWidth || relY < 0 || relY > videoHeight) {
            // Touch is in letterbox area - clamp to edge
            val nx = (relX / videoWidth).toDouble().coerceIn(0.0, 1.0)
            val ny = (relY / videoHeight).toDouble().coerceIn(0.0, 1.0)
            return Pair(nx, ny)
        }

        val nx = (relX / videoWidth).toDouble().coerceIn(0.0, 1.0)
        val ny = (relY / videoHeight).toDouble().coerceIn(0.0, 1.0)
        return Pair(nx, ny)
    }
}
