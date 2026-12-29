package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ExternalDocs
import com.neststudio.pocketshell.core.OpenRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalDocsTest {

    @Test
    fun mapsExtensionsToMime() {
        assertEquals("application/msword", ExternalDocs.mime("a.doc"))
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", ExternalDocs.mime("보고서.DOCX"))
        assertEquals("application/vnd.ms-excel", ExternalDocs.mime("a.xls"))
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ExternalDocs.mime("a.xlsx"))
        assertEquals("application/vnd.ms-excel.sheet.macroEnabled.12", ExternalDocs.mime("a.xlsm"))
        assertEquals("application/vnd.ms-powerpoint", ExternalDocs.mime("a.ppt"))
        assertEquals("application/vnd.openxmlformats-officedocument.presentationml.presentation", ExternalDocs.mime("a.pptx"))
        assertEquals("application/x-hwp", ExternalDocs.mime("a.hwp"))
        assertEquals("application/hwp+zip", ExternalDocs.mime("a.hwpx"))
        assertEquals("application/vnd.oasis.opendocument.text", ExternalDocs.mime("a.odt"))
        assertEquals("application/vnd.oasis.opendocument.spreadsheet", ExternalDocs.mime("a.ods"))
        assertEquals("application/vnd.oasis.opendocument.presentation", ExternalDocs.mime("a.odp"))
        assertEquals("application/rtf", ExternalDocs.mime("a.rtf"))
        assertNull(ExternalDocs.mime("a.pdf"))
        assertNull(ExternalDocs.mime("a.csv"))
        assertNull(ExternalDocs.mime("a.txt"))
        assertNull(ExternalDocs.mime("docx"))
    }

    @Test
    fun routesTaps() {
        for (n in listOf("a.doc", "a.ppt", "a.odt", "a.ods", "a.odp", "a.rtf")) {
            assertEquals(n, OpenRoute.EXTERNAL, ExternalDocs.route(n))
        }
        val viewers = mapOf("a.hwp" to "hwp", "a.hwpx" to "hwp", "제안서.HWP" to "hwp", "보고서.docx" to "word", "a.DOCX" to "word",
            "a.xls" to "excel", "매출.xlsx" to "excel", "a.xlsm" to "excel", "발표.pptx" to "slides")
        for ((n, folder) in viewers) {
            assertEquals(n, OpenRoute.DOCUMENT, ExternalDocs.route(n))
            assertEquals(n, folder, ExternalDocs.viewer(n))
        }
        for (n in listOf("a.doc", "a.ppt", "a.odt", "a.pdf", "a.csv", "docx")) assertNull(n, ExternalDocs.viewer(n))
        // PDF (any size) and CSV keep the app's own viewer, as before.
        assertEquals(OpenRoute.VIEWER, ExternalDocs.route("a.pdf"))
        assertEquals(OpenRoute.VIEWER, ExternalDocs.route("a.PDF"))
        assertEquals(OpenRoute.VIEWER, ExternalDocs.route("a.csv"))
        assertEquals(OpenRoute.VIDEO, ExternalDocs.route("a.mp4"))
        for (n in listOf("a.html", "보고서.HTM")) assertEquals(n, OpenRoute.HTML, ExternalDocs.route(n))
        for (n in listOf("html", "a.html.txt", "a.xhtml", "a.css")) assertEquals(n, OpenRoute.VIEWER, ExternalDocs.route(n))
        assertEquals(OpenRoute.VIEWER, ExternalDocs.route("a.png"))
        assertEquals(OpenRoute.VIEWER, ExternalDocs.route("a.md"))
    }

    @Test
    fun cacheKeyFollowsVersion() {
        val k = ExternalDocs.cacheKey("E:\\d\\a.docx", 10, "2026-12-01T00:00:00Z")
        assertEquals(k, ExternalDocs.cacheKey("e:\\D\\A.docx", 10, "2026-12-01T00:00:00Z"))
        assertNotEquals(k, ExternalDocs.cacheKey("E:\\d\\a.docx", 11, "2026-12-01T00:00:00Z"))
        assertNotEquals(k, ExternalDocs.cacheKey("E:\\d\\a.docx", 10, "2026-12-02T00:00:00Z"))
        assertEquals(40, k.length)
    }

    @Test
    fun safeName() {
        assertEquals("a_b_.docx", ExternalDocs.safeName("a:b?.docx"))
        assertEquals("보고서 (1).hwp", ExternalDocs.safeName("보고서 (1).hwp"))
    }

    @Test
    fun evictsOldThenOverCap() {
        val day = 24L * 60 * 60 * 1000
        val now = 100 * day
        val items = listOf(
            ExternalDocs.Cached("old", 1, now - 8 * day),
            ExternalDocs.Cached("a", 60, now - 3 * day),
            ExternalDocs.Cached("b", 30, now - 2 * day),
            ExternalDocs.Cached("c", 30, now - day),
        )
        assertEquals(setOf("old"), ExternalDocs.evict(items, now, 7 * day, 200))
        assertEquals(setOf("old", "a"), ExternalDocs.evict(items, now, 7 * day, 100))
        assertEquals(setOf("old", "a", "b"), ExternalDocs.evict(items, now, 7 * day, 30))
        assertEquals(emptySet<String>(), ExternalDocs.evict(emptyList(), now))
    }
}
