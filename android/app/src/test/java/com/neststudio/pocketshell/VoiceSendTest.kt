package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.Dictation
import com.neststudio.pocketshell.core.Dictation.End
import com.neststudio.pocketshell.core.Dictation.Heard
import com.neststudio.pocketshell.core.PromptBox
import com.neststudio.pocketshell.core.VoiceSend
import com.neststudio.pocketshell.core.VoiceSend.Act
import com.neststudio.pocketshell.core.VoiceSend.EnterGate
import com.neststudio.pocketshell.core.VoiceSend.EnterGate.Step
import com.neststudio.pocketshell.core.VoiceSend.Plan
import com.neststudio.pocketshell.core.VoiceSend.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSendTest {
    private fun box(text: String = "", shell: Boolean = false) = PromptBox.Box(10, 11, 11, text, shell)
    private val claude = VoiceSend.Screen("s1", connected = true, running = true, agent = "claude", asking = false, box = box())
    private val said = Heard("테스트를 돌려 줘", End.USER, complete = true)
    private fun plan(h: Heard = said, s: VoiceSend.Screen = claude) = VoiceSend.plan(h, "s1", s)

    @Test
    fun onlyAFinalResultStoppedByTheUserIsSent() {
        assertEquals(Plan(Act.SEND), plan())
        assertEquals(Plan(Act.NOTHING), plan(said.copy(text = "  ")))
        assertEquals(Plan(Act.HOLD, Why.NOT_FINAL), plan(said.copy(complete = false)))
        assertEquals(Plan(Act.HOLD, Why.STOPPED), plan(said.copy(end = End.LIMIT)))
        assertEquals(Plan(Act.HOLD, Why.STOPPED), plan(said.copy(end = End.FAILED)))
        assertEquals(Plan(Act.HOLD, Why.LEFT), plan(said.copy(end = End.LEFT)))
    }

    @Test
    fun neverIntoTheWrongPlace() {
        assertEquals(Plan(Act.HOLD, Why.OTHER_SESSION), plan(s = claude.copy(session = "s2")))
        assertEquals(Plan(Act.HOLD, Why.OFFLINE), plan(s = claude.copy(connected = false)))
        assertEquals(Plan(Act.HOLD, Why.ENDED), plan(s = claude.copy(running = false)))
        // No prompt while Claude Code or Codex runs: a dialog, known to the PC yet or not.
        assertEquals(Plan(Act.HOLD, Why.MENU), plan(s = claude.copy(box = null)))
        assertEquals(Plan(Act.HOLD, Why.MENU), plan(s = claude.copy(agent = "gpt", box = null, asking = true)))
        assertEquals(Plan(Act.HOLD, Why.MENU), plan(s = claude.copy(agent = "qwen", box = null, asking = true)))
    }

    @Test
    fun aShellGetsTheTextWithoutEnter() {
        assertEquals(Plan(Act.INSERT, Why.SHELL), plan(s = claude.copy(agent = null, box = null)))
        assertEquals(Plan(Act.INSERT, Why.SHELL), plan(s = claude.copy(agent = null)))
        assertEquals(Plan(Act.INSERT, Why.SHELL), plan(s = claude.copy(box = box(shell = true)))) // Claude Code's "!" mode
        assertEquals(Plan(Act.INSERT, Why.UNKNOWN_PROMPT), plan(s = claude.copy(agent = "qwen", box = null)))
    }

    @Test
    fun theKeptTextIsCheckedAgain() {
        assertEquals(Plan(Act.SEND), VoiceSend.place(claude))
        assertEquals(Plan(Act.INSERT), VoiceSend.place(claude, enter = false))
        assertEquals(Plan(Act.HOLD, Why.MENU), VoiceSend.place(claude.copy(box = null), enter = false))
        assertEquals(Plan(Act.HOLD, Why.OFFLINE), VoiceSend.place(claude.copy(connected = false)))
    }

    @Test
    fun enterOnceAndOnlyAfterTheTextShows() {
        val g = EnterGate("s1", "", "테스트를 돌려 줘", 1000)
        assertEquals(Step.WAIT, g.check(claude, 1050))
        val shown = claude.copy(box = box("테스트를\n돌려 줘"))
        assertEquals(Step.WAIT, g.check(shown, 1100)) // too soon after the text
        assertEquals(Step.PRESS, g.check(shown, 1200))
        assertEquals(Step.DONE, g.check(shown, 1250))
        assertEquals(Step.DONE, g.check(shown, 9000))
    }

    @Test
    fun noEnterWhenTheTextNeverShows() {
        val g = EnterGate("s1", "", "안녕", 0)
        assertEquals(Step.WAIT, g.check(claude, 3900))
        assertEquals(Step.GIVE_UP, g.check(claude, 4000))
        assertEquals(Step.DONE, g.check(claude.copy(box = box("안녕")), 4100)) // late: the user was told already
    }

    @Test
    fun enterIsDroppedWhenTheScreenChangesUnderIt() {
        for (s in listOf(claude.copy(session = "s2"), claude.copy(connected = false), claude.copy(running = false), claude.copy(agent = null))) {
            assertEquals(Step.GIVE_UP, EnterGate("s1", "", "안녕", 0).check(s.copy(box = box("안녕")), 200))
        }
        // A question came up in place of the prompt.
        val g = EnterGate("s1", "", "안녕", 0)
        assertEquals(Step.WAIT, g.check(claude.copy(box = null), 200))
        assertEquals(Step.GIVE_UP, g.check(claude.copy(box = null), 4000))
    }

    @Test
    fun appendedRepeatedAndFoldedText() {
        assertEquals(Step.PRESS, EnterGate("s1", "이미 쓴 글", "안녕", 0).check(claude.copy(box = box("이미 쓴 글 안녕")), 200))
        // The same words were there before: only a change counts.
        val again = EnterGate("s1", "안녕", "안녕", 0)
        assertEquals(Step.WAIT, again.check(claude.copy(box = box("안녕")), 200))
        assertEquals(Step.PRESS, again.check(claude.copy(box = box("안녕 안녕")), 250))
        // Claude Code folds a long paste.
        val long = EnterGate("s1", "[Pasted text #1]", "긴 글 ".repeat(300), 0)
        assertEquals(Step.WAIT, long.check(claude.copy(box = box("[Pasted text #1] x")), 200))
        assertEquals(Step.PRESS, long.check(claude.copy(box = box("[Pasted text #1] [Pasted text #2]")), 250))
    }

    @Test
    fun wordsNeverConfirmedAreKeptButMarked() {
        val d = Dictation(keepUnconfirmed = true)
        d.start(0)
        d.final("첫 문장")
        d.partial("두 번째")
        assertEquals(Dictation.Next.RESTART, d.runEnded(2, 1000)) // network error: the live words had no result
        d.final("셋째")
        d.stop()
        assertEquals(Heard("첫 문장 두 번째 셋째", End.USER, complete = false), d.finish(End.USER))
        // The next dictation starts clean.
        d.start(2000)
        d.partial("안")
        d.final("안녕")
        d.stop()
        val h = d.finish(End.USER)
        assertTrue(h.complete)
        assertEquals("안녕", h.text)
        // Stopped before the last result: not final.
        d.start(3000)
        d.partial("반만")
        d.stop()
        assertFalse(d.finish(End.USER).complete)
    }
}
