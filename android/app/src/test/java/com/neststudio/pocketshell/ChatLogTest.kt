package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ChatLog
import com.neststudio.pocketshell.core.ChatPage
import com.neststudio.pocketshell.core.ChatView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLogTest {
    private fun msg(id: String, role: String = "assistant", text: String = "t$id", tool: String? = null) =
        JSONObject().put("id", id).put("role", role).put("text", text).put("time", "2026-01-01T00:00:00.000Z").put("tool", tool ?: JSONObject.NULL)

    private fun page(cursor: String, reset: Boolean, vararg msgs: JSONObject, more: Boolean = false): ChatPage = ChatPage.parse(
        JSONObject().put("status", "ok").put("agent", "claude").put("transcript", "k").put("cursor", cursor)
            .put("reset", reset).put("more", more).put("messages", JSONArray(msgs.toList())).toString(),
    )

    @Test
    fun parsesTheHostAnswer() {
        val p = page("k:120", true, msg("0.0", "user", "hi"), msg("50.1", "tool", "Bash ls", "Bash"), more = true)
        assertTrue(p.ok)
        assertEquals("claude", p.agent)
        assertEquals("k:120", p.cursor)
        assertTrue(p.reset)
        assertTrue(p.more)
        assertEquals(listOf("user", "tool"), p.messages.map { it.role })
        assertTrue(p.messages[0].isUser)
        assertNull(p.messages[0].tool)
        assertEquals("Bash", p.messages[1].tool)
        assertTrue(p.messages[1].isTool)
    }

    @Test
    fun unknownAndNoneCarryNoCursor() {
        val unknown = ChatPage.parse("""{"status":"unknown","agent":"codex","reason":"another Codex CLI runs in this folder"}""")
        assertFalse(unknown.ok)
        assertEquals(ChatPage.STATUS_UNKNOWN, unknown.status)
        assertNull(unknown.cursor)
        assertEquals(0, unknown.messages.size)
        assertEquals(ChatPage.STATUS_NONE, ChatPage.parse("""{"status":"none","reason":"x"}""").status)
        // The host's wording for "CLI started, nothing sent yet" (AgentTranscripts): the phone says so instead of "not found".
        assertEquals(ChatPage.REASON_NO_CONVERSATION, ChatPage.parse("""{"status":"unknown","agent":"claude","reason":"no conversation yet"}""").reason)
        // Entries without id or role are dropped, not shown as empty bubbles.
        val odd = ChatPage.parse("""{"status":"ok","cursor":"k:1","messages":[{"role":"user","text":"x"},{"id":"1.0","text":"y"},{"id":"2.0","role":"user","text":"z"}]}""")
        assertEquals(listOf("2.0"), odd.messages.map { it.id })
    }

    @Test
    fun appendsNewLinesOnceAndFollowsTheCursor() {
        val log = ChatLog()
        assertNull(log.cursor)
        assertTrue(log.apply(page("k:100", true, msg("0.0"), msg("40.0"))))
        assertEquals("k:100", log.cursor)
        assertFalse(log.apply(page("k:100", false))) // nothing new
        // A retried read returns a line already shown: kept once.
        assertTrue(log.apply(page("k:180", false, msg("40.0"), msg("100.0"), msg("100.1"))))
        assertEquals(listOf("0.0", "40.0", "100.0", "100.1"), log.messages.map { it.id })
        assertEquals("k:180", log.cursor)
    }

    @Test
    fun resetReplacesAndOtherStatusesClear() {
        val log = ChatLog()
        log.apply(page("a:10", true, msg("0.0"), msg("5.0")))
        // A new conversation (/clear, a new Codex rollout): the host starts over with reset.
        assertTrue(log.apply(page("b:20", true, msg("0.0", text = "new"))))
        assertEquals(listOf("new"), log.messages.map { it.text })
        assertEquals("b:20", log.cursor)
        // The PC is no longer sure which conversation this is: nothing from before stays on screen.
        assertTrue(log.apply(ChatPage.parse("""{"status":"unknown","agent":"claude"}""")))
        assertEquals(0, log.messages.size)
        assertNull(log.cursor)
        assertFalse(log.apply(ChatPage.parse("""{"status":"unknown"}""")))
    }

    @Test
    fun keepsOnlyTheNewestMessages() {
        val log = ChatLog(limit = 3)
        log.apply(page("k:1", true, msg("1"), msg("2")))
        log.apply(page("k:2", false, msg("3"), msg("4"), msg("5")))
        assertEquals(listOf("3", "4", "5"), log.messages.map { it.id })
        // A dropped id may come back (it is no longer remembered) — but only by a reset, which clears first.
        log.apply(page("k:3", false, msg("6")))
        assertEquals(listOf("4", "5", "6"), log.messages.map { it.id })
    }

    @Test
    fun offeredForClaudeAndCodexOnly() {
        assertTrue(ChatView.offered("claude"))
        assertTrue(ChatView.offered("gpt")) // the host names Codex "gpt"
        assertFalse(ChatView.offered("qwen"))
        assertFalse(ChatView.offered(null))
    }
}
