package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AnnexB
import com.neststudio.pocketshell.core.ClientProtocol
import com.neststudio.pocketshell.core.FrameDropQueue
import com.neststudio.pocketshell.core.ScreenProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStreamTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private val sc4 = bytes(0, 0, 0, 1)
    private val sc3 = bytes(0, 0, 1)
    private val sps = bytes(0x67, 0x42, 0xC0, 0x1F)
    private val pps = bytes(0x68, 0xCE, 0x3C, 0x80)
    private val idr = bytes(0x65, 0x88, 0x84, 0x00, 0x21)
    private val slice = bytes(0x41, 0x9A, 0x02)

    @Test
    fun headerMatchesTheHostLayout() {
        // Same bytes as the host test HeaderIsBigEndianWithFlags (ScreenTests.cs).
        val h = ScreenProtocol.FrameHeader(key = false, config = true, width = 0x0780, height = 0x0438, timestampUs = 0x0102030405060708L)
        val b = ScreenProtocol.writeHeader(h)
        assertArrayEquals(bytes(1, 2, 0x07, 0x80, 0x04, 0x38, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8), b)
        assertEquals(h, ScreenProtocol.readHeader(b))
    }

    @Test
    fun headerRoundTripsLargeValues() {
        val h = ScreenProtocol.FrameHeader(key = true, config = false, width = 3840, height = 65535, timestampUs = Long.MAX_VALUE - 5)
        assertEquals(h, ScreenProtocol.readHeader(ScreenProtocol.writeHeader(h) + bytes(0, 0, 0, 1, 0x65)))
    }

    @Test
    fun headerRejectsShortOrOtherVersion() {
        assertNull(ScreenProtocol.readHeader(ByteArray(15)))
        assertNull(ScreenProtocol.readHeader(ByteArray(16).also { it[0] = 2 }))
    }

    @Test
    fun controlMessagesParse() {
        val hello = ScreenProtocol.parseControl("""{"type":"hello","encoder":"hw","name":"NVIDIA H.264 Encoder MFT","width":1920,"height":1080,"fps":30,"monitor":"\\\\.\\DISPLAY1"}""")
        assertEquals(ScreenProtocol.Control.Hello("hw", "NVIDIA H.264 Encoder MFT", 1920, 1080, 30), hello)
        assertEquals(ScreenProtocol.Control.State("live", null), ScreenProtocol.parseControl("""{"type":"state","state":"live","message":null}"""))
        assertEquals(ScreenProtocol.Control.State("locked", "PC가 잠겨 있음"), ScreenProtocol.parseControl("""{"type":"state","state":"locked","message":"PC가 잠겨 있음"}"""))
        assertNull(ScreenProtocol.parseControl("""{"type":"other"}"""))
        assertNull(ScreenProtocol.parseControl("not json"))
    }

    @Test
    fun screenUrlCarriesSizeAndRate() {
        assertEquals("wss://192.168.0.5:7380/ws/screen?max=1920&fps=30&kbps=3000&ack=1&maxfps=30&maxkbps=3000", ClientProtocol.screenUrl("192.168.0.5", 7380, com.neststudio.pocketshell.core.ScreenQuality.Ask(1920, 30, 3000)))
        assertEquals("wss://[fd7a::1]:7380/ws/screen?max=1280&fps=15&kbps=1000&ack=1&maxfps=15&maxkbps=1000", ClientProtocol.screenUrl("fd7a::1", 7380, com.neststudio.pocketshell.core.ScreenQuality.Ask(1280, 15, 1000)))
    }

    @Test
    fun annexBSplitsBothStartCodes() {
        val au = bytes(0, 0, 0, 1, 0x09, 0xF0) + sc4 + sps + sc3 + pps + sc3 + idr
        assertEquals(listOf(9, 7, 8, 5), AnnexB.nalTypes(au))
        val nals = AnnexB.split(au)
        assertArrayEquals(idr, au.copyOfRange(nals[3].first, nals[3].first + nals[3].second))
    }

    @Test
    fun annexBSkipsTheFrameHeader() {
        val msg = ScreenProtocol.writeHeader(ScreenProtocol.FrameHeader(true, true, 2, 2, 0)) + sc4 + sps + sc4 + pps + sc4 + idr
        assertEquals(listOf(7, 8, 5), AnnexB.nalTypes(msg, ScreenProtocol.HEADER_SIZE))
        val (s, p) = AnnexB.parameterSets(msg, ScreenProtocol.HEADER_SIZE)!!
        assertArrayEquals(sc4 + sps, s)
        assertArrayEquals(sc4 + pps, p)
    }

    @Test
    fun annexBTrailingZerosBetweenNals() {
        val au = sc4 + bytes(0x65, 0x10, 0x00) + sc4 + slice
        assertEquals(2, AnnexB.split(au)[0].second)
        val last = sc4 + bytes(0x65, 0x10, 0x00)
        assertEquals(3, AnnexB.split(last)[0].second)
        assertNull(AnnexB.parameterSets(sc4 + slice))
        assertTrue(AnnexB.split(ByteArray(0)).isEmpty())
    }

    @Test
    fun queueWaitsForAKeyFrameFirst() {
        val q = FrameDropQueue<Int>(3)
        assertEquals(FrameDropQueue.Offer.DROPPED_WAITING_KEY, q.offer(1, key = false))
        assertEquals(FrameDropQueue.Offer.QUEUED, q.offer(2, key = true))
        assertEquals(FrameDropQueue.Offer.QUEUED, q.offer(3, key = false))
        assertFalse(q.waitingForKey)
        assertEquals(2, q.poll())
        assertEquals(3, q.poll())
        assertNull(q.poll())
    }

    @Test
    fun fullQueueDropsDeltasUntilTheNextKeyFrame() {
        val q = FrameDropQueue<Int>(2)
        q.offer(1, key = true)
        q.offer(2, key = false)
        assertEquals(FrameDropQueue.Offer.DROPPED_NEED_KEY, q.offer(3, key = false))
        while (q.poll() != null) Unit
        assertEquals(FrameDropQueue.Offer.DROPPED_WAITING_KEY, q.offer(4, key = false))
        assertEquals(FrameDropQueue.Offer.QUEUED, q.offer(5, key = true))
        assertEquals(5, q.poll())
    }

    @Test
    fun keyFrameReplacesAFullQueue() {
        val q = FrameDropQueue<Int>(2)
        q.offer(1, key = true)
        q.offer(2, key = false)
        assertEquals(FrameDropQueue.Offer.QUEUED, q.offer(3, key = true))
        assertEquals(1, q.size)
        assertEquals(3, q.take(10))
    }

    @Test
    fun resetAndCloseEmptyTheQueue() {
        val q = FrameDropQueue<Int>(4)
        q.offer(1, key = true)
        q.resetToKey()
        assertTrue(q.waitingForKey)
        assertNull(q.take(5))
        q.offer(2, key = true)
        q.close()
        assertNull(q.take(1000)) // returns at once after close
    }

    @Test
    fun monitorButtonCyclesThroughThePcMonitors() {
        fun m(i: Int) = ScreenProtocol.Monitor(i, "\\\\.\\DISPLAY${i + 1}", i * 2560, 0, 2560, 1440, i == 0)
        val three = listOf(m(0), m(1), m(2))
        assertEquals(1, ScreenProtocol.nextMonitor(three, 0)?.index)
        assertEquals(2, ScreenProtocol.nextMonitor(three, 1)?.index)
        assertEquals(0, ScreenProtocol.nextMonitor(three, 2)?.index) // wraps
        assertEquals(0, ScreenProtocol.nextMonitor(three, 7)?.index) // unknown current: the first
        // The PC's order, not the index order (the primary is listed first).
        assertEquals(0, ScreenProtocol.nextMonitor(listOf(m(2), m(0)), 2)?.index)
        assertNull(ScreenProtocol.nextMonitor(listOf(m(0)), 0))
        assertNull(ScreenProtocol.nextMonitor(emptyList(), 0))
    }
}
