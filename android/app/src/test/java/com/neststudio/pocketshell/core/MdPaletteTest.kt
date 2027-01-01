package com.neststudio.pocketshell.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MdPaletteTest {
    private fun ok(name: String, fore: Int, back: Int) {
        val c = MdPalette.contrast(fore, back)
        println("%-28s #%06X on #%06X  %.1f".format(name, fore and 0xFFFFFF, back and 0xFFFFFF, c))
        assertTrue("$name $c", c >= MdPalette.MIN)
    }

    @Test fun everyTextColorIsReadable() {
        for (l in 1..6) { ok("h$l", MdPalette.heading(l), MdPalette.PAGE) }
        ok("text", MdPalette.TEXT, MdPalette.PAGE); ok("muted", MdPalette.MUTED, MdPalette.PAGE); ok("quote", MdPalette.QUOTE, MdPalette.PAGE)
        for (b in listOf(MdPalette.PAGE, MdPalette.CODE_BLOCK, MdPalette.INLINE)) ok("link", MdPalette.LINK, b)
        ok("inline code", MdPalette.INLINE_CODE, MdPalette.INLINE); ok("kbd", MdPalette.KBD, MdPalette.INLINE)
        ok("table head", MdPalette.TEXT, MdPalette.INLINE); ok("mark", -1, MdPalette.MARK_BACK); ok("marker", MdPalette.MARKER, MdPalette.PAGE)
        for (c in Callout.entries) ok("callout $c", MdPalette.calloutTitle(c), MdPalette.PAGE)
        for (k in CodeToken.Kind.entries) { ok("code $k", MdPalette.of(k), MdPalette.background(k) ?: MdPalette.CODE_BLOCK); ok("source $k", MdPalette.of(k), MdPalette.PAGE) }
    }

    @Test fun cssColors() {
        assertEquals(0xFFFF0000.toInt(), MdPalette.parse(" Red "))
        assertEquals(0xFFAABBCC.toInt(), MdPalette.parse("#abc"))
        assertEquals(0xFF0969DA.toInt(), MdPalette.parse("#0969DA"))
        assertEquals(0xFF010203.toInt(), MdPalette.parse("rgba(1, 2,3, .5)"))
        for (bad in listOf("", "#12", "#ggg", "var(--x)", "inherit")) assertNull(bad, MdPalette.parse(bad))
    }

    @Test fun documentColorsAreLiftedUntilReadable() {
        for (c in listOf("blue", "navy", "black", "red", "purple", "#333", "white")) {
            val v = MdPalette.parse(c)!!
            assertTrue(c, MdPalette.contrast(MdPalette.readable(v, MdPalette.PAGE), MdPalette.PAGE) >= 4.5)
            assertTrue(c, MdPalette.contrast(MdPalette.readable(v, 0xFFFFFF00.toInt()), 0xFFFFFF00.toInt()) >= 4.5)
        }
        assertEquals(0xFFFFA500.toInt(), MdPalette.readable(0xFFFFA500.toInt(), MdPalette.PAGE))
    }
}
