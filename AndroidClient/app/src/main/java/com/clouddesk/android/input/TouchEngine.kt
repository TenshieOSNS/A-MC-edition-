package com.clouddesk.android.input

import com.clouddesk.android.core.InputMode
import com.clouddesk.android.core.MouseButton
import kotlin.math.abs
import kotlin.math.hypot

/** One finger currently touching the screen (view pixels). */
data class TouchPoint(val id: Long, val x: Float, val y: Float)

/** Where gestures end up. The session layer implements it by sending messages (only if the `input` permission was granted). */
interface PointerSink {
    fun moveAbsolute(nx: Double, ny: Double)
    fun moveRelative(dx: Int, dy: Int)
    fun button(button: MouseButton, down: Boolean)
    fun wheel(dx: Int, dy: Int)
}

data class TouchConfig(
    val touchSlopPx: Float = 16f,
    val longPressMs: Long = 500,
    val doubleTapMs: Long = 300,
    val doubleTapSlopPx: Float = 48f,
    val twoFingerTapMs: Long = 300,
    /** Remote pixels per finger pixel in trackpad mode. */
    val cursorSensitivity: Float = 1.5f,
    /** Wheel units (120 = one notch) per finger pixel when scrolling with two fingers. */
    val wheelUnitsPerPx: Float = 2f,
    val minWheelEmit: Float = 15f,
    /** Change of finger distance (px) before a two-finger gesture counts as pinch-zoom rather than scroll. */
    val zoomSpanThresholdPx: Float = 24f,
    val minMoveIntervalMs: Long = 8,
)

/**
 * Turns a stream of touch snapshots into pointer actions. Pure Kotlin, no Android types, so it is unit-tested on the JVM.
 *
 * Gestures
 *  - tap = left click (direct: at the touched point; trackpad: at the pointer); a second quick tap = a second click (double-click)
 *  - long-press without moving = right click
 *  - one-finger drag: direct mode = left-button drag from the touched point; trackpad = move the pointer
 *    (tap, then touch again quickly and drag = left-button drag)
 *  - two-finger drag = scroll ("natural": content follows the fingers); two-finger tap = right click
 *  - pinch / two-finger drag with changing distance = zoom + pan the VIEWPORT (local only, nothing is sent)
 *  - without the `input` permission nothing is ever sent; a one-finger drag pans the zoomed viewport instead
 *
 * Call [onTouch] with the full list of fingers that are down on EVERY touch event (an empty list = everything lifted), and
 * [onTick] about every 30 ms while any finger is down (long-press detection).
 */
class TouchEngine(
    private val sink: PointerSink,
    private val viewport: Viewport,
    private val mode: () -> InputMode,
    private val inputAllowed: () -> Boolean,
    private val onViewportChanged: () -> Unit = {},
    private val config: TouchConfig = TouchConfig(),
) {
    private enum class State { IDLE, PENDING, DRAG_DIRECT, MOVE_TRACKPAD, TAP_DRAG, PAN_VIEW, LONG_DONE, TWO, SCROLL, ZOOM, IGNORE }

    private var state = State.IDLE
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastTapUpTime = Long.MIN_VALUE / 2
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var tapDragCandidate = false
    private var leftDown = false
    private var accX = 0f
    private var accY = 0f
    private var wheelAccX = 0f
    private var wheelAccY = 0f
    private var lastMoveSent = Long.MIN_VALUE / 2
    private var pendingAbs: Pair<Double, Double>? = null

    // two-finger state
    private var twoStartTime = 0L
    private var startSpan = 0f
    private var startCx = 0f
    private var startCy = 0f
    private var lastSpan = 0f
    private var lastCx = 0f
    private var lastCy = 0f

    /** True while this engine itself holds the left mouse button down (for tests and for the stuck-input guard). */
    val isLeftButtonDown: Boolean get() = leftDown

    fun onTouch(timeMs: Long, points: List<TouchPoint>) {
        val p = if (points.size > 2) points.sortedBy { it.id }.take(2) else points.sortedBy { it.id }
        val n = p.size
        when (state) {
            State.IDLE -> when {
                n == 1 -> startSingle(timeMs, p[0])
                n >= 2 -> startTwo(timeMs, p[0], p[1])
            }
            State.PENDING -> when {
                n == 0 -> finishTap(timeMs)
                n >= 2 -> startTwo(timeMs, p[0], p[1])
                else -> pendingMove(timeMs, p[0])
            }
            State.DRAG_DIRECT, State.MOVE_TRACKPAD, State.TAP_DRAG, State.PAN_VIEW -> when {
                n == 0 -> endSingle(timeMs)
                n >= 2 -> { releaseLeft(); flushAbs(); startTwo(timeMs, p[0], p[1]) }
                else -> singleMove(timeMs, p[0])
            }
            State.LONG_DONE -> {
                if (n == 0) state = State.IDLE else if (n >= 2) state = State.IGNORE
            }
            State.TWO, State.SCROLL, State.ZOOM -> when {
                n == 0 -> endTwo(timeMs)
                n == 1 -> state = State.IGNORE      // one finger left: wait until everything is lifted
                else -> twoMove(p[0], p[1])
            }
            State.IGNORE -> {
                if (n == 0) state = State.IDLE
            }
        }
    }

    /** Long-press detection. Cheap; call it regularly while a finger is down. */
    fun onTick(timeMs: Long) {
        if (state == State.PENDING && timeMs - downTime >= config.longPressMs) {
            if (inputAllowed()) {
                if (mode() == InputMode.DIRECT) moveAbsAt(downX, downY)
                click(MouseButton.RIGHT)
            }
            state = State.LONG_DONE
        }
    }

    /** The gesture was cancelled by the system or the screen went away: release anything held. */
    fun cancel() {
        releaseLeft()
        flushAbs()
        state = State.IDLE
    }

    // ------------------------------------------------------------------ single finger

    private fun startSingle(t: Long, pt: TouchPoint) {
        state = State.PENDING
        downTime = t
        downX = pt.x; downY = pt.y; lastX = pt.x; lastY = pt.y
        accX = 0f; accY = 0f
        tapDragCandidate = mode() == InputMode.TRACKPAD &&
            t - lastTapUpTime <= config.doubleTapMs &&
            hypot(pt.x - lastTapX, pt.y - lastTapY) <= config.doubleTapSlopPx
    }

    private fun pendingMove(t: Long, pt: TouchPoint) {
        if (hypot(pt.x - downX, pt.y - downY) <= config.touchSlopPx) return
        if (!inputAllowed()) {
            state = State.PAN_VIEW
            lastX = pt.x; lastY = pt.y
            return
        }
        if (mode() == InputMode.DIRECT) {
            moveAbsAt(downX, downY)
            pressLeft()
            state = State.DRAG_DIRECT
            moveAbsAt(pt.x, pt.y, t)
        } else {
            if (tapDragCandidate) { pressLeft(); state = State.TAP_DRAG } else state = State.MOVE_TRACKPAD
        }
        lastX = pt.x; lastY = pt.y
    }

    private fun singleMove(t: Long, pt: TouchPoint) {
        when (state) {
            State.DRAG_DIRECT -> moveAbsAt(pt.x, pt.y, t)
            State.MOVE_TRACKPAD, State.TAP_DRAG -> {
                accX += (pt.x - lastX) * config.cursorSensitivity
                accY += (pt.y - lastY) * config.cursorSensitivity
                if (t - lastMoveSent >= config.minMoveIntervalMs) {
                    val ix = accX.toInt()
                    val iy = accY.toInt()
                    if (ix != 0 || iy != 0) {
                        accX -= ix; accY -= iy
                        sink.moveRelative(ix, iy)
                        lastMoveSent = t
                    }
                }
            }
            State.PAN_VIEW -> {
                viewport.panBy(pt.x - lastX, pt.y - lastY)
                onViewportChanged()
            }
            else -> Unit
        }
        lastX = pt.x; lastY = pt.y
    }

    private fun endSingle(t: Long) {
        if (state == State.MOVE_TRACKPAD || state == State.TAP_DRAG) {
            val ix = accX.toInt()
            val iy = accY.toInt()
            if (ix != 0 || iy != 0) sink.moveRelative(ix, iy)
        }
        flushAbs()
        releaseLeft()
        state = State.IDLE
    }

    private fun finishTap(t: Long) {
        if (inputAllowed()) {
            if (mode() == InputMode.DIRECT) moveAbsAt(downX, downY)
            click(MouseButton.LEFT)
        }
        lastTapUpTime = t
        lastTapX = downX; lastTapY = downY
        state = State.IDLE
    }

    // ------------------------------------------------------------------ two fingers

    private fun startTwo(t: Long, a: TouchPoint, b: TouchPoint) {
        state = State.TWO
        twoStartTime = t
        startSpan = hypot(a.x - b.x, a.y - b.y)
        startCx = (a.x + b.x) / 2; startCy = (a.y + b.y) / 2
        lastSpan = startSpan; lastCx = startCx; lastCy = startCy
        wheelAccX = 0f; wheelAccY = 0f
    }

    private fun twoMove(a: TouchPoint, b: TouchPoint) {
        val span = hypot(a.x - b.x, a.y - b.y)
        val cx = (a.x + b.x) / 2
        val cy = (a.y + b.y) / 2
        if (state == State.TWO) {
            if (abs(span - startSpan) > config.zoomSpanThresholdPx) state = State.ZOOM
            else if (hypot(cx - startCx, cy - startCy) > config.touchSlopPx) state = State.SCROLL
        }
        when (state) {
            State.ZOOM -> {
                if (lastSpan > 0f) viewport.zoomBy(span / lastSpan, cx, cy)
                viewport.panBy(cx - lastCx, cy - lastCy)
                onViewportChanged()
            }
            State.SCROLL -> scroll(cx - lastCx, cy - lastCy)
            else -> Unit
        }
        lastSpan = span; lastCx = cx; lastCy = cy
    }

    private fun scroll(fingerDx: Float, fingerDy: Float) {
        if (!inputAllowed()) return
        wheelAccY += fingerDy * config.wheelUnitsPerPx       // fingers down = content follows = scroll up = positive
        wheelAccX += -fingerDx * config.wheelUnitsPerPx      // fingers left = reveal right = positive
        var dx = 0
        var dy = 0
        if (abs(wheelAccY) >= config.minWheelEmit) { dy = wheelAccY.toInt(); wheelAccY -= dy }
        if (abs(wheelAccX) >= config.minWheelEmit) { dx = wheelAccX.toInt(); wheelAccX -= dx }
        if (dx != 0 || dy != 0) sink.wheel(dx, dy)
    }

    private fun endTwo(t: Long) {
        if (state == State.TWO && t - twoStartTime <= config.twoFingerTapMs && inputAllowed()) {
            if (mode() == InputMode.DIRECT) moveAbsAt(startCx, startCy)
            click(MouseButton.RIGHT)
        }
        state = State.IDLE
    }

    // ------------------------------------------------------------------ helpers

    private fun click(b: MouseButton) {
        sink.button(b, true)
        sink.button(b, false)
    }

    private fun pressLeft() {
        if (!leftDown) { sink.button(MouseButton.LEFT, true); leftDown = true }
    }

    private fun releaseLeft() {
        if (leftDown) { sink.button(MouseButton.LEFT, false); leftDown = false }
    }

    private fun moveAbsAt(x: Float, y: Float, t: Long? = null) {
        val r = viewport.toRemote(x, y) ?: return
        if (t != null && t - lastMoveSent < config.minMoveIntervalMs) { pendingAbs = r; return }
        pendingAbs = null
        sink.moveAbsolute(r.first, r.second)
        if (t != null) lastMoveSent = t
    }

    private fun flushAbs() {
        pendingAbs?.let { sink.moveAbsolute(it.first, it.second) }
        pendingAbs = null
    }
}
