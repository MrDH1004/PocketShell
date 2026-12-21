package com.neststudio.pocketshell

import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 취소 on a file transfer must stop the network at once, not after the whole file (a blocked read/write). */
class TransferCancelTest {
    /** The client talks plain HTTP to the test server (the app itself always uses https). */
    private val plainHttp = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            chain.proceed(req.newBuilder().url(req.url.newBuilder().scheme("http").build()).build())
        })
        .build()

    private fun readHeaders(s: Socket) {
        val input = s.getInputStream()
        var last = 0
        var run = 0
        while (true) {
            val b = input.read()
            if (b < 0) return
            run = if (b == '\n'.code && last == '\r'.code) run + 1 else if (b == '\r'.code) run else 0
            last = b
            if (run == 2) return
        }
    }

    @Test
    fun cancelStopsADownloadMidway() = runBlocking {
        val server = ServerSocket(0)
        val clientGone = CountDownLatch(1)
        Thread {
            try {
                server.accept().use { s ->
                    readHeaders(s)
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${100L shl 20}\r\n\r\n".toByteArray())
                    out.write(ByteArray(64 * 1024))
                    out.flush()
                    // Then stall, as a slow network would: only the client hanging up ends this.
                    if (s.getInputStream().read() < 0) clientGone.countDown()
                }
            } catch (e: IOException) {
                clientGone.countDown() // reset by the client: also gone
            }
        }.apply { isDaemon = true; start() }
        val started = CompletableDeferred<Unit>()
        val error = AtomicReference<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                ApiClient(listOf("127.0.0.1"), server.localPort, null, plainHttp).download("C:\\x.bin", ByteArrayOutputStream()) { _, _ ->
                    started.complete(Unit)
                }
            } catch (e: Throwable) {
                error.set(e)
                throw e
            }
        }
        withTimeout(5_000) { started.await() }
        job.cancel()
        withTimeout(3_000) { job.join() }
        server.close()
        assertTrue("the download ends as cancelled, not as an error: ${error.get()}", error.get() is kotlinx.coroutines.CancellationException)
        assertTrue("the connection is closed", clientGone.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun cancelStopsAnUploadMidway() = runBlocking {
        val server = ServerSocket(0)
        val accepted = AtomicReference<Socket?>()
        Thread {
            try {
                val s = server.accept()
                accepted.set(s)
                readHeaders(s) // and then never read the body: the client's writes block
            } catch (e: IOException) {
                // server closed: test over
            }
        }.apply { isDaemon = true; start() }
        val writing = CompletableDeferred<Unit>()
        val writeStopped = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = 1L shl 30
            override fun writeTo(sink: BufferedSink) {
                try {
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        sink.write(chunk)
                        writing.complete(Unit)
                    }
                } finally {
                    writeStopped.countDown()
                }
            }
        }
        val error = AtomicReference<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                ApiClient(listOf("127.0.0.1"), server.localPort, null, plainHttp).upload("C:\\", "x.bin", body, overwrite = false)
            } catch (e: Throwable) {
                error.set(e)
                throw e
            }
        }
        withTimeout(5_000) { writing.await() }
        job.cancel()
        withTimeout(3_000) { job.join() }
        accepted.get()?.close()
        server.close()
        assertTrue("the upload ends as cancelled, not as an error: ${error.get()}", error.get() is kotlinx.coroutines.CancellationException)
        assertTrue("the body stops being written", writeStopped.await(3, TimeUnit.SECONDS))
    }
}
