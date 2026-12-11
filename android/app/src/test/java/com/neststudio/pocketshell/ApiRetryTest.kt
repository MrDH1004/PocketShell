package com.neststudio.pocketshell

import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

class ApiRetryTest {
    /** Every address refusing (network mid-change) is retried twice before the error is shown. */
    @Test
    fun refusedEverywhereIsRetried() = runBlocking {
        val port = ServerSocket(0).use { it.localPort } // closed again: connections are refused
        val attempts = AtomicInteger()
        val old = ApiClient.warn
        ApiClient.warn = { _, _ -> attempts.incrementAndGet() }
        try {
            ApiClient(listOf("127.0.0.1"), port, null, OkHttpClient()).sessions()
            fail("expected a connection error")
        } catch (e: IOException) {
            assertEquals(3, attempts.get())
        } finally {
            ApiClient.warn = old
        }
    }

    /** A failure that is not a refusal (here: the connection is dropped) fails at once on a settled network… */
    @Test
    fun droppedIsNotRetriedWhenSettled() = runBlocking { assertEquals(1, attemptsAgainstDroppingServer(settling = false)) }

    /** …but is retried while the VPN is coming back on (connects then time out or are aborted). */
    @Test
    fun droppedIsRetriedWhileVpnSettles() = runBlocking { assertEquals(3, attemptsAgainstDroppingServer(settling = true)) }

    private suspend fun attemptsAgainstDroppingServer(settling: Boolean): Int {
        val server = ServerSocket(0)
        val acceptor = Thread {
            try {
                while (true) server.accept().close() // accept, then hang up without an answer
            } catch (e: IOException) {
                // server closed: test over
            }
        }.apply { isDaemon = true; start() }
        val attempts = AtomicInteger()
        val oldWarn = ApiClient.warn
        val oldSettling = ApiClient.networkSettling
        ApiClient.warn = { _, _ -> attempts.incrementAndGet() }
        ApiClient.networkSettling = { settling }
        try {
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            ApiClient(listOf("127.0.0.1"), server.localPort, null, client).sessions()
            fail("expected a connection error")
        } catch (e: IOException) {
            // expected
        } finally {
            ApiClient.warn = oldWarn
            ApiClient.networkSettling = oldSettling
            server.close()
            acceptor.join(1000)
        }
        return attempts.get()
    }
}
