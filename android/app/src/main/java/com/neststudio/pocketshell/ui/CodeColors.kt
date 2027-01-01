package com.neststudio.pocketshell.ui

import android.graphics.Typeface
import android.text.Spannable
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import com.neststudio.pocketshell.core.CodeToken
import com.neststudio.pocketshell.core.MdPalette

/** Code colors ([MdPalette]) as spans: chat answers and the markdown viewer. */
object CodeColors {
    /** [tokens] (ascending) that touch [from]..[from]+length of the whole code, put on [text] = that piece of it. */
    fun add(text: Spannable, tokens: List<CodeToken>, from: Int = 0) {
        val to = from + text.length
        var i = tokens.binarySearch { it.end.compareTo(from + 1) }.let { if (it < 0) -it - 1 else it }
        while (i < tokens.size && tokens[i].start < to) {
            val t = tokens[i++]
            val s = maxOf(t.start, from) - from
            val e = minOf(t.end, to) - from
            text.setSpan(ForegroundColorSpan(MdPalette.of(t.kind)), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            MdPalette.background(t.kind)?.let { text.setSpan(BackgroundColorSpan(it), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            if (t.kind == CodeToken.Kind.COMMENT) text.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
