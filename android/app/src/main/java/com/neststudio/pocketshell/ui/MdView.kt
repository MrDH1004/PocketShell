package com.neststudio.pocketshell.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.CodeHighlight
import com.neststudio.pocketshell.core.MdDoc
import com.neststudio.pocketshell.core.MdPalette
import com.neststudio.pocketshell.core.MdPart
import com.neststudio.pocketshell.core.MdSource
import com.neststudio.pocketshell.core.TerminalLinks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.commonmark.node.Heading
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/**
 * The rendered page of a markdown file (DESIGN §8.1): a list of rows built off the main thread and shown as they come,
 * so a large file neither blocks the screen nor makes one huge text. Long code blocks and tables are several rows that
 * scroll sideways together. Text can be selected within a row; links go to [openLink].
 */
@SuppressLint("ViewConstructor")
class MdView(context: Context, private val filePaths: Boolean, private val openLink: OnLink) : FrameLayout(context) {
    /** Sideways place shared by the rows of one code block or table. */
    private class Group(val width: Int) { var x = 0 }

    private sealed class Row { abstract val line: Int; abstract val top: Int }
    private class TextRow(override val line: Int, override val top: Int, val text: Spanned, val render: MdRender) : Row()
    private class CodeRow(override val line: Int, override val top: Int, val group: Group, val text: CharSequence, val first: Boolean, val last: Boolean, val lang: String, val all: String) : Row()
    private class CellRow(override val line: Int, override val top: Int, val group: Group, val cells: List<CharSequence>, val widths: IntArray, val align: List<Char>, val index: Int) : Row()

    private val density = resources.displayMetrics.density
    private val mono: Typeface = ResourcesCompat.getFont(context, R.font.d2coding) ?: Typeface.MONOSPACE
    private val rows = ArrayList<Row>()
    private val places = HashMap<String, Int>()
    private var lineCount = 0
    private var job: Job? = null
    private var shown: String? = null
    private val manager = LinearLayoutManager(context)
    private val adapter = Rows()
    private val loading = TextView(context).apply {
        setText(R.string.files_loading)
        textSize = 14f
        setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        setPadding(dp(24), dp(24), dp(24), dp(24))
        visibility = View.GONE
    }
    private val list = RecyclerView(ContextThemeWrapper(context, R.style.ThemeOverlay_Pkshell_Scrollbar)).apply {
        layoutManager = manager
        adapter = this@MdView.adapter
        itemAnimator = null
        clipToPadding = false
        setPadding(dp(16), dp(12), dp(16), dp(32))
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) { if (state != RecyclerView.SCROLL_STATE_IDLE) moved = true }
        })
    }

    /** The reader has scrolled since the last [show]. */
    var moved = false
        private set

    init {
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(loading)
    }

    /**
     * Renders [source] and puts source line [line] (0-based, with a fraction) at the top. The same text as before keeps
     * its rows. [failed]: nested too deep or too large to draw.
     */
    fun show(scope: CoroutineScope, source: String, line: Float, failed: () -> Unit) {
        moved = false
        if (source == shown) return toLine(line)
        job?.cancel()
        shown = source
        rows.clear()
        places.clear()
        lineCount = 0
        @SuppressLint("NotifyDataSetChanged") // a new document
        adapter.notifyDataSetChanged()
        loading.visibility = View.VISIBLE
        job = scope.launch {
            try {
                withContext(Dispatchers.Default) { build(source, line) }
            } catch (e: StackOverflowError) {
                shown = null
                failed()
            } catch (e: OutOfMemoryError) {
                shown = null
                rows.clear()
                failed()
            }
        }
    }

    private suspend fun build(source: String, line: Float) {
        val doc = MdDoc.parse(if (filePaths) TerminalLinks.protectMarkdown(source) else source)
        val render = MdRender(context, doc, filePaths, mono) { key -> post { jump(key) } }
        val batch = ArrayList<Row>()
        val found = HashMap<String, Int>()
        val slugs = HashMap<String, Int>()
        var total = 0
        var placed = false
        suspend fun publish() {
            val add = ArrayList(batch)
            val names = HashMap(found)
            batch.clear()
            found.clear()
            withContext(Dispatchers.Main.immediate) {
                val at = rows.size
                rows += add
                for ((k, v) in names) places.putIfAbsent(k, v)
                lineCount = doc.lineCount
                loading.visibility = View.GONE
                adapter.notifyItemRangeInserted(at, add.size)
                if (!placed) { placed = true; if (line > 0) toLine(line) }
            }
        }
        for (part in doc.parts) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val at = total + batch.size
            when (part) {
                is MdPart.Code -> code(part, batch)
                is MdPart.Table -> table(part, render, batch)
                is MdPart.Block -> {
                    val s = render.render(part.node)
                    for (a in render.anchors) found.putIfAbsent(a, at)
                    (part.node as? Heading)?.let { found.putIfAbsent("#" + MdDoc.slug(MdDoc.text(it), slugs), at) }
                    val top = when {
                        at == 0 -> 0
                        part.joined -> if (part.loose) 10 else 2
                        part.node is Heading -> if (part.node.level <= 2) 26 else 20
                        part.node is ThematicBreak -> 16
                        else -> 12
                    }
                    if (s.isNotEmpty()) pieces(s) { text, first -> batch += TextRow(part.line, if (first) dp(top) else 0, text, render) }
                }
            }
            // First what fills the screen around the wanted line, the rest in large steps.
            val want = if (placed) LATER else FIRST
            if (batch.size >= want && (placed || batch.last().line > line)) { total += batch.size; publish() }
        }
        total += batch.size
        publish()
    }

    /** One enormous paragraph is laid out in pieces, cut at a line end or a blank. */
    private fun pieces(s: SpannableStringBuilder, add: (Spanned, Boolean) -> Unit) {
        var from = 0
        while (s.length - from > PIECE * 3 / 2) {
            var to = from + PIECE
            while (to > from + PIECE / 2 && !s[to - 1].isWhitespace()) to--
            if (to == from + PIECE / 2) to = from + PIECE
            if (Character.isHighSurrogate(s[to - 1])) to--
            add(s.subSequence(from, to) as Spanned, from == 0)
            from = to
        }
        add(if (from == 0) s else s.subSequence(from, s.length) as Spanned, from == 0)
    }

    private fun code(part: MdPart.Code, out: MutableList<Row>) {
        val code = cutLines(part.code.replace("\t", "    "))
        val tokens = CodeHighlight.tokens(code, part.lang)
        val paint = TextPaint().apply { typeface = mono; textSize = sp(CODE_SP) }
        var longest = 0
        var longestAt = 0
        val ends = ArrayList<Int>() // where each row's text ends
        var s = 0
        var line = 0
        while (s <= code.length) {
            val e = code.indexOf('\n', s).let { if (it < 0) code.length else it }
            var cells = 0
            for (i in s until e) cells += if (code[i].code < 0x1100) 1 else 2
            if (cells > longest) { longest = cells; longestAt = s }
            line++
            if (line % CODE_LINES == 0 || e == code.length) ends += e
            s = e + 1
        }
        val longLine = code.substring(longestAt, code.indexOf('\n', longestAt).let { if (it < 0) code.length else it })
        val group = Group(kotlin.math.ceil(paint.measureText(longLine)).toInt() + dp(25))
        var from = 0
        for ((i, e) in ends.withIndex()) {
            val text = SpannableString(code.substring(from, e))
            CodeColors.add(text, tokens, from)
            WebLinks.add(context, text, WebLinks.find(text.toString(), filePaths))
            out += CodeRow(part.line + if (i == 0) 0 else 1 + i * CODE_LINES, if (i == 0) dp(12) else 0, group, text, i == 0, i == ends.size - 1, part.lang, part.code)
            from = e + 1
        }
    }

    /** A line of a megabyte (minified code) would take seconds to draw: shown in several. */
    private fun cutLines(code: String): String {
        var s = 0
        var long = false
        while (s < code.length && !long) {
            val e = code.indexOf('\n', s).let { if (it < 0) code.length else it }
            long = e - s > LONG_LINE
            s = e + 1
        }
        return if (!long) code else code.split('\n').joinToString("\n") { it.chunked(LONG_LINE).joinToString("\n") }
    }

    private fun table(part: MdPart.Table, render: MdRender, out: MutableList<Row>) {
        val paint = TextPaint().apply { textSize = sp(TABLE_SP) }
        val max = dp(TABLE_CELL_MAX_DP)
        val widths = IntArray(part.header.size) { dp(44) }
        fun cells(row: List<Node>, bold: Boolean): List<CharSequence> = row.map { cell(it, render, bold) }
        fun measure(cells: List<CharSequence>) = cells.forEachIndexed { c, text ->
            if (widths[c] < max) widths[c] = maxOf(widths[c], minOf(max, kotlin.math.ceil(Layout.getDesiredWidth(text, 0, minOf(text.length, 200), paint)).toInt() + dp(21)))
        }
        val head = cells(part.header, true).also(::measure)
        // Widths come from rows all over the table; a longer cell elsewhere wraps.
        val step = part.rows.size / MEASURED_ROWS + 1
        val measured = HashMap<Int, List<CharSequence>>()
        for (i in part.rows.indices) if (i % step == 0 || i >= part.rows.size - 20) measured[i] = cells(part.rows[i], false).also(::measure)
        val group = Group(widths.sum() + widths.size + 1)
        out += CellRow(part.line, dp(12), group, head, widths, part.align, 0)
        for (i in part.rows.indices) {
            out += CellRow(part.line + 2 + i, 0, group, measured[i] ?: cells(part.rows[i], false), widths, part.align, i + 1)
        }
    }

    private fun cell(n: Node, render: MdRender, bold: Boolean): CharSequence {
        val only = n.firstChild
        val text = if (only == null) "" else if (only is Text && only.next == null && "[^" !in only.literal) render.plain(only.literal) else render.render(n)
        val s = if (text.length <= CELL_MAX) text else SpannableStringBuilder(text, 0, CELL_MAX).append(context.getString(R.string.md_cell_cut))
        if (!bold) return s
        return SpannableStringBuilder(s).apply { setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }

    /** The source line at the top of the screen, with the part of the row above it as a fraction. */
    fun topLine(): Float {
        val at = manager.findFirstVisibleItemPosition()
        val v = manager.findViewByPosition(at) ?: return 0f
        if (at == 0 && v.top >= 0) return 0f
        val line = rows[at].line
        val next = rows.getOrNull(at + 1)?.line ?: lineCount
        return line + (next - line).coerceAtLeast(0) * (-v.top.toFloat() / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    private fun toLine(line: Float) {
        if (line <= 0f || rows.isEmpty()) { manager.scrollToPositionWithOffset(0, 0); return }
        var at = rows.binarySearch { it.line.compareTo(line.toInt()) }
        if (at < 0) at = (-at - 2).coerceAtLeast(0)
        while (at > 0 && rows[at - 1].line == rows[at].line) at--
        val start = rows[at].line
        val next = rows.getOrNull(at + 1)?.line ?: lineCount
        manager.scrollToPositionWithOffset(at, 0)
        if (next > start && line > start) list.post {
            manager.findViewByPosition(at)?.let { list.scrollBy(0, (it.height * ((line - start) / (next - start)).coerceIn(0f, 1f)).toInt()) }
        }
    }

    private fun jump(key: String) {
        val at = places[key] ?: places["#user-content-" + key.removePrefix("#")] ?: return
        moved = true
        manager.scrollToPositionWithOffset(at, 0)
    }

    /** Rows of one group move sideways together; a row coming into view starts where the others are. */
    private inner class Sideways(context: Context) : HorizontalScrollView(context) {
        var group: Group? = null
        init { overScrollMode = OVER_SCROLL_NEVER; isHorizontalScrollBarEnabled = false }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val x = group?.x ?: 0
            super.onLayout(changed, l, t, r, b)
            if (scrollX != x) scrollTo(x, 0)
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            val g = group ?: return
            if (!isLaidOut || isLayoutRequested || g.x == l) return
            g.x = l
            for (i in 0 until list.childCount) {
                val other = (list.getChildAt(i) as? RowBox)?.sideways
                if (other != null && other !== this && other.group === g) other.scrollTo(l, 0)
            }
        }
    }

    private class RowBox(context: Context) : LinearLayout(context) {
        var sideways: HorizontalScrollView? = null
    }
    private val HorizontalScrollView.group get() = (this as Sideways).group

    private inner class Rows : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = when (val r = rows[position]) {
            is TextRow -> 0
            is CodeRow -> 1
            is CellRow -> 2 + r.cells.size
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = when (viewType) {
                0 -> selectable(TextView(context)).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP)
                    setTextColor(MdPalette.TEXT)
                    setLineSpacing(0f, 1.25f)
                }
                1 -> codeBox()
                else -> RowBox(context).apply {
                    val side = Sideways(context)
                    sideways = side
                    side.addView(LinearLayout(context).apply {
                        setBackgroundColor(MdPalette.RULE)
                        repeat(viewType - 2) {
                            addView(selectable(TextView(context)).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, TABLE_SP)
                                setTextColor(MdPalette.TEXT)
                                setLineSpacing(0f, 1.15f)
                                setPadding(dp(10), dp(6), dp(10), dp(6))
                            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, 0, 1, 1) })
                        }
                    })
                    addView(side)
                }
            }
            v.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val v = holder.itemView
            val r = rows[position]
            // Padding, not a margin: the blank above belongs to the row, so places within it add up.
            when (r) {
                is TextRow -> { v.setPadding(0, r.top, 0, 0); r.render.into(v as TextView, r.text) }
                is CodeRow -> bindCode(v as RowBox, r)
                is CellRow -> bindCells(v as RowBox, r)
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) = wake(holder.itemView)
    }

    /** Selectable text loses its long press after the list attaches it again; this wakes it up. */
    private fun wake(v: View) {
        if (v is TextView && v.isTextSelectable) { v.isEnabled = false; v.isEnabled = true }
        else if (v is ViewGroup) for (i in 0 until v.childCount) wake(v.getChildAt(i))
    }

    private fun codeBox() = RowBox(context).apply {
        orientation = LinearLayout.VERTICAL
        val inner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(2), 0)
            addView(TextView(context).apply {
                setTextColor(MdPalette.MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.ic_copy)
                setColorFilter(ContextCompat.getColor(context, R.color.text_muted))
                contentDescription = context.getString(R.string.aichat_copy_code)
                background = ContextCompat.getDrawable(context, R.drawable.bg_row)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
            }, LinearLayout.LayoutParams(dp(40), dp(36)))
        })
        val side = Sideways(context)
        side.addView(selectable(TextView(context)).apply {
            typeface = mono
            setTextSize(TypedValue.COMPLEX_UNIT_SP, CODE_SP)
            setTextColor(MdPalette.TEXT)
            setLineSpacing(0f, 1.15f)
            includeFontPadding = false
        })
        inner.addView(side, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        sideways = side
    }

    private fun bindCode(box: RowBox, r: CodeRow) {
        box.setPadding(0, r.top, 0, 0)
        val inner = box.getChildAt(0) as LinearLayout
        val round = dp(8).toFloat()
        inner.background = GradientDrawable().apply {
            setColor(MdPalette.CODE_BLOCK)
            val t = if (r.first) round else 0f
            val b = if (r.last) round else 0f
            cornerRadii = floatArrayOf(t, t, t, t, b, b, b, b)
        }
        val header = inner.getChildAt(0) as LinearLayout
        header.visibility = if (r.first) View.VISIBLE else View.GONE
        (header.getChildAt(0) as TextView).text = r.lang.ifEmpty { "code" }
        header.getChildAt(1).setOnClickListener { copy(r.all) }
        val side = box.sideways as Sideways
        side.group = r.group
        (side.getChildAt(0) as TextView).apply {
            minWidth = r.group.width
            setPadding(dp(12), 0, dp(12), if (r.last) dp(12) else 0)
            text = r.text
        }
        side.requestLayout()
    }

    private fun bindCells(box: RowBox, r: CellRow) {
        box.setPadding(0, r.top, 0, 0)
        val side = box.sideways as Sideways
        side.group = r.group
        val line = side.getChildAt(0) as LinearLayout
        line.setPadding(1, if (r.index == 0) 1 else 0, 0, 0)
        for (c in r.cells.indices) (line.getChildAt(c) as TextView).apply {
            layoutParams.width = r.widths[c]
            setBackgroundColor(when { r.index == 0 -> MdPalette.INLINE; r.index % 2 == 0 -> MdPalette.CODE_BLOCK; else -> MdPalette.PAGE })
            gravity = Gravity.CENTER_VERTICAL or when (r.align.getOrNull(c)) { 'C' -> Gravity.CENTER_HORIZONTAL; 'R' -> Gravity.END; else -> Gravity.START }
            text = r.cells[c]
        }
        side.requestLayout()
    }

    private fun selectable(tv: TextView): TextView = tv.apply {
        setTextIsSelectable(true)
        WebLinks.touch(this, openLink)
    }

    private fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("code", text))
        Toast.makeText(context, R.string.chat_tool_copied, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int) = (v * density).toInt()
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    companion object {
        const val BODY_SP = 15f
        const val CODE_SP = 13f
        const val TABLE_SP = 14f
        private const val TABLE_CELL_MAX_DP = 240
        private const val CELL_MAX = 4000
        private const val MEASURED_ROWS = 200
        private const val CODE_LINES = 60
        private const val LONG_LINE = 1500
        private const val PIECE = 3000
        private const val FIRST = 60
        private const val LATER = 1500
    }
}

/**
 * Colors the markdown source in the editor ([MdSource]): only the lines around the shown ones, a moment after the last
 * change. The marks are plain drawing colors (no metrics, not copied with the text), so neither the layout nor the
 * keyboard's composing text is touched.
 */
class MdSourceColors(private val et: android.widget.EditText) : android.text.TextWatcher {
    private class Mark(val color: Int) : android.text.style.CharacterStyle(), android.text.style.UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) { tp.color = color }
    }

    private var from = 0
    private var to = -1 // characters colored now
    private val run = Runnable { color() }

    init {
        et.addTextChangedListener(this)
        et.setOnScrollChangeListener { _, _, _, _, _ -> if (!covers()) later(SCROLL_MS) }
        later(0)
    }

    private fun later(ms: Long) { et.removeCallbacks(run); et.postDelayed(run, ms) }
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
    override fun afterTextChanged(s: android.text.Editable?) { to = -1; later(TYPED_MS) }

    private fun shown(around: Int): IntRange? {
        val layout = et.layout ?: return null
        if (et.height == 0) return null
        val a = layout.getLineForVertical(et.scrollY)
        val b = layout.getLineForVertical(et.scrollY + et.height)
        return layout.getLineStart(maxOf(0, a - around))..layout.getLineEnd(minOf(layout.lineCount - 1, b + around))
    }

    private fun covers() = shown(0)?.let { it.first >= from && it.last <= to } ?: true

    private fun color() {
        val text = et.text ?: return
        for (m in text.getSpans(0, text.length, Mark::class.java)) text.removeSpan(m)
        to = -1
        if (text.length > MAX_CHARS) return
        val range = shown(AROUND) ?: return
        from = range.first
        to = range.last
        val before = CharArray(from).also { text.getChars(0, from, it, 0) }
        val tokens = ArrayList<com.neststudio.pocketshell.core.CodeToken>()
        val part = text.subSequence(from, to).toString()
        MdSource.scan(part, 0, part.length, MdSource.fenceAt(java.nio.CharBuffer.wrap(before), from), tokens)
        for (t in tokens) text.setSpan(Mark(MdPalette.of(t.kind)), from + t.start, from + t.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    companion object {
        /** Larger files are edited without colors. */
        const val MAX_CHARS = 200_000
        private const val AROUND = 40
        private const val TYPED_MS = 200L
        private const val SCROLL_MS = 60L
    }
}
