package com.neststudio.pocketshell.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchivesTest {
    private val support = ArchiveSupport.parse("""{"create":["zip","7z","tar.gz"],"extract":[".zip",".tar",".tar.gz",".tgz",".7z"]}""")

    @Test
    fun opensWhatThePcReads() {
        assertEquals(listOf("zip", "7z", "tar.gz"), support.create)
        for (name in listOf("a.zip", "A.ZIP", "b.tar.gz", "c.tgz", "한글.7z", "docs\\sub\\a.zip")) assertTrue(name, support.canExtract(name))
        for (name in listOf("a.rar", "a.gz", "zip", ".zip", "a.zip.txt", "app.apk", "a.docx")) assertFalse(name, support.canExtract(name))
    }

    @Test
    fun contents() {
        val c = ArchiveContents.parse(
            """{"path":"C:\\a.zip","format":"zip","files":2,"folders":1,"size":30,"packedSize":12,
               "entries":[{"name":"d","dir":true,"size":0},{"name":"d/a.txt","dir":false,"size":30}],"more":true,"partial":false,"problem":null}""",
        )
        assertEquals(listOf(FileEntry("d", true, 0, ""), FileEntry("d/a.txt", false, 30, "")), c.entries)
        assertEquals(listOf<Any?>(2, 1, 30L, 12L, true, false, null), listOf(c.files, c.folders, c.size, c.packedSize, c.more, c.partial, c.problem))
    }

    private fun job(state: String, phase: String = "working", done: Long = 0, total: Long = 0) = ArchiveJob.parseList(
        """{"jobs":[{"id":"1","kind":"compress","name":"a.zip","dir":"C:\\w","state":"$state","phase":"$phase","done":$done,"total":$total,
           "items":3,"result":null,"error":null,"code":null,"notes":["빠짐: b"],"noteCount":1}]}""",
    ).single()

    @Test
    fun jobs() {
        val j = job("running", done = 1, total = 3)
        assertTrue(j.compress)
        assertEquals(listOf("빠짐: b"), j.notes)
        assertEquals(333, j.permille)
        assertNull(j.result)
        assertFalse(j.isOver)
        // Nothing to measure: no made-up percentage.
        assertNull(job("queued", "preparing").permille)
        assertNull(job("running", "finishing", 3, 3).permille)
        assertNull(job("running", total = 0).permille)
        assertEquals(1000, job("running", done = 9, total = 3).permille)
        for (s in listOf("done", "failed", "cancelled")) assertTrue(job(s).isOver)
        assertEquals(emptyList<ArchiveJob>(), ArchiveJob.parseList("{}"))
    }

    @Test
    fun suggestedNames() {
        val dir = FileEntry("v1.2", true, 0, "")
        val file = FileEntry("보고서.final.docx", false, 1, "")
        assertEquals("v1.2", ArchiveNames.suggest("C:\\w", listOf("v1.2"), dir))
        assertEquals("보고서.final", ArchiveNames.suggest("C:\\w", listOf(file.name), file))
        assertEquals("shot", ArchiveNames.suggest("C:\\w", listOf("img\\shot.png"), null)) // a search result
        assertEquals(".env", ArchiveNames.suggest("C:\\w", listOf(".env"), FileEntry(".env", false, 1, "")))
        assertEquals("w", ArchiveNames.suggest("C:\\w", listOf("a", "b"), null))
        assertEquals("C", ArchiveNames.suggest("C:\\", listOf("a", "b"), null))
    }

    @Test
    fun archiveNamesInTextAreLinks() {
        fun links(s: String) = TerminalLinks.all(s).map { it.url }
        assertEquals(listOf(".\\pack.zip"), links("created .\\pack.zip"))
        assertEquals(listOf("dist/app-1.2.tar.gz"), links("wrote dist/app-1.2.tar.gz (3 MB)"))
        assertEquals(listOf("결과.7z"), links("결과.7z를 만들었습니다"))
        assertEquals(emptyList<String>(), links("the .zip format, 7z and gzip, v1.7"))
    }

    @Test
    fun aFailedJobsEventSaysSo() {
        fun failed(extra: String) = AgentEvents.parse("""{"epoch":"e","seq":1,"events":[{"seq":1,"sessionId":"arc-1","title":"a.zip","state":"done"$extra}]}""").events.single().failed
        assertTrue(failed(""","failed":true"""))
        assertFalse(failed(""))
    }
}
