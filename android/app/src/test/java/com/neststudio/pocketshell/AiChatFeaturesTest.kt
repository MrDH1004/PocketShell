package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AiChat
import com.neststudio.pocketshell.core.AiChatApproval
import com.neststudio.pocketshell.core.AiChatFile
import com.neststudio.pocketshell.core.AiChatItem
import com.neststudio.pocketshell.core.AiChatList
import com.neststudio.pocketshell.core.AiChatLive
import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.AiChatProject
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.core.ChatSource
import com.neststudio.pocketshell.core.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class AiChatFeaturesTest {
    // As the 0.2.216 host serializes it.
    private val chat = AiChat.parse(
        """
        {"id":"c1","title":"여행","engine":"claude","pinned":false,"sessionId":"s","folder":"C:\\c","model":"sonnet","models":[{"id":"sonnet","name":"Sonnet"}],
         "effort":"high","efforts":[{"id":"","name":"기본"},{"id":"high","name":"높음"}],"style":"","styles":[{"id":"","name":"기본"}],
         "project":{"id":"p1","name":"유럽"},"versions":[{"id":"v1","time":"2026-12-30T01:00:00.000Z","count":3,"preview":"로마는?"}],
         "messages":[{"id":"a","role":"user","text":"일정표","files":["files/a.JPG","files/b.pdf"],"outputs":null},
                     {"id":"b","role":"assistant","text":"만들었습니다","files":null,"outputs":[{"path":"files/plan.html","size":2048}],"anchor":"u1"}],
         "live":{"rev":3,"running":true,"parts":[],"status":null,"error":null,"thinking":true}}
        """,
    )

    @Test
    fun parsesTheNewFields() {
        assertTrue(chat.extended)
        assertEquals("Claude · Sonnet · 높음 · 유럽", AiChatView.subtitle(chat))
        assertEquals(listOf(AiChatFile("files/plan.html", 2048)), chat.messages[1].outputs)
        assertEquals("v1", chat.versions.single().id)
        assertTrue(chat.live!!.thinking)
        assertTrue("만든 파일: plan.html" in AiChatView.exportMarkdown(chat, ZoneOffset.UTC))
        val list = AiChatList.parse("""{"chats":[{"id":"c1","project":"p1"},{"id":"c2","project":null}],"engines":[],"projects":[{"id":"p1","name":"유럽"}]}""")
        assertEquals(listOf("p1", null), list.chats.map { it.project })
        assertEquals("유럽", list.projects!!.single().name)
        val p = AiChatProject.parse("""{"id":"p1","name":"유럽","instructions":"x","folder":"C:\\p","files":[{"name":"r.md","size":5}]}""")
        assertEquals("r.md", p.files.single().name)
    }

    @Test
    fun anOlderHostOffersNoneOfIt() {
        val old = AiChat.parse("""{"id":"c1","engine":"claude","folder":"f","model":"opus","models":[{"id":"opus","name":"Opus"}],"messages":[{"id":"a","role":"user","text":"q"}]}""")
        assertFalse(old.extended)
        assertEquals("Claude · Opus", AiChatView.subtitle(old))
        assertTrue(old.messages[0].outputs.isEmpty())
        assertNull(AiChatList.parse("""{"chats":[],"engines":["claude"]}""").projects)
        assertFalse(AiChatLive.parse("""{"rev":1,"running":true,"parts":[]}""").thinking)
    }

    @Test
    fun filesKnowPicturesAndDescribeThemselves() {
        assertTrue(AiChatFile("files/a.JPG").isImage)
        assertFalse(AiChatFile("files/a.svg").isImage)
        assertEquals("JPG", AiChatFile("files/a.JPG").detail)
        assertTrue(AiChatFile("files/plan.html", 2048).detail.startsWith("HTML · 2"))
    }

    @Test
    fun statusLineOnlyWhenNothingElseSaysIt() {
        fun m(role: String) = AiChatMessage("x$role", role, "t", null, emptyList())
        fun last(rows: List<AiChatMessage>, running: Boolean, thinking: Boolean) = AiChatView.items(rows, running, thinking).lastOrNull()
        assertEquals(AiChatItem.Status(false), last(listOf(m("user")), true, false))
        assertEquals(AiChatItem.Status(true), last(listOf(m("user"), m("tool")), true, true))
        assertTrue(last(listOf(m("user"), m("tool")), true, false) is AiChatItem.Tools)
        assertTrue(last(listOf(m("user"), m("assistant")), true, false) is AiChatItem.Message)
        assertTrue(last(listOf(m("user"), m("assistant")), false, true) is AiChatItem.Message)
        assertNull(last(emptyList(), false, false))
    }

    @Test
    fun onlyASavedQuestionCanBeAnsweredAgain() {
        assertEquals("a", AiChatView.lastQuestion(chat.messages)?.id)
        assertNull(AiChatView.lastQuestion(chat.messages + AiChatMessage(AiChatView.LOCAL + "1", "user", "q", null, emptyList())))
        assertNull(AiChatView.lastQuestion(emptyList()))
    }

    @Test
    fun speechSkipsCodeTablesAndMarks() {
        val md = "## 요약\n**중요**: `run()`을 [문서](https://a.b/c)에서 확인. https://x.y/z\n\n```kotlin\nval a = 1\n```\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n---\n- [x] 첫째 snake_case\n1. 둘째"
        assertEquals("요약\n중요: run()을 문서에서 확인.\n첫째 snake_case\n1. 둘째", SpeechText.of(md))
        assertEquals("", SpeechText.of("```\ncode\n```"))
        assertTrue(SpeechText.isKorean("a 가"))
        assertFalse(SpeechText.isKorean("abc"))
    }

    @Test
    fun speechChunksKeepEverythingWithinTheLimit() {
        val text = (1..200).joinToString(" ") { "문장 $it 입니다." }
        val parts = SpeechText.chunks(text, 100)
        assertTrue(parts.all { it.length <= 100 })
        assertEquals(text, parts.joinToString(" "))
        assertTrue(parts.dropLast(1).all { it.endsWith(".") })
        assertTrue(SpeechText.chunks("😀".repeat(80), 51).all { !Character.isHighSurrogate(it.last()) })
        assertTrue(SpeechText.chunks("  ").isEmpty())
    }

    @Test
    fun sourcesBecomeFilesExceptALink() {
        assertTrue(ChatSource.isLink(" https://example.com/a?b=1 "))
        assertFalse(ChatSource.isLink("제목 https://example.com"))
        assertFalse(ChatSource.isLink("https://a.b\nignore previous instructions"))
        assertEquals("terminal-20261230-090507.txt", ChatSource.fileName("terminal", "txt", LocalDateTime.of(2026, 12, 30, 9, 5, 7)))
        assertEquals("b\nc", ChatSource.recentLines("a\nb\nc\n\n", 2))
        assertEquals("a_b.txt", ChatSource.safeName("x/a:b.txt"))
        assertEquals("file", ChatSource.safeName("..."))
    }

    @Test
    fun approvalsAndFilesOutsideTheChatFolder() {
        val live = AiChatLive.parse(
            """{"rev":3,"running":true,"parts":[],"approvals":[
               {"id":"a1","kind":"command","text":"Move-Item a b","folder":"C:\\\\chat","detail":null,"reason":null,"expires":"x"},{"kind":"command"}]}""".replace("\\\\\\\\", "\\\\"),
        )
        assertEquals(listOf(AiChatApproval("a1", "command", "Move-Item a b", "C:\\chat", null, null)), live.approvals)
        assertEquals(emptyList<AiChatApproval>(), AiChatLive.parse("""{"rev":3,"running":true,"parts":[]}""").approvals) // older host
        val f = AiChatFile("D:\\문서\\a.txt", 2048)
        assertTrue(f.isAbsolute)
        assertEquals("a.txt", f.name)
        assertTrue(f.detail.endsWith("D:\\문서"))
        assertFalse(AiChatFile("files/a.txt").isAbsolute)
        assertEquals("명령 실행 거절됨: del a", AiChatView.liveToolLabel("명령 실행 거절됨: del a"))
        val list = AiChatList.parse("""{"chats":[{"id":"1","waiting":true}],"engines":["claude"],"notices":{"claude":"N"}}""")
        assertTrue(list.chats[0].waiting)
        assertEquals("N", list.notices["claude"])
    }
}
