package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.LinkTarget
import com.neststudio.pocketshell.core.LinkTargets
import com.neststudio.pocketshell.core.TerminalLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalFileLinksTest {

    private fun links(text: String) = TerminalLinks.all(text).map { it.url }

    @Test
    fun findsWindowsAbsolutePaths() {
        assertEquals(listOf("C:\\work\\docs\\a.md"), links("Wrote C:\\work\\docs\\a.md."))
        assertEquals(listOf("D:/shots/x.png:12"), links("see D:/shots/x.png:12, then"))
        assertEquals(listOf("E:\\proj\\src\\Main.kt:40:7"), links("(E:\\proj\\src\\Main.kt:40:7)"))
        assertEquals(listOf("C:\\한글\\메모.txt"), links("→ C:\\한글\\메모.txt"))
    }

    @Test
    fun findsRelativePathsWithKnownTypes() {
        assertEquals(listOf("src/app.kt:40"), links("error at src/app.kt:40: boom"))
        assertEquals(listOf(".\\docs\\guide.md"), links("open .\\docs\\guide.md now"))
        assertEquals(listOf("../img/shot.png"), links("saved ../img/shot.png"))
        assertEquals(listOf("README.md"), links("Updated README.md."))
        assertEquals(listOf("screenshot.png"), links("`screenshot.png` 저장"))
        assertEquals(listOf("보고서.docx", "out/표.xlsx"), links("보고서.docx 와 out/표.xlsx 생성"))
        assertEquals(listOf("제안서.hwp"), links("제안서.hwp 저장"))
    }

    @Test
    fun plainTextIsNotALink() {
        for (text in listOf(
            "version 1.2.3 released", "e.g. this", "node.js is fine", "file.kt alone", "a/b/c",
            "ratio 3:4", "user@mail.md", "Mr.Smith", "C: drive", "10:30 meeting", "foo.bar.baz",
        )) assertTrue(text, links(text).isEmpty())
    }

    @Test
    fun webAddressesKeepTheirPathsAsWebLinks() {
        assertEquals(listOf("http://localhost:5173/docs/a.png"), links("at localhost:5173/docs/a.png"))
        assertEquals(listOf("https://ex.com/a/b.md"), links("https://ex.com/a/b.md"))
    }

    @Test
    fun classifiesFilesAgainstTheSessionFolder() {
        assertEquals(LinkTarget.PcFile("E:\\proj\\src\\app.kt", 40), LinkTargets.classify("src/app.kt:40", "E:\\proj"))
        assertEquals(LinkTarget.PcFile("E:\\img\\shot.png", null), LinkTargets.classify("..\\img\\shot.png", "E:\\proj\\"))
        assertEquals(LinkTarget.PcFile("E:\\proj\\README.md", null), LinkTargets.classify("./README.md", "E:\\proj"))
        assertEquals(LinkTarget.PcFile("D:\\shots\\x.png", 12), LinkTargets.classify("D:/shots/x.png:12", null))
        assertEquals(LinkTarget.PcFile("C:\\a.md", null), LinkTargets.classify("C:\\x\\..\\..\\a.md", null))
        assertNull(LinkTargets.classify("src/app.kt", null)) // relative, folder unknown
        assertNull(LinkTargets.classify("src/app.kt", ""))
        assertTrue(LinkTargets.needsFolder("src/app.kt"))
        assertFalse(LinkTargets.needsFolder("C:/a.md"))
        assertFalse(LinkTargets.needsFolder("http://localhost:3000/a.md"))
    }

    @Test
    fun webImagesAndDocumentsOpenInTheViewer() {
        assertEquals(LinkTarget.WebFile("http://localhost:5173/a/b%20c.png?v=2", "b c.png"),
            LinkTargets.classify("http://localhost:5173/a/b%20c.png?v=2", null))
        assertEquals(LinkTarget.WebFile("https://ex.com/r/README.md#top", "README.md"),
            LinkTargets.classify("https://ex.com/r/README.md#top", null))
        assertEquals(LinkTarget.WebFile("https://ex.com/f.pdf", "f.pdf"), LinkTargets.classify("https://ex.com/f.pdf", null))
        for (page in listOf("http://localhost:3000", "http://localhost:3000/", "https://ex.com/docs", "https://ex.com/index.html",
            "https://ex.com/app.js", "https://ex.com/png")) {
            assertEquals(page, LinkTarget.Web(page), LinkTargets.classify(page, null))
        }
    }
}
