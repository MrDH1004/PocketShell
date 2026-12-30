package com.neststudio.pocketshell.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.TerminalLinks
import io.noties.markwon.ext.tables.TableRowSpan

/**
 * Web addresses in the app's text views (chats, previews, terminal text): blue and underlined, a tap opens, a long
 * press offers 열기 / 복사. The terminal itself paints its own ([TerminalLinkMarker]) and shares [menu].
 */
object WebLinks {
    /** A web address in a text; what a tap does is up to [touch]. */
    class Span(val url: String, private val color: Int) : ClickableSpan() {
        override fun onClick(widget: View) = Unit
        override fun updateDrawState(ds: TextPaint) {
            ds.color = color
            ds.isUnderlineText = true
        }
    }

    fun color(context: Context) = ContextCompat.getColor(context, R.color.web_link)

    /** [text] with its addresses marked; the same object when it has none. */
    fun mark(context: Context, text: String): CharSequence {
        val links = TerminalLinks.web(text)
        return if (links.isEmpty()) text else SpannableString(text).also { add(context, it, links) }
    }

    fun add(context: Context, text: Spannable, links: List<TerminalLinks.Link>) {
        val color = color(context)
        for (l in links) text.setSpan(Span(l.url, color), l.start, l.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /**
     * [add] for the text [tv] shows inside [scroll]. With very many addresses (a long log) only the ones near the
     * shown lines are marked, and again after scrolling: tens of thousands of spans would block the screen.
     */
    fun addShown(tv: TextView, scroll: View, links: List<TerminalLinks.Link>) {
        val text = tv.text as? Spannable ?: return
        scroll.setOnScrollChangeListener(null)
        if (links.size <= MANY) return add(tv.context, text, links)
        var from = 0
        var to = -1 // lines marked now
        fun mark() {
            val layout = tv.layout ?: return
            if (tv.text !== text) return
            val first = layout.getLineForVertical(scroll.scrollY)
            val last = layout.getLineForVertical(scroll.scrollY + scroll.height)
            if (first >= from && last <= to) return
            for (s in text.getSpans(0, text.length, Span::class.java)) text.removeSpan(s)
            from = maxOf(0, first - AROUND)
            to = minOf(layout.lineCount - 1, last + AROUND)
            val start = layout.getLineStart(from)
            val end = layout.getLineEnd(to)
            val i = links.binarySearch { it.start.compareTo(start) }.let { if (it < 0) -it - 1 else it }
            // A line's end is the next one's start; an address cut by the first line belongs to the lines before.
            add(tv.context, text, links.subList(i, links.size).asSequence().takeWhile { it.end <= end }.toList())
            if (to == layout.lineCount - 1) to = Int.MAX_VALUE
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> mark() }
        tv.post { mark() }
    }

    const val MANY = 3000
    private const val AROUND = 150

    /** Marks the addresses of rendered markdown that are not links yet, and repaints the ones that are. */
    fun addToMarkdown(context: Context, text: Spannable) {
        val color = color(context)
        for (s in text.getSpans(0, text.length, URLSpan::class.java)) {
            if (!TerminalLinks.isWeb(s.url)) continue
            val start = text.getSpanStart(s)
            val end = text.getSpanEnd(s)
            text.removeSpan(s)
            text.setSpan(Span(s.url, color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        add(context, text, TerminalLinks.web(text.toString()).filter { text.getSpans(it.start, it.end, ClickableSpan::class.java).isEmpty() })
    }

    /**
     * Taps and long presses on the links of [tv]: a web address goes to [open] or the menu, any other link is clicked.
     * Presses elsewhere are the view's own ([longClick], or text selection when that is null).
     */
    @SuppressLint("ClickableViewAccessibility") // the view's own clicks are left to it
    fun touch(tv: TextView, open: (String) -> Unit, longClick: (() -> Unit)? = null) {
        var down: ClickableSpan? = null
        var x = 0f
        var y = 0f
        val slop = ViewConfiguration.get(tv.context).scaledTouchSlop
        tv.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x = e.x; y = e.y; down = at(tv, x, y) }
                MotionEvent.ACTION_MOVE -> if (kotlin.math.hypot(e.x - x, e.y - y) > slop) down = null
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> down = null
                MotionEvent.ACTION_UP -> {
                    val link = down
                    down = null
                    // With text selected a tap only ends the selection.
                    if (link != null && !tv.hasSelection() && e.eventTime - e.downTime < ViewConfiguration.getLongPressTimeout()) {
                        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                        v.onTouchEvent(cancel)
                        cancel.recycle()
                        val url = webUrl(link)
                        if (url != null) open(url) else link.onClick(v)
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }
        tv.setOnLongClickListener {
            val url = down?.let(::webUrl)
            down = null
            when {
                url != null -> { menu(tv.context, url, open = open); true }
                longClick != null -> { longClick(); true }
                else -> false
            }
        }
    }

    /** 열기 / 복사 for [link], the same on every screen. */
    fun menu(context: Context, link: String, copyLabel: Int = R.string.link_copy, open: (String) -> Unit) {
        if ((context as? Activity)?.isFinishing == true) return
        AlertDialog.Builder(context)
            .setTitle(link)
            .setItems(arrayOf(context.getString(R.string.term_link_open), context.getString(copyLabel))) { _, which ->
                if (which == 0) open(link) else copy(context, link)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun copy(context: Context, link: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("url", link))
        Toast.makeText(context, R.string.term_link_copied, Toast.LENGTH_SHORT).show()
    }

    private fun webUrl(s: ClickableSpan): String? = when (s) {
        is Span -> s.url
        is URLSpan -> s.url?.takeIf(TerminalLinks::isWeb)
        else -> null
    }

    private fun at(tv: TextView, x: Float, y: Float): ClickableSpan? {
        val layout = tv.layout ?: return null
        val px = x - tv.totalPaddingLeft + tv.scrollX
        val py = (y - tv.totalPaddingTop + tv.scrollY).toInt()
        val text = tv.text as? Spanned ?: return null
        if (py < 0 || py >= layout.height) return null
        val line = layout.getLineForVertical(py)
        val row = text.getSpans(layout.getLineStart(line), layout.getLineEnd(line), TableRowSpan::class.java).firstOrNull()
        if (row == null) return at(layout, text, line, px)
        // A markdown preview's table row is one drawn piece with a layout per cell.
        val cell = row.findLayoutForHorizontalOffset(px.toInt()) ?: return null
        // Where TableRowSpan draws a cell: its default padding (4dp), plus a quarter of the row's spare height.
        val pad = 4 * tv.resources.displayMetrics.density
        val top = layout.getLineTop(line) + pad + (layout.getLineBottom(line) - layout.getLineTop(line) - cell.height) / 4
        val inCell = (py - top).toInt()
        if (inCell < 0 || inCell >= cell.height) return null
        return at(cell, cell.text as? Spanned ?: return null, cell.getLineForVertical(inCell), px % row.cellWidth() - pad)
    }

    private fun at(layout: Layout, text: Spanned, line: Int, px: Float): ClickableSpan? {
        if (px < layout.getLineLeft(line) || px > layout.getLineRight(line)) return null
        val off = layout.getOffsetForHorizontal(line, px)
        return text.getSpans(off, off, ClickableSpan::class.java).firstOrNull()
    }
}
