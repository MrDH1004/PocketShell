package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.Outbox
import com.neststudio.pocketshell.core.OutboxItem
import com.neststudio.pocketshell.core.OutboxRules
import com.neststudio.pocketshell.core.OutboxState
import com.neststudio.pocketshell.core.SessionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class OutboxTest {
    private fun item(id: String, session: String = "s1", pc: String = "pc", created: String = "2026-12-26T00:00:00Z") =
        OutboxItem(id, pc, session, created, "proj", "text $id", true, "chat", 1000L + id.hashCode().toLong().and(0xff))

    private fun session(id: String = "s1", state: String = SessionInfo.STATE_RUNNING, created: String = "2026-12-26T00:00:00Z") =
        SessionInfo(id, SessionInfo.KIND_HOST, "t", "", "", state, created, "", 0, 0, null, null, "claude")

    @Test
    fun itemsGoOutInTheOrderTheyWereTyped() {
        val o = Outbox()
        o.add(item("a")); o.add(item("b")); o.add(item("c", pc = "other"))
        assertEquals("a", o.next("pc")?.id)
        assertTrue(o.begin("a"))
        assertEquals("b", o.next("pc")?.id) // a is being sent
        assertTrue(o.sent("a", 5))
        assertEquals(OutboxState.SENT, o.items.first { it.id == "a" }.state)
        assertEquals("c", o.next("other")?.id)
    }

    @Test
    fun aMessageIsNeverSentTwiceOnItsOwn() {
        val o = Outbox()
        o.add(item("a"))
        assertTrue(o.begin("a"))
        assertFalse(o.begin("a"))      // already under way
        assertFalse(o.remove("a"))     // cannot be cancelled while sending
        assertTrue(o.sent("a", 5))
        assertFalse(o.sent("a", 6))
        assertFalse(o.notDelivered("a")) // only from SENDING
        assertNull(o.next("pc"))
    }

    @Test
    fun notDeliveredGoesBackToWaitingAndFailedStays() {
        val o = Outbox()
        o.add(item("a")); o.add(item("b"))
        o.begin("a")
        assertTrue(o.notDelivered("a"))
        assertEquals("a", o.next("pc")?.id) // keeps its place
        o.begin("a")
        assertTrue(o.failed("a", "x", 9))
        assertEquals("b", o.next("pc")?.id)
        assertFalse(o.failed("a", "y", 9))
    }

    @Test
    fun anEndedSessionFailsWhatWaitsForIt() {
        val o = Outbox()
        o.add(item("a")); o.add(item("b")); o.add(item("c", session = "s2"))
        assertEquals(2, o.failSession("pc", "s1", OutboxRules.ENDED_TEXT, 7))
        assertEquals(listOf(OutboxState.FAILED, OutboxState.FAILED, OutboxState.PENDING), o.items.map { it.state })
        assertEquals(OutboxRules.ENDED_TEXT, o.items[0].error)
        assertEquals("c", o.next("pc")?.id)
    }

    @Test
    fun cancelAndDiscard() {
        val o = Outbox()
        o.add(item("a")); o.add(item("b"))
        assertTrue(o.remove("a")) // cancel a waiting one
        o.begin("b"); o.sent("b", 3)
        assertEquals(1, o.clearSent("pc"))
        assertTrue(o.items.isEmpty())
    }

    @Test
    fun theQueueSurvivesARestartAndAnInterruptedSendIsNotRetried() {
        val o = Outbox()
        o.add(item("a")); o.add(item("b")); o.add(item("c"))
        o.begin("a")              // the app died here
        o.begin("b"); o.sent("b", 4)
        val restored = Outbox.parse(o.toJson())
        assertEquals(o.items, restored.items)
        assertEquals(1, restored.recover(10))
        val a = restored.items.first { it.id == "a" }
        assertEquals(OutboxState.FAILED, a.state)
        assertEquals(Outbox.UNSURE, a.error)
        assertEquals("c", restored.next("pc")?.id)
        // Broken storage is an empty queue, not a crash; broken items are skipped.
        assertTrue(Outbox.parse("{oops").items.isEmpty())
        assertTrue(Outbox.parse(null).items.isEmpty())
        assertEquals(1, Outbox.parse("""[{"id":"x","pcId":"p","sessionId":"s","text":"t","state":"PENDING"},{"id":"y","state":"WHAT"},{}]""").items.size)
    }

    @Test
    fun pruneDropsOldSentItemsButNeverWaitingOnes() {
        val o = Outbox()
        repeat(Outbox.MAX_ITEMS + 5) { o.add(item("p$it")) }
        o.add(item("done")); o.begin("done"); o.sent("done", 0)
        o.prune(Outbox.KEEP_SENT_MS + 1)
        assertEquals(Outbox.MAX_ITEMS + 5, o.items.size) // all still waiting: kept
        assertTrue(o.items.none { it.id == "done" })
    }

    @Test
    fun onlyTheSameRunningSessionGetsTheMessage() {
        val i = item("a")
        assertEquals(OutboxRules.Verdict.SEND, OutboxRules.check(i, session()))
        assertEquals(OutboxRules.Verdict.ENDED, OutboxRules.check(i, null))
        assertEquals(OutboxRules.Verdict.ENDED, OutboxRules.check(i, session(state = "exited")))
        assertEquals(OutboxRules.Verdict.ENDED, OutboxRules.check(i, session(id = "s9")))
        // Same id, started at another time (a PC console's pid used again): another session.
        assertEquals(OutboxRules.Verdict.OTHER_SESSION, OutboxRules.check(i, session(created = "2026-12-27T00:00:00Z")))
        // Creation time unknown on one side: the id and the running state decide.
        assertEquals(OutboxRules.Verdict.SEND, OutboxRules.check(item("b", created = ""), session()))
    }

    @Test
    fun onlyAFailedConnectCountsAsNotDelivered() {
        assertTrue(OutboxRules.undelivered(ConnectException("Failed to connect to /192.168.0.2:7380")))
        assertTrue(OutboxRules.undelivered(UnknownHostException("Unable to resolve host \"pc\"")))
        assertTrue(OutboxRules.undelivered(SocketTimeoutException("connect timed out")))
        assertTrue(OutboxRules.undelivered(IOException("192.168.0.2: Failed to connect to /192.168.0.2:7380\n100.64.0.2: connect timed out", ConnectException("x"))))
        // A timeout after connecting may have delivered it.
        assertFalse(OutboxRules.undelivered(SocketTimeoutException("timeout")))
        assertFalse(OutboxRules.undelivered(IOException("192.168.0.2: timeout\n100.64.0.2: Failed to connect to /100.64.0.2:7380", ConnectException("x"))))
        assertFalse(OutboxRules.undelivered(IOException("unexpected end of stream")))
        // Marked by the client as possibly delivered (a retry pass ended in connect failures): still not queued.
        assertFalse(OutboxRules.undelivered(com.neststudio.pocketshell.core.MaybeDeliveredException("pc: timeout", ConnectException("x"))))
    }
}
