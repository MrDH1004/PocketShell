package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.BtwPanel
import com.neststudio.pocketshell.core.ConsoleHistory
import com.neststudio.pocketshell.core.PromptBox
import com.neststudio.pocketshell.core.VoiceSend
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Claude Code 2.1.358's `/btw` panel, captured from real sessions: btw-screens.txt (`== name cursorRow cursorCol cols`,
 * pc = 78 columns, ph = 57, side = 130) and btw-frames.txt (the host's console frames of the same PC window).
 */
class BtwPanelTest {
    private class Shot(val rows: List<String>, val row: Int, val col: Int)

    private fun parts(file: String) = javaClass.classLoader!!.getResource(file)!!.readText().replace("\r\n", "\n")
        .split(Regex("(?m)^== ")).drop(1)

    private val shots = parts("btw-screens.txt").associate { s ->
        val lines = s.trimEnd('\n').split('\n')
        val h = lines[0].split(' ')
        h[0] to Shot(lines.drop(1), h[1].toInt(), h[2].toInt())
    }
    private val frames = parts("btw-frames.txt").associate { s ->
        s.substringBefore(' ') to (s.substringBefore('\n').substringAfter(' ').toInt() to s.substringAfter('\n').trimEnd('\n').replace("\\e", "\u001b"))
    }

    private fun panel(name: String) = BtwPanel.find(shots.getValue(name).rows)
    private fun focused(name: String) = shots.getValue(name).let { panel(name)!!.focused(it.row, it.col) }

    private fun history(name: String) = ConsoleHistory().apply {
        val (cols, frame) = frames.getValue(name)
        pcCols = cols
        accept(frame.toByteArray())
    }

    /** What the phone shows, and its cursor (row, col) from 0. */
    private fun phone(h: ConsoleHistory, rows: Int, cols: Int, scroll: Int = 0): Pair<List<String>, Pair<Int, Int>?> {
        val out = String(h.render(rows, scroll, cols))
        val lines = Regex("\u001b\\[(\\d+);1H\u001b\\[0m\u001b\\[K(.*?)(?=\u001b\\[\\d+;1H\u001b\\[0m\u001b\\[K|\u001b\\[\\d+;\\d+H\u001b\\[\\?25h|$)")
            .findAll(out).map { it.groupValues[2].replace(Regex("\u001b\\[[0-9;]*m"), "") }.toList()
        val c = Regex("\u001b\\[(\\d+);(\\d+)H\u001b\\[\\?25h$").find(out)?.let { it.groupValues[1].toInt() - 1 to it.groupValues[2].toInt() - 1 }
        return lines to c
    }

    private fun width(s: String) = PromptBox.cells(s) { WcWidth.width(it) }

    @Test
    fun findsThePanelInEveryCapturedLayout() {
        for (name in shots.keys) {
            val s = shots.getValue(name)
            val p = panel(name)
            assertNotNull(name, p)
            p!!
            assertEquals(name, "✕", s.rows[p.top].trimEnd().trimEnd('─', '╮').takeLast(1))
            assertTrue(name, s.rows[p.more].contains(" more"))
            assertEquals(name, p.more + 1, p.rule)
            assertTrue(name, s.rows[p.input].contains("❯ "))
            assertTrue(name, Regex("esc to|ctrl\\+x").containsMatchIn(s.rows[p.hint]))
            assertEquals(name, name.startsWith("side"), p.side)
            assertEquals(name, !name.endsWith("unfocused"), focused(name))
        }
        val p = panel("pc-table")!!
        assertEquals(139 to 34, p.up to p.down)
        assertEquals(10, p.page)
    }

    @Test
    fun ordinaryOutputIsNoPanel() {
        val shot = shots.getValue("ph-focused").rows
        val p = panel("ph-focused")!!
        // The same lines quoted in an answer (indented), or with text between them and the prompt.
        assertNull(BtwPanel.find(shot.mapIndexed { i, r -> if (i in p) "  $r" else r }))
        assertNull(BtwPanel.find(shot.toMutableList().also { it.add(p.bottom + 1, "✻ Baked for 3s") }))
        assertNull(BtwPanel.find(shot.subList(0, p.bottom + 1)))
        // A part missing: the ✕, the hints, a border, the input.
        assertNull(BtwPanel.find(shot.toMutableList().also { it[p.top] = it[p.top].replace('✕', '─') }))
        assertNull(BtwPanel.find(shot.toMutableList().also { it[p.hint] = it[p.hint].replace("esc to", "how to") }))
        assertNull(BtwPanel.find(shot.toMutableList().also { it[p.top + 2] = "  text" }))
        assertNull(BtwPanel.find(shot.toMutableList().also { it[p.input] = it[p.input].replace('❯', ' ') }))
        assertNull(BtwPanel.find(listOf("  ↓ 5 more", "─".repeat(40), "❯ ", "─".repeat(40))))
        // "N more" counts only on its own row above the rule.
        assertEquals(-1, BtwPanel.find(shot.toMutableList().also { it[p.more] = it[p.more].replace("↑ ", "x ") })!!.more)
    }

    @Test
    fun tapsMeanWhatIsUnderThem() {
        val p = panel("ph-focused")!! // │ ↑ 139 more · ↓ 103 more
        val w = p.right + 1
        fun tap(row: Int, col: Int) = BtwPanel.tap(p, row, col, w)
        assertEquals(BtwPanel.Tap.UP, tap(p.more, 4))
        assertEquals(BtwPanel.Tap.DOWN, tap(p.more, 20))
        assertEquals(BtwPanel.Tap.DOWN, tap(p.rule, 50))
        assertEquals(BtwPanel.Tap.CLOSE, tap(p.top, p.close))
        assertEquals(BtwPanel.Tap.CLOSE, tap(p.top + 1, p.close - 3))
        assertEquals(BtwPanel.Tap.NONE, tap(p.top, 10))
        assertEquals(BtwPanel.Tap.NONE, tap(p.more - 1, 4))
        assertEquals(BtwPanel.Tap.NONE, tap(p.input, 4))
        assertEquals(BtwPanel.Tap.NONE, tap(p.bottom + 3, 4))
        assertEquals(BtwPanel.Tap.DOWN, BtwPanel.tap(p.copy(up = 0, split = -1), p.more, 4, w))
        assertEquals(BtwPanel.Tap.UP, BtwPanel.tap(p.copy(down = 0, split = -1), p.more, 30, w))
    }

    @Test
    fun sendsKeysOnlyToAFocusedPanel() {
        val p = panel("ph-unfocused")!!
        assertEquals("\u001b[6~", String(BtwPanel.page(p, true, focused = true)))
        assertEquals("\u001b[5~", String(BtwPanel.page(p, false, focused = true)))
        val wheel = String(BtwPanel.page(p, true, focused = false))
        assertEquals("\u001b[<65;4;${p.rule + 1}M".repeat(p.page - 2), wheel)
        assertEquals("\u001b[<64;4;${p.rule + 1}M", String(BtwPanel.scroll(p, -2)))
        assertEquals("\u001b[<65;4;${p.rule + 1}M".repeat(5), String(BtwPanel.scroll(p, 7)))
        assertEquals("\u001b[<0;55;24M\u001b[<0;55;24m", String(BtwPanel.click(23, 54)))
    }

    /** The report: rows of the PC's panel ran past the right border on the phone. */
    @Test
    fun pcPanelKeepsItsBoxOnThePhone() {
        for (name in frames.keys) for (cols in listOf(57, 40)) {
            val h = history(name)
            val (rows, cursor) = phone(h, 45, cols)
            val p = BtwPanel.find(rows) ?: BtwPanel.find(rows, partial = true)
            assertNotNull("$name $cols\n${rows.joinToString("\n")}", p)
            p!!
            for (r in maxOf(0, p.top)..p.bottom) assertEquals("$name $cols: ${rows[r]}", cols, width(rows[r]))
            assertEquals(name, !name.endsWith("unfocused"), p.focused(cursor!!.first, cursor.second))
            // Each phone row knows its PC row: the same "N more", the same input.
            val pc = h.panel!!
            assertEquals(pc.more, h.panelRowAt(p.more))
            assertEquals(pc.input, h.panelRowAt(p.input))
            assertEquals(pc.up to pc.down, p.up to p.down)
            assertEquals(-1, h.panelRowAt(p.bottom + 1))
            if (p.top >= 0) {
                assertTrue(h.panelTopShown)
                assertEquals(pc.top, h.panelRowAt(p.top))
                assertEquals(BtwPanel.Tap.CLOSE, BtwPanel.tap(pc, h.panelRowAt(p.top), p.close, h.panelWidth(cols)))
            }
            assertEquals(BtwPanel.Tap.UP, BtwPanel.tap(pc, h.panelRowAt(p.more), 4, h.panelWidth(cols)))
        }
    }

    @Test
    fun textInsideKeepsItsWordsAndOrder() {
        val (rows, _) = phone(history("pc-table"), 60, 57)
        val p = BtwPanel.find(rows)!!
        val text = (p.top + 1 until p.more).joinToString(" ") { rows[it].trim('│', ' ') }.replace(Regex("\\s+"), " ")
        assertTrue(text, "방문객, 문화와 쇼핑을 모두 원하는 사람에게 적합하다." in text)
        // The PC panel beside the conversation comes below it.
        val (side, _) = phone(history("side-typed"), 60, 57)
        val s = BtwPanel.find(side)!!
        assertFalse(side.subList(0, s.top).any { '│' in it })
        assertTrue(side.subList(0, s.top).any { "Baked for" in it })
        assertTrue(side.subList(s.input, s.inputEnd).joinToString("").contains("숙소도"))
    }

    @Test
    fun aPanelAlreadyNarrowEnoughIsShownAsItIs() {
        val (rows, _) = phone(history("pc-focused"), 50, 90)
        assertEquals(78, width(rows[BtwPanel.find(rows)!!.top]))
    }

    // ---------------------------------------------------------------- the mic that sends

    @Test
    fun speechGoesToTheInputWithTheFocus() {
        for (name in shots.keys) {
            val s = shots.getValue(name)
            val box = PromptBox.find(s.rows)!!
            assertTrue("$name ${box.first}..${box.last} cursor ${s.row}", s.row in box.first..box.last)
            assertFalse(name, '⏎' in box.text || '│' in box.text)
            val plan = VoiceSend.place(VoiceSend.Screen("s", true, true, "claude", false, box))
            assertEquals(VoiceSend.Act.SEND, plan.act)
        }
        for (name in frames.keys) {
            val (rows, cursor) = phone(history(name), 20, 57) // the panel's top is off the screen
            val box = PromptBox.find(rows)!!
            assertTrue(name, cursor!!.first in box.first..box.last)
        }
        fun lead(name: String) = shots.getValue(name).let { s -> PromptBox.lead(s.rows, PromptBox.find(s.rows)!!, s.row, s.col) { WcWidth.width(it) } }
        assertEquals(PromptBox.Lead(false, ""), lead("pc-focused")) // only the grey hint
        assertEquals(PromptBox.Lead(false, " "), lead("pc-typed"))
        assertEquals(PromptBox.Lead(false, " "), lead("ph-typed"))
        assertEquals(PromptBox.Lead(false, " "), lead("side-typed"))
        assertTrue(PromptBox.find(shots.getValue("ph-typed").rows)!!.text.startsWith("이 내용을"))
    }

    @Test
    fun enterWaitsForTheTextInThePanel() {
        val before = PromptBox.find(shots.getValue("pc-focused").rows)!!
        val said = "이 내용을 바탕으로 부산과 제주 중에서 겨울에 가기 좋은 곳을 골라서 이유를 세 가지로 자세히 알려 주세요 그리고 숙소도"
        val gate = VoiceSend.EnterGate("s", before.text, said, 0)
        fun screen(box: PromptBox.Box?) = VoiceSend.Screen("s", true, true, "claude", false, box)
        assertEquals(VoiceSend.EnterGate.Step.WAIT, gate.check(screen(before), 200))
        assertEquals(VoiceSend.EnterGate.Step.PRESS, gate.check(screen(PromptBox.find(shots.getValue("pc-typed").rows)), 300))
    }
}
