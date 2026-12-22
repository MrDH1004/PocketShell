package com.neststudio.pocketshell.core

import kotlin.math.hypot
import kotlin.math.min

/**
 * Where the PC picture is on the phone (PC 화면): the video ([videoW]x[videoH], already in the PC monitor's own
 * orientation, so a rotated monitor needs nothing here) is letterboxed into the view ([viewW]x[viewH]) and the view is
 * zoomed by [scale] around its top-left and moved by ([tx], [ty]) (ZoomPanLayout). Touch points are in the
 * (untransformed) ZoomPanLayout's coordinates. The PC side maps 0..1 of the monitor onto its virtual desktop
 * (monitor offset, DPI), so the phone only ever deals with 0..1.
 */
data class ScreenGeometry(
    val viewW: Float, val viewH: Float, val videoW: Int, val videoH: Int,
    val scale: Float = 1f, val tx: Float = 0f, val ty: Float = 0f,
) {
    val valid: Boolean get() = viewW > 0f && viewH > 0f && videoW > 0 && videoH > 0 && scale > 0f

    /** Letterboxed picture inside the unzoomed view: left, top, width, height. */
    private fun picture(): FloatArray {
        val fit = min(viewW / videoW, viewH / videoH)
        val pw = videoW * fit
        val ph = videoH * fit
        return floatArrayOf((viewW - pw) / 2f, (viewH - ph) / 2f, pw, ph)
    }

    /**
     * Touch point → 0..1 of the PC monitor. Null on the black bars (or without a picture) unless [clamp], which pins
     * the point onto the picture's edge (a drag that leaves the picture keeps going along its edge).
     */
    fun toPc(x: Float, y: Float, clamp: Boolean = false): Pair<Float, Float>? {
        if (!valid) return null
        val p = picture()
        val nx = ((x - tx) / scale - p[0]) / p[2]
        val ny = ((y - ty) / scale - p[1]) / p[3]
        // A hair outside (float rounding at the picture's edge) still counts as the edge.
        val inside = nx in -EDGE..1f + EDGE && ny in -EDGE..1f + EDGE
        return if (clamp || inside) nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f) else null
    }

    private companion object {
        const val EDGE = 1e-4f
    }

    /** 0..1 of the PC monitor → point in the ZoomPanLayout (where to draw the PC's pointer). */
    fun toView(nx: Float, ny: Float): Pair<Float, Float>? {
        if (!valid) return null
        val p = picture()
        return (p[0] + nx * p[2]) * scale + tx to (p[1] + ny * p[3]) * scale + ty
    }
}

/**
 * One-finger gestures in control mode, without Android types (times in ms, points in view pixels). The view feeds
 * [down] / [move] / [up] / [cancel] and calls [holdElapsed] [HOLD_MS] after [down]:
 * - tap = left click (a second tap close in time and place lands exactly on the first one, so the PC sees a double click);
 * - hold, then release without moving = right click; hold, then move = left-button drag;
 * - move before the hold = scroll (wheel), like scrolling a phone page;
 * - a second finger cancels (it zooms / pans the view; a drag in progress is released where it was).
 */
class TouchGestures(private val slop: Float, private val listener: Listener) {
    interface Listener {
        fun tap(x: Float, y: Float)
        /** The hold time passed without moving: show that a right click / drag is armed (vibrate). */
        fun held() {}
        fun rightClick(x: Float, y: Float)
        fun dragStart(x: Float, y: Float)
        fun dragMove(x: Float, y: Float)
        fun dragEnd(x: Float, y: Float)
        /** Finger moved by (dx, dy) view pixels while scrolling. */
        fun scroll(dx: Float, dy: Float)
    }

    enum class State { IDLE, PENDING, HELD, DRAG, SCROLL, CANCELLED }

    var state = State.IDLE
        private set
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var lastTapAt = Long.MIN_VALUE / 2

    fun down(x: Float, y: Float, now: Long) {
        state = State.PENDING
        downX = x; downY = y; lastX = x; lastY = y
        downAt = now
    }

    /** Called [HOLD_MS] after [down] (the view posts it); ignored when the finger moved or went up meanwhile. */
    fun holdElapsed(now: Long) {
        if (state == State.PENDING && now - downAt >= HOLD_MS) {
            state = State.HELD
            listener.held()
        }
    }

    fun move(x: Float, y: Float) {
        val far = hypot(x - downX, y - downY) > slop
        when (state) {
            State.PENDING -> if (far) {
                state = State.SCROLL
                listener.scroll(x - downX, y - downY)
            }
            State.HELD -> if (far) {
                state = State.DRAG
                listener.dragStart(downX, downY)
                listener.dragMove(x, y)
            }
            State.DRAG -> listener.dragMove(x, y)
            State.SCROLL -> listener.scroll(x - lastX, y - lastY)
            else -> Unit
        }
        if (state == State.DRAG || state == State.SCROLL) { lastX = x; lastY = y }
    }

    fun up(x: Float, y: Float, now: Long) {
        when (state) {
            State.PENDING -> {
                // Time-wise a tap, even if the hold callback has not run yet.
                if (now - downAt >= HOLD_MS) listener.rightClick(downX, downY) else tap(now)
            }
            State.HELD -> listener.rightClick(downX, downY)
            State.DRAG -> listener.dragEnd(x, y)
            else -> Unit
        }
        state = State.IDLE
    }

    /** A second finger came down, or the system took the touch: nothing more from this finger. */
    fun cancel() {
        if (state == State.DRAG) listener.dragEnd(lastX, lastY)
        if (state != State.IDLE) state = State.CANCELLED
    }

    private fun tap(now: Long) {
        var x = downX
        var y = downY
        if (now - lastTapAt <= DOUBLE_TAP_MS && hypot(x - lastTapX, y - lastTapY) <= slop * 3) {
            x = lastTapX
            y = lastTapY
            lastTapAt = Long.MIN_VALUE / 2 // a third tap starts over
        } else {
            lastTapAt = now
        }
        lastTapX = x
        lastTapY = y
        listener.tap(x, y)
    }

    companion object {
        const val HOLD_MS = 450L
        /** Within Windows' default double-click time (500 ms). */
        const val DOUBLE_TAP_MS = 450L
    }
}

/** Finger scrolling → wheel deltas (120 = one notch), keeping the remainder between messages. */
class WheelAccumulator(private val pxPerNotch: Float) {
    private var x = 0f
    private var y = 0f

    fun add(dx: Float, dy: Float) {
        x += dx
        y += dy
    }

    /**
     * Whole wheel units so far as (horizontal, vertical); finger up = content up = scroll down (negative wheel), finger
     * left = scroll right (positive horizontal wheel).
     */
    fun take(): Pair<Int, Int> {
        val h = (-x / pxPerNotch * 120f).toInt()
        val v = (y / pxPerNotch * 120f).toInt()
        x += h * pxPerNotch / 120f
        y -= v * pxPerNotch / 120f
        return h to v
    }

    fun reset() {
        x = 0f
        y = 0f
    }
}

/** Windows virtual-key codes the phone sends, and sticky modifiers applied to the next key or typed character. */
object RemoteKeys {
    const val VK_BACK = 0x08
    const val VK_TAB = 0x09
    const val VK_RETURN = 0x0D
    const val VK_ESCAPE = 0x1B
    const val VK_PRIOR = 0x21
    const val VK_NEXT = 0x22
    const val VK_END = 0x23
    const val VK_HOME = 0x24
    const val VK_LEFT = 0x25
    const val VK_UP = 0x26
    const val VK_RIGHT = 0x27
    const val VK_DOWN = 0x28
    const val VK_DELETE = 0x2E
    const val VK_LWIN = 0x5B

    /** Android KeyEvent key codes (the IME's own key events) → VK; null for keys without a mapping. */
    fun vkForKeyCode(keyCode: Int): Int? = when (keyCode) {
        67 -> VK_BACK          // KEYCODE_DEL
        112 -> VK_DELETE       // KEYCODE_FORWARD_DEL
        66, 160 -> VK_RETURN   // KEYCODE_ENTER, KEYCODE_NUMPAD_ENTER
        61 -> VK_TAB
        111 -> VK_ESCAPE
        21 -> VK_LEFT
        19 -> VK_UP
        22 -> VK_RIGHT
        20 -> VK_DOWN
        122 -> VK_HOME         // KEYCODE_MOVE_HOME
        123 -> VK_END          // KEYCODE_MOVE_END
        92 -> VK_PRIOR         // KEYCODE_PAGE_UP
        93 -> VK_NEXT          // KEYCODE_PAGE_DOWN
        else -> null
    }

    /**
     * What to send for typed [text] while [mods] are on: one letter / digit with a modifier becomes that key with the
     * modifiers (Ctrl+C, Alt+F4 needs the F key row, Win+E), anything else is plain text (modifiers do not apply).
     * Shift alone does not turn a character into a key (the character is already the shifted one).
     */
    fun forText(text: String, mods: Set<String>): String {
        val active = mods - "shift"
        if (active.isNotEmpty() && text.length == 1) {
            val c = text[0]
            val vk = when (c) {
                in 'a'..'z' -> c.code - 'a'.code + 0x41
                in 'A'..'Z' -> c.code - 'A'.code + 0x41
                in '0'..'9' -> c.code
                ' ' -> 0x20
                else -> null
            }
            if (vk != null) return ScreenProtocol.keyMessage(vk, ordered(mods))
        }
        return ScreenProtocol.textMessage(text)
    }

    /** ctrl, alt, shift, win: the order they are pressed on the PC. */
    fun ordered(mods: Set<String>): List<String> = listOf("ctrl", "alt", "shift", "win").filter { it in mods }
}

/**
 * Between the phone's IME and the PC: the IME composes (Korean syllables, suggestions) in a local buffer that is
 * shown as a preview and never sent; only committed text goes to the PC. Deleting with nothing composed is a
 * backspace on the PC. [send] gets the messages; [preview] the composing text ("" = none).
 */
class ImeBridge(private val send: (Out) -> Unit, private val preview: (String) -> Unit) {
    sealed class Out {
        data class Text(val text: String) : Out()
        data class Key(val vk: Int) : Out()
    }

    var composing = ""
        private set

    fun setComposing(text: String) {
        composing = text
        preview(text)
    }

    /** The IME's final text for the composing region (or new text); replaces the composing text. */
    fun commit(text: String) {
        composing = ""
        preview("")
        if (text.isNotEmpty()) send(Out.Text(text))
    }

    /** The IME ends composing as is (focus moves, a key is pressed). */
    fun finishComposing() {
        val t = composing
        composing = ""
        preview("")
        if (t.isNotEmpty()) send(Out.Text(t))
    }

    /** deleteSurroundingText with nothing composed: the text is on the PC, delete it there. */
    fun delete(before: Int, after: Int) {
        if (composing.isNotEmpty()) return
        repeat(before.coerceIn(0, 64)) { send(Out.Key(RemoteKeys.VK_BACK)) }
        repeat(after.coerceIn(0, 64)) { send(Out.Key(RemoteKeys.VK_DELETE)) }
    }

    /** A key event from the IME (Backspace / Enter on many keyboards) or a hardware keyboard. */
    fun key(keyCode: Int, unicodeChar: Int) {
        val vk = RemoteKeys.vkForKeyCode(keyCode)
        if (vk != null) {
            finishComposing()
            send(Out.Key(vk))
        } else if (unicodeChar > 0) {
            finishComposing() // the composing text comes first, then the typed character
            commit(String(Character.toChars(unicodeChar)))
        }
    }
}

/** Sends at most one message per [intervalMs] from a stream of updates, always delivering the last one. */
class Throttle(private val intervalMs: Long) {
    private var lastAt = Long.MIN_VALUE / 2

    /** True when an update at [now] may go out now. */
    fun ready(now: Long): Boolean {
        if (now - lastAt < intervalMs) return false
        lastAt = now
        return true
    }

    fun reset() {
        lastAt = Long.MIN_VALUE / 2
    }
}
