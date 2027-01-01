package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.LinkLookup
import com.neststudio.pocketshell.core.Reflow
import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.ScreenLinks.Row
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.WcWidth
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a tap on each row of a path broken over rows opens, with a PC that answers as Windows does. */
class WrappedPathTapTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }
    private fun columns(s: String): Int = s.codePoints().map { w(it).coerceAtLeast(0) }.sum()
    private fun String.pad(cols: Int) = this + " ".repeat((cols - columns(this)).coerceAtLeast(0))

    /** [files] exist (and their folders; a name ending in `\` is a folder). */
    private class Pc(vararg files: String) {
        private val folders = HashMap<String, MutableMap<String, FileEntry>>()
        val asked = mutableListOf<String>()

        init {
            for (f in files) {
                val parts = f.trimEnd('\\').split('\\')
                for (i in 1 until parts.size) {
                    val dir = i < parts.size - 1 || f.endsWith("\\")
                    folders.getOrPut(key(parts.subList(0, i).joinToString("\\"))) { linkedMapOf() }[parts[i].lowercase()] = FileEntry(parts[i], dir, 1, "")
                    if (dir) folders.getOrPut(key(parts.subList(0, i + 1).joinToString("\\"))) { linkedMapOf() }
                }
            }
        }

        private fun key(path: String) = path.trimEnd('\\', ' ').lowercase()

        /** As `GET /api/files`: the spaces at the end of the folder's name do not count (Path.GetFullPath). */
        fun list(folder: String): Result<List<FileEntry>> {
            asked += folder
            return folders[key(folder)]?.let { Result.success(it.values.toList()) } ?: Result.failure(java.io.FileNotFoundException(folder))
        }
    }

    private fun tap(rows: List<Row>, cols: Int, row: Int, col: Int, pc: Pc, cwd: String = "E:\\proj"): LinkLookup.Found? {
        val links = ScreenLinks.find(rows, cols, w, detect = TerminalLinks::all)
        val (l, piece) = links.firstNotNullOfOrNull { l ->
            l.pieces.indexOfFirst { it.row == row && col >= it.start && col < it.end }.takeIf { it >= 0 }?.let { l to it }
        } ?: return null
        return runBlocking { LinkLookup.find(l.link(piece), listOf(cwd), { it is java.io.FileNotFoundException }) { pc.list(it) } }
    }

    private fun opened(rows: List<Row>, cols: Int, row: Int, col: Int, pc: Pc) = tap(rows, cols, row, col, pc)?.let { f -> if (f.entry == null) "missing" else f.file!!.path }

    /** As Claude Code prints [text]: words over lines, a word longer than a line cut at the edge. */
    private fun printed(text: String, cols: Int, indent: Int, first: String = " ".repeat(indent)): List<String> {
        val out = mutableListOf(StringBuilder(first))
        fun width() = columns(out.last().toString())
        fun next() { out += StringBuilder(" ".repeat(indent)) }
        for ((i, word) in text.split(' ').withIndex()) {
            if (i > 0 && width() < cols) out.last().append(' ')
            if (columns(word) > cols - indent) {
                for (c in word) { if (width() + columns(c.toString()) > cols) next(); out.last().append(c) }
            } else {
                if (width() + columns(word) > cols) next()
                out.last().append(word)
            }
        }
        return out.map { it.toString() }
    }

    private val shot = "E:\\AIWork\\RNDAIProjects\\babybrezza\\baby_brezza_result.png"

    /** The user's screen (57 columns, v0.2.235): the file exists, the viewer said it could not be loaded. */
    private val screen = listOf(
        "● 이미지 표 생성 완료: E:\\AIWork\\RNDAIProjects\\babybrezza",
        "  \\baby_brezza_result.png",
        "",
        "  - 내용: 120mL Type 3·4·5, 150mL Type 4의 5회 측정값,",
        "    평균, 총량, 목표 대비 차이",
    )

    @Test
    fun theScreenshot() {
        for (wrapped in listOf(false, true)) for ((row, col) in listOf(0 to 23, 0 to 56, 1 to 2, 1 to 24)) {
            val rows = screen.mapIndexed { i, s -> Row(s.pad(57), wrapped && i == 0) }
            assertEquals(shot, opened(rows, 57, row, col, Pc(shot)))
            // Gone: the whole path is said to be missing, not its folder opened.
            val gone = tap(rows, 57, row, col, Pc("E:\\AIWork\\RNDAIProjects\\babybrezza\\other.png"))!!
            assertNull(gone.entry)
            assertEquals(shot, gone.file!!.path)
        }
    }

    @Test
    fun brokenAtEveryCharacter() {
        val bad = mutableListOf<String>()
        val path = "E:\\AIWork\\my-app_v1.2\\out\\baby-brezza_result.v2.png"
        for (p in listOf(path, path.replace('\\', '/'), path.replace(".png", ".bat"), "src/main/java/com/pocketshell/ui/Terminal-View_two.kt", "E:\\작업\\결과물\\아기_분유-결과.표.png")) {
            val full = (if (p[1] == ':') p else "E:\\proj\\$p").replace('/', '\\')
            for (at in 3 until p.length) for (indent in listOf(0, 2, 4, 6)) for (after in listOf("", " 저장 완료", "을 확인", ")")) {
                val head = "● 저장: " + p.substring(0, at)
                val cols = columns(head)
                if (columns(p.substring(at)) + indent > cols) continue
                if (p[1] != ':' && columns(p) <= cols - indent) continue // would not have been cut
                val rows = listOf(Row(head, false), Row((" ".repeat(indent) + p.substring(at) + after).pad(cols), false), Row("  다음 줄".pad(cols), false))
                for ((row, col) in listOf(0 to 9, 0 to cols - 1, 1 to indent)) {
                    val got = opened(rows, cols, row, col, Pc(full))
                    if (got != full) bad += "$cols $row,$col -> $got\n${rows.joinToString("\n") { it.text }}"
                }
            }
        }
        assertTrue("${bad.size}\n" + bad.take(12).joinToString("\n"), bad.isEmpty())
    }

    private val family = listOf(
        "E:\\AIWork\\RNDAIProjects\\babybrezza\\baby_brezza_result.png",
        "E:\\AIWork\\deep\\folder-name\\another_folder\\third.folder\\last-folder\\result_of_the-test.final.png",
        "E:\\작업 모음\\아기 분유\\측정 결과 정리 최종.png",
        "C:\\Program Files (x86)\\My App\\build all.bat",
        "E:\\out\\run_everything_now.cmd",
        "docs\\measurement-results\\baby_brezza_type4_test.md",
        "docs/measurement-results/작업내역_전체.md",
    )

    @Test
    fun familyAtEveryWidth() {
        val bad = mutableListOf<String>()
        var untappable = 0
        var taps = 0
        for (p in family) {
            val full = (if (p[1] == ':') p else "E:\\proj\\$p").replace('/', '\\')
            val spaced = ' ' in p
            for ((open, close) in listOf("" to "", "(" to ")", "\"" to "\"", "`" to "`", "결과: " to "", "저장한 곳은 " to " 확인", "" to "에 저장")) {
                if (spaced && open == "(") continue
                for ((first, indent) in listOf("" to 0, "● " to 2, "  - " to 4, "  1. " to 5, "      - " to 8)) for (cols in 24..100) {
                    val text = open + p + close
                    val lines = printed(text, cols, indent, first)
                    val rows = (lines + "" + "  끝.").map { Row(it.pad(cols), false) }
                    // Where the path's own characters are.
                    val start = text.indexOf(p)
                    var seen = -start
                    for ((r, line) in lines.withIndex()) {
                        var col = 0
                        val cells = mutableListOf<Int>()
                        for ((i, c) in line.withIndex()) {
                            if (i >= (if (r == 0) first.length else indent)) {
                                if (seen in p.indices && c != ' ') cells += col
                                seen++
                            }
                            col += columns(c.toString())
                        }
                        // A space at which the line was broken is not in the next one.
                        for (col1 in listOfNotNull(cells.firstOrNull(), cells.lastOrNull())) {
                            taps++
                            val got = opened(rows, cols, r, col1, Pc(full))
                            if (got == null) { if (untappable++ % 40 == 0) println("UNT $cols $r,$col1\n${lines.joinToString("\n")}") } else if (got != full) bad += "$cols $r,$col1 -> $got\n${lines.joinToString("\n")}"
                        }
                    }
                }
            }
        }
        println("FAMILY taps=$taps untappable=$untappable bad=${bad.size}")
        assertTrue("${bad.size} of $taps\n" + bad.filterIndexed { i, _ -> i % (bad.size / 14 + 1) == 0 }.joinToString("\n"), bad.isEmpty())
    }

    private fun rows(cols: Int, vararg s: String) = s.map { Row(it.pad(cols), false) }

    @Test
    fun separatePathsStaySeparate() {
        val pc = Pc("E:\\work\\out\\x.txt", "E:\\proj\\src\\b.kt", "E:\\proj\\report.pdf", "E:\\other\\b.txt", "\\\\nas\\share\\c.txt", "E:\\work\\out.png")
        for ((next, want) in listOf("src\\b.kt 수정" to "E:\\proj\\src\\b.kt", "src\\b.kt" to "E:\\proj\\src\\b.kt", "report.pdf" to "E:\\proj\\report.pdf",
            "report.pdf 저장" to "E:\\proj\\report.pdf", "E:\\other\\b.txt" to "E:\\other\\b.txt", "위가 334.5, 아래" to null, "done" to null, "\\d+ 는 숫자" to null, "- item" to null, "/c/x.png" to "missing")) {
            val r = rows(17, "저장: E:\\work\\out", "  $next", "  끝")
            for (col in listOf(6, 16)) assertEquals(next, "E:\\work\\out", opened(r, 17, 0, col, pc))
            if (want != null) assertEquals(next, want, opened(r, 17, 1, 2, pc))
        }
        // Two files, the first complete; two bullets; two names under a folder.
        val r = rows(18, "  E:\\work\\out.png", "  src\\b.kt")
        assertEquals("E:\\work\\out.png", opened(r, 18, 0, 3, pc))
        assertEquals("E:\\proj\\src\\b.kt", opened(r, 18, 1, 3, pc))
        // A third row: the path of its own is there, whatever was read over the rows above.
        val three = rows(17, "저장: E:\\work\\out", "  src\\some\\lon", "  g\\b.kt")
        assertEquals("E:\\proj\\src\\some\\long\\b.kt", opened(rows(14, "  E:\\work\\out", "  src\\some\\lon", "  g\\b.kt"), 14, 2, 3, Pc("E:\\work\\out\\", "E:\\proj\\src\\some\\long\\b.kt")))
        assertEquals("E:\\work\\out", opened(three, 17, 0, 8, pc))
    }

    @Test
    fun neverAnotherBatchFile() {
        // The wrapped path is gone; the folder of the session has a file named like the last row.
        val pc = Pc("E:\\proj\\build.bat", "E:\\work\\x.txt")
        val r = rows(16, "  E:\\work\\my_old", "  build.bat")
        assertEquals("missing", opened(r, 16, 0, 4, pc))
        assertEquals("missing", opened(r, 16, 1, 4, pc))
        assertEquals("E:\\work\\my_oldbuild.bat", tap(r, 16, 1, 4, pc)!!.file!!.path)
    }

    @Test
    fun theLongestThatExistsWins() {
        val r = rows(16, "  E:\\work\\result", "  s_new.png 저장")
        assertEquals("E:\\work\\results_new.png", opened(r, 16, 0, 4, Pc("E:\\work\\result\\", "E:\\work\\results_new.png")))
        assertEquals("E:\\work\\result", opened(r, 16, 0, 4, Pc("E:\\work\\result\\")))
        val said = tap(r, 16, 0, 4, Pc("E:\\work\\x"))!!
        assertTrue(said.tried.containsAll(listOf("E:\\work\\results_new.png", "E:\\work\\result")))
    }

    @Test
    fun narrowedPcRowsAndTables() {
        val bad = mutableListOf<String>()
        for (p in family) {
            val full = (if (p[1] == ':') p else "E:\\proj\\$p").replace('/', '\\')
            val table = listOf("┌" + "─".repeat(92) + "┬──────┐", "│ " + p.pad(90) + " │ 완료 │", "└" + "─".repeat(92) + "┴──────┘")
            for (cols in 30..90) for (body in listOf(listOf("● 결과: \"$p\" 저장"), listOf("  - `$p`"), table)) {
                if (body === table && ' ' in p) continue
                val lines = Reflow.layoutGroup(body, cols).lines.map { it.replace(Regex("\u001b\\[[0-9;]*m"), "") }
                val rows = lines.map { Row(it.pad(cols), false) }
                val links = ScreenLinks.find(rows, cols, w, detect = TerminalLinks::all)
                if (links.isEmpty()) bad += "$cols no link\n${lines.joinToString("\n")}"
                for (l in links) for (piece in l.pieces) {
                    val got = opened(rows, cols, piece.row, piece.start, Pc(full))
                    if (got != full) bad += "$cols ${piece.row} -> $got\n${lines.joinToString("\n")}"
                }
            }
        }
        assertTrue("${bad.size}\n" + bad.filterIndexed { i, _ -> i % (bad.size / 12 + 1) == 0 }.joinToString("\n"), bad.isEmpty())
    }
}
