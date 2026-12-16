package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AgentList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Screens as Claude Code drew them in recorded PocketShell sessions (output.vt). */
class AgentListTest {

    private val prompt = listOf(
        "● 메시지 본문",
        "────────────",
        "> 입력",
        "────────────",
        "  ⏵⏵ bypass permissions on · ← 2 agents · ↓ to manage",
        "",
    )

    @Test
    fun promptFocusedListHasNoCursor() {
        val lines = prompt + listOf("  ● main", "  ◯ eval48   qwen4 vs …", "  ◯ gpt55    GPT 5.5 답 수집")
        val rows = AgentList.find(lines)!!
        assertEquals(6, rows.first)
        assertEquals(3, rows.count)
        assertEquals(-1, rows.cursor)
        assertNull(AgentList.moves(rows, 2))
        assertTrue(8 in rows)
        assertFalse(5 in rows)
    }

    @Test
    fun cursorRowGivesArrowCount() {
        val lines = prompt + listOf(
            "  ● main",
            "> ( ) w-npupack  Single APK … 2m 28s · ↓ 128.2k tokens",
            "  ( ) mss        mss 모델이 …                       4s",
        )
        val rows = AgentList.find(lines)!!
        assertEquals(1, rows.cursor)
        assertEquals(1, AgentList.moves(rows, 2))
        assertEquals(-1, AgentList.moves(rows, 0))
        assertEquals(0, AgentList.moves(rows, 1))
    }

    @Test
    fun cursorOnViewedRowAndOnMain() {
        val viewing = AgentList.find(listOf("  ( ) main", "  ( ) w-npupack  Single", "> ●   mss        mss"))!!
        assertEquals(2, viewing.cursor)
        assertEquals(-2, AgentList.moves(viewing, 0))
        val entered = AgentList.find(listOf("x", "> ● main", "  ( ) w-npupack"))!!
        assertEquals(1, entered.first)
        assertEquals(0, entered.cursor)
    }

    @Test
    fun messageBulletsAreNotTheList() {
        // Claude's own "● text" lines look alike but have no "main" row.
        assertNull(AgentList.find(listOf("● Bash(ls)", "● Read 3 files", "")))
        assertNull(AgentList.find(listOf()))
    }

    @Test
    fun bulletLinesAboveDoNotJoinTheList() {
        val rows = AgentList.find(listOf("● Done.", "", "  ● main", "  ○ gpt55"))!!
        assertEquals(2, rows.first)
        assertEquals(2, rows.count)
    }

    @Test
    fun twoCursorsAreUnknown() {
        val rows = AgentList.find(listOf("> ● main", "> ○ a"))!!
        assertEquals(-1, rows.cursor)
    }
}
