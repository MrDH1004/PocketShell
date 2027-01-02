package com.neststudio.pocketshell.ui

import com.neststudio.pocketshell.core.ScreenLinks
import com.neststudio.pocketshell.core.TerminalLinks
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.WcWidth
import com.termux.view.TerminalLinkRanges

/**
 * Which cells of the terminal are web addresses and, with [files], file paths ([ScreenLinks]): asked at every draw to paint them blue, and by taps
 * and long presses. Looked up again only when the text shown (and [CONTEXT] rows around it) changed.
 */
class TerminalLinkMarker(private val files: () -> Boolean) : TerminalLinkRanges {
    private var key = 0L
    private var keyTop = Int.MIN_VALUE
    private var from = 0
    private var links: List<ScreenLinks.ScreenLink> = emptyList()
    private var ranges: Array<IntArray?>? = null

    override fun of(emulator: TerminalEmulator, topRow: Int): Array<IntArray?>? {
        update(emulator, topRow)
        return ranges
    }

    /** The whole link at column [col] of [row] (rows as the emulator counts them: negative = history). */
    fun at(emulator: TerminalEmulator, topRow: Int, row: Int, col: Int): TerminalLinks.Link? {
        update(emulator, topRow)
        for (l in links) l.pieces.indexOfFirst { it.row == row - from && col >= it.start && col < it.end }.let { if (it >= 0) return l.link(it) }
        return null
    }

    /** The only link on [row], or null (none, or several). */
    fun onlyOn(emulator: TerminalEmulator, topRow: Int, row: Int): TerminalLinks.Link? {
        update(emulator, topRow)
        return links.filter { l -> l.pieces.any { it.row == row - from } }.singleOrNull()?.let { l -> l.link(l.pieces.indexOfFirst { it.row == row - from }) }
    }

    /** The file paths shown above column [col] of [row], nearest first, as far back as [ABOVE] rows. */
    fun above(emu: TerminalEmulator, row: Int, col: Int): List<String> {
        val first = maxOf(-emu.screen.activeTranscriptRows, row - ABOVE)
        return ScreenLinks.above((first..row).map { rowOf(emu, it) }, emu.mColumns, row - first, col, { WcWidth.width(it) }, ::detect)
    }

    private fun rowOf(emu: TerminalEmulator, r: Int): ScreenLinks.Row {
        val line = emu.screen.allocateFullLineIfNecessary(emu.screen.externalToInternalRow(r))
        return ScreenLinks.Row(String(line.mText, 0, line.spaceUsed), emu.screen.getLineWrap(r))
    }

    private fun update(emu: TerminalEmulator, topRow: Int) {
        val screen = emu.screen
        val first = maxOf(-screen.activeTranscriptRows, topRow - CONTEXT)
        val last = minOf(emu.mRows - 1, topRow + emu.mRows - 1 + CONTEXT)
        var hash = 31L * first + emu.mColumns
        var any = false
        for (r in first..last) {
            val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(r))
            val text = line.mText
            val used = line.spaceUsed
            for (i in 0 until used) {
                val c = text[i]
                hash = hash * 1000003 + c.code
                if (c == ':' || c == '\\' || c == '/' || c == '.') any = true
            }
            hash = hash * 31 + if (screen.getLineWrap(r)) 1 else 2
        }
        if (hash == key && topRow == keyTop) return
        key = hash
        keyTop = topRow
        from = first
        links = emptyList()
        ranges = null
        if (!any) return
        links = ScreenLinks.find(
            (first..last).map { rowOf(emu, it) },
            emu.mColumns,
            { WcWidth.width(it) },
            topRow - first..topRow - first + emu.mRows - 1,
            ::detect,
        )
        if (links.isEmpty()) return
        val out = arrayOfNulls<IntArray>(emu.mRows)
        for (l in links) for (p in l.pieces) {
            val row = p.row + first - topRow
            if (row in out.indices) out[row] = (out[row] ?: IntArray(0)) + intArrayOf(p.start, p.end)
        }
        ranges = out
    }

    /** Lines looked at lately: while scrolling nearly all of them were on screen a moment ago. */
    private val known = object : LinkedHashMap<String, List<TerminalLinks.Link>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<TerminalLinks.Link>>?) = size > REMEMBERED
    }

    private fun detect(line: String): List<TerminalLinks.Link> = known.getOrPut(line) { if (files()) TerminalLinks.all(line) else TerminalLinks.web(line) }

    private companion object {
        const val REMEMBERED = 1000

        /** Rows above and below the shown ones that may hold the rest of an address. */
        const val CONTEXT = 20

        const val ABOVE = 300
    }
}
