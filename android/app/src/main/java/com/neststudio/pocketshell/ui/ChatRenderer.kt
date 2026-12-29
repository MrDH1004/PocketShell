package com.neststudio.pocketshell.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.ArrowKeyMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ChatBlocks
import com.neststudio.pocketshell.core.CodeHighlight
import com.neststudio.pocketshell.core.CodeToken
import com.neststudio.pocketshell.core.MdBlock
import com.neststudio.pocketshell.core.TerminalLinks
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin

/**
 * Chat answers as views, shared by the 챗 screen and the terminal's chat view (DESIGN §16.1): markdown text through
 * Markwon with the chat type scale, pipe tables as real tables (rows as tall as their text, a header row, sideways
 * scroll when wider than the bubble), fenced code highlighted and scrolled sideways with a copy button. Text is
 * selectable with a long press; links still open with a tap. [openLink] (챗 screen) also gets the paths and
 * addresses Markwon did not link ([TerminalLinks]); without it links open in the browser.
 */
class ChatRenderer(private val context: Context, private val openLink: ((String) -> Unit)? = null) {
    private val density = context.resources.displayMetrics.density
    /** Text size factor (pinch zoom on the 챗 screen); 1 = [BODY_SP]. */
    var scale = 1f

    private val markwon: Markwon = Markwon.builder(context)
        .usePlugin(StrikethroughPlugin.create())
        // A single line break in an answer stays a line break (chat answers are not wrapped markdown prose).
        .usePlugin(SoftBreakAddsNewLinePlugin.create())
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureTheme(builder: MarkwonTheme.Builder) {
                builder.headingTextSizeMultipliers(HEADING_SCALE)
                    .headingBreakHeight(0)
                    .headingTypeface(Typeface.DEFAULT_BOLD)
                    .blockMargin(dp(18))
                    .bulletWidth(dp(5))
                    .listItemColor(color(R.color.text_secondary))
                    .blockQuoteColor(color(R.color.hairline_strong))
                    .blockQuoteWidth(dp(3))
                    .codeBackgroundColor(color(R.color.ink_3))
                    .codeTextColor(color(R.color.text_primary))
                    .linkColor(color(R.color.accent))
                    .thematicBreakColor(color(R.color.hairline_strong))
                    .thematicBreakHeight(dp(1))
            }

            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                openLink?.let { open -> builder.linkResolver { _, link -> open(link) } }
            }
        })
        .build()
    private val spans = HashMap<String, Spanned>()
    private val mono: Typeface by lazy { ResourcesCompat.getFont(context, R.font.d2coding) ?: Typeface.MONOSPACE }

    /** Fills [body] (vertical) with [md]; views of the same kind are reused, so a streaming answer only updates. */
    fun bind(body: LinearLayout, md: String) {
        val blocks = ChatBlocks.split(md).ifEmpty { listOf(MdBlock.Text("")) }
        for ((i, b) in blocks.withIndex()) {
            val kind = b.javaClass.simpleName
            var v = body.getChildAt(i)
            if (v == null || v.tag != kind) {
                if (v != null) body.removeViewAt(i)
                v = create(b)
                v.tag = kind
                body.addView(v, i, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            (v.layoutParams as LinearLayout.LayoutParams).topMargin = if (i == 0) 0 else dp(10)
            fill(v, b)
        }
        while (body.childCount > blocks.size) body.removeViewAt(body.childCount - 1)
    }

    /** Selectable text views lose their selection handles after RecyclerView reattaches them; this wakes them up. */
    fun reattach(root: View) {
        if (root is TextView && root.isTextSelectable) {
            root.isEnabled = false
            root.isEnabled = true
        } else if (root is ViewGroup) for (i in 0 until root.childCount) reattach(root.getChildAt(i))
    }

    private fun create(b: MdBlock): View = when (b) {
        is MdBlock.Text -> selectable(TextView(context)).apply {
            setTextColor(color(R.color.text_primary))
            setLineSpacing(0f, LINE_SPACING)
        }
        is MdBlock.Code -> codeView()
        is MdBlock.Table -> HorizontalScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(TableLayout(context).apply {
                setBackgroundColor(color(R.color.hairline_strong))
                setPadding(1, 1, 0, 0)
                isStretchAllColumns = false
            })
        }
    }

    private fun fill(v: View, b: MdBlock) {
        when (b) {
            is MdBlock.Text -> (v as TextView).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, BODY_SP * scale)
                text = spanned(b.md)
            }
            is MdBlock.Code -> {
                val box = v as LinearLayout
                val header = box.getChildAt(0) as LinearLayout
                (header.getChildAt(0) as TextView).text = b.lang.ifEmpty { "code" }
                header.getChildAt(1).setOnClickListener { copy(b.code) }
                val tv = (box.getChildAt(1) as HorizontalScrollView).getChildAt(0) as TextView
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, CODE_SP * scale)
                tv.text = highlighted(b.code, b.lang)
            }
            is MdBlock.Table -> fillTable((v as HorizontalScrollView).getChildAt(0) as TableLayout, b)
        }
    }

    private fun codeView(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(color(R.color.ink_1))
            setStroke(1, color(R.color.hairline))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(2), 0)
            addView(TextView(context).apply {
                setTextColor(color(R.color.text_muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.ic_copy)
                setColorFilter(color(R.color.text_muted))
                contentDescription = context.getString(R.string.aichat_copy_code)
                background = ContextCompat.getDrawable(context, R.drawable.bg_row)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }, LinearLayout.LayoutParams(dp(36), dp(36)))
        }
        addView(header)
        addView(HorizontalScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(selectable(TextView(context)).apply {
                typeface = mono
                setTextColor(color(R.color.text_primary))
                setLineSpacing(0f, 1.1f)
                setPadding(dp(12), 0, dp(12), dp(10))
            })
        })
    }

    private fun fillTable(table: TableLayout, b: MdBlock.Table) {
        table.removeAllViews()
        val cellMax = (TABLE_CELL_MAX_DP * density * scale).toInt()
        val rows = listOf(b.header) + b.rows
        for ((r, cells) in rows.withIndex()) {
            val row = TableRow(context)
            for ((c, cell) in cells.withIndex()) {
                val tv = selectable(TextView(context)).apply {
                    setTextColor(color(R.color.text_primary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, TABLE_SP * scale)
                    setLineSpacing(0f, 1.1f)
                    setBackgroundColor(color(if (r == 0) R.color.ink_3 else R.color.ink_2))
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    maxWidth = cellMax
                    minWidth = dp(40)
                    gravity = Gravity.CENTER_VERTICAL or when (b.align.getOrNull(c)) {
                        'C' -> Gravity.CENTER_HORIZONTAL
                        'R' -> Gravity.END
                        else -> Gravity.START
                    }
                    val s = SpannableStringBuilder(spanned(ChatBlocks.cellMarkdown(cell)))
                    if (r == 0) s.setSpan(StyleSpan(Typeface.BOLD), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    text = s
                }
                row.addView(tv, TableRow.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    setMargins(0, 0, 1, 1)
                })
            }
            table.addView(row)
        }
    }

    /** Markdown → spans (cached by source), plus taps on the paths Markwon did not link. Trailing newlines dropped. */
    private fun spanned(md: String): Spanned = spans.getOrPut(md) {
        if (spans.size > CACHE_MAX) spans.clear()
        val s = SpannableStringBuilder(markwon.toMarkdown(md))
        while (s.isNotEmpty() && s[s.length - 1] == '\n') s.delete(s.length - 1, s.length)
        val open = openLink
        if (open != null) {
            val plain = s.toString()
            for (l in TerminalLinks.all(plain)) {
                if (s.getSpans(l.start, l.end, URLSpan::class.java).isNotEmpty()) continue
                s.setSpan(object : ClickableSpan() {
                    override fun onClick(widget: View) = open(l.url)
                }, l.start, l.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        s
    }

    private fun highlighted(code: String, lang: String): CharSequence {
        val toks = CodeHighlight.tokens(code, lang)
        if (toks.isEmpty()) return code
        val s = SpannableString(code)
        for (t in toks) {
            val c = when (t.kind) {
                CodeToken.Kind.KEYWORD -> CODE_KEYWORD
                CodeToken.Kind.STRING -> CODE_STRING
                CodeToken.Kind.COMMENT -> CODE_COMMENT
                CodeToken.Kind.NUMBER -> CODE_NUMBER
            }
            s.setSpan(ForegroundColorSpan(c), t.start, t.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (t.kind == CodeToken.Kind.COMMENT) s.setSpan(StyleSpan(Typeface.ITALIC), t.start, t.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    private fun selectable(tv: TextView): TextView = tv.apply {
        setTextIsSelectable(true)
        movementMethod = SelectableLinks
    }

    private fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("code", text))
        Toast.makeText(context, R.string.chat_tool_copied, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int) = (v * density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(context, id)

    /**
     * Selection (long press, handles) as a selectable TextView has it, and a tap on a link still opens it
     * ([android.text.method.LinkMovementMethod] would drop the selection).
     */
    private object SelectableLinks : ArrowKeyMovementMethod() {
        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP && Selection.getSelectionStart(buffer) == Selection.getSelectionEnd(buffer)) {
                val layout: Layout? = widget.layout
                if (layout != null) {
                    val x = event.x.toInt() - widget.totalPaddingLeft + widget.scrollX
                    val y = event.y.toInt() - widget.totalPaddingTop + widget.scrollY
                    val line = layout.getLineForVertical(y)
                    if (x >= layout.getLineLeft(line) && x <= layout.getLineRight(line)) {
                        val off = layout.getOffsetForHorizontal(line, x.toFloat())
                        val link = buffer.getSpans(off, off, ClickableSpan::class.java).firstOrNull()
                        if (link != null) {
                            link.onClick(widget)
                            return true
                        }
                    }
                }
            }
            return super.onTouchEvent(widget, buffer, event)
        }
    }

    companion object {
        /** Chat type scale (DESIGN §16.1). */
        const val BODY_SP = 15f
        const val CODE_SP = 13f
        const val TABLE_SP = 14f
        const val TOOL_SP = 13f
        const val FOOTER_SP = 12f
        const val LINE_SPACING = 1.15f
        val HEADING_SCALE = floatArrayOf(1.30f, 1.18f, 1.07f, 1f, 1f, 1f)
        const val TABLE_CELL_MAX_DP = 220
        private const val CACHE_MAX = 400
        private const val CODE_KEYWORD = 0xFFC79BE8.toInt()
        private const val CODE_STRING = 0xFF9CCB8A.toInt()
        private const val CODE_COMMENT = 0xFF6F7782.toInt()
        private const val CODE_NUMBER = 0xFFE3B55A.toInt()
    }
}
