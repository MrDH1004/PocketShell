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

    private val opened = "E:\\proj\\report\\x.html"
    private fun reads(p: String, page: String = opened) = HtmlPage.mayRead(p, page)

    @Test
    fun scriptsReadDataFilesBesideTheOpenedPage() {
        for (n in listOf("data.json", "DATA.JSON", "a.geojson", "a.jsonl", "a.ndjson", "표 1.csv", "a.tsv", "data\\deep\\매출.json",
            "keywords.json", "keyboard.json", "authors.json", "monkeys.csv", "app-config.json", "report.v2.json"))
            assertTrue(n, reads("E:\\proj\\report\\$n"))
        assertTrue(reads("e:\\PROJ\\Report\\data.json"))
        assertTrue(reads("\\\\nas\\share\\a\\d\\x.json", "\\\\nas\\share\\a\\x.html"))
    }

    @Test
    fun scriptsReadNothingElse() {
        for (n in listOf("a.txt", "a.env", "a.xml", "a.js", "a.html", "a.png", "a.yaml", "a.json5", "json", "a.json.txt", "a.sqlite", "a.pem"))
            assertFalse(n, reads("E:\\proj\\report\\$n"))
        for (p in listOf("E:\\proj\\up.json", "E:\\up.json", "E:\\proj\\report2\\a.json", "E:\\proj\\report\\..\\up.json", "D:\\proj\\report\\a.json",
            "\\\\nas\\share\\a.json", "\\\\?\\E:\\proj\\report\\a.json", "\\\\nas\\report\\a.json"))
            assertFalse(p, reads(p))
        for (n in listOf("x.json::\$DATA", "x.json:s.json", "x.json.", "x.json ", "d.\\x.json", "d \\x.json", "...\\x.json", "CREDEN~1.CSV", "NODE_M~1\\x.json", "GIT~1\\x.json"))
            assertFalse(n, reads("E:\\proj\\report\\$n"))
    }

    @Test
    fun hiddenAndSecretNamesAreNotRead() {
        for (n in listOf(".hidden.json", ".git\\x.json", ".vscode\\settings.json", "sub\\.d\\x.json", "node_modules\\a\\package.json", "Node_Modules\\x.json",
            "credentials.json", "CREDENTIALS.JSON", "aws-Credential.csv", "client_secret_1.json", "my.secrets.json", "tokens.json", "auth.json", "oauth2.json",
            "authorization.json", "passwords.csv", "pass-word.csv", "passwd.json", "key.json", "apiKey.json", "keys\\a.json", "secret\\a.json", "keywordkey.json",
            "service-account.json", "serviceAccount.json", "service_account_x.json", "config.json", "Config.JSON", "appsettings.Development.json", "local.settings.json",
            "settings.local.json", "google-services.json", "firebase-adminsdk-x.json", "claude_desktop_config.json", "mcp.json", "비밀번호.csv", "\uFF4B\uFF45\uFF59.json"))
            assertFalse(n, reads("E:\\proj\\report\\$n"))
        assertFalse(reads("E:\\proj\\.cache\\a.json", "E:\\proj\\.cache\\x.html")) // the page itself in a hidden folder
    }

    @Test
    fun broadFoldersGiveOnlyTheFilesBesideThePage() {
        for (d in listOf("E:\\", "C:\\Users\\", "C:\\Users\\me\\", "C:\\Users\\me\\Desktop\\", "C:\\Users\\me\\DOCUMENTS\\", "C:\\Users\\me\\Downloads\\",
            "C:\\Users\\me\\OneDrive - Corp\\", "C:\\Users\\me\\OneDrive\\바탕 화면\\", "D:\\Downloads\\", "\\\\nas\\share\\")) {
            assertTrue(d, reads(d + "a.json", d + "x.html"))
            assertFalse(d, reads(d + "sub\\a.json", d + "x.html"))
            assertFalse(d, reads(d + "credentials.json", d + "x.html"))
        }
        assertTrue(reads("C:\\Users\\me\\Downloads\\site\\d\\a.json", "C:\\Users\\me\\Downloads\\site\\x.html"))
    }

    @Test
    fun dataAddressesAreDecodedBeforeTheRule() {
        val r = HtmlPage.root(opened)
        fun ok(ref: String) = HtmlPage.resolve(HtmlPage.ORIGIN + ref, r)?.let { reads(it) } ?: false
        assertTrue(ok("report/data.json?t=1"))
        assertTrue(ok("report/%EB%A7%A4%EC%B6%9C.json"))
        for (u in listOf("up.json", "report/%2e%2e/up.json", "report/..%2Fup.json", "report/..%5Cup.json", "report/%63redentials.json", "report/%2Egit/x.json",
            "report/x.json::\$DATA", "report/x.json%3A%3A\$DATA", "report/x.json%20", "report/x.json%2E", "report/x.json%00.json", "report/%252e%252e/up.json.txt",
            "report/", "report", "/nas/share/a.json", "report/x.txt%23.js")) assertFalse(u, ok(u))
    }

    /** The rule takes the tapped file: a page deeper in the tree, or one folder up, reads the same files as before. */
    @Test
    fun followingALinkDoesNotMoveTheRule() {
        val r = HtmlPage.root(opened)
        assertEquals(PageLink.Page("E:\\proj\\other.html"), HtmlPage.classify(o + "other.html", r))
        assertFalse(reads("E:\\proj\\other.json"))
        assertTrue(reads("E:\\proj\\report\\data.json"))
    }

    @Test
    fun onlyPublicFileHostsAreStaticCdns() {
        for (h in listOf("cdn.jsdelivr.net", "UNPKG.com", "fonts.gstatic.com")) assertTrue(h, HtmlPage.isStaticCdn(h))
        for (h in listOf(null, "", "example.com", "evil.cdn.jsdelivr.net", "cdn.jsdelivr.net.evil.com", "storage.googleapis.com")) assertFalse("$h", HtmlPage.isStaticCdn(h))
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
