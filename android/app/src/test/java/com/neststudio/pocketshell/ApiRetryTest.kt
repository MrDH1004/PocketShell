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
}
