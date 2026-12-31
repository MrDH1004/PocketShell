package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.Reflow
import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** An address a table wrapped inside its cell opens whole when any of its pieces is tapped. */
class TableLinkTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }

    private fun at(rows: List<String>, row: Int, col: Int): String? =
        ScreenLinks.find(rows.map { ScreenLinks.Row(it, false) }, rows.maxOf { it.length } + 20, w, detect = TerminalLinks::all)
            .firstOrNull { l -> l.pieces.any { it.row == row && col >= it.start && col < it.end } }?.url

    // As on the phone (screenshot, linuxsetup): the address column is 16 wide, addresses cut mid-word.
    private val phone = listOf(
        "┌──────────────────┬───────────┐",
        "│ 주소             │ 상태      │",
        "├──────────────────┼───────────┤",
        "│ http://192.168.1 │ 지금 열림 │",
        "│ 8.67:8767/qa/gat │           │",
        "│ e/               │           │",
        "├──────────────────┼───────────┤",
        "│ http://192.168.1 │ 열림      │",
        "│ 8.67:8766/       │           │",
        "└──────────────────┴───────────┘",
    )

    @Test
    fun everyPieceOpensTheWholeAddress() {
        for (row in 3..5) assertEquals("row $row", "http://192.168.18.67:8767/qa/gate/", at(phone, row, 2))
        assertEquals("http://192.168.18.67:8766/", at(phone, 8, 3))
    }

    @Test
    fun otherCellsAndLinesHaveNoTableLink() {
        assertNull(at(phone, 3, 22)) // "지금 열림" cell
        assertNull(at(phone, 2, 5))  // border row
        assertNull(at(listOf("see http://a.b/c here"), 0, 2))
    }

    @Test
    fun wordsOfAShortLineKeepTheirSpace() {
        val t = listOf("┌────────────┐", "│ open       │", "│ http://x/y │", "└────────────┘")
        assertEquals("http://x/y", at(t, 2, 4))
    }

    @Test
    fun tableLaidOutByReflowStillOpensWhole() {
        val url = "http://192.168.18.67:8767/qa/visible/"
        val pc = listOf(
            "┌" + "─".repeat(40) + "┬" + "─".repeat(12) + "┐",
            "│ " + url.padEnd(38) + " │ 열림       │",
            "└" + "─".repeat(40) + "┴" + "─".repeat(12) + "┘",
        )
        val lines = Reflow.layoutGroup(pc, 30).lines.map { it.replace(Regex("\u001b\\[[0-9;]*m"), "") }
        val first = lines.indexOfFirst { it.contains("http") }
        assertEquals(lines.joinToString("\n"), url, at(lines, first + 1, 3))
    }
}
