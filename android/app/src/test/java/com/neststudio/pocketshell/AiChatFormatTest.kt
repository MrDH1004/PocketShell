package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AiChat
import com.neststudio.pocketshell.core.AiChatItem
import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.core.AnswerFooter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class AiChatFormatTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private fun user(id: String, text: String, time: String? = null, files: List<String> = emptyList()) = AiChatMessage(id, "user", text, null, files, time)
    private fun ai(id: String, text: String, time: String? = null, status: String? = null) = AiChatMessage(id, "assistant", text, status, emptyList(), time)
    private fun tool(id: String, text: String, time: String? = null) = AiChatMessage(id, "tool", text, null, emptyList(), time)

    @Test
    fun consecutiveToolsFoldIntoOneRow() {
        val rows = listOf(user("u", "q"), ai("a1", "찾아볼게요"), tool("t1", "웹 검색: x"), tool("t2", "웹 페이지: https://e.com"), ai("a2", "답"), tool("t3", "파일 씀: a.md"))
        val items = AiChatView.items(rows, running = false)
        assertEquals(5, items.size)
        val g = items[2] as AiChatItem.Tools
        assertEquals("t1", g.key)
        assertEquals(listOf("t1", "t2"), g.tools.map { it.id })
        assertFalse(g.live)
        assertFalse((items[4] as AiChatItem.Tools).live)
        assertEquals("도구 2개 사용", AiChatView.toolsLabel(g.tools))
        assertEquals("파일 씀: a.md", AiChatView.toolsLabel((items[4] as AiChatItem.Tools).tools))
        // While running, only the run at the very end is live.
        val live = AiChatView.items(rows, running = true)
        assertFalse((live[2] as AiChatItem.Tools).live)
        assertTrue((live[4] as AiChatItem.Tools).live)
        assertTrue(AiChatView.items(rows.dropLast(1), running = true).none { it is AiChatItem.Tools && it.live })
    }

    @Test
    fun liveToolLabelSaysWhatIsHappening() {
        assertEquals("웹 검색 중: 날씨", AiChatView.liveToolLabel("웹 검색: 날씨"))
        assertEquals("웹 페이지 여는 중: https://e.com/a: b", AiChatView.liveToolLabel("웹 페이지: https://e.com/a: b"))
        assertEquals("파일 읽는 중: a.png", AiChatView.liveToolLabel("파일 읽음: a.png"))
        assertEquals("도구 사용 중: x.y", AiChatView.liveToolLabel("도구: x.y"))
        assertEquals("새 동작 중", AiChatView.liveToolLabel("새 동작"))
    }

    @Test
    fun footerPerTurnWithTimeAndDuration() {
        val rows = listOf(
            user("u1", "q1", "2026-12-29T04:52:00.000Z"),
            ai("a1", "앞", "2026-12-29T04:52:24.500Z"), tool("t", "웹 검색: x", "2026-12-29T04:52:24.500Z"), ai("a2", "뒤", "2026-12-29T04:52:24.500Z"),
            user("u2", "q2", "2026-12-29T05:00:00.000Z"), ai("a3", "멈춘 답", null, "stopped"),
            user("u3", "q3", "2026-12-29T05:10:00.000Z"), ai("live-0", "쓰는 중"),
        )
        val f = AiChatView.footers(rows, running = true, zone = seoul)
        assertEquals(setOf("a2", "a3"), f.keys)
        assertEquals(AnswerFooter("13:52", 24, "앞\n\n뒤", null), f["a2"])
        assertEquals(AnswerFooter(null, null, "멈춘 답", "stopped"), f["a3"])
        assertEquals("13:52 · 24초", AiChatView.footerLine(f.getValue("a2"), null))
        assertEquals("멈춤", AiChatView.footerLine(f.getValue("a3"), "멈춤"))
        // Finished: the last turn gets one too; old chat.json without times still gets the copy button.
        assertEquals(setOf("a2", "a3", "live-0"), AiChatView.footers(rows, running = false, zone = seoul).keys)
        assertEquals(AnswerFooter(null, null, "x", null), AiChatView.footers(listOf(user("u", "q"), ai("a", "x")), false, seoul)["a"])
    }

    @Test
    fun durationFormat() {
        assertEquals("0초", AiChatView.duration(0))
        assertEquals("59초", AiChatView.duration(59))
        assertEquals("1분", AiChatView.duration(60))
        assertEquals("3분 5초", AiChatView.duration(185))
        assertEquals("1시간", AiChatView.duration(3600))
        assertEquals("1시간 2분", AiChatView.duration(3725))
        assertEquals("0초", AiChatView.duration(-3))
    }

    @Test
    fun exportMarkdownAndFileName() {
        val chat = AiChat(
            "id", "날씨 질문", "claude", false, null, "C:\\c",
            listOf(
                user("u", "서울 날씨?", "2026-12-29T04:52:00.000Z", listOf("files/a.png")),
                ai("a1", "찾아볼게요"), tool("t1", "웹 검색: 서울 날씨"), tool("t2", "웹 페이지: https://e.com"),
                ai("a2", "## 맑음\n- 영하 3도\n"), user("u2", "고마워"), ai("a3", "", status = "stopped"),
            ),
            null,
        )
        val expected = """
            # 날씨 질문

            _Claude · PocketShell 챗_

            ---

            **나** · 2026-12-29 13:52

            서울 날씨?

            첨부: a.png

            **Claude**

            찾아볼게요

            > 웹 검색: 서울 날씨
            > 웹 페이지: https://e.com

            ## 맑음
            - 영하 3도

            ---

            **나**

            고마워

            **Claude**

            _(멈춤)_

        """.trimIndent()
        assertEquals(expected, AiChatView.exportMarkdown(chat, seoul))
        assertEquals("chat-export-20261229-0905.md", AiChatView.exportFileName(LocalDateTime.of(2026, 12, 29, 9, 5)))
    }
}
