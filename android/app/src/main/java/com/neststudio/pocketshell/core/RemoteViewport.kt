package com.neststudio.pocketshell.core

import kotlin.math.max
import kotlin.math.min

/**
 * Where the PC picture is on the phone (PC 화면), without Android types. The picture ([contentW]x[contentH], any
 * unit: only the shape matters) is fitted into the view minus its fixed bars, then zoomed by [zoom] and moved. The
 * keyboard covers the bottom without changing the size: the picture only moves, so what is typed into can be brought
 * above it. Smaller than the free area = centered in it, larger = always covers it.
 * The PC side maps 0..1 of the monitor onto its virtual desktop (monitor offset, DPI); the phone only deals with 0..1.
 */
class RemoteViewport {
    private var viewW = 0f
    private var viewH = 0f
    private var left = 0f
    private var top = 0f
    private var right = 0f
    private var bottom = 0f
    private var covered = 0f
    private var contentW = 0f
    private var contentH = 0f
    private var pcW = 0f

    var zoom = 1f
        private set
    /** Top-left corner of the picture in the view. */
    var x = 0f
        private set
    var y = 0f
        private set

    val valid: Boolean get() = viewW - left - right > 0f && viewH - top - bottom > 0f && contentW > 0f && contentH > 0f
    private val fit: Float get() = min((viewW - left - right) / contentW, (viewH - top - bottom) / contentH)
    val width: Float get() = if (valid) contentW * fit * zoom else 0f
    val height: Float get() = if (valid) contentH * fit * zoom else 0f

    /** The free area: below the top bar, above the key row or the keyboard. */
    private val freeBottom: Float get() = max(top + 1f, viewH - max(bottom, covered))

    /** Phone pixels per PC pixel: how large letters are, whatever the orientation. */
    val scale: Float get() = if (valid) contentW * fit * zoom / pcW else 0f

    /** The picture's place itself, for moving smoothly: on the way from one to another every point moves in a straight line. */
    data class Pose(val zoom: Float, val x: Float, val y: Float)

    val pose: Pose get() = Pose(zoom, x, y)

    /** The place [l] would give, without going there. */
    fun poseOf(l: Look): Pose {
        val now = pose
        show(l)
        return pose.also { set(now) }
    }

    /** [t] = 0..1 of the way. */
    fun glide(from: Pose, to: Pose, t: Float) =
        set(Pose(from.zoom + (to.zoom - from.zoom) * t, from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t))

    private fun set(p: Pose) {
        zoom = p.zoom; x = p.x; y = p.y
    }

    /** The zoom with [pxPerPc] phone pixels per PC pixel. */
    fun zoomFor(pxPerPc: Float): Float = if (valid) (pxPerPc * pcW / (contentW * fit)).coerceIn(1f, maxZoom) else 1f

    /** Height of [h] (0..1 of the picture) in PC pixels. */
    fun pcHeight(h: Float): Float = if (contentW > 0f) h * contentH * pcW / contentW else 0f

    /**
     * The point typed at in the middle of the free area's height; the field's start at the left edge while the point
     * is well inside then, else the point right of the middle (most of what was just typed is left of it).
     */
    fun lookAt(z: Float, atX: Float, atY: Float, fieldX: Float?, margin: Float): Look {
        if (!valid) return Look(z, atX, atY)
        val w = contentW * fit * z
        val free = viewW - left - right
        val px = if (fieldX != null && atX >= fieldX && (atX - fieldX) * w + margin <= free * 0.7f) margin - fieldX * w else free * 0.6f - atX * w
        return Look(z, (free / 2f - px) / w, atY)
    }

    /** What is looked at: kept per monitor and across a rotation ([cx], [cy] = 0..1 of the picture at the free area's center). */
    data class Look(val zoom: Float, val cx: Float, val cy: Float)

    fun look(): Look {
        if (!valid) return Look(zoom, 0.5f, 0.5f)
        return Look(zoom, ((left + viewW - right) / 2f - x) / width, ((top + freeBottom) / 2f - y) / height)
    }

    fun show(l: Look) {
        zoom = l.zoom
        if (!valid) return
        zoom = zoom.coerceIn(1f, maxZoom)
        x = (left + viewW - right) / 2f - l.cx * width
        y = (top + freeBottom) / 2f - l.cy * height
        clamp()
    }

    fun setView(w: Float, h: Float, left: Float, top: Float, right: Float, bottom: Float) {
        if (w == viewW && h == viewH && left == this.left && top == this.top && right == this.right && bottom == this.bottom) return
        val l = look()
        val before = if (valid) fit else 0f
        viewW = w; viewH = h
        this.left = left; this.top = top; this.right = right; this.bottom = bottom
        // Rotated while zoomed: letters keep their size. The whole picture stays the whole picture.
        show(if (before > 0f && valid && l.zoom > 1f) l.copy(zoom = l.zoom * before / fit) else l)
    }

    /** [px] = height from the view's bottom that the keyboard (and the key row on it) covers; 0 = closed. */
    fun setCovered(px: Float) {
        covered = px
        clamp()
    }

    /** [pcWidth] = the monitor's width in its own pixels, for 100%. */
    fun setContent(w: Int, h: Int, pcWidth: Int) {
        val l = look()
        contentW = w.toFloat(); contentH = h.toFloat(); pcW = pcWidth.toFloat()
        show(l)
    }

    /** One PC pixel = one phone pixel. */
    private val actualZoom: Float get() = if (valid) pcW / (contentW * fit) else 1f
    private val maxZoom: Float get() = max(MAX_ZOOM, actualZoom * 2f)

    enum class Fit { SCREEN, FILL, ACTUAL }

    fun fitTo(f: Fit) {
        if (!valid) return
        val l = look()
        val z = when (f) {
            Fit.SCREEN -> 1f
            Fit.FILL -> max((viewW - left - right) / contentW, (viewH - top - bottom) / contentH) / fit
            Fit.ACTUAL -> actualZoom
        }
        show(l.copy(zoom = z))
    }

    /** Zooms by [factor], the picture's point under ([fx], [fy]) stays there. */
    fun zoomBy(factor: Float, fx: Float, fy: Float) {
        if (!valid) return
        val next = (zoom * factor).coerceIn(1f, maxZoom)
        val f = next / zoom
        x = fx - (fx - x) * f
        y = fy - (fy - y) * f
        zoom = next
        clamp()
    }

    /** Moves the picture; what is left over at an edge is returned (0, 0 = all of it was used). */
    fun panBy(dx: Float, dy: Float): Pair<Float, Float> {
        val wx = x + dx
        val wy = y + dy
        x = wx; y = wy
        clamp()
        return wx - x to wy - y
    }

    /** Some of the picture is outside the free area: a one-finger drag moves it. */
    val canPan: Boolean get() = valid && (width > viewW - left - right + 1f || height > freeBottom - top + 1f)

    /** Moves the picture just enough that the point (0..1 of the picture) is at least [margin] inside the free area. */
    fun ensureVisible(nx: Float, ny: Float, margin: Float): Boolean {
        val p = toView(nx, ny) ?: return false
        val bx = x
        val by = y
        val mx = min(margin, (viewW - left - right) / 3f)
        val my = min(margin, (freeBottom - top) / 3f)
        x += p.first.coerceIn(left + mx, viewW - right - mx) - p.first
        y += p.second.coerceIn(top + my, freeBottom - my) - p.second
        clamp()
        return x != bx || y != by
    }

    /** How far (px) a point is inside the strip of [width] along the free area's edges, as a direction to move the picture (-1..1). */
    fun edgePull(px: Float, py: Float, width: Float): Pair<Float, Float> {
        fun pull(v: Float, lo: Float, hi: Float) = when {
            v < lo + width -> ((lo + width - v) / width).coerceAtMost(1f)
            v > hi - width -> -((v - hi + width) / width).coerceAtMost(1f)
            else -> 0f
        }
        return pull(px, left, viewW - right) to pull(py, top, freeBottom)
    }

    private fun clamp() {
        if (!valid) return
        x = axis(x, width, left, viewW - right)
        y = axis(y, height, top, freeBottom)
    }

    private fun axis(at: Float, size: Float, lo: Float, hi: Float) =
        if (size <= hi - lo) lo + (hi - lo - size) / 2f else at.coerceIn(hi - size, lo)

    /**
     * Touch point → 0..1 of the PC monitor. Null beside the picture (or without one) unless [clamp], which pins the
     * point onto the picture's edge (a drag that leaves the picture keeps going along its edge).
     */
    fun toPc(px: Float, py: Float, clamp: Boolean = false): Pair<Float, Float>? {
        if (!valid) return null
        val nx = (px - x) / width
        val ny = (py - y) / height
        // A hair outside (float rounding at the picture's edge) still counts as the edge.
        val inside = nx in -EDGE..1f + EDGE && ny in -EDGE..1f + EDGE
        return if (clamp || inside) nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f) else null
    }

    fun toView(nx: Float, ny: Float): Pair<Float, Float>? = if (valid) x + nx * width to y + ny * height else null

    companion object {
        const val MAX_ZOOM = 6f
        private const val EDGE = 1e-4f
    }
}
