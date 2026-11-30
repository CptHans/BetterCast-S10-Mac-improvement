package com.bettercast.receiver.input

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot

/** One stylus/hover/pressure sample, stripped of every Android type so the state machine is pure JVM. */
data class StylusSample(
    val x: Float,
    val y: Float,
    val pressure: Float,
    val tiltRad: Double,
    val orientationRad: Double,
    val eventTimeMs: Long
)

enum class StylusAction { HOVER_ENTER, HOVER_MOVE, HOVER_EXIT, DOWN, MOVE, UP, CANCEL }

enum class PointerTool { STYLUS, ERASER, FINGER, PALM, OTHER }

/**
 * AOSP's palm tool type. The public SDK bundled with this module's compileSdk does
 * not expose `MotionEvent.TOOL_TYPE_PALM` yet, but the platform value is stable.
 */
internal const val ANDROID_TOOL_TYPE_PALM = 5

/** How long a hover exit waits for the tip-down that usually follows it. */
private const val PENDING_EXIT_FLUSH_DELAY_MS = 50L

/**
 * Contract §3 stylus state machine. It never touches Android and never emits an event
 * for a sample outside the video rect except for the final up / hover-exit.
 */
class StylusStateMachine(
    private val doubleTapTimeoutMs: Long,
    private val doubleTapSlopPx: Float,
    private val palmRejectionGraceMs: Long = 300L,
    private val normalizeInRect: (Float, Float) -> Pair<Double, Double>?,
    private val clampToRect: (Float, Float) -> Pair<Double, Double>
) {
    private data class PendingExit(val event: InputEvent, val eventTimeMs: Long)

    private var inHover = false
    private var inContact = false
    private var lastOutOfRangeMs = -1L
    private var lastEventTimeMs = -1L

    /**
     * A hover exit that has been computed but not emitted yet. Systems send a spurious
     * hover exit right before every tip-down, so the exit is held briefly and dropped if
     * contact follows.
     */
    private var pendingExit: PendingExit? = null

    val hasPendingExit: Boolean
        get() = pendingExit != null

    private var strokeStartedWithRightButton = false
    private var activeClickCount = 1

    private var lastTapTimeMs = -1L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var lastTapWasRightButton = false

    private var lastNormalizedX = 0.0
    private var lastNormalizedY = 0.0
    private var hasLastNormalized = false

    /**
     * True while the pen is hovering or touching, and for [palmRejectionGraceMs] after
     * it leaves range so a palm settling just afterwards is still ignored.
     */
    fun isPalmSuppressed(nowMs: Long): Boolean =
        inHover || inContact || pendingExit != null ||
            (lastOutOfRangeMs >= 0 && nowMs - lastOutOfRangeMs < palmRejectionGraceMs)

    /**
     * Emits a held hover exit, if any, and starts the palm grace window at [nowMs]
     * (or at the exit's own event time when no clock is supplied).
     */
    fun flushPendingExit(nowMs: Long? = null): List<InputEvent> {
        val pending = pendingExit ?: return emptyList()
        pendingExit = null
        if (inContact || inHover) return emptyList()
        lastOutOfRangeMs = nowMs ?: pending.eventTimeMs
        return listOf(pending.event)
    }

    fun processStylus(
        action: StylusAction,
        tool: PointerTool,
        buttonStatePrimary: Boolean,
        samples: List<StylusSample>
    ): List<InputEvent> {
        val eraserFlag = if (tool == PointerTool.ERASER) true else null
        val events = mutableListOf<InputEvent>()
        samples.lastOrNull()?.let { lastEventTimeMs = it.eventTimeMs }

        when (action) {
            StylusAction.HOVER_ENTER, StylusAction.HOVER_MOVE -> {
                inHover = true
                // The pen is still in range, so any held exit was spurious.
                pendingExit = null
                for (s in samples) {
                    val (nx, ny) = normalizeInRect(s.x, s.y) ?: continue
                    remember(nx, ny)
                    events += InputEvent.stylus(
                        type = InputEvent.TYPE_MOUSE_MOVE,
                        x = nx,
                        y = ny,
                        pressure = 0.0,
                        altitude = StylusMath.altitudeFromTilt(s.tiltRad),
                        azimuth = StylusMath.azimuthFromOrientation(s.orientationRad),
                        inRange = true,
                        eraser = eraserFlag
                    )
                }
            }

            StylusAction.HOVER_EXIT -> {
                inHover = false
                if (inContact) {
                    // The stroke's own up/exit handling covers this; nothing to hold.
                    pendingExit = null
                    return emptyList()
                }

                val s = samples.lastOrNull()
                val point = when {
                    s != null -> normalizeInRect(s.x, s.y) ?: clampToRect(s.x, s.y)
                    hasLastNormalized -> Pair(lastNormalizedX, lastNormalizedY)
                    else -> return emptyList()
                }
                // Hold the exit until the handler's short timer fires: an immediate
                // tip-down after a hover exit means the exit was spurious.
                pendingExit = PendingExit(
                    event = InputEvent.stylus(
                        type = InputEvent.TYPE_MOUSE_MOVE,
                        x = point.first,
                        y = point.second,
                        pressure = 0.0,
                        inRange = false,
                        eraser = eraserFlag
                    ),
                    eventTimeMs = s?.eventTimeMs ?: lastEventTimeMs
                )
                return emptyList()
            }

            StylusAction.DOWN -> {
                val s = samples.lastOrNull() ?: return emptyList()
                // A down outside the video rect must not start a stroke.
                val (nx, ny) = normalizeInRect(s.x, s.y) ?: return emptyList()
                pendingExit = null
                remember(nx, ny)

                inContact = true
                strokeStartedWithRightButton = buttonStatePrimary

                val elapsed = if (lastTapTimeMs >= 0) s.eventTimeMs - lastTapTimeMs else Long.MAX_VALUE
                val distance = hypot(
                    (s.x - lastTapX).toDouble(),
                    (s.y - lastTapY).toDouble()
                )
                val isDoubleTap = lastTapTimeMs >= 0 &&
                    !lastTapWasRightButton &&
                    !buttonStatePrimary &&
                    elapsed in 0..doubleTapTimeoutMs &&
                    distance <= doubleTapSlopPx.toDouble()

                if (isDoubleTap) {
                    activeClickCount = 2
                    // A third tap starts a fresh pair instead of a triple click.
                    lastTapTimeMs = -1L
                } else {
                    activeClickCount = 1
                    lastTapTimeMs = s.eventTimeMs
                    lastTapX = s.x
                    lastTapY = s.y
                    lastTapWasRightButton = buttonStatePrimary
                }

                events += InputEvent.stylus(
                    type = if (strokeStartedWithRightButton) {
                        InputEvent.TYPE_RIGHT_MOUSE_DOWN
                    } else {
                        InputEvent.TYPE_LEFT_MOUSE_DOWN
                    },
                    x = nx,
                    y = ny,
                    pressure = StylusMath.clampPressure(s.pressure),
                    altitude = StylusMath.altitudeFromTilt(s.tiltRad),
                    azimuth = StylusMath.azimuthFromOrientation(s.orientationRad),
                    inRange = true,
                    eraser = eraserFlag,
                    clickCount = if (activeClickCount == 2) 2 else null
                )
            }

            StylusAction.MOVE -> {
                if (!inContact) return emptyList()
                for (s in samples) {
                    val (nx, ny) = normalizeInRect(s.x, s.y) ?: continue
                    remember(nx, ny)
                    events += InputEvent.stylus(
                        type = InputEvent.TYPE_MOUSE_MOVE,
                        x = nx,
                        y = ny,
                        pressure = StylusMath.clampPressure(s.pressure),
                        altitude = StylusMath.altitudeFromTilt(s.tiltRad),
                        azimuth = StylusMath.azimuthFromOrientation(s.orientationRad),
                        inRange = true,
                        eraser = eraserFlag
                    )
                }
            }

            StylusAction.UP, StylusAction.CANCEL -> {
                if (!inContact) return emptyList()
                val s = samples.lastOrNull()
                inContact = false
                if (!inHover) {
                    if (s != null) lastOutOfRangeMs = s.eventTimeMs
                }
                if (s == null) {
                    // Still end the stroke's button state even without a final sample.
                    strokeStartedWithRightButton = false
                    activeClickCount = 1
                    return emptyList()
                }

                val (nx, ny) = normalizeInRect(s.x, s.y) ?: clampToRect(s.x, s.y)
                remember(nx, ny)
                events += InputEvent.stylus(
                    type = if (strokeStartedWithRightButton) {
                        InputEvent.TYPE_RIGHT_MOUSE_UP
                    } else {
                        InputEvent.TYPE_LEFT_MOUSE_UP
                    },
                    x = nx,
                    y = ny,
                    pressure = 0.0,
                    altitude = StylusMath.altitudeFromTilt(s.tiltRad),
                    azimuth = StylusMath.azimuthFromOrientation(s.orientationRad),
                    inRange = true,
                    eraser = eraserFlag,
                    clickCount = if (activeClickCount == 2) 2 else null
                )
                strokeStartedWithRightButton = false
                activeClickCount = 1
            }
        }

        return events
    }

    private fun remember(x: Double, y: Double) {
        lastNormalizedX = x
        lastNormalizedY = y
        hasLastNormalized = true
    }
}

/**
 * Translates Android [MotionEvent]s into [StylusStateMachine] samples and forwards the
 * resulting wire events. Finger input stays in [TouchHandler].
 */
class StylusHandler(
    private val view: View,
    normalizeInRect: (Float, Float) -> Pair<Double, Double>?,
    clampToRect: (Float, Float) -> Pair<Double, Double>,
    private val onInputEvent: (InputEvent) -> Unit
) {
    private val stateMachine = StylusStateMachine(
        doubleTapTimeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
        doubleTapSlopPx = ViewConfiguration.get(view.context).scaledDoubleTapSlop.toFloat(),
        normalizeInRect = normalizeInRect,
        clampToRect = clampToRect
    )

    private val handler = Handler(Looper.getMainLooper())

    /**
     * A spurious hover exit arrives right before tip-down on some devices. The exit is
     * held for [PENDING_EXIT_FLUSH_DELAY_MS] so a prompt down can cancel it.
     */
    private val pendingExitFlush = Runnable { flushPendingExit() }

    fun isPalmSuppressed(nowMs: Long): Boolean = stateMachine.isPalmSuppressed(nowMs)

    fun handleTouchEvent(event: MotionEvent): Boolean {
        val stylusIndex = findStylusPointerIndex(event) ?: return false

        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> StylusAction.DOWN
            MotionEvent.ACTION_POINTER_DOWN ->
                if (event.actionIndex == stylusIndex) StylusAction.DOWN else return true
            MotionEvent.ACTION_MOVE -> StylusAction.MOVE
            MotionEvent.ACTION_UP -> StylusAction.UP
            MotionEvent.ACTION_POINTER_UP ->
                if (event.actionIndex == stylusIndex) StylusAction.UP else return true
            MotionEvent.ACTION_CANCEL -> StylusAction.CANCEL
            else -> return true
        }

        if (action == StylusAction.DOWN && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.requestUnbufferedDispatch(event)
        }

        dispatch(
            action = action,
            tool = pointerTool(event.getToolType(stylusIndex)),
            buttonStatePrimary = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0,
            samples = samples(event, stylusIndex)
        )
        return true
    }

    fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        val stylusIndex = findStylusPointerIndex(event) ?: return false
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER -> StylusAction.HOVER_ENTER
            MotionEvent.ACTION_HOVER_MOVE -> StylusAction.HOVER_MOVE
            MotionEvent.ACTION_HOVER_EXIT -> StylusAction.HOVER_EXIT
            else -> return false
        }

        dispatch(
            action = action,
            tool = pointerTool(event.getToolType(stylusIndex)),
            buttonStatePrimary = false,
            samples = samples(event, stylusIndex)
        )
        return true
    }

    private fun dispatch(
        action: StylusAction,
        tool: PointerTool,
        buttonStatePrimary: Boolean,
        samples: List<StylusSample>
    ) {
        // A tip-down, re-enter/re-hover, or a newer exit supersedes a held exit.
        val supersedesPendingExit = when (action) {
            StylusAction.DOWN,
            StylusAction.HOVER_ENTER,
            StylusAction.HOVER_MOVE,
            StylusAction.HOVER_EXIT -> true
            else -> false
        }
        if (supersedesPendingExit) {
            handler.removeCallbacks(pendingExitFlush)
        }

        for (event in stateMachine.processStylus(action, tool, buttonStatePrimary, samples)) {
            onInputEvent(event)
        }

        when {
            !stateMachine.hasPendingExit -> handler.removeCallbacks(pendingExitFlush)
            action == StylusAction.HOVER_EXIT ->
                handler.postDelayed(pendingExitFlush, PENDING_EXIT_FLUSH_DELAY_MS)
            // Only a down outside the video rect can leave the exit held; emit it now
            // instead of leaving palm suppression latched forever.
            else -> flushPendingExit()
        }
    }

    private fun flushPendingExit() {
        for (event in stateMachine.flushPendingExit(SystemClock.uptimeMillis())) {
            onInputEvent(event)
        }
    }

    private fun findStylusPointerIndex(event: MotionEvent): Int? {
        for (index in 0 until event.pointerCount) {
            val toolType = event.getToolType(index)
            if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
                return index
            }
        }
        return null
    }

    /** Historical samples first, then the current one, matching contract §3. */
    private fun samples(event: MotionEvent, pointerIndex: Int): List<StylusSample> {
        val result = ArrayList<StylusSample>(event.historySize + 1)
        for (i in 0 until event.historySize) {
            result += StylusSample(
                x = event.getHistoricalX(pointerIndex, i),
                y = event.getHistoricalY(pointerIndex, i),
                pressure = event.getHistoricalPressure(pointerIndex, i),
                tiltRad = event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIndex, i).toDouble(),
                orientationRad = event.getHistoricalAxisValue(
                    MotionEvent.AXIS_ORIENTATION,
                    pointerIndex,
                    i
                ).toDouble(),
                eventTimeMs = event.getHistoricalEventTime(i)
            )
        }
        result += StylusSample(
            x = event.getX(pointerIndex),
            y = event.getY(pointerIndex),
            pressure = event.getPressure(pointerIndex),
            tiltRad = event.getAxisValue(MotionEvent.AXIS_TILT, pointerIndex).toDouble(),
            orientationRad = event.getAxisValue(MotionEvent.AXIS_ORIENTATION, pointerIndex).toDouble(),
            eventTimeMs = event.eventTime
        )
        return result
    }

    private fun pointerTool(toolType: Int): PointerTool = when (toolType) {
        MotionEvent.TOOL_TYPE_STYLUS -> PointerTool.STYLUS
        MotionEvent.TOOL_TYPE_ERASER -> PointerTool.ERASER
        MotionEvent.TOOL_TYPE_FINGER -> PointerTool.FINGER
        ANDROID_TOOL_TYPE_PALM -> PointerTool.PALM
        else -> PointerTool.OTHER
    }
}
