package com.neststudio.pocketshell.ui

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.neststudio.pocketshell.BuildConfig
import com.neststudio.pocketshell.core.AnnexB
import com.neststudio.pocketshell.core.FrameDropQueue
import com.neststudio.pocketshell.core.ScreenProtocol
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Decodes the PC 화면 stream onto [surface] with MediaCodec ("video/avc") on its own thread. Frames come in through
 * [offer] (any thread) into a small [FrameDropQueue]: when the decoder falls behind, delta frames are dropped up to
 * the next key frame and [requestKeyFrame] asks the PC for one. A new picture size (the PC changed resolution or
 * monitor) arrives with a key frame carrying its SPS/PPS and the codec is configured again for it.
 */
class ScreenDecoder(
    private val surface: Surface,
    private val requestKeyFrame: () -> Unit,
    /** The first picture after each (re)configuration is on screen. */
    private val onPicture: () -> Unit,
    /** The phone cannot decode the stream (no H.264 decoder, repeated codec errors). */
    private val onError: (String) -> Unit,
) {
    private class Item(val header: ScreenProtocol.FrameHeader, val data: ByteArray)

    private val queue = FrameDropQueue<Item>(8)
    @Volatile private var running = true
    @Volatile var hasPicture = false
        private set
    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0
    /** KEY_MAX_INPUT_SIZE of the codec: a key frame larger than this configures it again with room for it. */
    private var maxInput = 0
    private var shown = false
    private var failures = 0
    private val thread = Thread(::loop, "screen-decoder").apply { start() }

    /** Returns how many frames wait for the decoder. */
    fun offer(header: ScreenProtocol.FrameHeader, message: ByteArray): Int {
        val r = queue.offer(Item(header, message), header.key)
        if (r == FrameDropQueue.Offer.DROPPED_NEED_KEY) requestKeyFrame()
        val waiting = queue.size
        if (BuildConfig.DEBUG) stats(r != FrameDropQueue.Offer.QUEUED, waiting)
        return waiting
    }

    // Debug builds log what came in and went out every 5 s.
    private var statsAt = 0L
    private var came = 0
    private var dropped = 0
    private var mostWaiting = 0
    @Volatile private var drawn = 0

    private fun stats(drop: Boolean, waiting: Int) {
        came++
        if (drop) dropped++
        mostWaiting = maxOf(mostWaiting, waiting)
        val now = SystemClock.elapsedRealtime()
        if (now - statsAt < 5000) return
        if (statsAt > 0) Log.i(TAG, "stats ${now - statsAt} ms: came $came drawn $drawn dropped $dropped waiting $mostWaiting")
        statsAt = now
        came = 0; drawn = 0; dropped = 0; mostWaiting = 0
    }

    /** Stops the thread and releases the codec (before the surface goes away). */
    fun release() {
        running = false
        queue.close()
        thread.join(2000)
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                queue.take(20)?.let(::feed)
                drain(info)
            }
        } finally {
            releaseCodec()
        }
    }

    private fun feed(item: Item) {
        val h = item.header
        val len = item.data.size - ScreenProtocol.HEADER_SIZE
        if (codec == null || h.width != width || h.height != height || (h.key && len > maxInput)) {
            if (!h.key || !configure(item)) return
        }
        val c = codec ?: return
        try {
            val idx = c.dequeueInputBuffer(100_000)
            if (idx < 0) {
                // The decoder is stuck behind: skip to the next key frame.
                queue.resetToKey()
                requestKeyFrame()
                return
            }
            val buf = c.getInputBuffer(idx) ?: return
            if (len > buf.capacity()) {
                // The codec gave less room than asked: the next key frame this large configures it again.
                maxInput = minOf(maxInput, buf.capacity())
                c.queueInputBuffer(idx, 0, 0, h.timestampUs, 0)
                queue.resetToKey()
                requestKeyFrame()
                return
            }
            buf.clear()
            buf.put(item.data, ScreenProtocol.HEADER_SIZE, len)
            c.queueInputBuffer(idx, 0, len, h.timestampUs, if (h.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        } catch (e: IllegalStateException) { // MediaCodec.CodecException too
            failed(e)
        }
    }

    private fun configure(item: Item): Boolean {
        releaseCodec()
        val h = item.header
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, h.width, h.height)
        AnnexB.parameterSets(item.data, ScreenProtocol.HEADER_SIZE)?.let { (sps, pps) ->
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }
        // A full-screen change can make a key frame bigger than width x height bytes: leave half again its size.
        val input = maxOf(h.width * h.height, 1 shl 20, (item.data.size - ScreenProtocol.HEADER_SIZE) * 3 / 2)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, input)
        if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        var c: MediaCodec? = null
        return try {
            c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, surface, null, 0)
            c.start()
            codec = c
            width = h.width
            height = h.height
            maxInput = input
            shown = false
            Log.i(TAG, "decoder ${c.name} configured for ${h.width}x${h.height}")
            true
        } catch (e: IOException) {
            c?.release()
            onError("H.264 디코더 없음: ${e.message}")
            false
        } catch (e: IllegalArgumentException) {
            c?.release()
            onError("H.264 디코더 설정 실패: ${e.message}")
            false
        } catch (e: IllegalStateException) {
            c?.release()
            failed(e)
            false
        }
    }

    private fun drain(info: MediaCodec.BufferInfo) {
        val c = codec ?: return
        try {
            while (true) {
                val idx = c.dequeueOutputBuffer(info, 0)
                if (idx >= 0) {
                    c.releaseOutputBuffer(idx, true)
                    drawn++
                    failures = 0
                    if (!shown) {
                        shown = true
                        hasPicture = true
                        onPicture()
                    }
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    return
                }
                // INFO_OUTPUT_FORMAT_CHANGED / INFO_OUTPUT_BUFFERS_CHANGED: nothing to do for surface output.
            }
        } catch (e: IllegalStateException) {
            failed(e)
        }
    }

    private fun failed(e: IllegalStateException) {
        Log.w(TAG, "decoder error", e)
        releaseCodec()
        queue.resetToKey()
        if (++failures >= 3) {
            onError("H.264 디코딩 오류: ${e.message}")
            failures = 0
        }
        requestKeyFrame()
    }

    private fun releaseCodec() {
        val c = codec ?: return
        codec = null
        try { c.stop() } catch (e: IllegalStateException) { Log.w(TAG, "decoder stop", e) }
        c.release()
    }

    companion object {
        private const val TAG = "ScreenDecoder"

        /** The widest 16:9 H.264 picture this phone's decoder takes (1920 when it does not say). */
        fun maxWidth(): Int {
            val caps = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes }
                .mapNotNull { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }
            // The codec that will be used is the first listed.
            val c = caps.firstOrNull() ?: return ScreenProtocol.DEFAULT_MAX_SIZE
            return listOf(2560, 1920, 1280).firstOrNull { c.isSizeSupported(it, it * 9 / 16) } ?: 1280
        }
    }
}
