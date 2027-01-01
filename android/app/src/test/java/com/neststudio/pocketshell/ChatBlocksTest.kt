package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ChatBlocks
import com.neststudio.pocketshell.core.CodeHighlight
import com.neststudio.pocketshell.core.CodeToken
import com.neststudio.pocketshell.core.MdBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBlocksTest {
    @Test
    fun splitsTextTableAndCode() {
        val md = """
            ## 비교

            | 항목 | 설명 |
            |:--|--:|
            | 속도 | 아주 긴 설명이 들어가서 두 줄로 넘어가는 셀 |
            | 값 |
            뒤 문단

            ```kotlin
            val a = 1
            ```
            끝
        """.trimIndent()
        val b = ChatBlocks.split(md)
        assertEquals(5, b.size)
        assertEquals(MdBlock.Text("## 비교"), b[0])
        val t = b[1] as MdBlock.Table
        assertEquals(listOf("항목", "설명"), t.header)
        assertEquals(listOf('L', 'R'), t.align)
        assertEquals(listOf(listOf("속도", "아주 긴 설명이 들어가서 두 줄로 넘어가는 셀"), listOf("값", "")), t.rows)
        assertEquals(MdBlock.Text("뒤 문단"), b[2])
        assertEquals(MdBlock.Code("kotlin", "val a = 1"), b[3])
        assertEquals(MdBlock.Text("끝"), b[4])
    }

    @Test
    fun headerWithoutDelimiterStaysText() {
        // Streaming: the delimiter row has not arrived yet.
        assertEquals(listOf(MdBlock.Text("| a | b |")), ChatBlocks.split("| a | b |"))
        assertEquals(listOf(MdBlock.Text("a | b\nplain")), ChatBlocks.split("a | b\nplain"))
        // Column counts must match.
        assertEquals(1, ChatBlocks.split("| a | b |\n|---|").size)
    }

    @Test
    fun openFenceRunsToTheEndAndIndentedFenceIsStripped() {
        assertEquals(listOf(MdBlock.Text("x"), MdBlock.Code("py", "print(1)\nprint(2)")), ChatBlocks.split("x\n```py\nprint(1)\nprint(2)"))
        assertEquals(listOf(MdBlock.Text("1. step"), MdBlock.Code("", "cd x\n  y")), ChatBlocks.split("1. step\n   ```\n   cd x\n     y\n   ```"))
        // ``` inside a line is inline code, not a fence; a longer closing fence closes; ~~~ works too.
        assertEquals(listOf(MdBlock.Text("```a``` b")), ChatBlocks.split("```a``` b"))
        assertEquals(listOf(MdBlock.Code("sh", "ls")), ChatBlocks.split("~~~sh title\nls\n~~~~"))
    }

    @Test
    fun cellsHandleEscapesAndCode() {
        assertEquals(listOf("a|b", "`x|y`", ""), ChatBlocks.cells("| a\\|b | `x|y` | |"))
        assertEquals(listOf("a", "b"), ChatBlocks.cells("a | b"))
        assertEquals(listOf('L', 'C', 'R'), ChatBlocks.delimiter("| --- | :-: | -: |"))
        assertNull(ChatBlocks.delimiter("| a | b |"))
        assertNull(ChatBlocks.delimiter("| | |"))
        assertEquals("a\nb\nc", ChatBlocks.cellMarkdown("a<br>b<BR/>c"))
    }

    private fun kinds(code: String, lang: String) = CodeHighlight.tokens(code, lang).map { code.substring(it.start, it.end) to it.kind }

    @Test
    fun highlightsKeywordsStringsCommentsNumbers() {
        assertEquals(
            listOf("val" to CodeToken.Kind.KEYWORD, "\"a // b\"" to CodeToken.Kind.STRING, "// c" to CodeToken.Kind.COMMENT),
            kinds("val s = \"a // b\" // c", "kotlin"),
        )
        assertEquals(
            listOf("def" to CodeToken.Kind.KEYWORD, "f" to CodeToken.Kind.FUNCTION, "return" to CodeToken.Kind.KEYWORD, "42" to CodeToken.Kind.NUMBER, "# x" to CodeToken.Kind.COMMENT),
            kinds("def f():\n    return 42 # x", "Python"),
        )
        assertEquals(listOf("/* a\nb */" to CodeToken.Kind.COMMENT, "0x1F" to CodeToken.Kind.NUMBER), kinds("/* a\nb */ x1 = 0x1F;", "c"))
        assertEquals(listOf("\"\"\"q\n\"\"\"" to CodeToken.Kind.STRING), kinds("\"\"\"q\n\"\"\"", "py"))
        // Unknown language, or a word like "obj.val": no color.
        assertTrue(CodeHighlight.tokens("if x then", "text").isEmpty())
        assertTrue(kinds("obj.val", "kotlin").isEmpty())
        // Batch: REM only at the line start.
        assertEquals(listOf("REM note" to CodeToken.Kind.COMMENT, "echo" to CodeToken.Kind.KEYWORD), kinds("REM note\necho REM x", "bat"))
    }
}
