package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FileListing
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.FileSearchResult
import com.neststudio.pocketshell.core.FileSort
import com.neststudio.pocketshell.core.ImageNav
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.PreviewKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesTest {

    @Test
    fun parsesListing() {
        val l = FileListing.parse(
            """{"path":"E:\\proj","entries":[{"name":"src","dir":true,"size":0,"modified":"2026-11-08T00:48:12.1190000Z"},
            {"name":"a.txt","dir":false,"size":12,"modified":"2026-11-08T00:48:12Z"}]}"""
        )
        assertEquals("E:\\proj", l.path)
        assertEquals(listOf("src", "a.txt"), l.entries.map { it.name })
        assertTrue(l.entries[0].dir)
        assertEquals(12L, l.entries[1].size)
    }

    @Test
    fun pathsStayInsideTheProjectFolder() {
        val root = "E:\\proj"
        assertEquals("E:\\proj\\src", PcPath.child(root, "src"))
        assertEquals("E:\\a.txt", PcPath.child("E:\\", "a.txt"))
        assertNull(PcPath.parentWithin(root, root))
        assertNull(PcPath.parentWithin("E:\\proj\\", root))
        assertEquals(root, PcPath.parentWithin("E:\\proj\\src", root))
        assertEquals("E:\\PROJ\\src", PcPath.parentWithin("E:\\PROJ\\src\\main", root)) // case of the path kept
        assertEquals("src\\main", PcPath.relative("E:\\proj\\src\\main", root))
        assertEquals("", PcPath.relative("E:\\proj", root))
        assertTrue(PcPath.inside("e:\\proj\\x", root))
        assertFalse(PcPath.inside("E:\\project2", root))
        assertEquals("E:\\", PcPath.parentWithin("E:\\proj", "E:\\"))
    }

    @Test
    fun previewKinds() {
        assertEquals(PreviewKind.TEXT, FilePreview.kind("Program.cs", 100))
        assertEquals(PreviewKind.TEXT, FilePreview.kind("Makefile", 100))
        assertEquals(PreviewKind.IMAGE, FilePreview.kind("shot.PNG", 5_000_000))
        assertEquals(PreviewKind.NONE, FilePreview.kind("app.exe", 100))
        assertEquals(PreviewKind.PDF, FilePreview.kind("manual.PDF", 5_000_000))
        assertEquals(PreviewKind.NONE, FilePreview.kind("scan.pdf", FilePreview.MAX_PDF_BYTES + 1))
        assertEquals(PreviewKind.NONE, FilePreview.kind("huge.log", FilePreview.MAX_TEXT_BYTES + 1))
        assertTrue(FilePreview.looksBinary(byteArrayOf(65, 0, 66)))
        assertFalse(FilePreview.looksBinary("abc".toByteArray()))
    }

    @Test
    fun decodesUtf8AndCp949() {
        assertEquals("한글", FilePreview.decodeText(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "한글".toByteArray()))
        assertEquals("한글", FilePreview.decodeText("한글".toByteArray(charset("x-windows-949"))))
        assertEquals("1.5 KB", FilePreview.humanSize(1536))
    }

    @Test
    fun progressTextShowsPercentOrBytes() {
        assertEquals("40% · 2.0 MB / 5.0 MB", FilePreview.progressText(2L shl 20, 5L shl 20))
        assertEquals("100% · 10 B / 10 B", FilePreview.progressText(10, 10))
        assertEquals("1.5 KB", FilePreview.progressText(1536, -1))
    }

    @Test
    fun videoFilesOpenInThePlayer() {
        assertTrue(FilePreview.isVideo("clip.mp4"))
        assertTrue(FilePreview.isVideo("Clip.MOV"))
        assertTrue(FilePreview.isVideo("a.b.webm"))
        assertTrue(FilePreview.isVideo("x.mkv"))
        assertFalse(FilePreview.isVideo("song.mp3"))
        assertFalse(FilePreview.isVideo("mp4"))
        assertFalse(FilePreview.isVideo("notes.txt"))
    }

    @Test
    fun contentPathEncodesThePcPath() {
        assertEquals(
            "/api/files/content?path=E%3A%5C%EB%8F%99%EC%98%81%EC%83%81%5Ca+b%26c.mp4",
            FilePreview.contentPath("E:\\동영상\\a b&c.mp4"),
        )
    }

    @Test
    fun imageNavKeepsOnlyPreviewableImagesInBrowserOrder() {
        val entries = listOf(
            FileEntry("img10.png", false, 10, "2026-01-03"),
            FileEntry("pics.jpg", true, 0, ""), // a folder named like an image
            FileEntry("img2.JPG", false, 30, "2026-01-01"),
            FileEntry("notes.txt", false, 5, "2026-01-05"),
            FileEntry("clip.mp4", false, 5, "2026-01-06"),
            FileEntry("huge.png", false, FilePreview.MAX_IMAGE_BYTES + 1, "2026-01-07"),
            FileEntry("a.webp", false, 20, "2026-01-02"),
        )
        assertEquals(listOf("a.webp", "img2.JPG", "img10.png"), ImageNav.images(entries, FileSort.NAME, false).map { it.name })
        assertEquals(listOf("img10.png", "img2.JPG", "a.webp"), ImageNav.images(entries, FileSort.NAME, true).map { it.name })
        assertEquals(listOf("img10.png", "a.webp", "img2.JPG"), ImageNav.images(entries, FileSort.MODIFIED, false).map { it.name })
        assertEquals(listOf("img2.JPG", "a.webp", "img10.png"), ImageNav.images(entries, FileSort.SIZE, false).map { it.name })
        assertTrue(ImageNav.images(emptyList(), FileSort.NAME, false).isEmpty())
    }

    @Test
    fun imageNavStepsStopAtTheEnds() {
        assertEquals(1, ImageNav.step(0, 1, 3))
        assertEquals(1, ImageNav.step(2, -1, 3))
        assertNull(ImageNav.step(0, -1, 3)) // first: no previous
        assertNull(ImageNav.step(2, 1, 3)) // last: no next, no wrap
        assertNull(ImageNav.step(0, 1, 1)) // a single image
        assertNull(ImageNav.step(-1, 1, 3)) // current file not in the list
        assertNull(ImageNav.step(0, 1, 0))
    }

    @Test
    fun parsesSubfolderSearchHitsAsRelativeNames() {
        val r = FileSearchResult.parse(
            """{"path":"E:\\p","hits":[{"name":"top.png","folder":"","size":3,"modified":"m"},
            {"name":"shot.png","folder":"docs\\img","size":5,"modified":"m"}],"more":true,"timedOut":false}"""
        )
        assertEquals(listOf("top.png", "docs\\img\\shot.png"), r.hits.map { it.name })
        assertTrue(r.more)
        assertFalse(r.timedOut)
        assertEquals(5L, r.hits[1].size)
        assertFalse(r.hits[1].dir)
        assertEquals("E:\\p\\docs\\img\\shot.png", PcPath.child("E:\\p", r.hits[1].name))
        assertEquals("docs\\img", FileSearchResult.folderOf(r.hits[1].name))
        assertEquals("", FileSearchResult.folderOf("top.png"))
        assertTrue(FileSearchResult.parse("{}").hits.isEmpty())
    }
}
