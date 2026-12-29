package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.HtmlPage
import com.neststudio.pocketshell.core.PageLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.nio.charset.Charset

class HtmlPageTest {
    private val o = HtmlPage.ORIGIN
    private val root = "E:\\proj"

    @Test
    fun rootReachesTwoFoldersUpButNotABroadFolder() {
        assertEquals("E:\\a\\b", HtmlPage.root("E:\\a\\b\\c\\d\\x.html"))
        assertEquals("E:\\a", HtmlPage.root("E:\\a\\b\\x.html"))
        assertEquals("E:\\a", HtmlPage.root("E:\\a\\x.html"))
        assertEquals("E:\\", HtmlPage.root("E:\\x.html"))
        assertEquals("C:\\Users\\me\\Downloads", HtmlPage.root("C:\\Users\\me\\Downloads\\x.html"))
        assertEquals("C:\\Users\\me\\Downloads", HtmlPage.root("C:\\Users\\me\\Downloads\\site\\x.html"))
        assertEquals("c:\\users\\me", HtmlPage.root("c:\\users\\me\\x.html"))
        assertEquals("\\\\nas\\share\\a", HtmlPage.root("\\\\nas\\share\\a\\x.html"))
        assertEquals("\\\\nas\\share\\a", HtmlPage.root("\\\\nas\\share\\a\\b\\x.html"))
    }

    @Test
    fun addressesGoBackToTheSamePath() {
        for (p in listOf("E:\\proj\\docs\\보고서 1+2.html", "E:\\proj\\a%20b#c.html", "E:\\proj\\x.html", "E:\\proj\\😀.html")) {
            assertEquals(p, HtmlPage.resolve(HtmlPage.url(p, root), root))
        }
        assertEquals("E:\\x.html", HtmlPage.resolve(HtmlPage.url("E:\\x.html", "E:\\"), "E:\\"))
    }

    @Test
    fun relativeReferencesResolveUnderTheRoot() {
        val page = URI(HtmlPage.url("E:\\proj\\docs\\pages\\x.html", root))
        fun ref(r: String) = HtmlPage.resolve(page.resolve(r).toString(), root)
        assertEquals("E:\\proj\\docs\\pages\\css\\a.css", ref("css/a.css"))
        assertEquals("E:\\proj\\docs\\img\\a.png", ref("../img/a.png?v=3#x"))
        assertEquals("E:\\proj\\a.js", ref("../../a.js"))
        assertNull(ref("../../../a.js")) // above the root
    }

    @Test
    fun refusesAddressesThatCouldLeaveTheRoot() {
        for (u in listOf(
            "../a.css", "x/../../a.css", "%2e%2e/a.css", "%2E%2E%2Fa.css", "..%5Ca.css", "%2e%2e%5c%2e%2e%5cWindows%5cwin.ini",
            "x%2Fa.css", "x%5Ca.css", "x\\a.css", "C:/a.css", "C%3A/a.css", "a.css%3Astream", "a.css:stream", "...%20/a.css",
            "..%20/a.css", "a.css.", "a.css%20", "a%00.css", "a%0A.css", "//server/share/a.css", "", "x/", "%", "%4", "%zz", "%+1", "%FF.css", "a*.css",
        )) assertNull(u, HtmlPage.resolve(o + u, root))
        // Decoded once only: this names a file literally called "%2e%2e".
        assertEquals("E:\\proj\\%2e%2e\\a.css", HtmlPage.resolve(o + "%252e%252e/a.css", root))
        assertNull(HtmlPage.resolve("https://pocketshell-page.invalid.evil.com/a.css", root))
        assertNull(HtmlPage.resolve("http://pocketshell-page.invalid/a.css", root))
        assertNull(HtmlPage.resolve("https://pocketshell-page.invalid:444/a.css", root))
    }

    @Test
    fun onlyPageResourcesHaveAMime() {
        assertEquals("text/html", HtmlPage.mime("A.HTM"))
        assertEquals("text/javascript", HtmlPage.mime("a.min.js"))
        assertEquals("image/svg+xml", HtmlPage.mime("a.svg"))
        assertEquals("font/woff2", HtmlPage.mime("a.woff2"))
        for (n in listOf(".env", "a.json", "a.txt", "id_rsa", "a.pdf", "a.js.map", "a.sqlite", "a.key", "a.xml")) assertNull(n, HtmlPage.mime(n))
    }

    @Test
    fun charsetFromMarkDeclarationOrBytes() {
        val cp949 = Charset.forName("x-windows-949")
        fun html(s: String, cs: Charset = Charsets.UTF_8) = HtmlPage.charset(s.toByteArray(cs), "text/html")
        assertEquals("utf-8", html("<p>한글"))
        assertEquals("euc-kr", html("<p>한글", cp949))
        assertEquals("euc-kr", html("<meta charset=\"euc-kr\"><p>한글", cp949))
        assertEquals("euc-kr", html("<META http-equiv='Content-Type' content='text/html; charset=CP949'>", cp949))
        assertEquals("ks_c_5601-1987", html("<meta http-equiv=Content-Type content=\"text/html; charset=ks_c_5601-1987\">", cp949))
        assertEquals("shift_jis", html("<meta charset=Shift_JIS>"))
        assertEquals("utf-8", html("<meta charset=utf-16>"))
        assertEquals("utf-8", html("\uFEFF<meta charset=euc-kr>"))
        assertEquals("utf-16le", HtmlPage.charset(byteArrayOf(-1, -2, 65, 0), "text/html"))
        assertEquals("utf-8", HtmlPage.charset(ByteArray(0), "text/html"))
        assertEquals("euc-kr", HtmlPage.charset("@charset \"euc-kr\";".toByteArray(), "text/css"))
        assertEquals("euc-kr", HtmlPage.charset("alert('한글')".toByteArray(cp949), "text/javascript"))
        assertEquals("utf-8", HtmlPage.charset("한글".repeat(20_000).toByteArray(), "text/javascript"))
        assertEquals("euc-kr", HtmlPage.charset(("a".repeat(20_000) + "한글").toByteArray(cp949), "text/javascript"))
    }

    @Test
    fun linksGoToTheirScreen() {
        assertEquals(PageLink.Page("E:\\proj\\b.html"), HtmlPage.classify(o + "b.html#top", root))
        assertEquals(PageLink.PcFile("E:\\proj\\보고서.pdf"), HtmlPage.classify(o + "%EB%B3%B4%EA%B3%A0%EC%84%9C.pdf", root))
        assertEquals(PageLink.Web("https://example.com/a.html"), HtmlPage.classify("https://example.com/a.html", root))
        assertEquals(PageLink.Web("http://192.168.0.2/"), HtmlPage.classify("http://192.168.0.2/", root))
        for (u in listOf("file:///C:/a.html", "content://x/a", "intent://x#Intent;end", "javascript:alert(1)", "mailto:a@b.c", "about:blank", o, o + "sub/"))
            assertEquals(u, PageLink.None, HtmlPage.classify(u, root))
    }

    @Test
    fun pagesNeverShareTheOriginOfTheFiles() {
        assertTrue(HtmlPage.CSP.startsWith("sandbox "))
        assertFalse("allow-same-origin" in HtmlPage.CSP)
        assertFalse("allow-top-navigation" in HtmlPage.CSP)
    }
}
