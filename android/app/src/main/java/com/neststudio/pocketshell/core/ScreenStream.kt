package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * PC 화면 stream (`/ws/screen`, host ScreenProtocol.cs). Each binary message is one H.264 access unit (Annex-B)
 * behind a 16-byte big-endian header: version(1) u8, flags u8 (1 = key frame, 2 = has SPS/PPS), width u16,
 * height u16, reserved u16, capture time µs i64. Text messages are JSON control messages, both ways: the phone
 * also sends monitor switches and remote control input (host RemoteControl.cs).
 */
object ScreenProtocol {
    const val HEADER_SIZE = 16
    const val VERSION = 1
    const val FLAG_KEY = 1
    const val FLAG_CONFIG = 2
    const val KEYFRAME_REQUEST = """{"type":"keyframe"}"""
    const val DEFAULT_MAX_SIZE = 1920
    const val DEFAULT_FPS = 30

    data class FrameHeader(val key: Boolean, val config: Boolean, val width: Int, val height: Int, val timestampUs: Long)

    /** Null when [data] is shorter than a header or has another version. */
    fun readHeader(data: ByteArray): FrameHeader? {
        if (data.size < HEADER_SIZE || data[0].toInt() != VERSION) return null
        val flags = data[1].toInt()
        var ts = 0L
        for (i in 8 until 16) ts = (ts shl 8) or (data[i].toLong() and 0xFF)
        return FrameHeader(flags and FLAG_KEY != 0, flags and FLAG_CONFIG != 0, u16(data, 2), u16(data, 4), ts)
    }

    fun writeHeader(h: FrameHeader): ByteArray {
        val b = ByteArray(HEADER_SIZE)
        b[0] = VERSION.toByte()
        b[1] = ((if (h.key) FLAG_KEY else 0) or (if (h.config) FLAG_CONFIG else 0)).toByte()
        b[2] = (h.width shr 8).toByte(); b[3] = h.width.toByte()
        b[4] = (h.height shr 8).toByte(); b[5] = h.height.toByte()
        for (i in 0 until 8) b[8 + i] = (h.timestampUs shr (56 - 8 * i)).toByte()
        return b
    }

    private fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    /**
     * `/ws/screen` query: the long side the phone wants (host clamps to 320..3840), the frame rate, the monitor. `fps` and `kbps`
     * are fixed values for hosts before 0.2.242; newer ones follow the connection up to `maxfps` and `maxkbps`.
     */
    fun query(q: ScreenQuality.Ask, monitor: Int = 0): String =
        "max=${q.maxSize}&fps=${q.fps}&kbps=${q.kbps}&ack=1&maxfps=${q.maxFps}&maxkbps=${q.maxKbps}" +
            if (monitor > 0) "&monitor=$monitor" else ""

    /** Every frame is acknowledged as it comes in ([ts] = its time, [waiting] = frames the decoder is behind): the PC fits the stream to it. */
    fun ackMessage(ts: Long, waiting: Int = 0): String =
        if (waiting > 0) """{"type":"ack","ts":$ts,"q":$waiting}""" else """{"type":"ack","ts":$ts}"""

    /** The time in the PC's ping (answered like a frame, at once); null for any other message. */
    fun pingTime(text: String): Long? = if (!text.startsWith("""{"type":"ping"""")) null else try {
        JSONObject(text).getLong("ts")
    } catch (e: JSONException) {
        null
    }

    /** A PC monitor: [x]..[height] = its desktop rectangle in physical pixels. */
    data class Monitor(val index: Int, val name: String, val x: Int, val y: Int, val width: Int, val height: Int, val primary: Boolean)

    /** 0..1 of the streamed monitor. */
    data class PcRect(val x: Float, val y: Float, val width: Float, val height: Float) {
        val centerX: Float get() = x + width / 2f
        val centerY: Float get() = y + height / 2f
    }

    private fun rect(a: JSONArray?): PcRect? =
        if (a == null || a.length() != 4) null
        else PcRect(a.optDouble(0, 0.0).toFloat(), a.optDouble(1, 0.0).toFloat(), a.optDouble(2, 0.0).toFloat(), a.optDouble(3, 0.0).toFloat())

    sealed class Control {
        /** [index] = the monitor streamed now, [monitors] = every attached one (empty from hosts before 0.2.188). */
        data class Hello(
            val encoder: String, val name: String, val width: Int, val height: Int, val fps: Int,
            val index: Int = 0, val monitors: List<Monitor> = emptyList(),
        ) : Control()
        /** live, locked (PC locked), screensaver, paused (secure desktop such as a UAC prompt), error. */
        data class State(val state: String, val message: String?) : Control()
        /** Remote control: allowed by the PC's settings, active = this phone controls; [message] = why it was refused,
         *  [features] = what the PC understands beyond 0.2.188 (mouseMods, alive, caret, clipboard, saver; none from older hosts). */
        data class Remote(val allowed: Boolean, val active: Boolean, val message: String?, val features: Set<String> = emptySet()) : Control()
        /** [shape] = text, hand, ew / ns / nwse / nesw (resize) or empty for the arrow. The PC's mouse pointer, 0..1 of the streamed monitor; not visible when on another monitor or hidden. */
        data class Cursor(val x: Float, val y: Float, val visible: Boolean, val shape: String = "") : Control()
        /** After a click: whether the PC's focused element takes text (the phone opens its keyboard). */
        data class Focus(val editable: Boolean, val caret: PcRect? = null, val field: PcRect? = null) : Control()
        /** The caret moved in the focused text field. */
        data class Caret(val caret: PcRect, val field: PcRect?) : Control()
        /** The PC clipboard's text, asked for with [clipGetMessage]; [error] = why it could not be read. */
        data class Clip(val text: String, val truncated: Boolean, val error: String?) : Control()
        /** Something to show the user (e.g. an elevated window that cannot be controlled). */
        data class Notice(val message: String) : Control()
    }

    fun parseControl(text: String): Control? = try {
        val o = JSONObject(text)
        fun str(name: String) = if (o.isNull(name)) null else o.optString(name)
        when (o.optString("type")) {
            "hello" -> Control.Hello(
                o.optString("encoder"), o.optString("name"), o.optInt("width"), o.optInt("height"), o.optInt("fps"),
                o.optInt("index", 0), monitors(o.optJSONArray("monitors")),
            )
            "state" -> Control.State(o.optString("state"), str("message"))
            "control" -> Control.Remote(o.optBoolean("allowed"), o.optBoolean("active"), str("message"),
                o.optJSONArray("features")?.let { f -> (0 until f.length()).map(f::optString).toSet() }.orEmpty())
            "cursor" -> Control.Cursor(o.optDouble("x", 0.0).toFloat(), o.optDouble("y", 0.0).toFloat(), o.optBoolean("visible"), o.optString("shape"))
            "focus" -> Control.Focus(o.optBoolean("editable"), rect(o.optJSONArray("caret")), rect(o.optJSONArray("field")))
            "caret" -> rect(o.optJSONArray("caret"))?.let { Control.Caret(it, rect(o.optJSONArray("field"))) }
            "clip" -> Control.Clip(o.optString("text"), o.optBoolean("truncated"), str("error"))
            "notice" -> str("message")?.let { Control.Notice(it) }
            else -> null
        }
    } catch (e: JSONException) {
        null
    }

    private fun monitors(a: JSONArray?): List<Monitor> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val m = a.optJSONObject(i) ?: return@mapNotNull null
            Monitor(m.optInt("index", i), m.optString("name"), m.optInt("x"), m.optInt("y"), m.optInt("width"), m.optInt("height"), m.optBoolean("primary"))
        }
    }

    // ---- phone → PC

    /**
     * The monitor after [current] in the PC's list order, wrapping to the first (the monitor button cycles); null with
     * fewer than two. A [current] not in the list goes to the first.
     */
    fun nextMonitor(monitors: List<Monitor>, current: Int): Monitor? {
        if (monitors.size < 2) return null
        val at = monitors.indexOfFirst { it.index == current }
        return monitors[(at + 1) % monitors.size]
    }

    fun monitorMessage(index: Int): String = JSONObject().put("type", "monitor").put("index", index).toString()

    fun controlMessage(on: Boolean): String = JSONObject().put("type", "control").put("on", on).toString()

    /**
     * [action] = move / down / up / click / wheel; [x], [y] = 0..1 of [monitor] (the one in the last hello, so a
     * message sent across a monitor switch is dropped by the PC). Wheel deltas in WHEEL_DELTA units (120 = one notch,
     * dy > 0 = up / away from the user, dx > 0 = right). [mods] are held around a click or the wheel; [alive] on a down =
     * this phone keeps sending while it drags, so the PC may let go when it falls silent (host features of those names).
     */
    fun mouseMessage(
        action: String, x: Float, y: Float, monitor: Int, button: String = "left", count: Int = 1, dx: Int = 0, dy: Int = 0,
        mods: Collection<String> = emptyList(), alive: Boolean = false,
    ): String {
        val o = JSONObject().put("type", "mouse").put("action", action)
            .put("x", round4(x)).put("y", round4(y)).put("monitor", monitor)
        if (button != "left") o.put("button", button)
        if (count != 1) o.put("count", count)
        if (dx != 0) o.put("dx", dx)
        if (dy != 0) o.put("dy", dy)
        if (mods.isNotEmpty()) o.put("mods", JSONArray(mods.toList()))
        if (alive) o.put("alive", true)
        return o.toString()
    }

    /** A complete key press on the PC with [mods] (ctrl / alt / shift / win) held around it. */
    fun keyMessage(vk: Int, mods: Collection<String> = emptyList()): String {
        val o = JSONObject().put("type", "key").put("vk", vk)
        if (mods.isNotEmpty()) o.put("mods", JSONArray(mods.toList()))
        return o.toString()
    }

    /** Typed text (any script: sent as Unicode, the PC's IME state does not matter); "\n" = Enter. */
    fun textMessage(text: String): String = JSONObject().put("type", "text").put("text", text).toString()

    /** Puts [text] on the PC clipboard and presses Ctrl+V there. */
    fun clipSetMessage(text: String): String = JSONObject().put("type", "clip").put("action", "set").put("text", text).toString()

    /** Asks for the PC clipboard's text. */
    fun clipGetMessage(): String = """{"type":"clip","action":"get"}"""

    /** Ends the PC's screen saver (host feature "saver"): the phone may control, whether or not it does now. */
    const val SAVER_END = """{"type":"saver"}"""

    const val MAX_CLIP = 100_000
    /** Longest text in one message (the PC cuts the rest off). */
    const val MAX_TEXT = 500

    private fun round4(v: Float): Double = Math.round(v.coerceIn(0f, 1f) * 10000.0) / 10000.0
}

/** PC 화면 화질: what the phone asks the PC for (every host since 0.2.184 takes it from the address). */
enum class ScreenQuality(val id: String) {
    AUTO("auto"), SHARP("sharp"), SAVING("saving");

    /** [fps], [kbps] = fixed values for an older PC; [maxFps], [maxKbps] = how far a PC that follows the connection may go. */
    data class Ask(val maxSize: Int, val fps: Int, val kbps: Int, val maxFps: Int = fps, val maxKbps: Int = kbps)

    /** [longSide] = the phone screen's long side, [decoderMax] = the widest picture its decoder takes, [metered] = mobile data. */
    fun ask(longSide: Int, decoderMax: Int, metered: Boolean): Ask {
        val own = longSide.coerceIn(720, ScreenProtocol.DEFAULT_MAX_SIZE)
        val a = when {
            this == SHARP -> Ask(2560, 30, 8000, 60, 20_000)
            this == SAVING -> Ask(minOf(own, 1280), 15, 1000)
            metered -> Ask(minOf(own, 1280), 15, 1000) // no more than it always used there (7.5 MB a minute while moving)
            else -> Ask(own, 30, 3000, 60, 12_000)
        }
        return a.copy(maxSize = minOf(a.maxSize, decoderMax))
    }

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/** What the stream uses now, as MB a minute: the average of the last [WINDOW_MS] (thread-safe). */
class StreamUse {
    private val seen = ArrayDeque<Pair<Long, Int>>()
    private var sum = 0L

    @Synchronized fun add(bytes: Int, nowMs: Long) {
        seen.addLast(nowMs to bytes)
        sum += bytes
        trim(nowMs)
    }

    @Synchronized fun mbPerMinute(nowMs: Long): Double {
        trim(nowMs)
        return sum / 1_000_000.0 * 60_000 / WINDOW_MS
    }

    private fun trim(nowMs: Long) {
        while (seen.isNotEmpty() && seen.first().first <= nowMs - WINDOW_MS) sum -= seen.removeFirst().second
    }

    companion object { const val WINDOW_MS = 5_000L }
}

/** H.264 Annex-B helpers (start codes 00 00 01 / 00 00 00 01). */
object AnnexB {
    const val NAL_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    /** NAL units of [data] from [from] as (payload offset, length), start codes excluded. */
    fun split(data: ByteArray, from: Int = 0): List<Pair<Int, Int>> {
        val starts = ArrayList<Pair<Int, Int>>() // (start code offset, payload offset)
        var i = from
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) { starts.add(i to i + 3); i += 3; continue }
                if (data[i + 2].toInt() == 0 && i + 3 < data.size && data[i + 3].toInt() == 1) { starts.add(i to i + 4); i += 4; continue }
            }
            i++
        }
        val nals = ArrayList<Pair<Int, Int>>(starts.size)
        for (k in starts.indices) {
            val payload = starts[k].second
            var end = if (k + 1 < starts.size) starts[k + 1].first else data.size
            while (k + 1 < starts.size && end > payload && data[end - 1].toInt() == 0) end--
            if (end > payload) nals.add(payload to end - payload)
        }
        return nals
    }

    fun nalTypes(data: ByteArray, from: Int = 0): List<Int> = split(data, from).map { data[it.first].toInt() and 0x1F }

    /** SPS and PPS of [data] each with a 4-byte start code (MediaCodec csd-0 / csd-1); null when missing. */
    fun parameterSets(data: ByteArray, from: Int = 0): Pair<ByteArray, ByteArray>? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for ((off, len) in split(data, from)) {
            val unit = byteArrayOf(0, 0, 0, 1) + data.copyOfRange(off, off + len)
            when (data[off].toInt() and 0x1F) {
                NAL_SPS -> if (sps == null) sps = unit
                NAL_PPS -> if (pps == null) pps = unit
            }
        }
        return if (sps != null && pps != null) sps to pps else null
    }
}

/**
 * Bounded queue between the socket and the decoder. When full, a delta frame is dropped and so is every delta frame
 * after it (they reference it) until the next key frame, for which [offer] says to ask the PC. A key frame is always
 * taken and replaces a full queue. A new queue waits for a key frame. Thread-safe; [take] blocks.
 */
class FrameDropQueue<T>(private val capacity: Int = 6) {
    enum class Offer { QUEUED, DROPPED_WAITING_KEY, DROPPED_NEED_KEY }

    private val lock = Object()
    private val items = ArrayDeque<T>()
    private var waitKey = true
    private var closed = false

    init { require(capacity >= 1) }

    val waitingForKey: Boolean get() = synchronized(lock) { waitKey }
    val size: Int get() = synchronized(lock) { items.size }

    fun offer(item: T, key: Boolean): Offer = synchronized(lock) {
        when {
            key -> {
                if (items.size >= capacity) items.clear()
                items.addLast(item)
                waitKey = false
            }
            waitKey -> return Offer.DROPPED_WAITING_KEY
            items.size >= capacity -> {
                waitKey = true
                return Offer.DROPPED_NEED_KEY
            }
            else -> items.addLast(item)
        }
        lock.notifyAll()
        Offer.QUEUED
    }

    /** The decoder lost its state (error, reconfigure): drop what is queued and wait for a key frame. */
    fun resetToKey() = synchronized(lock) {
        items.clear()
        waitKey = true
    }

    fun poll(): T? = synchronized(lock) { items.removeFirstOrNull() }

    /** Next item, waiting up to [timeoutMs]; null on timeout or after [close]. */
    fun take(timeoutMs: Long): T? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (items.isEmpty() && !closed) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            lock.wait(left)
        }
        items.removeFirstOrNull()
    }

    fun close() = synchronized(lock) {
        closed = true
        items.clear()
        lock.notifyAll()
    }
}
