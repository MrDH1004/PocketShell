package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.BatchFiles
import com.neststudio.pocketshell.core.BatchFiles.LinkAction
import com.neststudio.pocketshell.core.LinkTarget
import com.neststudio.pocketshell.core.LinkTargets
import com.neststudio.pocketshell.core.RunGate
import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.ScreenLinks.Row
import com.neststudio.pocketshell.core.TerminalLinks
import com.neststudio.pocketshell.core.SessionInfo
import com.termux.terminal.WcWidth
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchFilesTest {
    private fun links(text: String) = TerminalLinks.all(text).map { it.url }

    @Test
    fun onlyBatAndCmdRun() {
        for (n in listOf("run.bat", "RUN.BAT", "a.cmd", "실행 파일.bat", "a & b.bat", "sub\\x.cmd", "a.b.bat")) assertTrue(n, BatchFiles.isBatch(n))
        for (n in listOf("a.ps1", "a.exe", "a.bat.txt", "bat", "a.sh", "a.vbs", "a.batx", "")) assertFalse(n, BatchFiles.isBatch(n))
    }

    @Test
    fun aPathInATextOffersRunCopyAndContentsInThatOrder() {
        assertEquals(listOf(LinkAction.RUN, LinkAction.COPY, LinkAction.VIEW), BatchFiles.linkActions(guest = false))
        assertEquals(listOf(LinkAction.COPY), BatchFiles.linkActions(guest = true))
    }

    @Test
    fun batchPathsInTextAreLinks() {
        assertEquals(listOf("C:\\work\\build.bat"), links("run C:\\work\\build.bat."))
        assertEquals(listOf("scripts\\run.bat"), links("실행: scripts\\run.bat"))
        assertEquals(listOf("start.cmd"), links("start.cmd 를 실행"))
        assertEquals(listOf("실행.bat"), links("실행.bat을 누르세요"))
        assertEquals(listOf("C:\\내 작업\\실행 파일.bat"), links("\"C:\\내 작업\\실행 파일.bat\""))
        assertEquals(LinkTarget.PcFile("E:\\proj\\scripts\\run.bat", null), LinkTargets.classify("scripts\\run.bat", "E:\\proj"))
    }

    @Test
    fun aPathWrappedByTheScreenIsOneLink() {
        val path = "C:\\work\\deep\\folder\\name\\build_all.bat"
        val rows = listOf(Row(path.substring(0, 24), true), Row(path.substring(24).padEnd(24), false))
        val found = ScreenLinks.find(rows, 24, { WcWidth.width(it) }, detect = TerminalLinks::all)
        assertEquals(setOf(path), found.map { it.url }.toSet())
    }

    @Test
    fun aBatchSessionIsNamedAfterItsFile() {
        fun title(kind: String, title: String) = SessionInfo.fromJson(JSONObject()
            .put("id", "1").put("kind", kind).put("title", title).put("cwd", "E:\\proj").put("state", "running")).displayTitle
        assertEquals("run.bat", title("host", "run.bat"))
        assertEquals("proj", title("host", "pwsh"))
        assertEquals("proj", title("external", "C:\\x\\run.bat")) // a PC window: its folder, as before
    }

    @Test
    fun aDoubleTapRunsOnce() {
        var now = 5000L
        val gate = RunGate { now }
        assertTrue(gate.take())
        assertFalse(gate.take()) // the PC has not answered yet
        now += 60_000
        assertFalse(gate.take())
        gate.free()
        now += RunGate.QUIET_MS - 1
        assertFalse(gate.take()) // the terminal is just opening over the list
        now += 1
        assertTrue(gate.take())
    }
}
