package com.neststudio.pocketshell.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.Callout
import com.neststudio.pocketshell.core.CalloutTitle
import com.neststudio.pocketshell.core.CodeHighlight
import com.neststudio.pocketshell.core.MdDoc
import com.neststudio.pocketshell.core.MdHtml
import com.neststudio.pocketshell.core.MdPalette
import com.neststudio.pocketshell.core.MdTag
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonPlugin
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.core.CorePlugin
import io.noties.markwon.core.CoreProps
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.core.spans.CodeSpan
import io.noties.markwon.core.spans.HeadingSpan
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tables.TableRowSpan
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList

/** A link inside the document: a heading (`#name`), a footnote (`fn:1`) and its first mention (`ref:1`). */
class MdJump(val key: String, private val go: (String) -> Unit) : ClickableSpan() {
    override fun onClick(widget: View) = go(key)
    override fun updateDrawState(ds: TextPaint) {
        ds.color = MdPalette.LINK
        ds.isUnderlineText = true
    }
}

/**
 * Blocks of a markdown file as styled text (DESIGN §8.1): Markwon with the viewer's colors, plus callouts, task boxes,
 * the usual HTML tags, footnotes and links within the document. One thread at a time (the viewer's build).
 */
class MdRender(private val context: Context, private val doc: MdDoc, private val filePaths: Boolean, private val mono: Typeface, private val jump: (String) -> Unit) {
    private val density = context.resources.displayMetrics.density
    /** Names the last [render] gives its place: `<a id>`, footnotes. */
    val anchors = ArrayList<String>()
    /** A task box and the blank after it, in body text. */
    private val boxWidth = TextPaint().run {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, MdView.BODY_SP, context.resources.displayMetrics)
        (textSize * BOX).toInt() + measureText(" ").toInt()
    }
    private val html = Html()
    private var nestedTable = false

    private val markwon: Markwon = Markwon.builder(context)
        .usePlugin(TablePlugin.create { t ->
            t.tableBorderColor(MdPalette.RULE).tableBorderWidth(1).tableHeaderRowBackgroundColor(MdPalette.INLINE)
                .tableEvenRowBackgroundColor(MdPalette.CODE_BLOCK).tableOddRowBackgroundColor(0)
        })
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureTheme(builder: MarkwonTheme.Builder) {
                builder.headingTextSizeMultipliers(HEADING_SCALE)
                    .headingTypeface(Typeface.DEFAULT_BOLD)
                    .headingBreakHeight(dp(1))
                    .headingBreakColor(MdPalette.RULE)
                    .blockMargin(dp(20))
                    .bulletWidth(dp(6))
                    .listItemColor(MdPalette.MARKER)
                    .blockQuoteColor(MdPalette.RULE)
                    .blockQuoteWidth(dp(4))
                    .codeTypeface(mono)
                    .codeTextColor(MdPalette.INLINE_CODE)
                    .codeBackgroundColor(MdPalette.INLINE)
                    .codeBlockTypeface(mono)
                    .codeBlockTextColor(MdPalette.TEXT)
                    .codeBlockBackgroundColor(MdPalette.CODE_BLOCK)
                    .codeBlockMargin(dp(10))
                    .linkColor(MdPalette.LINK)
                    .thematicBreakColor(MdPalette.RULE)
                    .thematicBreakHeight(dp(2))
            }

            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.syntaxHighlight { info, code ->
                    SpannableString(code).also { CodeColors.add(it, CodeHighlight.tokens(code, MdDoc.lang(info))) }
                }
            }

            override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
                builder.appendFactory(Heading::class.java) { _, props -> ForegroundColorSpan(MdPalette.heading(CoreProps.HEADING_LEVEL.require(props))) }
                builder.appendFactory(Strikethrough::class.java) { _, _ -> ForegroundColorSpan(MdPalette.MUTED) }
                builder.appendFactory(BlockQuote::class.java) { _, _ -> ForegroundColorSpan(MdPalette.QUOTE) }
            }

            // A table inside a list or quote is drawn by Markwon: its cells cannot be reached afterwards, so their links are marked now.
            override fun configure(registry: MarkwonPlugin.Registry) {
                registry.require(CorePlugin::class.java) { core ->
                    core.addOnTextAddedListener { visitor, text, start -> if (nestedTable) markLinks(visitor, text, start) }
                }
            }

            override fun configureVisitor(builder: MarkwonVisitor.Builder) {
                builder.on(Code::class.java) { v, code ->
                    val start = v.length()
                    v.builder().append('\u00a0').append(code.literal).append('\u00a0')
                    v.setSpansForNodeOptional(code, start)
                    if (nestedTable) markLinks(v, code.literal, start + 1)
                }
                builder.on(ListItem::class.java, ::listItem)
                builder.on(CalloutTitle::class.java) { v, title ->
                    val kind = doc.callouts[title.parent] ?: return@on
                    val start = v.length()
                    v.visitChildren(title)
                    if (v.length() == start) v.builder().append(context.getString(label(kind)))
                    v.builder().setSpan(ForegroundColorSpan(titleColor(kind)), start, v.length())
                    v.builder().setSpan(StyleSpan(Typeface.BOLD), start, v.length())
                    if (v.hasNext(title)) v.ensureNewLine()
                }
                builder.on(BlockQuote::class.java) { v, quote ->
                    v.blockStart(quote)
                    val start = v.length()
                    v.visitChildren(quote)
                    val kind = doc.callouts[quote]
                    if (kind == null) v.setSpansForNodeOptional(quote, start) else v.builder().setSpan(Bar(barColor(kind)), start, v.length())
                    v.blockEnd(quote)
                }
                builder.on(Image::class.java) { v, image -> image(v, image.destination, MdDoc.text(image)) }
                builder.on(HtmlInline::class.java) { v, h ->
                    val t = MdHtml.tag(h.literal)
                    if (t != null) html.tag(v, t, h.literal) else if (!h.literal.startsWith("<!")) v.builder().append(h.literal)
                }
                builder.on(HtmlBlock::class.java) { v, h ->
                    v.blockStart(h)
                    MdHtml.walk(h.literal, { t, raw -> html.tag(v, t, raw) }) { text ->
                        val atStart = v.length() == 0 || v.builder().lastChar() == '\n'
                        v.builder().append(if (atStart && !html.inPre) text.trimStart() else text)
                    }
                    v.blockEnd(h)
                }
            }
        })
        .build()

    private fun listItem(v: MarkwonVisitor, item: ListItem) {
        val start = v.length()
        val done = doc.tasks[item]
        if (done != null) {
            v.builder().append(if (done) "☑ " else "☐ ")
            v.builder().setSpan(Box(done), start, start + 1)
        }
        v.visitChildren(item)
        if (done != null) {
            v.builder().setSpan(LeadingMarginSpan.Standard(dp(2), dp(2) + boxWidth), start, v.length())
        } else {
            val parent = item.parent
            if (parent is OrderedList) {
                CoreProps.LIST_ITEM_TYPE.set(v.renderProps(), CoreProps.ListItemType.ORDERED)
                var number = parent.startNumber
                var p = item.previous
                while (p != null) { number++; p = p.previous }
                CoreProps.ORDERED_LIST_ITEM_NUMBER.set(v.renderProps(), number)
            } else {
                CoreProps.LIST_ITEM_TYPE.set(v.renderProps(), CoreProps.ListItemType.BULLET)
                var level = 0
                var p: Node? = parent?.parent
                while (p != null) { if (p is ListItem) level++; p = p.parent }
                CoreProps.BULLET_LIST_ITEM_LEVEL.set(v.renderProps(), level)
            }
            v.setSpansForNodeOptional(item, start)
        }
        if (v.hasNext(item)) v.ensureNewLine()
    }

    /** No pictures are loaded: a name that opens them. */
    private fun image(v: MarkwonVisitor, target: String?, alt: String) {
        val start = v.length()
        v.builder().append(context.getString(R.string.md_image, alt.ifBlank { target.orEmpty().substringAfterLast('/').substringBefore('?') }))
        // Inside a link ([![badge](..)](..)) the link around it wins.
        if (!target.isNullOrBlank() && !target.startsWith("data:")) v.builder().setSpan(URLSpan(target), start, v.length())
        v.builder().setSpan(StyleSpan(Typeface.ITALIC), start, v.length())
    }

    private fun markLinks(v: MarkwonVisitor, text: String, start: Int) {
        for (l in WebLinks.find(text, filePaths)) v.builder().setSpan(WebLinks.Span(l, MdPalette.LINK), start + l.start, start + l.end)
    }

    /** [node] as text with its links marked; empty when there is nothing to show (a comment, a closing `</details>`). */
    fun render(node: Node): SpannableStringBuilder {
        anchors.clear()
        html.reset()
        nestedTable = holdsTable(node)
        val s = SpannableStringBuilder(markwon.render(node))
        var end = s.length
        while (end > 0 && s[end - 1] in " \t\r\n") end-- // not the no-break space that ends inline code
        if (end < s.length) s.delete(end, s.length)
        var start = 0
        while (start < s.length && s[start] == '\n') start++
        if (start > 0) s.delete(0, start)
        for (u in s.getSpans(0, s.length, URLSpan::class.java)) {
            val key = u.url?.takeIf { it.startsWith("#") && it.length > 1 } ?: continue
            s.setSpan(MdJump(java.net.URLDecoder.decode(key.replace("+", "%2B").replace(BAD_PERCENT, "%25"), "UTF-8").lowercase(), jump), s.getSpanStart(u), s.getSpanEnd(u), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.removeSpan(u)
        }
        footnotes(s)
        WebLinks.addToMarkdown(context, s, filePaths)
        return s
    }

    /** What a plain text (a table cell without marks) needs. */
    fun plain(text: String): CharSequence = WebLinks.mark(context, text, filePaths)

    /** Shows [text] in [tv] (number widths and nested tables need the view). */
    fun into(tv: TextView, text: Spanned) = markwon.setParsedMarkdown(tv, text)

    private fun holdsTable(n: Node): Boolean {
        if (n is TableBlock) return true
        if (n !is BlockQuote && n !is ListItem && n !is BulletList && n !is OrderedList) return false
        return MdDoc.children(n).any(::holdsTable)
    }

    private fun footnotes(s: SpannableStringBuilder) {
        if (!s.contains("[^")) return
        // From the end, so the places before stay right.
        for (m in FOOTNOTE.findAll(s).toList().asReversed()) {
            val from = m.range.first
            val to = m.range.last + 1
            if (s.getSpans(from, to, CodeSpan::class.java).isNotEmpty() || s.getSpans(from, to, TableRowSpan::class.java).isNotEmpty()) continue
            val name = m.groupValues[1]
            val note = (from == 0 || s[from - 1] == '\n') && to < s.length && s[to] == ':'
            if (note) s.delete(to, to + 1)
            s.replace(from, to, "[$name]")
            val end = from + name.length + 2
            s.setSpan(MdJump(if (note) "ref:$name" else "fn:$name", jump), from, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (!note) {
                s.setSpan(SuperscriptSpan(), from, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                s.setSpan(RelativeSizeSpan(0.75f), from, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            anchors += if (note) "fn:$name" else "ref:$name"
        }
    }

    /** The open HTML tags of the block being rendered. */
    private inner class Html {
        private inner class Open(val tag: MdTag, val start: Int)
        private val open = ArrayList<Open>()
        val inPre get() = open.any { it.tag.name == "pre" }

        fun reset() = open.clear()

        fun tag(v: MarkwonVisitor, t: MdTag, raw: String) {
            if (!MdHtml.isKnown(t)) {
                val at = v.length()
                v.builder().append(raw)
                v.builder().setSpan(ForegroundColorSpan(MdPalette.of(com.neststudio.pocketshell.core.CodeToken.Kind.TAG)), at, v.length())
                return
            }
            (t.attrs["id"] ?: t.attrs["name"])?.let { anchors += "#" + it.lowercase() }
            if (t.name in MdHtml.BLOCKS && v.length() > 0) v.ensureNewLine()
            when (t.name) {
                "br" -> { v.forceNewLine(); return }
                "hr" -> { v.builder().append("────────────\n"); return }
                "img" -> { image(v, t.attrs["src"], t.attrs["alt"].orEmpty()); return }
                "input" -> {
                    if (t.attrs["type"] == "checkbox") {
                        val at = v.length()
                        val done = "checked" in t.attrs
                        v.builder().append(if (done) "☑ " else "☐ ")
                        v.builder().setSpan(Box(done), at, at + 1)
                    }
                    return
                }
                "wbr", "source", "col" -> return
            }
            if (!t.close) {
                when (t.name) {
                    "li" -> { val at = v.length(); v.builder().append("•  "); v.builder().setSpan(ForegroundColorSpan(MdPalette.MARKER), at, at + 1) }
                    "summary" -> v.builder().append("▾ ")
                    "td", "th" -> if (v.length() > 0 && v.builder().lastChar() != '\n') v.builder().append("  │  ")
                }
                if (!t.selfClosed) open += Open(t, v.length())
                return
            }
            val i = open.indexOfLast { it.tag.name == t.name }
            if (i < 0) return
            val o = open.removeAt(i)
            if (v.length() > o.start) for (span in spans(v, o.tag)) v.builder().setSpan(span, o.start, v.length())
        }

        private fun spans(v: MarkwonVisitor, t: MdTag): List<Any> {
            val theme = v.configuration().theme()
            val out = ArrayList<Any>()
            when (t.name) {
                "b", "strong", "summary", "th", "dt" -> out += StyleSpan(Typeface.BOLD)
                "i", "em", "cite", "dfn", "q", "figcaption" -> out += StyleSpan(Typeface.ITALIC)
                "u", "ins" -> out += UnderlineSpan()
                "s", "del", "strike" -> { out += StrikethroughSpan(); out += ForegroundColorSpan(MdPalette.MUTED) }
                "code", "tt", "samp", "var", "pre" -> out += CodeSpan(theme)
                "kbd" -> out += Key()
                "sub" -> { out += SubscriptSpan(); out += RelativeSizeSpan(0.78f) }
                "sup" -> { out += SuperscriptSpan(); out += RelativeSizeSpan(0.78f) }
                "mark" -> { out += BackgroundColorSpan(MdPalette.MARK_BACK); out += ForegroundColorSpan(-1) }
                "small" -> out += RelativeSizeSpan(0.87f)
                "big" -> out += RelativeSizeSpan(1.2f)
                "a" -> t.attrs["href"]?.takeIf { it.isNotBlank() }?.let { out += URLSpan(it) }
                "blockquote" -> { out += Bar(MdPalette.RULE); out += ForegroundColorSpan(MdPalette.QUOTE) }
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    val level = t.name[1] - '0'
                    out += HeadingSpan(theme, level)
                    out += ForegroundColorSpan(MdPalette.heading(level))
                }
            }
            val (fore, back) = MdHtml.colors(t)
            if (back != null) out += BackgroundColorSpan(back)
            val on = back ?: MdPalette.PAGE
            if (fore != null) out += ForegroundColorSpan(MdPalette.readable(fore, on))
            else if (back != null) out += ForegroundColorSpan(if (MdPalette.contrast(MdPalette.TEXT, back) >= MdPalette.MIN) MdPalette.TEXT else MdPalette.PAGE)
            return out
        }
    }

    private fun label(kind: Callout) = when (kind) {
        Callout.NOTE -> R.string.md_note
        Callout.TIP -> R.string.md_tip
        Callout.IMPORTANT -> R.string.md_important
        Callout.WARNING -> R.string.md_warning
        Callout.CAUTION -> R.string.md_caution
    }

    private fun titleColor(kind: Callout) = MdPalette.calloutTitle(kind)
    private fun barColor(kind: Callout) = MdPalette.calloutBar(kind)
    private fun dp(v: Int) = (v * density).toInt()

    /** The colored bar of a callout (Markwon's quote span knows one color). */
    private inner class Bar(private val color: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean) = dp(20)
        override fun drawLeadingMargin(c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?) {
            val style = p.style
            val was = p.color
            p.style = Paint.Style.FILL
            p.color = color
            c.drawRect(x.toFloat(), top.toFloat(), x + density * 4 * dir, bottom.toFloat(), p)
            p.style = style
            p.color = was
        }
    }

    /** A task box over the characters ☐ / ☑ (fonts draw those as emoji): empty outline, or filled with a tick. */
    private inner class Box(private val done: Boolean) : ReplacementSpan() {
        override fun getSize(p: Paint, text: CharSequence, s: Int, e: Int, fm: Paint.FontMetricsInt?) = (p.textSize * BOX).toInt()
        override fun draw(c: Canvas, text: CharSequence, s: Int, e: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val size = paint.textSize * 0.92f
            val r = RectF(x + density, y - size * 0.86f, x + density + size, y + size * 0.14f)
            p.color = if (done) MdPalette.DONE else MdPalette.MUTED
            p.strokeWidth = density * 1.5f
            p.style = if (done) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            c.drawRoundRect(r, density * 3, density * 3, p)
            if (!done) return
            p.style = Paint.Style.STROKE
            p.color = MdPalette.PAGE
            p.strokeWidth = density * 2
            c.drawPath(Path().apply {
                moveTo(r.left + size * 0.2f, r.top + size * 0.52f)
                lineTo(r.left + size * 0.42f, r.top + size * 0.74f)
                lineTo(r.left + size * 0.8f, r.top + size * 0.28f)
            }, p)
        }
    }

    /** `<kbd>`: a key cap. */
    private inner class Key : ReplacementSpan() {
        private fun paint(from: Paint) = TextPaint(from).apply { typeface = mono; textSize = from.textSize * 0.85f }
        override fun getSize(p: Paint, text: CharSequence, s: Int, e: Int, fm: Paint.FontMetricsInt?): Int {
            if (fm != null) p.getFontMetricsInt(fm)
            return (paint(p).measureText(text, s, e) + density * 14).toInt()
        }
        override fun draw(c: Canvas, text: CharSequence, s: Int, e: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val p = paint(paint)
            val w = p.measureText(text, s, e)
            val r = RectF(x + density * 2, y + p.ascent() - density, x + density * 12 + w, y + p.descent() + density * 1.5f)
            p.style = Paint.Style.FILL
            p.color = MdPalette.RULE // the cap's lower edge
            c.drawRoundRect(r.left, r.top, r.right, r.bottom + density, density * 4, density * 4, p)
            p.color = MdPalette.INLINE
            c.drawRoundRect(r, density * 4, density * 4, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = density
            p.color = MdPalette.RULE
            c.drawRoundRect(r, density * 4, density * 4, p)
            p.style = Paint.Style.FILL
            p.color = MdPalette.KBD
            c.drawText(text, s, e, x + density * 7, y.toFloat(), p)
        }
    }

    companion object {
        val HEADING_SCALE = floatArrayOf(1.6f, 1.38f, 1.2f, 1.08f, 1f, 0.94f)
        private const val BOX = 1.15f
        private val FOOTNOTE = Regex("""\[\^([^\]\s]{1,60})]""")
        private val BAD_PERCENT = Regex("%(?![0-9A-Fa-f]{2})")
    }
}
