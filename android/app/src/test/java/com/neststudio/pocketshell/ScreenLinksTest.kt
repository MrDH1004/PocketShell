package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.ScreenLinks.Piece
import com.neststudio.pocketshell.core.ScreenLinks.Row
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which cells of the terminal are painted as web addresses, and what they open. */
class ScreenLinksTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }

    private fun columns(s: String): Int = s.codePoints().map { w(it).coerceAtLeast(0) }.sum()
    private fun String.pad(cols: Int) = this + " ".repeat((cols - columns(this)).coerceAtLeast(0))

    /** Rows as separate lines (a program's own line breaks). */
    private fun lines(cols: Int, vararg s: String) = s.map { Row(it.pad(cols), false) }

    /** [s] printed into a terminal [cols] wide that wraps it itself. */
    private fun soft(cols: Int, s: String): List<Row> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var col = 0
        for (cp in s.codePoints().toArray()) {
            val cw = w(cp).coerceAtLeast(0)
            if (col + cw > cols) { out += sb.toString().pad(cols); sb.setLength(0); col = 0 }
            sb.appendCodePoint(cp)
            col += cw
        }
        out += sb.toString().pad(cols)
        return out.mapIndexed { i, r -> Row(r, i < out.size - 1) }
    }

    private fun find(rows: List<Row>, cols: Int) = ScreenLinks.find(rows, cols, w)
    private fun urls(rows: List<Row>, cols: Int) = find(rows, cols).map { it.url }

    @Test
    fun oneLineAndKoreanBefore() {
        val l = find(lines(60, "주소는 https://example.com/a?b=1, 확인"), 60).single()
        assertEquals("https://example.com/a?b=1", l.url)
        assertEquals(listOf(Piece(0, 7, 32)), l.pieces) // 3 wide characters + space = 7 columns
    }

    @Test
    fun wrappedByTheTerminal() {
        val url = "https://example.com/very/long/path/to/some/page.html?x=1&y=2"
        val l = find(soft(20, "가 $url 끝"), 20).single()
        assertEquals(url, l.url)
        assertEquals(listOf(Piece(0, 3, 20), Piece(1, 0, 20), Piece(2, 0, 20), Piece(3, 0, 3)), l.pieces)
    }

    @Test
    fun wideCharacterThatDidNotFitLeavesNoGap() {
        val url = "http://localhost:8767/사이트/a"
        for (cols in 12..30) assertEquals("$cols", listOf(url), urls(soft(cols, "a $url"), cols))
    }

    @Test
    fun brokenByTheProgram() {
        // Claude Code: hard line breaks at its own width, continued under the text.
        val rows = lines(24, "⏺ https://example.com/a", "  bc/def/ghi/jkl/mnopqr", "  st?u=1 확인하세요")
        val l = find(rows, 24).single()
        assertEquals("https://example.com/abc/def/ghi/jkl/mnopqrst?u=1", l.url)
        assertEquals(listOf(Piece(0, 2, 23), Piece(1, 2, 23), Piece(2, 2, 8)), l.pieces)
        // The same with rows the program filled to the edge, marked as wrapped (seen with Claude Code on the phone).
        assertEquals(l, find(rows.map { Row(it.text, true) }, 24).single())
        // The last piece alone on its line, letters only.
        assertEquals(listOf("https://example.com/install"), urls(lines(24, "  https://example.com/in", "  stall"), 24))
    }

    @Test
    fun nextLineIsNotSwallowed() {
        // Ends before the right edge.
        assertEquals(listOf("https://example.com/a"), urls(lines(40, "https://example.com/a", "b/c"), 40))
        // Reaches the edge, but what follows is ordinary text, a list, a date, a prompt, Korean, another address.
        for (next in listOf("see the page", "- item", "2026-12-30 12:00 log", "PS C:\\> ", "다음 줄", "* x", "\$ ls -l", "")) {
            assertEquals(next, listOf("https://example.com/abcd"), urls(lines(24, "https://example.com/abcd", next), 24))
        }
        assertEquals(
            listOf("https://example.com/abcd", "https://example.com/efgh"),
            urls(lines(24, "https://example.com/abcd", "https://example.com/efgh"), 24),
        )
    }

    @Test
    fun insideTableCells() {
        val t = lines(
            40,
            "┌──────────────────┬───────────┐",
            "│ 주소             │ 상태      │",
            "├──────────────────┼───────────┤",
            "│ http://192.168.1 │ 지금 열림 │",
            "│ 8.67:8767/qa/gat │           │",
            "│ e/               │           │",
            "├──────────────────┼───────────┤",
            "│ https://a.com/x  │ localhost │",
            "└──────────────────┴───────────┘",
        )
        val l = find(t, 40)
        assertEquals(listOf("http://192.168.18.67:8767/qa/gate/", "https://a.com/x"), l.map { it.url })
        assertEquals(listOf(Piece(3, 2, 18), Piece(4, 2, 18), Piece(5, 2, 4)), l[0].pieces)
    }

    @Test
    fun boxesAndNoPadding() {
        assertEquals(listOf("https://a.com/x"), urls(lines(30, "│https://a.com/x│"), 30))
        assertEquals(listOf("http://localhost:3000"), urls(lines(30, "─ localhost:3000 ─"), 30))
        assertEquals(emptyList<String>(), urls(lines(30, "12:30:01 src/app.kt:40 a::b"), 30))
    }

    @Test
    fun whatFollowsAnAddressIsNotPartOfIt() {
        fun one(s: String) = TerminalLinks.web(s).single().url
        assertEquals("https://a.com/x", one("https://a.com/x에서 확인"))
        assertEquals("https://a.com/x", one("https://a.com/x입니다."))
        assertEquals("http://localhost:3000", one("http://localhost:3000으로 접속"))
        assertEquals("http://localhost:3000", one("localhost:3000에서"))
        assertEquals("https://a.com", one("https://a.com(예시)"))
        assertEquals("https://a.com/x", one("**https://a.com/x**"))
        assertEquals("https://a.com/x", one("「https://a.com/x」을"))
        assertEquals("https://a.com/x", one("（https://a.com/x），"))
        assertEquals("https://a.com/x", one("|https://a.com/x|"))
        assertEquals("https://a.com/x", one("\"https://a.com/x\\n\""))
        assertEquals("http://localhost:8767/사이트로", one("http://localhost:8767/사이트로")) // a Korean name is kept whole
        assertEquals("http://[::1]:3000/a", one("http://[::1]:3000/a"))
        assertTrue(TerminalLinks.web("https:// 와 http://").isEmpty())
    }

    @Test
    fun rangesInManyLines() {
        val text = "a\nhttps://a.com/1 b\n\nlocalhost:5173 과 https://b.com\n"
        assertEquals(listOf("https://a.com/1", "localhost:5173", "https://b.com"), TerminalLinks.web(text).map { text.substring(it.start, it.end) })
    }
}
