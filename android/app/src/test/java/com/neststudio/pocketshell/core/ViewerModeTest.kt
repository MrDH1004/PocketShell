package com.neststudio.pocketshell.core

import com.neststudio.pocketshell.core.ViewerMode.Back
import com.neststudio.pocketshell.core.ViewerMode.Button
import com.neststudio.pocketshell.core.ViewerMode.Mode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ViewerModeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun pencilAndEye() {
        val m = ViewerMode(markdown = true)
        assertEquals(Mode.RENDERED, m.mode)
        assertEquals(listOf(Button.EDIT, Button.SOURCE), m.buttons(canEdit = true))
        m.edit()
        assertEquals(listOf(Button.VIEW, Button.SAVE), m.buttons(canEdit = true))
        m.view()
        assertEquals(Mode.RENDERED, m.mode)
        // Also from the text of a markdown file the eye leads to the page.
        m.toggleSource(); assertEquals(Mode.TEXT, m.mode)
        assertEquals(listOf(Button.EDIT, Button.RENDERED), m.buttons(canEdit = true))
        m.edit(); m.toggleSource(); assertEquals(Mode.EDIT, m.mode)
        m.view(); assertEquals(Mode.RENDERED, m.mode)
    }

    @Test fun backGoesToTheViewFirstAndAsksOnlyWhenLeaving() {
        for (md in listOf(true, false)) {
            val m = ViewerMode(md)
            assertEquals(Back.CLOSE, m.back(dirty = false))
            m.edit()
            assertFalse(m.unsavedBar(dirty = true))
            assertEquals(Back.VIEW, m.back(dirty = true))
            assertEquals(if (md) Mode.RENDERED else Mode.TEXT, m.mode)
            assertTrue(m.unsavedBar(dirty = true))
            assertFalse(m.unsavedBar(dirty = false))
            assertEquals(Back.ASK, m.back(dirty = true))
            m.edit()
            assertEquals(Back.VIEW, m.back(dirty = false))
            assertEquals(Back.CLOSE, m.back(dirty = false))
        }
    }

    @Test fun otherTextFiles() {
        val m = ViewerMode(markdown = false, start = Mode.RENDERED)
        assertEquals(Mode.TEXT, m.mode)
        m.toggleSource(); assertEquals(Mode.TEXT, m.mode)
        assertEquals(listOf(Button.EDIT), m.buttons(canEdit = true))
        assertTrue(m.buttons(canEdit = false).isEmpty())
    }

    @Test fun draftsComeBackWithTheVersionTheyAreBasedOn() {
        val d = EditDrafts(tmp.root.resolve("drafts"))
        assertNull(d.read("k"))
        assertTrue(d.write("k", "a\r\n".toByteArray(), "한글\n"))
        assertTrue(d.write("k", "a\r\n".toByteArray(), "한글 2\n"))
        val r = d.read("k")!!
        assertArrayEquals("a\r\n".toByteArray(), r.base)
        assertEquals("한글 2\n", r.text)
        d.purge(System.currentTimeMillis())
        assertTrue(d.read("k") != null)
        d.purge(System.currentTimeMillis() + 8L * 24 * 3600 * 1000)
        assertNull(d.read("k"))
        d.write("k", ByteArray(0), ""); d.delete("k"); assertNull(d.read("k"))
    }
}
