package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AiChat
import com.neststudio.pocketshell.core.AiChatList
import com.neststudio.pocketshell.core.AiChatLive
import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.AiChatView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiChatsTest {
    // Shapes as the host serializes them (camelCase, nulls written out).
    private val listJson = """
        {"chats":[
          {"id":"20261229-130216-9923","title":"안녕, 1+1은?","engine":"claude","created":"2026-12-29T04:02:16.000Z",
           "updated":"2026-12-29T04:05:00.000Z","pinned":true,"count":4,"preview":"20","running":false},
          {"id":"20261229-130248-de59","title":"새 챗","engine":"codex","created":"2026-12-29T04:02:48.000Z",
           "updated":"2026-12-29T04:06:00.000Z","pinned":false,"count":0,"preview":null,"running":true},
          {"id":"","title":"broken"}
        ],"engines":["claude","codex"],"root":"C:\\Users\\me\\PocketShell\\chats"}
    """.trimIndent()

    private val chatJson = """
        {"id":"20261229-130216-9923","title":"안녕, 1+1은?","engine":"claude","created":"x","updated":"y","pinned":false,
         "sessionId":"9c5a6328-a324-4d02-be43-5a65cca0b297",
         "messages":[
           {"id":"a","role":"user","text":"안녕, 1+1은?","time":"t","status":null,"files":null},
           {"id":"b","role":"tool","text":"파일 씀: files/note.md","time":"t","status":null,"files":null},
           {"id":"c","role":"assistant","text":"1. 일\n2. 이","time":"t","status":"stopped","files":null},
           {"id":"d","role":"user","text":"이거 뭐야","time":"t","status":null,"files":["files/p.png"]}
         ],
         "folder":"C:\\Users\\me\\PocketShell\\chats\\20261229-130216-9923",
         "live":{"rev":42,"running":true,"parts":[{"role":"assistant","text":"그림은 "},{"role":"tool","text":"파일 읽음: files/p.png"},{"role":"assistant","text":""}],"status":null,"error":null}}
    """.trimIndent()

    @Test
    fun parsesTheList() {
        val l = AiChatList.parse(listJson)
        assertEquals(listOf("claude", "codex"), l.engines)
        assertEquals(2, l.chats.size) // the one without an id is dropped
        val a = l.chats[0]
        assertTrue(a.pinned)
        assertEquals("20", a.preview)
        assertNull(l.chats[1].preview)
        assertTrue(l.chats[1].running)
    }

    @Test
    fun orderPinsFirstThenNewest() {
        val l = AiChatList.parse(listJson).chats
        assertEquals(listOf("20261229-130216-9923", "20261229-130248-de59"), AiChatList.ordered(l).map { it.id })
        val unpinned = l.map { it.copy(pinned = false) }
        assertEquals(listOf("20261229-130248-de59", "20261229-130216-9923"), AiChatList.ordered(unpinned).map { it.id })
    }

    @Test
    fun parsesChatWithLiveAnswer() {
        val c = AiChat.parse(chatJson)
        assertEquals("9c5a6328-a324-4d02-be43-5a65cca0b297", c.sessionId)
        assertTrue(c.folder.endsWith("20261229-130216-9923"))
        assertEquals(4, c.messages.size)
        assertTrue(c.messages[1].isTool)
        assertEquals(AiChatView.STATUS_STOPPED, c.messages[2].status)
        assertEquals(listOf("files/p.png"), c.messages[3].files)
        assertEquals(emptyList<String>(), c.messages[0].files)
        val live = c.live!!
        assertEquals(42L, live.rev)
        assertTrue(live.running)
        assertEquals(3, live.parts.size)
    }

    @Test
    fun rowsAppendTheRunningAnswerOnly() {
        val c = AiChat.parse(chatJson)
        val rows = AiChatView.rows(c.messages, c.live)
        assertEquals(6, rows.size) // 4 saved + 2 live parts (the empty one is not shown yet)
        assertEquals("그림은 ", rows[4].text)
        assertTrue(rows[5].isTool)
        val done = AiChatLive.parse("""{"rev":43,"running":false,"parts":[{"role":"assistant","text":"끝"}],"status":null,"error":null}""")
        assertEquals(4, AiChatView.rows(c.messages, done).size) // finished: the saved chat has it
        assertEquals(4, AiChatView.rows(c.messages, null).size)
    }

    @Test
    fun liveWithoutRun() {
        val l = AiChatLive.parse("""{"rev":0,"running":false,"parts":[]}""")
        assertFalse(l.running)
        assertNull(l.status)
        assertTrue(l.parts.isEmpty())
    }

    @Test
    fun titleFromFirstLine() {
        assertEquals("안녕, 1+1은?", AiChatView.titleFrom("\n  안녕,   1+1은?  \n둘째 줄"))
        assertEquals("새 챗", AiChatView.titleFrom("  \n "))
        val long = AiChatView.titleFrom("가".repeat(50))
        assertEquals(AiChatView.TITLE_CHARS + 1, long.length)
        assertTrue(long.endsWith("…"))
        // Never half an emoji (surrogate pair) at the cut.
        val emoji = AiChatView.titleFrom("😀".repeat(40))
        assertEquals(AiChatView.TITLE_CHARS, emoji.codePointCount(0, emoji.length) - 1)
    }

    @Test
    fun namesAndAttachLine() {
        assertEquals("Codex", AiChatView.engineName("codex"))
        assertEquals("Claude", AiChatView.engineName("claude"))
        assertEquals("첨부: a.png, b.pdf", AiChatView.attachLine(listOf("files/a.png", "files/b.pdf")))
        assertEquals(AiChatMessage("x", "tool", "t", null, emptyList()).isTool, true)
    }
}
