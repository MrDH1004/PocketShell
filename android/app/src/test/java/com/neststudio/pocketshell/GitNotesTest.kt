package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AgentPrompts
import com.neststudio.pocketshell.core.DiffNote
import com.neststudio.pocketshell.core.DiffNoteStore
import com.neststudio.pocketshell.core.DiffPos
import com.neststudio.pocketshell.core.DiffPositions
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.LastScreen
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.core.ShareTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitNotesTest {
    private fun session(id: String, cwd: String, agent: String? = "claude", kind: String = SessionInfo.KIND_HOST, state: String = SessionInfo.STATE_RUNNING) =
        SessionInfo(id, kind, "", "pwsh", cwd, state, "", "2026-01-01T00:00:00Z", 80, 24, null, null, agent = agent)

    @Test
    fun diffPositionsFollowHunks() {
        val lines = listOf(
            "diff --git a/x.kt b/x.kt", "--- a/x.kt", "+++ b/x.kt",
            "@@ -10,3 +10,4 @@ fun a()", " keep", "-old", "+new1", "+new2", " tail", "\\ No newline at end of file",
            "@@ -40 +41 @@", "-gone",
        )
        val p = DiffPositions.of(lines)
        assertEquals(listOf<DiffPos?>(null, null, null, null), p.take(4))
        assertEquals(DiffPos(10, false), p[4])
        assertEquals(DiffPos(11, true), p[5])
        assertEquals(DiffPos(11, false), p[6])
        assertEquals(DiffPos(12, false), p[7])
        assertEquals(DiffPos(13, false), p[8])
        assertNull(p[9])
        assertNull(p[10])
        assertEquals(DiffPos(40, true), p[11])
    }

    @Test
    fun storeKeepsOneNotePerLineSorted() {
        val s = DiffNoteStore()
        s.put(DiffNote("b.kt", 5, false, "+x", "second file"))
        s.put(DiffNote("a.kt", 9, false, "+y", "later line"))
        s.put(DiffNote("a.kt", 2, false, "+z", " first "))
        s.put(DiffNote("a.kt", 2, true, "-z", "removed line, same number"))
        assertEquals(4, s.size)
        s.put(DiffNote("a.kt", 9, false, "+y", "replaced"))
        assertEquals(4, s.size)
        assertEquals(listOf("first", "removed line, same number", "replaced", "second file"), s.all().map { it.note })
        assertEquals("replaced", s.get("a.kt", DiffPos(9, false))?.note)
        s.put(DiffNote("a.kt", 9, false, "+y", "  ")) // blank removes
        assertNull(s.get("a.kt", DiffPos(9, false)))
        s.remove(s.all().first())
        assertEquals(2, s.size)
        s.clear()
        assertEquals(0, s.size)
        assertTrue(DiffNoteStore.of("pc", "E:\\Repo\\") === DiffNoteStore.of("pc", "e:\\repo"))
        assertFalse(DiffNoteStore.of("pc", "E:\\Repo") === DiffNoteStore.of("pc2", "E:\\Repo"))
    }

    @Test
    fun notesMessageFormat() {
        val long = "+" + "x".repeat(AgentPrompts.MAX_CODE + 1)
        val text = AgentPrompts.notes(
            listOf(
                DiffNote("src/a.kt", 12, false, "+    val n = 1   ", "이름\n바꿔줘"),
                DiffNote("src/a.kt", 30, true, "-old()", "왜 지웠지?"),
                DiffNote("b.md", 3, false, long, "너무 김"),
            ),
        )
        assertEquals(
            "아래 변경 줄에 메모를 남겼어. 확인하고 반영해줘.\n" +
                "src/a.kt:12 — 이름 바꿔줘\n    +    val n = 1\n" +
                "src/a.kt:30(삭제된 줄) — 왜 지웠지?\n    -old()\n" +
                "b.md:3 — 너무 김",
            text,
        )
        assertEquals("변경사항 커밋하고 푸시해", AgentPrompts.commit(push = true))
        assertEquals("변경사항 커밋해", AgentPrompts.commit(push = false))
    }

    @Test
    fun inputTextPastesSeveralLines() {
        assertEquals("변경사항 커밋해", AgentPrompts.inputText("변경사항 커밋해\n"))
        assertEquals("\u001b[200~a\rb\u001b[201~", AgentPrompts.inputText("a\r\nb"))
        val big = "head\n" + "y".repeat(5000)
        val wire = AgentPrompts.inputText(big)
        assertEquals(ShareTargets.MAX_TEXT, wire.length)
        assertTrue(wire.endsWith("\u001b[201~"))
        assertFalse(AgentPrompts.fits(big))
        assertTrue(AgentPrompts.fits("short"))
    }

    @Test
    fun targetsAreLiveAiSessionsInTheRepo() {
        val list = listOf(
            session("1", "E:\\repo"),
            session("2", "E:\\repo\\sub"),
            session("3", "E:\\repo", agent = null), // plain shell
            session("4", "E:\\repo2"),
            session("5", "E:\\repo", kind = SessionInfo.KIND_HISTORY),
            session("ext-9", "e:\\REPO\\", kind = SessionInfo.KIND_EXTERNAL),
        )
        assertEquals(setOf("1", "2", "ext-9"), AgentPrompts.targets(list, "E:\\repo").map { it.id }.toSet())
        assertTrue(AgentPrompts.targets(list, "").isEmpty())
    }

    @Test
    fun markdownDetection() {
        assertTrue(FilePreview.isMarkdown("README.md"))
        assertTrue(FilePreview.isMarkdown("notes.MARKDOWN"))
        assertFalse(FilePreview.isMarkdown("a.txt"))
        assertFalse(FilePreview.isMarkdown("md"))
    }

    @Test
    fun restoreDecision() {
        val saved = LastScreen("pc1", "s1")
        assertEquals(saved, LastScreen.restore(saved, listOf("pc1", "pc2")))
        assertNull(LastScreen.restore(saved, listOf("pc2"))) // PC removed
        assertNull(LastScreen.restore(null, listOf("pc1"))) // backed out to the PC list
        assertNull(LastScreen.restore(LastScreen("", null), listOf("")))
        val live = session("s1", "E:\\a")
        assertEquals(live, LastScreen.session("s1", listOf(live)))
        assertNull(LastScreen.session("s1", listOf(session("s1", "E:\\a", state = SessionInfo.STATE_EXITED))))
        assertNull(LastScreen.session("s1", listOf(session("s2", "E:\\a"))))
        assertNull(LastScreen.session(null, listOf(live)))
    }
}
