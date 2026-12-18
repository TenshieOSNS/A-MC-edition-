package com.clouddesk.android.input

import kotlin.math.max
import kotlin.math.min

/**
 * Maps between the on-screen view and the remote desktop, including pinch-zoom/pan of the viewport. Pure Kotlin.
 *
 * The video is drawn letterboxed ("contain") inside a view of [viewW] x [viewH]. Zoom is a view transform about the view
 * centre: `screen = (local - centre) * scale + centre + t`, where `t` is the pan translation ([tx], [ty]) in view pixels.
 * The UI applies exactly this transform to the renderer view (scaleX/scaleY/translationX/translationY).
 */
class Viewport {
    var viewW = 0f
        private set
    var viewH = 0f
        private set
    var videoW = 0
        private set
    var videoH = 0
        private set
    var scale = 1f
        private set
    var tx = 0f
        private set
    var ty = 0f
        private set

    fun setView(w: Float, h: Float) {
        viewW = w
        viewH = h
        clampPan()
    }

    fun setVideo(w: Int, h: Int) {
        videoW = w
        videoH = h
    }

    fun reset() {
        scale = 1f
        tx = 0f
        ty = 0f
    }

    /** Zooms by [factor] keeping the content under ([focusX], [focusY]) (screen coordinates) fixed. */
    fun zoomBy(factor: Float, focusX: Float, focusY: Float) {
        if (factor <= 0f || factor.isNaN() || viewW <= 0f || viewH <= 0f) return
        val cx = viewW / 2
        val cy = viewH / 2
        val localX = (focusX - cx - tx) / scale + cx
        val localY = (focusY - cy - ty) / scale + cy
        scale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        tx = focusX - cx - (localX - cx) * scale
        ty = focusY - cy - (localY - cy) * scale
        clampPan()
    }

    fun panBy(dx: Float, dy: Float) {
        tx += dx
        ty += dy
        clampPan()
    }

    val isZoomed: Boolean get() = scale > 1.001f

    /** Screen position -> normalised (0..1) position on the remote monitor; null until the video size is known. */
    fun toRemote(x: Float, y: Float): Pair<Double, Double>? {
        if (videoW <= 0 || videoH <= 0 || viewW <= 0f || viewH <= 0f) return null
        val cx = viewW / 2
        val cy = viewH / 2
        val localX = (x - cx - tx) / scale + cx
        val localY = (y - cy - ty) / scale + cy
        val fitScale = min(viewW / videoW, viewH / videoH)
        val fw = videoW * fitScale
        val fh = videoH * fitScale
        val left = (viewW - fw) / 2
        val top = (viewH - fh) / 2
        val nx = ((localX - left) / fw).toDouble().coerceIn(0.0, 1.0)
        val ny = ((localY - top) / fh).toDouble().coerceIn(0.0, 1.0)
        return nx to ny
    }

    private fun clampPan() {
        val maxX = max(0f, (scale - 1f) * viewW / 2)
        val maxY = max(0f, (scale - 1f) * viewH / 2)
        tx = tx.coerceIn(-maxX, maxX)
        ty = ty.coerceIn(-maxY, maxY)
        if (scale <= 1.001f) {
            tx = 0f
            ty = 0f
        }
    }

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 6f
    }
}
