package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ConsoleHistory
import com.neststudio.pocketshell.core.Dictation
import com.neststudio.pocketshell.core.PromptBox
import com.neststudio.pocketshell.core.VoiceSend
import com.termux.terminal.RemoteTerminalSession
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Screens captured from Claude Code 2.1.358 (c…) and Codex 0.180 (x…) at 48×40 (test resource prompt-screens.txt). */
class PromptBoxTest {
    private class Shot(val rows: List<String>, val row: Int, val col: Int)

    private val shots: Map<String, Shot> = javaClass.classLoader!!.getResource("prompt-screens.txt")!!.readText()
        .split(Regex("(?m)^== ")).drop(1).associate { s ->
            val lines = s.split(Regex("\r?\n"))
            val (name, row, col) = lines[0].split(' ')
            name to Shot(lines.drop(1).take(40), row.toInt(), col.toInt())
        }

    private fun shot(name: String) = shots.getValue(name)
    private fun find(name: String) = PromptBox.find(shot(name).rows)
    private fun lead(name: String) = shot(name).let { PromptBox.lead(it.rows, PromptBox.find(it.rows)!!, it.row, it.col) { c -> WcWidth.width(c) } }
    private fun screen(s: String) = s.trimIndent().split('\n')

    @Test
    fun claudePromptIsTheRowsBetweenTheRules() {
        val idle = find("c-idle")!!
        assertEquals(33, idle.top)
        assertEquals(34..34, idle.first..idle.last)
        val typed = find("c-typed")!!
        assertEquals(32, typed.top)
        assertEquals(33..34, typed.first..typed.last)
        assertEquals("안녕 하세요 이것은 줄바꿈이 필요할 만큼\n충분히 긴 음성 인식 글입니다 테스트 테스트", typed.text)
        assertEquals("줄1\n줄2 두번째\n줄3", find("c-multi")!!.text)
        assertEquals("", find("c-working")!!.text)
        assertEquals("/", find("c-slash")!!.text)
        assertEquals("[Pasted text #1]", find("c-long")!!.text)
    }

    @Test
    fun codexPromptBesideItsRecapMenu() {
        assertEquals("Ask Codex to do anything", find("x-idle")!!.text)
        assertEquals("Ask Codex to do anything", find("x-working")!!.text)
        val withMenu = find("x-esc")!!
        assertTrue(shot("x-esc").rows[withMenu.top].startsWith("──"))
        assertEquals("Ask Codex to do anything", withMenu.text)
        assertTrue(find("x-typed")!!.text.endsWith("히 긴 음성 인식 글입니다 테스트 테스트"))
    }

    @Test
    fun dialogsAndShellsAreNotPrompts() {
        for (name in listOf("c1-start", "c-perm", "c-ask", "x-perm")) assertNull(name, find(name))
        assertNull(PromptBox.find(screen("PS C:\\work> dir\n\nPS C:\\work>")))
        assertNull(PromptBox.find(screen("~/work main\n❯ ")))
        assertNull(PromptBox.find(emptyList()))
        // Claude Code ended and a menu of another program follows under the old box.
        assertNull(PromptBox.find(screen("─────────\n❯ \n─────────\nPick one\n❯ 1. Yes\n  2. No")))
    }

    /** Built after Codex's approval overlay (not captured): it takes the composer's place, below a transcript with rules and an old question. */
    @Test
    fun codexApprovalIsNotAPrompt() {
        val question = """
            › delete the old logs

            ────────────────────────────────────

            • I need to remove them with the shell.


              Would you like to run the following command?

              Reason: the logs are outside the workspace

              $ Remove-Item ..\logs\*.log

            › 1. Yes, proceed (y)
              2. Yes, and don't ask again for commands that start with `Remove-Item` (p)
              3. No, and tell Codex what to do differently (esc)

              Press enter to confirm or esc to cancel
        """
        val rows = screen(question)
        assertNull(PromptBox.find(rows))
        val now = VoiceSend.Screen("s", connected = true, running = true, agent = "gpt", asking = false, box = PromptBox.find(rows))
        val heard = Dictation.Heard("그렇게 해", Dictation.End.USER, complete = true)
        assertEquals(VoiceSend.Plan(VoiceSend.Act.HOLD, VoiceSend.Why.MENU), VoiceSend.plan(heard, "s", now))
        // With the last option picked the marker is on another row.
        assertNull(PromptBox.find(screen(question.replace("› 1.", "  1.").replace("  3. No", "› 3. No"))))
    }

    @Test
    fun bashModeIsMarked() {
        assertTrue(find("c-bash")!!.shell)
        assertFalse(find("c-idle")!!.shell)
    }

    /** The user's screen: a session label on the upper rule, wrapped status lines and the agent list below. */
    @Test
    fun labelOnTheRuleAndTheLinesBelow() {
        val box = PromptBox.find(screen("""
            ● Reading .omc\artifacts\p32\p32_bld_before_after.jpg
              ⎿  .omc\artifacts\p32\p32_bld_before_after.jpg

            * Simmering… (40s · ↓ 2.7k tokens)

            ─────────────────────────────────────── /login (Branch) ─
            ❯
            ─────────────────────────────────────────────────────────
              branch:[main] ¦ ?3
              [OMC#5.31.1L] ¦ model:[Opus 5.6] ¦ effort:medium ¦
              wk:68%(4d2h) fable:7%(4d2h)session:2256m ¦
              skill:windows-bat-rules ¦ ctx:41% ¦ T:366 A:7 S:2
                 bypass permissions on · 2 shells · esc to interrupt
              · ← 2 agents · ↓ to manage

              ● main
              ○ oh-my-claudecode:executor  waiting on 1 shell ·
              윈도우용 숲 묶음 만들기 · since (목…
        """))!!
        assertEquals(5, box.top)
        assertEquals("", box.text)
    }

    /** A PC window wider than the phone: the rules arrive 120 cells wide and are re-flowed to the phone's 48. */
    @Test
    fun widePcConsoleReflowed() {
        val rule = "─".repeat(100) + " /login (Branch) ─"
        val rows = listOf("● 끝냄.", "", rule, "❯ 이미 쓴 글", "─".repeat(118), "  branch:[main] ¦ model:[Opus 5.6] ¦ effort:medium ¦ wk:68%(4d2h) fable:7%(4d2h) ¦ ctx:41%", "")
        val frame = "\u001b[?25l\u001b[H" + rows.mapIndexed { i, r -> "\u001b[${i + 1};1H$r\u001b[0m\u001b[K" }.joinToString("") + "\u001b[4;13H\u001b[?25h"
        val h = ConsoleHistory().apply { pcCols = 120 }
        assertEquals(0, h.accept(frame.toByteArray()))
        val t = object : RemoteTerminalSession.Transport {
            override fun sendInput(data: ByteArray) {}
            override fun onResize(columns: Int, rows: Int) {}
        }
        val s = RemoteTerminalSession(null, null, t)
        s.updateSize(48, 20, 10, 20)
        h.render(20, 0, 48).let { s.appendRemoteOutput(it, 0, it.size) }
        val shown = (0 until 20).map { r ->
            val line = s.emulator.screen.allocateFullLineIfNecessary(s.emulator.screen.externalToInternalRow(r))
            String(line.mText, 0, line.spaceUsed)
        }
        val box = PromptBox.find(shown)
        assertNotNull(shown.joinToString("\n"), box)
        assertEquals("이미 쓴 글", box!!.text)
        assertTrue(shown[box.top].contains("/login (Branch)"))
        assertEquals(PromptBox.Lead(false, " "), PromptBox.lead(shown, box, s.emulator.cursorRow, s.emulator.cursorCol) { WcWidth.width(it) })
    }

    @Test
    fun olderLooks() {
        // Codex before the rules: a bare row with its status under it; a past message is not one.
        val codex = screen("""
            › Create a file named hello.txt containing the word hi.

            • Added hello.txt (+1 -0)

            › Ask Codex to do anything

              GPT-5.6-Sol medium · weekly 4% left
        """)
        assertEquals(4, PromptBox.find(codex)!!.top)
        assertNull(PromptBox.find(codex.take(3)))
        assertNull(PromptBox.find(listOf("› my last message", "", "")))
        assertNull(PromptBox.find(screen("› 1. Yes, proceed (y)\n  2. No (esc)\n\n  Press enter to confirm or esc to cancel")))
        assertNull(PromptBox.find(screen("› Watch now\n  Later\n\n  ↑↓ choose · enter select · esc dismiss")))
        // The rounded box.
        assertEquals("fix it", PromptBox.find(screen("╭──────────────╮\n│ > fix it     │\n╰──────────────╯\n  ? for shortcuts"))!!.text)
    }

    @Test
    fun whereNewTextGoes() {
        val none = PromptBox.Lead(false, "")
        assertEquals(none, lead("c-working")) // empty
        assertEquals(none, lead("c-idle")) // grey suggestion: the cursor is at the start
        assertEquals(none, lead("x-idle"))
        assertEquals(PromptBox.Lead(false, " "), lead("c-typed"))
        assertEquals(PromptBox.Lead(false, " "), lead("c-multi"))
        assertEquals(PromptBox.Lead(false, " "), lead("x-typed"))
        val rows = listOf("─────", "❯ 안녕 abc", "─────")
        val box = PromptBox.find(rows)!!
        fun at(col: Int) = PromptBox.lead(rows, box, 1, col) { WcWidth.width(it) }
        assertEquals(PromptBox.Lead(false, " "), at(10))
        assertEquals(PromptBox.Lead(false, ""), at(11)) // a space was typed already
        assertEquals(PromptBox.Lead(true, " "), at(5)) // moved back into the text: to the end first
    }
}
