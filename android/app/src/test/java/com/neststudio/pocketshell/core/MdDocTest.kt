package com.neststudio.pocketshell.core

import org.commonmark.node.BlockQuote
import org.commonmark.node.Heading
import org.commonmark.node.ListItem
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MdDocTest {
    private fun parts(md: String) = MdDoc.parse(md).parts

    @Test fun partsKnowTheirSourceLine() {
        val md = listOf(
            "# A", "", "para one", "goes on", "", "- x", "- y", "", "```js", "let a", "```", "| a | b |", "|---|--:|", "| 1 | 2 |", "", "Under", "=====", "tail", "", "    code", "", "> q", "***",
        ).joinToString("\n")
        val p = parts(md)
        assertEquals(listOf(0, 2, 5, 8, 11, 15, 17, 19, 21, 22), p.map { it.line })
        assertEquals(MdPart.Code(8, "js", "let a"), p[3])
        val t = p[4] as MdPart.Table
        assertEquals(listOf('L', 'R'), t.align)
        assertEquals("2", MdDoc.text(t.rows[0][1]))
        assertTrue((p[5] as MdPart.Block).node is Heading)
        assertEquals(23, MdDoc.parse(md).lineCount)
        assertEquals(p.map { it.line }, parts(md.replace("\n", "\r\n")).map { it.line })
    }

    @Test fun textBeforeAnythingElseAndEmptyFiles() {
        assertEquals(listOf(0, 2), parts("hello\n\nworld").map { it.line })
        assertTrue(parts("").isEmpty())
        assertTrue(parts("\n\n").isEmpty())
    }

    @Test fun frontMatter() {
        val p = parts("---\ntitle: \"a\"\ntags: [x]\n---\n# H")
        assertEquals(MdPart.Code(0, "yaml", "title: \"a\"\ntags: [x]"), p[0])
        assertEquals(4, p[1].line)
        // A rule at the top is a rule; an open block is text.
        assertEquals(-1, MdDoc.frontMatter(listOf("---", "just text", "---")))
        assertEquals(-1, MdDoc.frontMatter(listOf("---", "a: b")))
    }

    @Test fun longListsAreCutAndKeepCounting() {
        val p = parts("intro\n\n" + (1..20).joinToString("\n") { "$it. item $it" })
        assertEquals(listOf(0, 2, 10, 18), p.map { it.line })
        val third = p[3] as MdPart.Block
        assertEquals(17, (third.node as OrderedList).startNumber)
        assertTrue(third.joined && !third.loose)
        assertEquals(4, MdDoc.children(third.node).size)
    }

    @Test fun calloutsAndTasks() {
        val d = MdDoc.parse("> [!WARNING]\n> careful `x`\n\n> [!tip] My title\n> body\n\n> [!nope]\n> plain\n\n- [x] done\n- [ ] open\n- [link](a)")
        val q = d.parts.map { (it as MdPart.Block).node }
        assertEquals(Callout.WARNING, d.callouts[q[0]])
        assertEquals("", MdDoc.text(q[0].firstChild))
        assertEquals("careful x", MdDoc.text(q[0].lastChild))
        assertEquals(Callout.TIP, d.callouts[q[1]])
        assertEquals("My title", MdDoc.text(q[1].firstChild))
        assertEquals("body", MdDoc.text(q[1].lastChild))
        assertTrue(q[2] is BlockQuote && d.callouts[q[2]] == null && MdDoc.text(q[2]).startsWith("[!nope]"))
        assertEquals(listOf(true, false, null), MdDoc.children(q[3]).map { d.tasks[it as ListItem] })
        assertEquals("done", MdDoc.text(q[3].firstChild))
        // Nothing but the mark.
        assertEquals(1, MdDoc.children((parts("> [!NOTE]")[0] as MdPart.Block).node).size)
    }

    @Test fun footnoteDefinitionsStay() {
        val p = parts("a[^1]\n\n[^1]: word\n\n```\n[^1]: code\n```")
        assertEquals("[^1]: word", MdDoc.text((p[1] as MdPart.Block).node as Paragraph))
        assertEquals("[^1]: code", (p[2] as MdPart.Code).code)
    }

    @Test fun slugs() {
        val used = HashMap<String, Int>()
        assertEquals("설치-및-사용법-v2", MdDoc.slug("설치 및 사용법 (v2)", used))
        assertEquals("a", MdDoc.slug("A", used))
        assertEquals("a-1", MdDoc.slug("a", used))
        assertEquals("c", MdDoc.lang("C title"))
        assertEquals("python", MdDoc.lang("{.python}"))
        assertEquals("c++", MdDoc.lang("c++"))
    }

    @Test fun html() {
        val seen = StringBuilder()
        MdHtml.walk("<p align=\"center\">a &amp;\n b<br/><!-- x --><script>if (a<b) x()</script><T> 1 < 2</p>", { t, _ -> seen.append(if (t.close) "{/${t.name}}" else "{${t.name}}") }) { seen.append(it) }
        assertEquals("{p}a & b{br}{t} 1 < 2{/p}", seen.toString())
        assertTrue(!MdHtml.isKnown(MdHtml.tag("<T>")!!) && MdHtml.isKnown(MdHtml.tag("<KBD>")!!))
        assertNull(MdHtml.tag("<!-- a -->"))
        assertEquals(0xFFFF0000.toInt() to null, MdHtml.colors(MdHtml.tag("<font color=red>")!!))
        assertEquals(0xFFFFFFFF.toInt() to 0xFF0000FF.toInt(), MdHtml.colors(MdHtml.tag("<span style=\"color: #fff; background-color: blue\">")!!))
        assertEquals("&bogus; é", MdHtml.unescape("&bogus; &#233;"))
    }

    @Test fun megabyteParsesQuickly() {
        val one = "## 제목 <b>x</b>\n\n본문 **굵게** `code` [link](a.md) 그리고 C:\\a\\b.txt\n\n- a\n- b\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```cs\nvar a = 1;\n```\n\n"
        val md = one.repeat(1024 * 1024 / one.toByteArray().size)
        val t = System.nanoTime()
        val n = parts(md).size
        val ms = (System.nanoTime() - t) / 1_000_000
        println("1 MB markdown: $n parts in $ms ms")
        assertTrue("$ms", ms < 5000)
    }
}
