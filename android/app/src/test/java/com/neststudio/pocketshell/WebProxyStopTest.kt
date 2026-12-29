package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ProxyHead
import com.neststudio.pocketshell.net.LocalWebProxy
import com.neststudio.pocketshell.net.WebTunnel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Closing the web view stops the proxy while connections still wait for the site: the interrupt must end them
 * quietly. An uncaught InterruptedException from [WebTunnel.read] used to kill the app (and the screen under it).
 */
class WebProxyStopTest {
    @Test
    fun interruptedReadEndsTheTunnelAndKeepsTheFlag() {
        val t = WebTunnel()
        Thread.currentThread().interrupt()
        assertNull(t.read())
        assertTrue(Thread.interrupted()) // flag kept (and cleared here for the other tests)
    }

    @Test
    fun stoppingWithOpenConnectionsThrowsNothing() {
        val uncaught = Collections.synchronizedList(ArrayList<Throwable>())
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            val waiting = CountDownLatch(2)
            val proxy = LocalWebProxy { _, _ -> WebTunnel().also { waiting.countDown() } } // the site never answers
            proxy.start()
            val clients = (1..2).map {
                Socket("127.0.0.1", proxy.port).apply {
                    getOutputStream().write(
                        ("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n" +
                            "Proxy-Authorization: ${ProxyHead.basic(proxy.user, proxy.secret)}\r\n\r\n").toByteArray(),
                    )
                }
            }
            assertTrue("tunnels opened", waiting.await(5, TimeUnit.SECONDS))
            for (c in clients) c.getInputStream().read(ByteArray(64)) // "200 Connection Established"
            proxy.stop()
            // The proxy closes the WebView's sockets: each client sees the end.
            for (c in clients) {
                c.soTimeout = 5000
                assertEquals(-1, c.getInputStream().read())
                c.close()
            }
            Thread.sleep(300)
            assertEquals(emptyList<Throwable>(), uncaught.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}
