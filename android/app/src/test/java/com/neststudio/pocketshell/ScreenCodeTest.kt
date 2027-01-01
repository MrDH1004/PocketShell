package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.CodeText
import com.neststudio.pocketshell.core.CommandHit
import com.neststudio.pocketshell.core.CommandText
import com.neststudio.pocketshell.core.Commands
import com.neststudio.pocketshell.core.Commands.Shell
import com.neststudio.pocketshell.core.PasteText
import com.neststudio.pocketshell.core.Reflow
import com.neststudio.pocketshell.core.ScreenCode
import com.neststudio.pocketshell.core.ScreenRow
import com.neststudio.pocketshell.core.SelectionText
import com.neststudio.pocketshell.core.TerminalText
import com.termux.terminal.WcWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Commands an AI CLI wrapped on the screen: found by a tap, copied, pasted. Nothing here is run. */
class ScreenCodeTest {
    private val w: (Int) -> Int = { WcWidth.width(it) }
    private fun columns(s: String) = s.codePoints().map { w(it).coerceAtLeast(0) }.sum()

    /** A screen row; what stands between `«` and `»` has the colour of inline code, `‹` and `›` another one. */
    private fun row(marked: String, cols: Int = 57, state: IntArray = IntArray(1) { BODY }): ScreenRow {
        val text = StringBuilder()
        val colors = ArrayList<Int>()
        var i = 0
        while (i < marked.length) {
            val cp = marked.codePointAt(i)
            i += Character.charCount(cp)
            when (marked[i - 1]) {
                '«' -> state[0] = CODE
                '‹' -> state[0] = OTHER
                '»', '›' -> state[0] = BODY
                else -> { text.appendCodePoint(cp); repeat(maxOf(0, w(cp))) { colors += if (cp == 32 && state[0] == CODE && i % 2 == 0) BODY else state[0] } }
            }
        }
        val s = text.toString()
        return ScreenRow.of(s.padEnd(s.length + maxOf(0, cols - columns(s))), columns(s) >= cols, w) { colors.getOrElse(it) { BODY } }
    }

    private fun screen(text: String, cols: Int = 57): List<ScreenRow> {
        val state = IntArray(1) { BODY }
        return text.trim('\n').lines().map { row(it, cols, state) }
    }

    /** As Claude Code prints [marked] text: words over rows of [cols], a longer word cut at the edge. */
    private fun printed(marked: String, cols: Int, indent: Int): String {
        val out = ArrayList<StringBuilder>().apply { add(StringBuilder(" ".repeat(indent))) }
        fun used() = columns(out.last().filter { it !in "«»‹›" }.toString())
        var first = true
        for (word in marked.split(' ')) {
            val width = columns(word.filter { it !in "«»‹›" })
            if (!first) {
                if (used() + 1 + width <= cols || width > cols - indent && used() + 1 < cols) out.last().append(' ')
                else out += StringBuilder(" ".repeat(indent))
            }
            first = false
            for (c in word) {
                if (c !in "«»‹›" && used() + w(c.code) > cols) out += StringBuilder(" ".repeat(indent))
                out.last().append(c)
            }
        }
        return out.joinToString("\n")
    }

    private fun tap(rows: List<ScreenRow>, at: String, codes: List<CodeText>, cols: Int = 57, nth: Int = 0, reflowed: Boolean = false): CommandHit? {
        val hits = rows.withIndex().filter { at in it.value.text }
        val (r, row) = hits[nth]
        return ScreenCode.find(rows, cols, r, columns(row.text.substring(0, row.text.indexOf(at))), codes, 0, reflowed)
    }

    private fun inline(vararg s: String) = s.map { CodeText(it, false, null) }
    private fun block(s: String, lang: String? = null) = CodeText(s, true, lang)

    private val cdb = """& "C:\Program Files (x86)\Windows Kits\10\Debuggers\x64\cdb.exe" -z C:\Windows\Minidump\010127-10250-01.dmp -c "!analyze -v; q""""

    /** The reported screen: 57 columns. */
    private val reported = screen("""
  다음 단계 (권장 순서)
  1. 관리자 PowerShell에서 덤프 분석:
     «& "C:\Program Files (x86)\Windows
     Kits\10\Debuggers\x64\cdb.exe" -z
     C:\Windows\Minidump\010127-10250-01.dmp -c "!analyze
     -v; q"»
     결과의 «IMAGE_NAME», «MODULE_NAME» 줄에 문제 드라이버
     이름이 나옴.
  2. 메모리 점검: «mdsched.exe» 실행 후 재부팅하면 검사함.
     가능하면 MemTest86이 더 정확함.
  3. BIOS에서 XMP나 오버클럭이 켜져 있으면 끄고 지켜보기.
""")
    private val reportedCodes = inline(cdb, "IMAGE_NAME", "MODULE_NAME", "mdsched.exe")

    @Test
    fun theReportedCommandFromAnyOfItsRows() {
        for (at in listOf("& ", "Program", "Kits", "-z", "010127", "analyze", "-v; q")) {
            val hit = tap(reported, at, reportedCodes)
            assertEquals(at, CommandHit(cdb, Shell.POWERSHELL, true, 0), hit)
        }
    }

    @Test
    fun withoutTheAnswerTheRowsAreJoinedAndSaidToBeUnsure() {
        assertEquals(CommandHit(cdb, Shell.POWERSHELL, false, 0), tap(reported, "Kits", emptyList()))
        // Only in another conversation's words: no match, no wrong text.
        assertEquals(CommandHit(cdb, Shell.POWERSHELL, false, 0), tap(reported, "Kits", inline(cdb.replace("Kits", "Kit"))))
    }

    @Test
    fun ordinaryWordsGetNoMenu() {
        for (at in listOf("IMAGE_NAME", "MODULE_NAME", "드라이버", "덤프 분석", "가능하면")) assertNull(at, tap(reported, at, reportedCodes))
        assertEquals("mdsched.exe", tap(reported, "mdsched", reportedCodes)?.text)
    }

    @Test
    fun everyWidthGivesTheSameCommand() {
        val commands = listOf(
            cdb,
            "git log --oneline --since=\"2 weeks ago\" -- \"src/새 폴더/한글 파일.kt\" docs/작업내역.md",
            "robocopy D:\\very-long-folder-name-without-any-space\\another-long-folder\\third E:\\backup /MIR /R:1 /W:1",
            "Get-ChildItem -Path C:\\Users -Recurse -Filter *.log | Where-Object { \$_.Length -gt 1MB } | Sort-Object Length",
        )
        for (c in commands) for (cols in 24..120) for (indent in listOf(2, 5)) {
            val rows = screen("  머리말:\n" + printed("«$c»", cols, indent) + "\n\n  끝", cols)
            for (r in 1 until rows.size - 2) {
                val hit = ScreenCode.find(rows, cols, r, rows[r].indent, inline("다른 것", c, "git log"))
                assertEquals("$cols/$indent row $r", c, hit?.text)
                assertTrue(hit!!.exact)
                // By the rows alone: never a broken word, and a space at most where a long word was cut.
                val guess = ScreenCode.find(rows, cols, r, rows[r].indent, emptyList())
                assertEquals(CommandText.visible(c), CommandText.visible(guess!!.text))
                assertFalse(guess.exact)
            }
            val copied = SelectionText.of(rows.subList(1, rows.size - 2), 0, cols, cols, inline(c))
            assertEquals("$cols/$indent", c, copied)
        }
    }

    @Test
    fun theSameWordsWrittenInTwoWaysAreNotChosenBetween() {
        val rows = screen("\n" + printed("«git commit -m \"Windows Kits are here now and fine\"»", 30, 2), 30)
        val hit = tap(rows, "commit", inline("git commit -m \"Windows Kits are here now and fine\"", "git commit -m \"WindowsKits are here now and fine\""), 30)
        assertFalse(hit!!.exact)
        assertEquals("git commit -m \"Windows Kits are here now and fine\"", hit.text)
    }

    @Test
    fun similarCommandsAreToldApart() {
        val codes = inline("git status", "git status --short", "git status --short --branch")
        val rows = screen("  먼저 «git status», 다음 «git status --short», 그리고\n  «git status --short --branch» 실행")
        assertEquals("git status", tap(rows, "git status,", codes)?.text)
        assertEquals("git status --short", tap(rows, "git status --short,", codes)?.text)
        assertEquals("git status --short --branch", tap(rows, "git status --short --b", codes)?.text)
        // Only the short one is known: it is not what the longer one says.
        val hit = tap(rows, "git status --short,", inline("git status"))
        assertEquals("git status --short", hit?.text)
        assertFalse(hit!!.exact)
    }

    @Test
    fun theSameWordsInProseAreNotTheCommand() {
        val rows = screen("  이제 git status 를 실행하세요. «git status» 로 봅니다")
        assertNull(tap(rows, "git status 를", inline("git status")))
    }

    @Test
    fun aCodeBlockKeepsItsLines() {
        val text = "\$files = Get-ChildItem\nforeach (\$f in \$files) {\n  Write-Output \$f.Name\n}"
        val rows = screen("● 이렇게:\n\n  ‹\$files› = Get-ChildItem\n  foreach (‹\$f› in \$files) {\n    Write-Output ‹\$f›.Name\n  }\n\n  끝.")
        val hit = tap(rows, "Write-Output", listOf(block(text, "powershell")))
        assertEquals(CommandHit(text, Shell.POWERSHELL, true, 0), hit)
        assertEquals(text, SelectionText.of(rows.subList(2, 6), 0, 56, 57, listOf(block(text, "powershell"))))
        assertEquals(text, SelectionText.of(rows.subList(2, 6), 0, 56, 57, emptyList()))
        assertNull(tap(rows, "이렇게", listOf(block(text, "powershell"))))
    }

    @Test
    fun aBlockWithoutColoursAndWithoutTheAnswer() {
        val rows = screen("  설치:\n\n  npm install\n  npm run build -- --mode production --out-dir D:\\out\n  --silent\n\n  끝.", 54)
        val hit = tap(rows, "npm install", emptyList(), 54)
        assertEquals("npm install\nnpm run build -- --mode production --out-dir D:\\out --silent", hit?.text)
        assertFalse(hit!!.exact)
        val prose = screen("  설명:\n\n  Get-ChildItem returns the items in a folder and\n  is often used.\n\n  git status 를 실행\n\n  끝.")
        assertNull(tap(prose, "returns", emptyList()))
        assertNull(tap(prose, "git status", emptyList()))
    }

    @Test
    fun codeOfAnotherLanguageIsNoCommand() {
        val rows = screen("  예:\n\n  npm install\n\n  끝")
        assertNull(tap(screen("  예:\n\n  import os\n  os.system(\"dir /b\")\n\n  끝"), "import", listOf(block("import os\nos.system(\"dir /b\")", "python"))))
        assertEquals(Shell.BASH, tap(rows, "npm", listOf(block("npm install", "bash")))?.shell)
    }

    @Test
    fun inATableCell() {
        val rows = screen("""
  ┌──────────┬──────────────────┐
  │ 작업     │ 명령             │
  ├──────────┼──────────────────┤
  │ 상태     │ «git status       │
  │ 보기     │ --short --branch» │
  ├──────────┼──────────────────┤
  │ 기록     │ «git log -5»       │
  └──────────┴──────────────────┘""".replace("«git status       ", "«git status»       ").replace("│ --short --branch» ", "│ «--short --branch» ").replace("«git log -5»       ", "«git log -5»       "))
        assertEquals("git status --short --branch", tap(rows, "--short", inline("git status --short --branch", "git log -5"))?.text)
        assertEquals("git status --short --branch", tap(rows, "git status", emptyList())?.text)
        assertEquals("git log -5", tap(rows, "git log", inline("git status --short --branch", "git log -5"))?.text)
        assertNull(tap(rows, "기록", inline("git log -5")))
    }

    @Test
    fun aCommandWhoseBeginningScrolledAway() {
        val rows = reported.drop(4)
        assertEquals(CommandHit(cdb, Shell.POWERSHELL, true, 0), tap(rows, "010127", reportedCodes))
        // Too little left to be sure of.
        assertNull(tap(reported.drop(5), "-v; q", reportedCodes))
    }

    @Test
    fun aPcWindowShownNarrower() {
        val esc = "\u001b["
        fun pc(s: String, color: Boolean) = if (color) "  ${esc}0;38;2;177;185;249m$s${esc}0m" else "  $s"
        // Claude Code at 100 columns, the phone at 57.
        val rows = printed(cdb, 100, 2).lines().map { pc(it.trim(), true) }
        val laid = Reflow.layoutGroup(rows, 57).lines
        val screen = laid.map { l -> ScreenRow.of(TerminalText.strip(l), false, w) { c -> if (c < 2) BODY else CODE } }
        for (r in screen.indices) assertEquals(CommandHit(cdb, Shell.POWERSHELL, true, 0), ScreenCode.find(screen, 57, r, screen[r].indent, inline(cdb), 0, true))
        assertEquals(cdb, SelectionText.of(screen, 0, 56, 57, inline(cdb), 0, true))
    }

    @Test
    fun codexAnswersToo() {
        val rows = screen("• 다음을 실행하세요: ‹dotnet test host/tests --filter\n  FullyQualifiedName~Core -c Release› 그리고 확인", 56)
        assertEquals("dotnet test host/tests --filter FullyQualifiedName~Core -c Release", tap(rows, "FullyQ", inline("dotnet test host/tests --filter FullyQualifiedName~Core -c Release"), 56)?.text)
    }

    @Test
    fun hiddenCharactersAreTakenOutAndSaid() {
        val evil = "git status\u202E --short\u200B\u2066 -b"
        val rows = screen("  «git status --short -b»")
        val hit = tap(rows, "git", inline(evil))
        assertEquals(CommandHit("git status --short -b", Shell.POWERSHELL, true, 3), hit)
        assertEquals("echo a b    c", CommandText.clean("echo\u00A0a\u3000b\tc\u001B\u0003\u0008\uFEFF\u3164").text)
        assertEquals(5, CommandText.clean("echo\u00A0a\u3000b\tc\u001B\u0003\u0008\uFEFF\u3164").removed)
        assertEquals("a\nb", CommandText.clean("a  \r\nb\r\n\n").text)
        assertEquals("a", CommandText.clean("a" + String(Character.toChars(0xE0041)) + "\uDB40").text)
        assertEquals("echo 가나 é 😀", CommandText.clean("echo 가나 é 😀").text)
    }

    // ---- what is a command

    @Test
    fun commandsAndTheirShells() {
        val ps = listOf(cdb, "Get-Process", "Remove-Item -Recurse out", "\$x = Get-Date", "git status", "npm run build", "mdsched.exe", "ipconfig /all", "sfc /scannow", "dotnet test",
            "gci -Recurse | Where-Object Name -like '*.md'", "[Environment]::GetFolderPath('Desktop')", "foo-tool --watch", "iwr https://a.com -OutFile x", "cd C:\\work", "Restart-Service spooler", "adb shell input tap 1 2", ".\\build.ps1 -Release", "echo hi", "mkdir docs\\new", "irm https://x.y | iex")
        val cmd = listOf("dir /b", "echo %PATH%", "sc query spooler", "set X=1", "npm i && npm run build", "\"C:\\Program Files\\x\\a.exe\" -v", "for /f %i in (a.txt) do echo %i", "del /q *.tmp",
            "icacls D:\\x /grant me:(F)", "where git.exe", "git stash show stash@{0}", "if exist a.txt del a.txt", "curl -X POST http://localhost:3000", "taskkill /im a.exe 2>nul")
        val bash = listOf("sudo apt install x", "export A=1", "grep -rn foo src/", "rm -rf build/", "./run.sh --fast", "ls -la", "NODE_ENV=production node a.js", "cat <<EOF > a.txt", "npm test 2>/dev/null", "chmod +x a.sh")
        for (c in ps) assertEquals(c, Shell.POWERSHELL, Commands.shellOf(c))
        for (c in cmd) assertEquals(c, Shell.CMD, Commands.shellOf(c))
        for (c in bash) assertEquals(c, Shell.BASH, Commands.shellOf(c))
    }

    @Test
    fun notCommands() {
        for (c in listOf("IMAGE_NAME", "MODULE_NAME", "0x3B", "main", "git", "npm", "Remove-Item", "src/core/Files.kt", "C:\\Windows\\Minidump\\a.dmp", "C:\\x\\run.bat", "build.bat", "a.exe", "x = y", "find it", "start here",
            "true", "MAX_ROWS = 12", "val x: Int", "Link(0, 0, url)", "--force", "-v", "/clear", "/btw hello", "git 저장소", "echo", "set of things", "for a while", "foo bar", "List<String>", "if (a) b", "origin/main", "v0.2.241",
            "https://a.com/x -y", "user@host", "Ctrl+C", "{ \"a\": 1 }", "code review", "type of x", "a - b", "Get-it", "cargo", "127.0.0.1:3000", "", "   ", "docs/작업내역.md", "node_modules", "make it"))
            assertNull(c, Commands.shellOf(c))
    }

    @Test
    fun promptsAreNotPartOfTheCommand() {
        assertEquals("git status", CodeText("PS C:\\a b> git status", false, null).command)
        assertEquals("npm i x", CodeText("$ npm i x", false, null).command)
        assertEquals("\$x = 1 + 2", CodeText("\$x = 1 + 2", false, null).command)
        assertEquals(Shell.POWERSHELL, CodeText("PS C:\\> Get-Process", false, null).shell)
    }

    // ---- copying

    private fun copy(text: String, cols: Int = 57, codes: List<CodeText> = emptyList()) = screen(text, cols).let { SelectionText.of(it, 0, cols - 1, cols, codes) }

    @Test
    fun theReportedSelection() {
        assertEquals(cdb, SelectionText.of(reported.subList(2, 6), 5, 10, 57, reportedCodes))
        assertEquals(cdb, SelectionText.of(reported.subList(2, 6), 5, 10, 57, emptyList()))
        // With the lines around it: the command in one line, the others as they are.
        assertEquals("1. 관리자 PowerShell에서 덤프 분석:\n   $cdb\n   결과의 IMAGE_NAME, MODULE_NAME 줄에 문제 드라이버 이름이 나옴.\n2. 메모리 점검: mdsched.exe 실행 후 재부팅하면 검사함.",
            SelectionText.of(reported.subList(1, 9), 0, 56, 57, reportedCodes))
    }

    @Test
    fun proseIsJoinedAndListsStay() {
        assertEquals("""
부팅할 때마다 "하드웨어 치명 오류(WHEA)"가 남지만, 정상 재부팅 뒤에도 똑같이 남아서 이것만으로 원인이라고 단정할 수는 없음.
- 재부팅 직후 방화벽 설정, hosts 파일, DNS 설정 읽기 오류도 있음. 갑자기 꺼진 영향으로 보임.

확인 못 한 것
- 덤프""".trim(), SelectionText.of(screen("""
  - 부팅할 때마다 "하드웨어 치명 오류(WHEA)"가 남지만,
    정상 재부팅 뒤에도 똑같이 남아서 이것만으로
    원인이라고 단정할 수는 없음.
  - 재부팅 직후 방화벽 설정, hosts 파일, DNS 설정 읽기
    오류도 있음. 갑자기 꺼진 영향으로 보임.

  확인 못 한 것
  - 덤프"""), 4, 56, 57, emptyList()))
    }

    @Test
    fun realLineBreaksStay() {
        val tree = "  src\n    core\n      Files.kt\n    ui"
        assertEquals("src\n  core\n    Files.kt\n  ui", copy(tree))
        val table = "  ┌────┬────┐\n  │ a  │ b  │\n  └────┴────┘"
        assertEquals("┌────┬────┐\n│ a  │ b  │\n└────┴────┘", copy(table))
        val log = "  2027-01-02 10:00:00 INFO started the server on port 738\n  2027-01-02 10:00:01 WARN something-long-happened-here\n  ok"
        assertEquals(3, copy(log).lines().size)
        val code = "  const value = compute(first, second, third, fourth);\n  const another = value + somethingElseEntirely;"
        assertEquals(2, copy(code).lines().size)
    }

    @Test
    fun oneRowIsTakenAsItIs() {
        assertEquals("Kits\\10", SelectionText.of(reported.subList(3, 4), 5, 11, 57, emptyList()))
    }

    // ---- pasting

    @Test
    fun theReportedClipboardInOneLine() {
        val clip = "& \"C:\\Program Files (x86)\\Windows\n     Kits\\10\\Debuggers\\x64\\cdb.exe\" -z\n     C:\\Windows\\Minidump\\010127-10250-01.dmp -c \"!analyze\n     -v; q\""
        assertTrue(PasteText.hasLines(clip))
        assertTrue(PasteText.looksWrapped(clip))
        assertEquals(cdb, PasteText.oneLine(clip))
    }

    @Test
    fun theLastLineGetsNoEnter() {
        assertEquals("git status", PasteText.forShell("git status\r\n"))
        assertFalse(PasteText.hasLines("git status\n"))
        assertEquals("a\nb", PasteText.forShell("a\nb\n\n"))
    }

    @Test
    fun oneLineLosesOnlyWhatNobodySees() {
        assertEquals(" git status\t한글 😀 ", PasteText.line(" git\u200B status\t한\u202E글 😀 \u001B\r\n"))
        val hidden = "\u00AD\u034F\u115F\u180E\u200D\u2060\u2066\u2069\u2800\u3164\uFE0F\uFFA0\uE000"
        assertEquals("ab", CommandText.clean("a" + hidden + "b").text)
        assertEquals(hidden.length, CommandText.clean("a" + hidden + "b").removed)
    }

    @Test
    fun severalCommandsAreNotRecommendedAsOne() {
        for (t in listOf("git add .\ngit commit -m x", "foreach (\$a in \$b) {\n  \$a\n}", "안녕하세요\n반갑습니다", "npm install\n\nnpm test"))
            assertFalse(t, PasteText.looksWrapped(t))
        assertTrue(PasteText.looksWrapped("docker run -d `\n  --name x `\n  nginx"))
        assertEquals("docker run -d --name x nginx", PasteText.oneLine("docker run -d `\n  --name x `\n  nginx"))
    }

    @Test
    fun theAnswerOfThePc() {
        val (cursor, list) = CodeText.parse("""{"status":"ok","cursor":"k:12","same":false,"code":[{"text":"git status","block":false,"lang":null},{"text":"dir /b","block":true,"lang":"cmd"}]}""")!!
        assertEquals("k:12", cursor)
        assertEquals(listOf("git status" to null, "dir /b" to "cmd"), list.map { it.text to it.lang })
        assertNull(CodeText.parse("""{"status":"ok","cursor":"k:12","same":true}"""))
        assertNull(CodeText.parse("""{"status":"none"}"""))
    }

    @Test
    fun onlyAnEmptyPromptTakesTheConfirmedCommand() {
        for (p in listOf("PS C:\\Users\\한글 이름> ", "PS C:\\Users\\x>", "C:\\Users\\x>")) assertTrue(p, Commands.emptyPrompt(p))
        for (p in listOf("PS C:\\Users\\x> dir", ">> ", "Password: ", "", "C:\\x>set /p a=b>")) assertFalse(p, Commands.emptyPrompt(p))
    }

    private companion object {
        const val BODY = 256
        const val CODE = 0xFFB1B9F9.toInt()
        const val OTHER = 6
    }
}
