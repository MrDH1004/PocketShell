package com.neststudio.pocketshell.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/**
 * Finger gestures on PC 화면, without Android types (times in ms, points in view pixels). It only tells gestures
 * apart; what they do (touch or trackpad mode, view only) is up to the listener:
 * - 1, 2 or 3 fingers down and up without moving = [Listener.tap];
 * - one finger held [HOLD_MS] = [Listener.held]; then up = [Listener.holdRelease], moved = a drag;
 * - one finger moved before that = [Listener.move];
 * - two fingers: moving together = [Listener.scroll], against each other (or one around the other) = [Listener.pinch].
 * A decision holds until every finger is up: lifting one finger of a pinch or scroll, a finger too many, or a second
 * finger during a drag (which ends it) leads to nothing else, so no stray click follows. The caller runs
 * [holdElapsed] [HOLD_MS] after the first finger's [down].
 */
class RemoteGestures(private val slop: Float, private val listener: Listener) {
    interface Listener {
        fun tap(fingers: Int, x: Float, y: Float)
        /** The hold time passed: a drag can start (vibrate). */
        fun held(x: Float, y: Float)
        fun holdRelease(x: Float, y: Float)
        fun dragStart(x: Float, y: Float)
        fun dragMove(x: Float, y: Float, dx: Float, dy: Float, dtMs: Long)
        fun dragEnd()
        fun move(dx: Float, dy: Float, dtMs: Long)
        /** The finger went up while moving, with this speed (px/s); 0 when it had stopped. */
        fun moveEnd(vx: Float, vy: Float)
        /** Two fingers start to scroll around (x, y). */
        fun scrollStart(x: Float, y: Float)
        fun scroll(dx: Float, dy: Float)
        fun scrollEnd(vx: Float, vy: Float)
        fun pinch(x: Float, y: Float, factor: Float, dx: Float, dy: Float)
    }

    enum class State { IDLE, ONE, HELD, DRAG, MOVE, MULTI, SCROLL, PINCH, DEAD }

    /** A finger: where it came down ([x0], [y0]) and where it is. */
    data class Finger(val id: Int, val x: Float, val y: Float)

    private class Track(val id: Int, var x0: Float, var y0: Float) {
        var x = x0
        var y = y0
        val far get() = hypot(x - x0, y - y0)
    }

    var state = State.IDLE
        private set
    private val fingers = ArrayList<Track>()
    private var most = 0
    private var mayTap = true
    private var downAt = 0L
    /** Average of the down points of all fingers of a tap. */
    private var tapX = 0f
    private var tapY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f
    private var lastAt = 0L
    private var lockX = false
    private var lockY = false
    private val speed = Speed()

    /** [quiet]: this touch only stops something (a scroll still running): it is no tap. */
    fun down(id: Int, x: Float, y: Float, now: Long, quiet: Boolean = false) {
        if (fingers.isEmpty()) {
            state = State.ONE
            most = 0
            mayTap = !quiet
            downAt = now
            tapX = 0f; tapY = 0f
            lastX = x; lastY = y; lastAt = now
        }
        fingers += Track(id, x, y)
        tapX += x; tapY += y
        most = maxOf(most, fingers.size)
        if (fingers.size == 1) return
        when (state) {
            State.ONE, State.MULTI -> state = if (fingers.size <= MAX_FINGERS) State.MULTI else State.DEAD
            State.MOVE -> {
                // The first finger of a scroll / pinch often moves before the second one lands.
                listener.moveEnd(0f, 0f)
                mayTap = false
                state = State.MULTI
                for (f in fingers) { f.x0 = f.x; f.y0 = f.y }
            }
            State.DRAG -> { listener.dragEnd(); state = State.DEAD }
            State.HELD -> state = State.DEAD
            State.SCROLL -> { listener.scrollEnd(0f, 0f); state = State.DEAD }
            else -> state = State.DEAD
        }
    }

    fun holdElapsed(now: Long) {
        if (state == State.ONE && mayTap && now - downAt >= HOLD_MS) {
            state = State.HELD
            listener.held(fingers[0].x0, fingers[0].y0)
        }
    }

    fun move(points: List<Finger>, now: Long) {
        for (p in points) fingers.firstOrNull { it.id == p.id }?.let { it.x = p.x; it.y = p.y }
        val f = fingers.firstOrNull() ?: return
        when (state) {
            State.ONE -> if (f.far > slop) {
                state = State.MOVE
                speed.reset()
                one(f, now) { dx, dy, dt -> listener.move(dx, dy, dt) }
            }
            State.MOVE -> one(f, now) { dx, dy, dt -> listener.move(dx, dy, dt) }
            State.HELD -> if (f.far > slop) {
                state = State.DRAG
                listener.dragStart(f.x0, f.y0)
                one(f, now) { dx, dy, dt -> listener.dragMove(f.x, f.y, dx, dy, dt) }
            }
            State.DRAG -> one(f, now) { dx, dy, dt -> listener.dragMove(f.x, f.y, dx, dy, dt) }
            State.MULTI -> decide(now)
            State.SCROLL -> two { cx, cy, _ ->
                speed.add(cx, cy, now)
                listener.scroll(if (lockY) 0f else cx - lastX, if (lockX) 0f else cy - lastY)
            }
            State.PINCH -> two { cx, cy, span ->
                listener.pinch(cx, cy, if (lastSpan > 1f && span > 1f) span / lastSpan else 1f, cx - lastX, cy - lastY)
            }
            else -> Unit
        }
    }

    private inline fun one(f: Track, now: Long, tell: (Float, Float, Long) -> Unit) {
        val dx = f.x - lastX
        val dy = f.y - lastY
        speed.add(f.x, f.y, now)
        if (dx != 0f || dy != 0f) tell(dx, dy, (now - lastAt).coerceAtLeast(1))
        lastX = f.x; lastY = f.y; lastAt = now
    }

    private inline fun two(tell: (Float, Float, Float) -> Unit) {
        val (a, b) = fingers
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f
        val span = hypot(a.x - b.x, a.y - b.y)
        tell(cx, cy, span)
        lastX = cx; lastY = cy; lastSpan = span
    }

    /** Two or three fingers are down and have not moved yet: is this a scroll or a pinch? */
    private fun decide(now: Long) {
        if (fingers.maxOf { it.far } <= slop) return
        if (fingers.size != 2 || most > 2) {
            // Three fingers moving, or one of a two-finger tap staying down and moving: nothing.
            if (fingers.maxOf { it.far } > slop * 2) state = State.DEAD
            return
        }
        val (a, b) = fingers
        val ax = a.x - a.x0
        val ay = a.y - a.y0
        val bx = b.x - b.x0
        val by = b.y - b.y0
        val together = ax * bx + ay * by > 0f
        when {
            // Both moved: same way = scroll, unless the distance between them changed more than they travelled together.
            minOf(a.far, b.far) > slop / 2f -> {
                val spread = abs(hypot(a.x - b.x, a.y - b.y) - hypot(a.x0 - b.x0, a.y0 - b.y0))
                val travel = hypot(ax + bx, ay + by) / 2f
                start(if (together && travel > spread) State.SCROLL else State.PINCH, now)
            }
            // One finger rests: a pinch around it, once it is clear that the other is not just late.
            maxOf(a.far, b.far) > slop * 3f -> start(State.PINCH, now)
        }
    }

    private fun start(s: State, now: Long) {
        state = s
        val (a, b) = fingers
        val sx = (a.x0 + b.x0) / 2f
        val sy = (a.y0 + b.y0) / 2f
        if (s == State.SCROLL) {
            val dx = abs((a.x + b.x) / 2f - sx)
            val dy = abs((a.y + b.y) / 2f - sy)
            lockY = dy > dx * 1.7f // a mostly vertical scroll does not wobble sideways
            lockX = dx > dy * 1.7f
            speed.reset()
            listener.scrollStart(sx, sy)
        }
        two { cx, cy, _ ->
            speed.add(cx, cy, now)
            if (s == State.SCROLL) listener.scroll(if (lockY) 0f else cx - sx, if (lockX) 0f else cy - sy)
        } // a pinch starts from here: no jump by the slop
    }

    fun up(id: Int, x: Float, y: Float, now: Long) {
        // The up event carries the last position; a finger that slid off at the very end still counts as moved.
        if (fingers.any { it.id == id }) move(listOf(Finger(id, x, y)), now)
        val f = fingers.firstOrNull { it.id == id } ?: return
        when (state) {
            State.ONE -> if (mayTap) {
                // Time-wise a hold, even if the hold callback has not run yet.
                if (now - downAt >= HOLD_MS) listener.holdRelease(f.x0, f.y0) else listener.tap(1, f.x0, f.y0)
            }
            State.HELD -> listener.holdRelease(f.x0, f.y0)
            State.DRAG -> listener.dragEnd()
            State.MOVE -> speed.at(now).let { listener.moveEnd(it.first, it.second) }
            State.MULTI -> if (fingers.size == 1 && mayTap && now - downAt <= MULTI_TAP_MS) listener.tap(most, tapX / most, tapY / most)
            State.SCROLL -> {
                val (vx, vy) = speed.at(now)
                listener.scrollEnd(if (lockY) 0f else vx, if (lockX) 0f else vy)
                state = State.DEAD
            }
            State.PINCH -> state = State.DEAD
            else -> Unit
        }
        fingers.remove(f)
        if (fingers.isEmpty()) state = State.IDLE
    }

    /** The system took the touch, control ended, the connection went away: whatever runs ends here. */
    fun cancel() {
        val s = state
        fingers.clear()
        state = State.IDLE
        when (s) {
            State.DRAG -> listener.dragEnd()
            State.MOVE -> listener.moveEnd(0f, 0f)
            State.SCROLL -> listener.scrollEnd(0f, 0f)
            else -> Unit
        }
    }

    /** Speed over the last [WINDOW_MS]. */
    private class Speed {
        private val t = ArrayDeque<Triple<Long, Float, Float>>()
        fun reset() = t.clear()
        fun add(x: Float, y: Float, now: Long) {
            if (t.lastOrNull()?.let { it.second == x && it.third == y } == true) return // resting, not a new move
            t.addLast(Triple(now, x, y))
            while (t.size > 2 && now - t.first().first > WINDOW_MS) t.removeFirst()
        }
        fun at(now: Long): Pair<Float, Float> {
            val a = t.firstOrNull() ?: return 0f to 0f
            val b = t.last()
            val dt = b.first - a.first
            if (dt <= 0 || now - b.first > REST_MS) return 0f to 0f
            return (b.second - a.second) * 1000f / dt to (b.third - a.third) * 1000f / dt
        }
    }

    companion object {
        const val HOLD_MS = 450L
        const val MULTI_TAP_MS = 500L
        private const val MAX_FINGERS = 3
        private const val WINDOW_MS = 100L
        private const val REST_MS = 60L
    }
}

/** A second tap close in time and place lands exactly on the first one, so the PC sees a double click. */
class TapSnap(private val reach: Float) {
    private var x = 0f
    private var y = 0f
    private var at = Long.MIN_VALUE / 2
    /** The last [place] was the second tap of a double tap. */
    var second = false
        private set

    fun place(tx: Float, ty: Float, now: Long): Pair<Float, Float> {
        if (now - at <= DOUBLE_TAP_MS && hypot(tx - x, ty - y) <= reach) {
            at = Long.MIN_VALUE / 2 // a third tap starts over
            second = true
            return x to y
        }
        x = tx; y = ty; at = now; second = false
        return tx to ty
    }

    companion object {
        /** Within Windows' default double-click time (500 ms). */
        const val DOUBLE_TAP_MS = 450L
    }
}

/** Scrolling or moving on after the fingers left, slowing down. */
class Fling {
    private var vx = 0f
    private var vy = 0f
    private var at = 0L
    var running = false
        private set

    fun start(vx: Float, vy: Float, now: Long, minSpeed: Float) {
        running = hypot(vx, vy) >= minSpeed
        this.vx = vx; this.vy = vy; at = now
    }

    fun stop() { running = false }

    /** Distance since the last step; null when it has come to rest. */
    fun step(now: Long): Pair<Float, Float>? {
        if (!running) return null
        val dt = (now - at).coerceIn(0, 100)
        at = now
        val keep = exp(-dt / DECAY_MS)
        val dist = DECAY_MS / 1000f * (1f - keep)
        val d = vx * dist to vy * dist
        vx *= keep; vy *= keep
        if (hypot(vx, vy) < STOP_SPEED) running = false
        return d
    }

    private companion object {
        const val DECAY_MS = 325f
        const val STOP_SPEED = 40f
    }
}

/** Trackpad mode: slow finger = fine steps, fast finger = across the screen. */
object PointerSpeed {
    fun gain(dx: Float, dy: Float, dtMs: Long, density: Float): Float {
        val dpPerMs = hypot(dx, dy) / density / dtMs.coerceAtLeast(1)
        return (0.7f + (dpPerMs - 0.1f) * 1.6f).coerceIn(0.7f, 2.4f)
    }
}

/**
 * What goes to the PC, in order. Pointer moves are merged to at most one per [moveMs] with the latest always sent
 * ([tick], called every frame); everything else goes out at once, after a move still waiting.
 */
class RemoteOut(private val moveMs: Long = 16, private val send: (String) -> Unit) {
    private var waiting: String? = null
    private var last: String? = null
    private var sentAt = Long.MIN_VALUE / 2

    fun move(json: String, now: Long) {
        waiting = json
        last = json
        tick(now)
    }

    fun tick(now: Long) {
        if (now - sentAt < moveMs) return
        waiting?.let { send(it); sentAt = now }
        waiting = null
    }

    /** During a drag: repeats the last move after [ms] of silence, so the PC knows the phone is still there. */
    fun keepAlive(now: Long, ms: Long) {
        if (waiting == null && now - sentAt >= ms) last?.let { send(it); sentAt = now }
    }

    fun now(json: String, now: Long) {
        waiting?.let(send)
        waiting = null
        send(json)
        sentAt = now
    }

    fun clear() { waiting = null; last = null }
}
