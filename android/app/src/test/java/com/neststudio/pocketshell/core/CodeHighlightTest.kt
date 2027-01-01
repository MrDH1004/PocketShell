package com.neststudio.pocketshell.core

import com.neststudio.pocketshell.core.CodeToken.Kind.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeHighlightTest {
    private fun kinds(code: String, lang: String) = CodeHighlight.tokens(code, lang).map { code.substring(it.start, it.end) to it.kind }
    private fun has(code: String, lang: String, vararg want: Pair<String, CodeToken.Kind>) {
        val got = kinds(code, lang)
        for (w in want) assertTrue("$lang: $w not in $got", w in got)
    }

    @Test fun csharp() {
        has("[Fact]\npublic async Task<int> Run(string s) => await Foo(@\"c:\\a\\\", $\"x{s}\", 'c', 1_000L); // n", "cs",
            "public" to KEYWORD, "async" to KEYWORD, "Task" to TYPE, "Foo" to FUNCTION, "@\"c:\\a\\\"" to STRING, "$\"x{s}\"" to STRING, "'c'" to STRING, "1_000L" to NUMBER, "// n" to COMMENT)
        has("#region A\nvar a = null;", "csharp", "#region A" to META, "null" to CONSTANT)
        has("var j = \"\"\"\n{ \"a\": 1 }\n\"\"\"; int x;", "cs", "\"\"\"\n{ \"a\": 1 }\n\"\"\"" to STRING, "int" to KEYWORD)
    }

    @Test fun kotlinJavaPython() {
        has("@Test fun f(a: Int = 3) { println(\"hi\") }", "kt", "@Test" to META, "fun" to KEYWORD, "f" to FUNCTION, "Int" to TYPE, "\"hi\"" to STRING)
        has("@app.route('/')\ndef f(x):\n  '''doc\n  two'''\n  return None  # c", "py", "@app.route" to META, "def" to KEYWORD, "'''doc\n  two'''" to STRING, "None" to CONSTANT, "# c" to COMMENT)
    }

    @Test fun jsAndTs() {
        has("const re = /[\"'\\/]+/gi, s = `a\n\${b}`; let n: number = a / b / 2;", "ts", "/[\"'\\/]+/gi" to STRING, "`a\n\${b}`" to STRING, "let" to KEYWORD, "number" to KEYWORD, "2" to NUMBER)
        has("x = undefined // c", "js", "undefined" to CONSTANT, "// c" to COMMENT)
    }

    @Test fun data() {
        assertEquals(listOf("\"a\"" to PROPERTY, "\"b\"" to STRING, "\"n\"" to PROPERTY, "-1.5e3".drop(1) to NUMBER, "true" to CONSTANT),
            kinds("{\"a\": \"b\", \"n\" : -1.5e3, true}", "json"))
        has("# c\nname: \"x\" # d\n- key: true\n- http://a.b\nport: 80\nurl: http://a:1", "yaml", "# c" to COMMENT, "name" to PROPERTY, "\"x\"" to STRING, "# d" to COMMENT, "key" to PROPERTY, "true" to CONSTANT, "80" to NUMBER)
        assertTrue(kinds("- http://a.b", "yaml").isEmpty())
        has("[sec]\na=1 ; c", "ini", "[sec]" to TYPE, "a" to PROPERTY, "1" to NUMBER, "; c" to COMMENT)
    }

    @Test fun markup() {
        has("<!-- c --><a href=\"x\" b>t</a><style>p{color:#fff}</style><script>let a=1</script>", "html",
            "<!-- c -->" to COMMENT, "<a" to TAG, "href" to PROPERTY, "\"x\"" to STRING, "</a" to TAG, "color" to PROPERTY, "#fff" to NUMBER, "let" to KEYWORD)
        has(".a:hover { margin: 1.5em; } /* c */ @media x { b { top: 0 } }", "css", ".a" to TAG, "margin" to PROPERTY, "1.5em" to NUMBER, "/* c */" to COMMENT, "@media" to KEYWORD)
    }

    @Test fun cAndCpp() = has("#include <vector>\n#define A 1\nstd::vector<int> v; // x\nint n = 1'000;", "cpp",
        "#include" to META, "<vector>" to STRING, "#define A" to META, "int" to KEYWORD, "// x" to COMMENT, "1'000" to NUMBER)

    @Test fun shells() {
        has("for f in *.txt; do echo \"\$f\" '\\'; done # c\necho a#b \${X:-1} \$1", "bash", "for" to KEYWORD, "'\\'" to STRING, "# c" to COMMENT, "\${X:-1}" to VARIABLE, "\$1" to VARIABLE)
        has("Get-ChildItem \$env:TEMP | ForEach-Object { \$_ } # c\n\$true\n@'\nit's\n'@\nIF (1) {}", "powershell",
            "Get-ChildItem" to FUNCTION, "\$env:TEMP" to VARIABLE, "\$true" to CONSTANT, "@'\nit's\n'@" to STRING, "IF" to KEYWORD, "# c" to COMMENT)
        has("@echo off\nREM note\n:start\nset A=%B% !C! %~dp0 %1\nfor %%i in (*) do copy x y\n:: c\nGOTO start", "bat",
            "echo" to KEYWORD, "REM note" to COMMENT, ":start" to FUNCTION, "%B%" to VARIABLE, "!C!" to VARIABLE, "%~dp0" to VARIABLE, "%1" to VARIABLE, "%%i" to VARIABLE, ":: c" to COMMENT, "GOTO" to KEYWORD)
    }

    @Test fun sqlAndDiff() {
        has("SELECT 'it''s' FROM t WHERE a IS Null -- c", "sql", "SELECT" to KEYWORD, "'it''s'" to STRING, "-- c" to COMMENT)
        assertEquals(listOf("--- a" to META, "+++ b" to META, "@@ -1 +1 @@" to META, "-old" to REMOVED, "+new" to ADDED), kinds("--- a\n+++ b\n@@ -1 +1 @@\n same\n-old\n+new", "diff"))
    }

    private val langs = "kotlin java js ts python c cpp cs go rust bash powershell sql json jsonc bat yaml ini xml html css diff md".split(' ')

    @Test fun unfinishedCodeIsSafeInEveryLanguage() {
        val bad = listOf("\"", "'", "`", "/*", "<!--", "<a b=\"", "\"\"\"x", "@\"", "@'", "$", "\${", "%", "%~", "#", "/", "\\", "\"\\", "<", "</", "<script>", "@", "a\n\"b\nc", "```\nx", "[", "- ", "\$\"", "🙂\"한", "")
        for (l in langs) for (b in bad) for (tail in listOf("", "\n", "\nx = 1")) {
            val code = b + tail
            var end = 0
            for (t in CodeHighlight.tokens(code, l)) {
                assertTrue("$l '$code' $t", t.start >= end && t.end > t.start && t.end <= code.length)
                end = t.end
            }
        }
        // An unclosed string ends at its line.
        has("a = \"open\nreturn 1", "kt", "\"open" to STRING, "return" to KEYWORD)
        has("x /* open\nnever", "cs", "/* open\nnever" to COMMENT)
    }

    @Test fun hugeInputsStayLinear() {
        val line = "var x = foo(\"text\", 123); // note <a href='b'> key: value %A% \$b /re/ `c` [d](e)\n"
        val big = line.repeat(1024 * 1024 / line.length)
        val single = big.replace("\n", " ")
        for (l in langs) for (code in listOf(big, single, "\"".repeat(200_000), "<".repeat(200_000), "`".repeat(200_000), "[".repeat(200_000), "%".repeat(200_000), "/".repeat(200_000), "a".repeat(1_000_000), "- ".repeat(200_000))) {
            val t = System.nanoTime()
            CodeHighlight.tokens(code, l)
            val ms = (System.nanoTime() - t) / 1_000_000
            assertTrue("$l ${code.take(8)} $ms ms", ms < 3000)
        }
    }

    @Test fun markdownSource() {
        val md = "# T\ntext `c` [a](b) https://x.y\n- [x] do\n1. n\n> q\n```js\n# no\n```\n<kbd>a</kbd>"
        assertEquals(listOf("# T" to HEADING, "`c`" to CODE, "[a](b)" to LINK, "https://x.y" to LINK, "- [x]" to MARKER, "1." to MARKER, ">" to MARKER, "```js" to META, "# no" to CODE, "```" to META, "<kbd>" to TAG, "</kbd>" to TAG), kinds(md, "md"))
        assertEquals("```", MdSource.fenceAt(md, md.indexOf("# no")))
        assertEquals(null, MdSource.fenceAt(md, md.indexOf("<kbd>")))
    }
}
