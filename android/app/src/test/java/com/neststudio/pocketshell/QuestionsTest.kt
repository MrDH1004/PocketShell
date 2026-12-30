package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.ChatLog
import com.neststudio.pocketshell.core.ChatPage
import com.neststudio.pocketshell.core.Question
import com.neststudio.pocketshell.core.QuestionPage
import com.neststudio.pocketshell.core.QuestionRow
import com.neststudio.pocketshell.core.Questions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class QuestionsTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private fun q(id: String, text: String, time: String? = null) = Question(id, text, time)

    @Test
    fun parsesTheHostAnswer() {
        val p = QuestionPage.parse("""{"status":"ok","agent":"claude","transcript":"k","more":false,"percent":100,"questions":[
            {"id":"0.0","text":"첫 질문","time":"2026-01-01T00:00:00.000Z","images":2,"earlier":true},{"id":"9.0","text":"","time":null,"images":1},{"text":"no id"}]}""")
        assertTrue(p.ok)
        assertEquals("k", p.transcript)
        assertEquals(listOf("0.0", "9.0"), p.questions.map { it.id })
        assertEquals(2, p.questions[0].images)
        assertTrue(p.questions[0].earlier)
        assertNull(p.questions[1].time)
        val reading = QuestionPage.parse("""{"status":"ok","more":true,"percent":45,"questions":[]}""")
        assertTrue(reading.more)
        assertEquals(45, reading.percent)
        val none = QuestionPage.parse("""{"status":"unknown","agent":"qwen","reason":"chat view does not support qwen"}""")
        assertFalse(none.ok)
        assertTrue(none.reason!!.startsWith(QuestionPage.REASON_UNSUPPORTED))
    }

    @Test
    fun newestFirstWithAHeaderPerDayInTheZone() {
        val rows = Questions.rows(listOf(
            q("1", "one", "2026-01-01T14:59:00Z"), // 23:59 in Seoul
            q("2", "two", "2026-01-01T15:01:00Z"), // the next day there
            q("3", "three", "2026-01-01T16:00:00Z"),
            q("4", "no time"),
        ), "", seoul)
        assertEquals(listOf("4", "2026-01-02", "3", "2", "2026-01-01", "1"), rows.map {
            when (it) {
                is QuestionRow.Day -> it.date.toString()
                is QuestionRow.Item -> it.q.id
            }
        })
        val today = LocalDate.of(2026, 1, 2)
        assertEquals("오늘 · 1월 2일 (금)", Questions.dayLabel(today, today))
        assertEquals("어제 · 1월 1일 (목)", Questions.dayLabel(today.minusDays(1), today))
        assertEquals("2025년 12월 31일 (수)", Questions.dayLabel(today.minusDays(2), today))
        assertNull(Questions.at("not a time", seoul))
    }

    @Test
    fun searchNeedsEveryWordAndShowsWhereItIs() {
        val list = listOf(q("1", "Fix the BUILD now"), q("2", "빌드 고쳐줘"), q("3", "fix it"))
        fun ids(query: String) = Questions.rows(list, query, seoul).map { (it as QuestionRow.Item).q.id }
        assertEquals(listOf("1"), ids("build fix"))
        assertEquals(listOf("3", "1"), ids(" fix "))
        assertEquals(listOf("2"), ids("빌드"))
        assertEquals(3, ids("").size)
        assertEquals("a\nb", Questions.preview("  a\n\n\n b ", ""))
        val far = "x".repeat(200) + " needle"
        val shown = Questions.preview(far, "needle")
        assertTrue(shown.startsWith("…") && shown.length < 50)
        assertEquals(listOf("needle"), Questions.marks(shown, "NEEDLE").map { shown.substring(it) })
        assertEquals(far, Questions.preview(far, "absent"))
        assertEquals(2, Questions.marks("aaaa", "aa").size)
    }

    @Test
    fun onlyTheTextGoesBackIntoTheBox() {
        assertEquals("look at this", Questions.again(q("1", "[Image #1] look at this [Image #12]")))
        assertEquals("", Questions.again(q("1", "[Image #1]")))
        assertEquals("new", Questions.appended("  ", "new"))
        assertEquals("draft\nnew", Questions.appended("draft \n", "new"))
    }

    @Test
    fun aChatsQuestionsAreItsUserMessages() {
        fun m(id: String, role: String, files: List<String> = emptyList()) = AiChatMessage(id, role, "t$id", null, files, "2026-01-01T00:00:00Z")
        val list = Questions.ofChat(listOf(m("a", "user", listOf("files/x.png")), m("b", "tool"), m("c", "assistant"), m("d", "user")))
        assertEquals(listOf("a", "d"), list.map { it.id })
        assertEquals(1, list[0].files)
    }

    private fun page(cursor: String?, reset: Boolean, vararg ids: String, start: Long? = null) = ChatPage.parse(
        """{"status":"ok"${cursor?.let { ",\"cursor\":\"$it\"" }.orEmpty()},"reset":$reset${start?.let { ",\"start\":$it" }.orEmpty()},
            "messages":[${ids.joinToString(",") { """{"id":"$it","role":"user","text":"t"}""" }}]}""")

    @Test
    fun theLogGrowsAtBothEndsWithoutGaps() {
        val log = ChatLog(limit = 3)
        log.apply(page("k:900", true, "500.0", "500.1", "600.0"))
        assertEquals("k", log.key)
        assertEquals("k:500", log.older)
        assertEquals(2, log.prepend(page(null, false, "300.0", "400.0", start = 300)))
        assertEquals("k:300", log.older)
        log.apply(page("k:950", false, "900.0"), trim = false) // reading further up: nothing drops
        assertEquals(6, log.messages.size)
        log.apply(page("k:999", false, "950.0"))
        // 500.0 and 500.1 come from one line, which is not split.
        assertEquals(listOf("600.0", "900.0", "950.0"), log.messages.map { it.id })
        assertEquals("k:600", log.older)
        assertEquals(0, log.prepend(page(null, false, start = 0)))
        assertNull(log.older)
    }

    @Test
    fun anOldPlaceReplacesWhatIsShown() {
        val log = ChatLog()
        log.apply(page("k:900", true, "800.0"))
        log.open(above = page(null, false, "80.0", "90.0", start = 80), from = page("k:300", false, "100.0", "200.0"))
        assertEquals(listOf("80.0", "90.0", "100.0", "200.0"), log.messages.map { it.id })
        assertEquals("k:300", log.cursor)
        assertEquals("k:80", log.older)
        // A PC that does not know `before` answers with its tail: not taken for older messages.
        assertEquals(0, log.prepend(page("k:900", true, "800.0")))
        assertNull(log.older)
    }
}
