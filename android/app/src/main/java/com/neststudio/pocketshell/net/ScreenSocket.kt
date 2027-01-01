package com.neststudio.pocketshell.net

import com.neststudio.pocketshell.core.ClientProtocol
import com.neststudio.pocketshell.core.ScreenProtocol
import com.neststudio.pocketshell.core.ScreenQuality
import com.neststudio.pocketshell.core.serverErrorText
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The PC refused the screen stream with an HTTP status (423 = PC locked). */
class ScreenRefusedException(val code: Int, message: String) : IOException(message)

/**
 * PC 화면 connection (`/ws/screen`; input reaches the PC only after it granted remote control). Frames and control
 * messages arrive on OkHttp's reader thread through [Listener]. Same pinned TLS client and bearer token as the rest.
 */
class ScreenSocket private constructor(private val listener: Listener) {
    interface Listener {
        /** Returns how many frames the decoder is behind. */
        fun onFrame(header: ScreenProtocol.FrameHeader, message: ByteArray): Int
        fun onControl(control: ScreenProtocol.Control)
        /** The connection ended after it was open (not called after [close]); [retry] = connecting again may work. */
        fun onEnded(reason: String, retry: Boolean)
    }

    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false

    fun requestKeyFrame() {
        socket?.send(ScreenProtocol.KEYFRAME_REQUEST)
    }

    /** A JSON control message (monitor switch, remote control); dropped when not connected. */
    fun send(json: String) {
        socket?.send(json)
    }

    fun close() {
        closed = true
        socket?.let { if (!it.close(1000, null)) it.cancel() }
    }

    companion object {
        /**
         * Opens the stream through the first PC address that answers. Blocking (call off the main thread). Throws
         * [ScreenRefusedException] when the PC answers with an error (423 when it is locked), IOException otherwise.
         */
        fun open(http: OkHttpClient, hosts: HostSelector, port: Int, token: String?, quality: ScreenQuality.Ask, monitor: Int, listener: Listener): ScreenSocket {
            var last: IOException = IOException("PC에 연결하지 못했습니다")
            for (host in hosts.ordered()) {
                val s = ScreenSocket(listener)
                val opened = CountDownLatch(1)
                var error: IOException? = null
                val req = Request.Builder().url(ClientProtocol.screenUrl(host, port, quality, monitor))
                    .apply { if (token != null) header("Authorization", "Bearer $token") }
                    .build()
                val ws = http.newWebSocket(req, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        hosts.reportSuccess(host)
                        opened.countDown()
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val data = bytes.toByteArray()
                        val h = ScreenProtocol.readHeader(data) ?: return
                        webSocket.send(ScreenProtocol.ackMessage(h.timestampUs, listener.onFrame(h, data)))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        ScreenProtocol.pingTime(text)?.let { return webSocket.send(ScreenProtocol.ackMessage(it)).let {} }
                        ScreenProtocol.parseControl(text)?.let(listener::onControl)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (!s.closed) listener.onEnded(if (code == 4401) "기기 등록이 취소되었습니다" else "연결 종료 ($code)", retry = code != 4401)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (opened.count > 0L) {
                            error = response?.let { r ->
                                val body = runCatching { r.body?.string() }.getOrNull().orEmpty().take(300)
                                ScreenRefusedException(r.code, serverErrorText(body) ?: "PC 응답 ${r.code}")
                            } ?: IOException("${t.javaClass.simpleName}: ${t.message}", t)
                            opened.countDown()
                        } else if (!s.closed) {
                            listener.onEnded("${t.javaClass.simpleName}: ${t.message}", retry = true)
                        }
                    }
                })
                s.socket = ws
                if (!opened.await(15, TimeUnit.SECONDS)) {
                    ws.cancel()
                    last = IOException("PC 응답 시간 초과")
                    continue
                }
                val err = error ?: return s
                last = err
                // The PC itself answered (locked, unauthorized): another address of it would say the same.
                if (err is ScreenRefusedException) break
            }
            throw last
        }
    }
}
