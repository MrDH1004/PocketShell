package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.Reflow
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** An address a table wrapped inside its cell opens whole when any of its pieces is tapped. */
class TableLinkTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }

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
        for (row in 3..5) assertEquals("row $row", "http://192.168.18.67:8767/qa/gate/", TerminalLinks.inTableCell(phone, row, 5, w))
        assertEquals("http://192.168.18.67:8766/", TerminalLinks.inTableCell(phone, 8, 3, w))
    }

    @Test
    fun otherCellsAndLinesHaveNoTableLink() {
        assertNull(TerminalLinks.inTableCell(phone, 3, 22, w)) // "지금 열림" cell
        assertNull(TerminalLinks.inTableCell(phone, 2, 5, w))  // border row
        assertNull(TerminalLinks.inTableCell(listOf("see http://a.b/c here"), 0, 6, w))
    }

    @Test
    fun wordsOfAShortLineKeepTheirSpace() {
        val t = listOf("┌────────────┐", "│ open       │", "│ http://x/y │", "└────────────┘")
        assertEquals("http://x/y", TerminalLinks.inTableCell(t, 2, 4, w))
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
        assertEquals(lines.joinToString("\n"), url, TerminalLinks.inTableCell(lines, first + 1, 3, w))
    }
}
