package com.neststudio.pocketshell.core

import org.json.JSONException
import org.json.JSONObject

/**
 * PC 화면 stream (`/ws/screen`, host ScreenProtocol.cs). Each binary message is one H.264 access unit (Annex-B)
 * behind a 16-byte big-endian header: version(1) u8, flags u8 (1 = key frame, 2 = has SPS/PPS), width u16,
 * height u16, reserved u16, capture time µs i64. Text messages are JSON control messages.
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

    /** `/ws/screen` query: the long side the phone wants (host clamps to 320..3840) and the frame rate. */
    fun query(maxSize: Int, fps: Int): String = "max=$maxSize&fps=$fps"

    sealed class Control {
        data class Hello(val encoder: String, val name: String, val width: Int, val height: Int, val fps: Int) : Control()
        /** live, locked (PC locked), screensaver, paused (secure desktop such as a UAC prompt), error. */
        data class State(val state: String, val message: String?) : Control()
    }

    fun parseControl(text: String): Control? = try {
        val o = JSONObject(text)
        when (o.optString("type")) {
            "hello" -> Control.Hello(o.optString("encoder"), o.optString("name"), o.optInt("width"), o.optInt("height"), o.optInt("fps"))
            "state" -> Control.State(o.optString("state"), if (o.isNull("message")) null else o.optString("message"))
            else -> null
        }
    } catch (e: JSONException) {
        null
    }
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
