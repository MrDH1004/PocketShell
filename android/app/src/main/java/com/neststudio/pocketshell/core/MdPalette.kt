package com.neststudio.pocketshell.core

import kotlin.math.pow

/**
 * Colors of rendered markdown and code (DESIGN §8.1, where each one's source is listed). Mostly GitHub's dark theme
 * (Primer "prettylights", github-markdown-css, MIT). Everything that is text has a contrast of 4.5:1 or more on the
 * surfaces it is used on (MdPaletteTest), and no meaning rests on color alone: headings differ in size, links are
 * underlined, callouts carry their name, diff lines their + / -.
 */
object MdPalette {
    /** Surfaces: page, code block, inline code and table head (ink_0, ink_1, ink_3). */
    const val PAGE = 0xFF0E1013.toInt()
    const val CODE_BLOCK = 0xFF15181D.toInt()
    const val INLINE = 0xFF232830.toInt()

    const val TEXT = 0xFFE7E9EC.toInt()
    const val MUTED = 0xFF9198A1.toInt()
    const val QUOTE = 0xFFA3A9B2.toInt()
    const val LINK = 0xFF6CB4FF.toInt()
    const val INLINE_CODE = 0xFFFFA657.toInt()
    const val MARKER = 0xFFF2CC60.toInt()
    const val DONE = 0xFF3FB950.toInt()
    const val KBD = 0xFFF0F6FC.toInt()
    const val MARK_BACK = 0xFF6B4E0A.toInt()
    const val RULE = 0xFF3D444D.toInt()

    private val HEADINGS = intArrayOf(
        0xFF79C0FF.toInt(), 0xFFD2A8FF.toInt(), 0xFF7EE787.toInt(), 0xFFF2CC60.toInt(), 0xFFA5D6FF.toInt(), MUTED,
    )

    fun heading(level: Int): Int = HEADINGS[(level - 1).coerceIn(0, HEADINGS.size - 1)]

    fun of(kind: CodeToken.Kind): Int = when (kind) {
        CodeToken.Kind.KEYWORD -> 0xFFFF7B72.toInt()
        CodeToken.Kind.STRING -> 0xFFA5D6FF.toInt()
        CodeToken.Kind.COMMENT -> MUTED
        CodeToken.Kind.NUMBER, CodeToken.Kind.CONSTANT, CodeToken.Kind.PROPERTY -> 0xFF79C0FF.toInt()
        CodeToken.Kind.FUNCTION, CodeToken.Kind.META -> 0xFFD2A8FF.toInt()
        CodeToken.Kind.TYPE, CodeToken.Kind.VARIABLE, CodeToken.Kind.CODE -> 0xFFFFA657.toInt()
        CodeToken.Kind.TAG -> 0xFF7EE787.toInt()
        CodeToken.Kind.ADDED -> 0xFFAFF5B4.toInt()
        CodeToken.Kind.REMOVED -> 0xFFFFDCD7.toInt()
        CodeToken.Kind.HEADING -> 0xFF79C0FF.toInt()
        CodeToken.Kind.LINK -> LINK
        CodeToken.Kind.MARKER -> MARKER
    }

    fun calloutTitle(kind: Callout): Int = when (kind) {
        Callout.NOTE -> 0xFF4493F8.toInt()
        Callout.TIP -> 0xFF3FB950.toInt()
        Callout.IMPORTANT -> 0xFFAB7DF8.toInt()
        Callout.WARNING -> 0xFFD29922.toInt()
        Callout.CAUTION -> 0xFFF85149.toInt()
    }

    fun calloutBar(kind: Callout): Int = when (kind) {
        Callout.NOTE -> 0xFF1F6FEB.toInt()
        Callout.TIP -> 0xFF238636.toInt()
        Callout.IMPORTANT -> 0xFF8957E5.toInt()
        Callout.WARNING -> 0xFF9E6A03.toInt()
        Callout.CAUTION -> 0xFFDA3633.toInt()
    }

    /** Background of a whole diff line, or null. */
    fun background(kind: CodeToken.Kind): Int? = when (kind) {
        CodeToken.Kind.ADDED -> 0xFF033A16.toInt()
        CodeToken.Kind.REMOVED -> 0xFF67060C.toInt()
        else -> null
    }

    /** WCAG contrast of two opaque colors, 1..21. */
    fun contrast(a: Int, b: Int): Double {
        val x = luminance(a)
        val y = luminance(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    private fun luminance(c: Int): Double {
        fun ch(v: Int): Double = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * ch(c shr 16 and 255) + 0.7152 * ch(c shr 8 and 255) + 0.0722 * ch(c and 255)
    }

    /** [color] (one a document asked for) mixed with white or black until it can be read on [back]. */
    fun readable(color: Int, back: Int): Int {
        if (contrast(color, back) >= MIN) return color
        val to = if (contrast(-1, back) >= contrast(0xFF000000.toInt(), back)) 255 else 0
        for (step in 1..20) {
            fun mix(shift: Int): Int = (color shr shift and 255).let { it + (to - it) * step / 20 }
            val c = 0xFF shl 24 or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
            if (contrast(c, back) >= MIN) return c
        }
        return if (to == 255) -1 else 0xFF000000.toInt()
    }

    const val MIN = 4.5

    private val NAMED = mapOf(
        "black" to 0x000000, "white" to 0xFFFFFF, "red" to 0xFF0000, "green" to 0x008000, "blue" to 0x0000FF, "yellow" to 0xFFFF00,
        "orange" to 0xFFA500, "purple" to 0x800080, "gray" to 0x808080, "grey" to 0x808080, "silver" to 0xC0C0C0, "pink" to 0xFFC0CB,
        "brown" to 0xA52A2A, "cyan" to 0x00FFFF, "aqua" to 0x00FFFF, "magenta" to 0xFF00FF, "fuchsia" to 0xFF00FF, "lime" to 0x00FF00,
        "navy" to 0x000080, "teal" to 0x008080, "olive" to 0x808000, "maroon" to 0x800000, "gold" to 0xFFD700, "crimson" to 0xDC143C,
        "tomato" to 0xFF6347, "coral" to 0xFF7F50, "salmon" to 0xFA8072, "violet" to 0xEE82EE, "indigo" to 0x4B0082,
        "skyblue" to 0x87CEEB, "royalblue" to 0x4169E1, "dodgerblue" to 0x1E90FF, "darkred" to 0x8B0000, "darkgreen" to 0x006400,
        "darkblue" to 0x00008B, "darkorange" to 0xFF8C00, "lightgray" to 0xD3D3D3, "lightgrey" to 0xD3D3D3, "darkgray" to 0xA9A9A9,
        "lightgreen" to 0x90EE90, "lightblue" to 0xADD8E6, "limegreen" to 0x32CD32, "forestgreen" to 0x228B22, "firebrick" to 0xB22222,
    )
    private val HEX = Regex("#([0-9a-f]{3,4}|[0-9a-f]{6}|[0-9a-f]{8})")
    private val RGB = Regex("""rgba?\(\s*(\d{1,3})\s*[, ]\s*(\d{1,3})\s*[, ]\s*(\d{1,3}).*""")

    /** A CSS color (`#f00`, `#ff0000`, `rgb(..)`, a common name), opaque; null for anything else. */
    fun parse(css: String): Int? {
        val s = css.trim().lowercase().removeSuffix("!important").trim()
        NAMED[s]?.let { return 0xFF shl 24 or it }
        HEX.matchEntire(s)?.groupValues?.get(1)?.let { h ->
            val six = if (h.length <= 4) h.take(3).map { "$it$it" }.joinToString("") else h.take(6)
            return 0xFF shl 24 or six.toInt(16)
        }
        return RGB.matchEntire(s)?.let { m ->
            val (r, g, b) = m.groupValues.drop(1).map { it.toInt().coerceAtMost(255) }
            0xFF shl 24 or (r shl 16) or (g shl 8) or b
        }
    }
}
