package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.LinkTarget
import com.neststudio.pocketshell.core.LinkTargets
import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.ScreenLinks.Piece
import com.neststudio.pocketshell.core.ScreenLinks.Row
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** File paths in terminal and chat text: what is a link, how far it reaches, and what else it may mean. */
class PathLinksTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }
    private fun urls(s: String) = TerminalLinks.all(s).map { it.url }
    private fun one(s: String) = TerminalLinks.all(s).single()
    private fun columns(s: String): Int = s.codePoints().map { w(it).coerceAtLeast(0) }.sum()
    private fun String.pad(cols: Int) = this + " ".repeat((cols - columns(this)).coerceAtLeast(0))
    private fun rows(cols: Int, vararg s: String, wrapped: Boolean = false) = s.map { Row(it.pad(cols), wrapped) }
    private fun find(rows: List<Row>, cols: Int) = ScreenLinks.find(rows, cols, w, detect = TerminalLinks::all)

    /** [text] as Claude Code prints it: words over lines of [cols], a word longer than a line cut at the edge, [indent] before each line. */
    private fun printed(text: String, cols: Int, indent: Int = 2): List<Row> {
        val out = mutableListOf(StringBuilder(" ".repeat(indent)))
        fun width() = columns(out.last().toString())
        for ((i, word) in text.split(' ').withIndex()) {
            if (i > 0 && width() < cols) out.last().append(' ')
            if (columns(word) > cols - indent) {
                for (c in word) { if (width() + columns(c.toString()) > cols) out += StringBuilder(" ".repeat(indent)); out.last().append(c) }
            } else {
                if (width() + columns(word) > cols) out += StringBuilder(" ".repeat(indent))
                out.last().append(word)
            }
        }
        return out.map { Row(it.toString().pad(cols), false) }
    }

    private val shot = "E:\\AIWork\\RNDAIProjects\\linuxsetup\\.omc\\artifacts\\gfx_1231\\whole_two.jpg"

    @Test
    fun theScreenshot() {
        val first = "  E:\\AIWork\\RNDAIProjects\\linuxsetup\\.omc\\artifacts\\gfx_1"
        for (indent in listOf("", "  ")) for (wrapped in listOf(false, true)) {
            val r = listOf(Row(first, wrapped), Row((indent + "231\\whole_two.jpg").pad(57), false), Row("${indent}위가 334.5, 아래가 349.5.".pad(57), false))
            val l = find(r, 57).single()
            assertEquals(shot, l.url)
            assertEquals(listOf(Piece(0, 2, 57), Piece(1, indent.length, indent.length + 17)), l.pieces)
            assertTrue(l.others.contains("E:\\AIWork\\RNDAIProjects\\linuxsetup\\.omc\\artifacts\\gfx_1"))
        }
    }

    @Test
    fun wrappedAtEveryWidth() {
        for (cols in 16..90) for (indent in listOf(0, 2, 4)) for (before in listOf("", "- ", "● ", "결과: ", "저장한 곳은 "))  {
            val r = printed("$before$shot", cols, indent) + printed("위가 334.5, 아래가 349.5.", cols, indent)
            assertEquals("$cols/$indent/$before\n" + r.joinToString("\n") { it.text }, listOf(shot), find(r, cols).map { it.url })
            val text = r.joinToString("\n") { it.text.trimEnd() }
            val inText = ScreenLinks.inText(text, cols, w, TerminalLinks::all)
            assertEquals(shot, inText.joinToString("") { text.substring(it.start, it.end) })
            assertTrue(inText.all { it.url == shot })
        }
    }

    @Test
    fun koreanAndLineNumberWrapped() {
        val p = "E:\\작업\\결과물 모음\\아주 긴 이름의 폴더\\보고서_최종본_검토완료.pdf"
        val q = "C:/work/pocketshell/android/app/src/main/java/Terminal.kt:1234"
        for (cols in 24..80) {
            assertEquals("$cols", q, find(printed("오류 ${q} 확인", cols), cols).first().url)
            // Broken at its spaces or cut in a word: whole, or the whole one is among what is asked of the PC.
            val l = find(printed("파일 \"$p\" 저장", cols), cols).first()
            assertTrue("$cols ${l.url} ${l.others}\n" + printed("파일 \"$p\" 저장", cols).joinToString("\n") { it.text }, l.url == p || p in l.others)
        }
    }

    @Test
    fun relativePathWrapped() {
        val p = "src/main/java/com/neststudio/pocketshell/ui/TerminalActivity.kt:40"
        for (cols in 20..60) assertEquals("$cols", p, find(printed("수정 $p 완료", cols), cols).first().url)
        val name = "화면기록_2026-12-31_아주아주아주아주_긴이름_final.pdf"
        for (cols in 20..50) assertEquals("$cols", name, find(printed("저장: $name 완료", cols), cols).firstOrNull()?.url ?: name)
        assertEquals(name, find(printed(name, 40), 40).single().url)
        // A word that ends right at the edge, and a file of its own on the next line.
        assertEquals(listOf("report.pdf"), find(rows(20, "  결과는 다음 and/or", "  report.pdf 저장"), 20).map { it.url })
        assertEquals(listOf("report.pdf"), find(rows(20, "  결과는 다음 파일은", "  report.pdf 저장"), 20).map { it.url })
    }

    @Test
    fun theNextLineIsNotSwallowed() {
        val row = "  E:\\work\\out\\result"
        for (next in listOf("위가 334.5, 아래가", "- item", "done", "2026-12-30 log", "Next steps", "E:\\other\\b.txt", "https://a.com/x.png", "", "│ x", "결과를 확인")) {
            assertEquals(next, "E:\\work\\out\\result", find(rows(20, row, "  $next"), 20).first().url)
        }
        // Complete at the edge.
        assertEquals("E:\\work\\out\\a1.jpg", find(rows(20, " E:\\work\\out\\a1.jpg", "  src\\b.kt 수정"), 20).first().url)
        // Far from the edge.
        assertEquals(listOf("E:\\work\\out", "src\\b.kt"), find(rows(40, "E:\\work\\out", "src\\b.kt"), 40).map { it.url })
        // A longer type goes on; so does a line number.
        assertEquals("E:\\work\\out\\a1.json", find(rows(20, "  E:\\work\\out\\a1.js", "  on 저장"), 20).first().url)
        // What it may be is asked of the PC.
        assertTrue("E:\\work\\out\\results_new" in find(rows(20, row, "  s_new 폴더"), 20).first().others)
    }

    @Test
    fun inTableCells() {
        val t = rows(
            40,
            "┌──────────────────┬───────────┐",
            "│ 파일             │ 상태      │",
            "├──────────────────┼───────────┤",
            "│ E:\\AIWork\\UTIL\\P │ 저장됨    │",
            "│ ocketShell\\a.png │ E:\\b.pdf  │",
            "│ 완료             │           │",
            "└──────────────────┴───────────┘",
        )
        assertEquals(setOf("E:\\AIWork\\UTIL\\PocketShell\\a.png", "E:\\b.pdf"), find(t, 40).map { it.url }.toSet())
        val wide = rows(
            40,
            "┌──────────────────┬───────────┐",
            "│ E:\\작업\\결과물\\  │ 저장됨    │",
            "│ 보고서.pdf       │           │",
            "└──────────────────┴───────────┘",
        )
        assertEquals(listOf("E:\\작업\\결과물\\보고서.pdf"), find(wide, 40).map { it.url })
    }

    @Test
    fun forms() {
        assertEquals("/c/Users/me/a.md", one("see /c/Users/me/a.md").url)
        assertEquals(LinkTarget.PcFile("C:\\Users\\me\\a.md", null), LinkTargets.classify("/c/Users/me/a.md", null))
        assertEquals("C:/Users/me/내 문서.md:3", one("file:///C:/Users/me/%EB%82%B4%20%EB%AC%B8%EC%84%9C.md:3 열기").url)
        assertEquals("\\\\nas\\share\\a b.pdf", one("`\\\\nas\\share\\a b.pdf`").url)
        assertEquals(LinkTarget.PcFile("\\\\nas\\share\\a.pdf", null), LinkTargets.classify("\\\\nas\\share\\x\\..\\a.pdf", null))
        assertEquals(LinkTarget.PcFile("\\\\nas\\share", null), LinkTargets.classify("\\\\nas\\share\\..", null))
        assertTrue(LinkTargets.isRoot("\\\\nas\\share") && LinkTargets.isRoot("E:\\") && !LinkTargets.isRoot("E:\\a"))
        assertEquals("D:/shots/x.png:12", one("D:/shots/x.png:12").url)
        assertEquals("C:\\\\work\\\\a.md", one("{\"p\": \"C:\\\\work\\\\a.md\"}").url)
        assertEquals("E:\\tools\\x.zip", one("E:\\tools\\x.zip(3MB)").url)
        assertEquals("E:\\work\\out", one("(E:\\work\\out)에").url)
    }

    @Test
    fun koreanAfterTheName() {
        assertEquals("E:\\a\\b.jpg", one("E:\\a\\b.jpg를 열어").url)
        assertEquals("report.pdf", one("report.pdf에서 확인").url)
        assertEquals("out/a.png", one("out/a.png입니다.").url)
        assertEquals("E:\\a\\보고서.zip", one("E:\\a\\보고서.zip을").url)
        assertEquals("E:\\work\\src", one("E:\\work\\src에서").url)
        assertEquals("E:\\작업\\회의", one("E:\\작업\\회의").url)
        assertTrue("E:\\작업\\결과" in one("E:\\작업\\결과를").others)
    }

    @Test
    fun spaces() {
        assertEquals("C:\\Program Files (x86)\\App\\read me.txt", one("\"C:\\Program Files (x86)\\App\\read me.txt\" 참고").url)
        assertEquals("C:\\Program Files (x86)\\App\\a.txt", one("열기 C:\\Program Files (x86)\\App\\a.txt 참고").url)
        val l = one("E:\\내 문서\\새 보고서 최종.docx를 저장")
        assertEquals("E:\\내 문서\\새 보고서 최종.docx", l.url)
        val folder = one("E:\\work\\New Folder 확인")
        assertTrue(folder.url == "E:\\work\\New" && "E:\\work\\New Folder" in folder.others)
        assertEquals(listOf("E:\\work", "src\\main.kt"), urls("E:\\work 폴더의 src\\main.kt"))
        assertEquals(listOf("C:\\a.txt", "D:\\b.txt"), urls("copy C:\\a.txt D:\\b.txt"))
        assertEquals("새 보고서.pdf", one("`새 보고서.pdf` 저장").url)
        assertEquals("새 보고서.pdf", one("새 보고서.pdf 저장").others.single())
        assertEquals("README.md", one("`cat README.md`").url)
        assertEquals("C:\\tools\\run.exe", one("`C:\\tools\\run.exe --all`").url)
        // The longest that exists wins, so the order is by length.
        assertEquals(listOf("E:\\p\\새 보고서.pdf", "E:\\p\\보고서.pdf"), LinkTargets.readings(one("새 보고서.pdf"), "E:\\p").map { it.path })
    }

    @Test
    fun notLinks() {
        for (s in listOf(
            "/home/user/a.md", "~/work/a.png", "user@host:/home/a.txt", "/var/log/syslog.log", "\$HOME/a.md", "%APPDATA%\\a.log", "github.com/a/b/README.md",
            "v0.2.226", "1.2.3", "2026-12-31", "a.b", "foo.bar()", "12:30", "C:", "C:\\", "e.g. x", "\\\\d+\\\\w", "GET /d/abc", "GET /u/a/b", "s/a/b/", "C:\\...\\x", "a::b",
            "file:///home/me/a.md", "C:\\work>", "PS C:\\my work>dir", "and/or", "1/2", "\\\\.\\pipe\\x", "\\\\?\\C",
        )) assertEquals(s, emptyList<String>(), urls(s))
        assertEquals(listOf("C:\\a b\\c", "D:\\d"), urls("C:\\a b\\c -> D:\\d"))
        assertEquals(listOf("https://a.com/c/x/a.md"), urls("https://a.com/c/x/a.md"))
    }

    @Test
    fun markdown() {
        assertEquals("docs/a b.md:10", TerminalLinks.href("docs/a%20b.md#L10")?.url)
        assertEquals("C:/a/b.md", TerminalLinks.href("file:///C:/a/b.md")?.url)
        assertEquals("E:\\a\\b", TerminalLinks.href("E:\\a\\b")?.url)
        for (s in listOf("#top", "mailto:a@b.md", "javascript:x.md", "/abs/a.md", "docs/", "//x/a.md", "/home/u/a.png")) assertEquals(s, null, TerminalLinks.href(s))
        assertEquals("E:\\\\a\\\\.omc\\\\\\_\\_init\\_\\_.py 와 `E:\\a\\.b`", TerminalLinks.protectMarkdown("E:\\a\\.omc\\__init__.py 와 `E:\\a\\.b`"))
        assertEquals("```\nE:\\.a\n```", TerminalLinks.protectMarkdown("```\nE:\\.a\n```"))
    }

    @Test
    fun longTextsStayQuick() {
        val line = "2026-12-31 12:00:01 [info] src/app/main.kt:40 wrote E:\\AIWork\\UTIL\\x y\\out.json (3 files) v1.2.3 and/or a.b\n"
        val nasty = "a".repeat(200_000) + "/" + "b.".repeat(100_000) + "\n" + "C:\\" + "x ".repeat(100_000) + "\n" + "\"".repeat(20_000)
        val t = System.nanoTime()
        TerminalLinks.all(line.repeat(20_000))
        TerminalLinks.all(nasty)
        val ms = (System.nanoTime() - t) / 1_000_000
        println("LONG $ms ms")
        assertTrue("$ms ms", ms < 20_000)
    }
}
