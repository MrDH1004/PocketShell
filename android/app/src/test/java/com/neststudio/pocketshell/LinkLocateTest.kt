package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FileSearchResult
import com.neststudio.pocketshell.core.LinkLookup
import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.ScreenLinks.Row
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.WcWidth
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

/** What a tap on a file name without its folder opens. */
class LinkLocateTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }
    private val cwd = "E:\\work\\jachung"
    private val png = "$cwd\\docs\\architecture\\shorts-architecture.png"
    private val wav = "$cwd\\reels\\brand\\bgm\\중간03_피치카토궁금.wav"

    private class Pc(vararg val files: String, val cap: Int = 500, val timedOut: Boolean = false) {
        val asked = mutableListOf<String>()
        val searched = mutableListOf<String>()

        fun list(folder: String): Result<List<FileEntry>> {
            asked += folder
            val f = folder.trimEnd('\\') + "\\"
            val inside = files.filter { it.startsWith(f, true) }.map { it.substring(f.length) }
            return if (inside.isEmpty()) Result.failure(FileNotFoundException(folder))
            else Result.success(inside.map { FileEntry(it.substringBefore('\\'), '\\' in it, 1, "") }.distinct())
        }

        fun search(folder: String, name: String): Result<FileSearchResult> {
            searched += name
            val re = Regex(Regex.escape(name).replace("?", "\\E.\\Q"), RegexOption.IGNORE_CASE)
            val hits = files.filter { it.startsWith("$folder\\", true) }.map { it.substring(folder.length + 1) }
                .filter { val n = it.substringAfterLast('\\'); if ('?' in name) re.matches(n) else n.contains(name, true) }
            return Result.success(FileSearchResult(hits.take(cap).map { FileEntry(it, false, 1, "") }, hits.size > cap, timedOut))
        }
    }

    private fun tap(screen: String, text: String, pc: Pc, cols: Int = 66, base: String? = cwd): LinkLookup.Located = runBlocking {
        val rows = screen.trimIndent().lines().map { Row(it, false) }
        val row = rows.indexOfLast { text in it.text }
        val col = rows[row].text.substring(0, rows[row].text.lastIndexOf(text)).codePoints().map { w(it) }.sum()
        val l = ScreenLinks.find(rows, cols, w, detect = TerminalLinks::all).first { l -> l.pieces.any { it.row == row && col >= it.start && col < it.end } }
        val link = l.link(l.pieces.indexOfFirst { it.row == row }).copy(near = ScreenLinks.above(rows.subList(0, row + 1), cols, row, col, w, TerminalLinks::all))
        LinkLookup.locate(link, listOfNotNull(base), { it is FileNotFoundException }, pc::search, pc::list)
    }

    private fun LinkLookup.Located.paths() = files.filter { it.entry != null }.map { it.file!!.path }

    private val answer = """
          폴더: E:\work\jachung\docs\architecture
          - shorts-architecture.png: 그림 파일
          - shorts-architecture.html: 확대해도 선명한 웹 문서
    """

    @Test
    fun aNameBelowItsFolderOpensThere() {
        val pc = Pc(png, png.replace("png", "html"), "$cwd\\CLAUDE.md")
        assertEquals(listOf(png), tap(answer, "shorts-architecture.png", pc).paths())
        assertEquals(listOf(png.replace("png", "html")), tap(answer, "shorts-architecture.html", pc).paths())
        assertTrue(pc.searched.isEmpty())
    }

    @Test
    fun aNameWithoutAFolderIsSearchedForBelowTheSessionFolder() {
        val r = tap("  다음 할 일: 공식 BGM 폴더의 중간03_피치카토궁금.wav를 들어 보기.", "중간03", Pc(wav, png))
        assertEquals(listOf(wav), r.paths())
        assertEquals("중간03_피치카토궁금.wav", r.files[0].entry!!.name)
    }

    @Test
    fun severalOfOneNameAreAllOffered() {
        val a = "$cwd\\a\\notes.md"
        val b = "$cwd\\b\\notes.md"
        assertEquals(listOf(a, b), tap("see notes.md", "notes.md", Pc(a, b, "$cwd\\old-notes.md")).paths())
        // In the session's folder and in the one named above: either may be meant.
        val own = "$cwd\\notes.md"
        assertEquals(listOf(own, b), tap("in E:\\work\\jachung\\b\nsee notes.md", "notes.md", Pc(own, a, b)).paths())
        assertEquals(listOf(own), tap("see notes.md", "notes.md", Pc(own, a, b)).paths())
        assertEquals(listOf(own), tap("in E:\\work\\jachung\\b\nin E:\\work\\jachung\nsee notes.md", "notes.md", Pc(own, a, b)).paths())
    }

    @Test
    fun choicesShowWhatTellsThemApart() {
        assertEquals(listOf("…\\w\\a\\x.md", "…\\w\\b\\c\\x.md", "…\\w\\x.md"), LinkLookup.labels(listOf("E:\\w\\a\\x.md", "E:\\w\\b\\c\\x.md", "E:\\w\\x.md")))
        assertEquals(listOf("C:\\x.md", "E:\\x.md"), LinkLookup.labels(listOf("C:\\x.md", "E:\\x.md")))
        assertEquals(listOf("E:\\w\\x.md"), LinkLookup.labels(listOf("E:\\w\\x.md")))
    }

    @Test
    fun theNearestFolderAboveWins() {
        val screen = "  E:\\out\\one\\log.txt\n  E:\\out\\two\n  a.png\n  E:\\out\\three"
        assertEquals(listOf("E:\\out\\two\\a.png"), tap(screen, "a.png", Pc("E:\\out\\one\\a.png", "E:\\out\\two\\a.png", "E:\\out\\three\\a.png", "$cwd\\x.md")).paths())
        assertEquals(listOf("E:\\out\\one\\a.png"), tap(screen, "a.png", Pc("E:\\out\\one\\a.png", "E:\\out\\three\\a.png", "$cwd\\x.md")).paths())
        assertEquals(listOf("E:\\out\\two\\a.png"), tap(screen, "a.png", Pc("E:\\out\\two\\a.png"), base = null).paths())
    }

    @Test
    fun namesWithSpacesAndPathsWithAFolderAndLines() {
        val spaced = "$cwd\\x\\final report.pdf"
        assertEquals(listOf(spaced), tap("the final report.pdf", "report.pdf", Pc(spaced, "$cwd\\y\\report.pdf")).paths())
        val r = tap("at src/app.kt:40", "src/app", Pc("$cwd\\android\\src\\app.kt", "$cwd\\other\\app.kt"))
        assertEquals(listOf("$cwd\\android\\src\\app.kt"), r.paths())
        assertEquals(40, r.files[0].file!!.line)
    }

    @Test
    fun aFullPathIsNeverLookedForElsewhere() {
        val pc = Pc(png)
        assertEquals(emptyList<String>(), tap("E:\\gone\\shorts-architecture.png", "E:", pc).paths())
        assertTrue(pc.searched.isEmpty())
        assertEquals(listOf(png), tap("  $png", "E:", pc, cols = 120).paths())
    }

    @Test
    fun aSearchCutShortSaysSo() {
        assertTrue(tap("see notes.md", "notes.md", Pc("$cwd\\a\\notes.md", timedOut = true)).partial)
        // Full of longer names: asked again for exactly this one.
        val pc = Pc("$cwd\\a\\1-notes.md", "$cwd\\a\\2-notes.md", "$cwd\\b\\notes.md", cap = 2)
        val r = tap("see notes.md", "notes.md", pc)
        assertEquals(listOf("$cwd\\b\\notes.md"), r.paths())
        assertFalse(r.partial)
        val none = tap("see none.md", "none.md", Pc("$cwd\\b\\notes.md"))
        assertNull(none.files.single().entry)
        assertEquals("$cwd\\none.md", none.files.single().file!!.path)
    }

    @Test
    fun sharesNamedAboveAreNotAskedUnlessTheSessionIsThere() {
        val pc = Pc("$cwd\\b\\c.md")
        tap("  \\\\evil\\share\\docs\n  a.png", "a.png", pc)
        assertTrue(pc.asked.none { it.startsWith("\\\\") })
        assertEquals(listOf("\\\\nas\\w\\docs"), LinkLookup.nearFolders(listOf("\\\\nas\\w\\docs\\a.md", "\\\\evil\\w\\x"), "\\\\nas\\w"))
    }
}
