package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ConsoleHistory
import com.neststudio.pocketshell.core.Reflow
import com.termux.terminal.RemoteTerminalSession
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Claude Code markdown table on an external console (91-column PC window, session "linuxsetup"), rows as the
 * host sent them (VtFrame bodies, test resource claude-table-rows.txt). Squeezed row by row, the borders lost their
 * longest run but the text rows could not lose their inner padding: the columns stopped lining up and rows with
 * long (Korean) text wrapped onto lines of their own ("상태 │").
 */
class TableReflowTest {
    private val esc = "\u001b"
    private val rows = javaClass.classLoader!!.getResource("claude-table-rows.txt")!!.readText().trimEnd().split(Regex("\r?\n"))

    private fun strip(s: String) = s.replace(Regex("$esc\\[[0-9;]*m"), "")

    /** Display columns of the box-drawing verticals / junctions in [line]. */
    private fun edges(line: String): List<Int> {
        val out = ArrayList<Int>()
        var col = 0
        line.codePoints().forEach { cp ->
            if (cp.toChar() in "│┌┐└┘├┤┬┴┼") out.add(col)
            col += maxOf(0, WcWidth.width(cp))
        }
        return out
    }

    private fun width(line: String): Int {
        var w = 0
        line.codePoints().forEach { w += maxOf(0, WcWidth.width(it)) }
        return w
    }

    @Test
    fun capturedTableWidthsAgreeWithClaudeCode() {
        // Claude Code (string-width): box drawing 1, Hangul 2. Every captured row is 87 cells wide on the PC.
        assertEquals(1, WcWidth.width(0x2502))
        assertEquals(1, WcWidth.width(0x2500))
        assertEquals(2, WcWidth.width('담'.code))
        rows.forEach { assertEquals(87, width(strip(it))) }
    }

    @Test
    fun tableIsLaidOutAgainAtThePhoneWidth() {
        for (cols in listOf(39, 45, 52, 60)) {
            val lines = Reflow.layoutGroup(rows, cols).lines.map(::strip)
            val top = edges(lines[0])
            assertEquals(4, top.size)
            for (l in lines) {
                assertEquals("cols=$cols: $l", cols, width(l))
                assertEquals("cols=$cols: $l", top, edges(l))
            }
            assertTrue(lines.last().startsWith("└"))
        }
    }

    @Test
    fun tableThatFitsIsUnchanged() {
        assertEquals(rows.map(::strip), Reflow.layoutGroup(rows, 91).lines.map(::strip))
    }

    @Test
    fun phoneScreenShowsAlignedTable() {
        val frame = StringBuilder("$esc[?25l$esc[H")
        rows.forEachIndexed { i, r -> frame.append("$esc[${i + 1};1H").append(r).append("$esc[0m$esc[K") }
        val h = ConsoleHistory().apply { pcCols = 91 }
        h.accept(frame.toString().toByteArray())
        val cols = 45
        val out = h.render(20, 0, cols)
        val s = RemoteTerminalSession(null, null, object : RemoteTerminalSession.Transport {
            override fun sendInput(data: ByteArray) {}
            override fun onResize(columns: Int, rows: Int) {}
        })
        s.updateSize(cols, 20, 10, 20)
        s.appendRemoteOutput(out, 0, out.size)
        val screen = (0 until 20).map { s.emulator.screen.getSelectedText(0, it, cols, it).trimEnd() }.filter { it.isNotEmpty() }
        val top = edges(screen[0])
        assertTrue(screen[0].startsWith("┌"))
        assertTrue(screen.last().startsWith("└"))
        screen.forEach { assertEquals(it, top, edges(it)) }
    }
}
