package com.neststudio.pocketshell.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.RemoteKeys
import com.neststudio.pocketshell.core.StickyMods

/**
 * PC 화면's key row: the keys a phone keyboard has not. 단축키 and F1-12 open a second row above it. Modifiers stay for
 * the next key (a tap) or until tapped again (a double tap, underlined).
 */
class ScreenKeyRow(
    private val row: LinearLayout,
    private val extraScroll: View,
    private val extra: LinearLayout,
    /** A key with the modifiers of its own (the sticky ones are added by the caller). */
    private val press: (Int, List<String>) -> Unit,
    keyboard: () -> Unit,
    private val extraChanged: () -> Unit,
) {
    val mods = StickyMods()
    private val context: Context = row.context
    private val d = context.resources.displayMetrics.density
    private val modKeys = HashMap<String, TextView>()
    private var extraKey: TextView? = null

    val extraOpen: Boolean get() = extraScroll.visibility == View.VISIBLE

    init {
        key(row, "⌨") { keyboard() }.contentDescription = context.getString(R.string.screen_keyboard)
        lateinit var combos: TextView
        combos = key(row, context.getString(R.string.screen_combos)) { toggleExtra(combos, ::fillCombos) }
        key(row, "Esc") { press(RemoteKeys.VK_ESCAPE, emptyList()) }
        key(row, "Tab") { press(RemoteKeys.VK_TAB, emptyList()) }
        for ((label, mod) in listOf("Ctrl" to "ctrl", "Alt" to "alt", "Shift" to "shift", "Win" to "win")) {
            modKeys[mod] = key(row, label) {
                if (mods.tap(mod, SystemClock.uptimeMillis())) press(RemoteKeys.VK_LWIN, emptyList())
                refreshMods()
            }
        }
        repeating("←", RemoteKeys.VK_LEFT, "왼쪽")
        repeating("↑", RemoteKeys.VK_UP, "위쪽")
        repeating("↓", RemoteKeys.VK_DOWN, "아래쪽")
        repeating("→", RemoteKeys.VK_RIGHT, "오른쪽")
        key(row, context.getString(R.string.screen_hangul)) { press(RemoteKeys.VK_HANGUL, emptyList()) }
        key(row, "Enter") { press(RemoteKeys.VK_RETURN, emptyList()) }
        repeating("Del", RemoteKeys.VK_DELETE, "Delete")
        key(row, "Home") { press(RemoteKeys.VK_HOME, emptyList()) }
        key(row, "End") { press(RemoteKeys.VK_END, emptyList()) }
        repeating("PgUp", RemoteKeys.VK_PRIOR, "Page Up")
        repeating("PgDn", RemoteKeys.VK_NEXT, "Page Down")
        lateinit var fn: TextView
        fn = key(row, "F1–12") { toggleExtra(fn, ::fillFunctionKeys) }
    }

    private fun fillCombos() {
        for (c in RemoteKeys.COMBOS) key(extra, "${c.label} ${c.keys}") { press(c.vk, c.mods) }.also { tv ->
            // The name first, the keys quieter: one glance tells what it does.
            tv.text = android.text.SpannableString(tv.text).apply {
                setSpan(android.text.style.ForegroundColorSpan(ContextCompat.getColor(context, R.color.text_muted)), c.label.length, length, 0)
                setSpan(android.text.style.RelativeSizeSpan(0.85f), c.label.length, length, 0)
            }
        }
    }

    private fun fillFunctionKeys() {
        for (i in 1..12) key(extra, "F$i") { press(RemoteKeys.VK_F1 + i - 1, emptyList()) }
    }

    private fun toggleExtra(by: TextView, fill: () -> Unit) {
        val open = extraKey !== by
        closeExtra()
        if (open) {
            extraKey = by
            fill()
            by.setBackgroundResource(R.drawable.bg_keycap_on)
            extraScroll.scrollTo(0, 0)
            extraScroll.visibility = View.VISIBLE
        }
        extraChanged()
    }

    private fun closeExtra() {
        extraKey?.setBackgroundResource(R.drawable.bg_keycap)
        extraKey = null
        extra.removeAllViews()
        extraScroll.visibility = View.GONE
    }

    fun reset() {
        mods.clear()
        refreshMods()
        closeExtra()
    }

    fun used() {
        mods.used()
        refreshMods()
    }

    private fun refreshMods() {
        for ((mod, tv) in modKeys) {
            val on = mod in mods.active
            val locked = mods.isLocked(mod)
            tv.setBackgroundResource(if (on) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
            tv.paintFlags = if (locked) tv.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG else tv.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
            androidx.core.view.ViewCompat.setStateDescription(tv, if (locked) "계속 눌림" else if (on) "다음 키에 적용" else null)
        }
    }

    private fun key(box: ViewGroup, label: String, onClick: () -> Unit): TextView {
        val tv = TextView(context)
        tv.text = label
        tv.gravity = Gravity.CENTER
        tv.setTextColor(ContextCompat.getColor(context, R.color.keybar_text))
        tv.textSize = 13f
        tv.maxLines = 1
        tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        tv.setPadding((d * 12).toInt(), 0, (d * 12).toInt(), (d * 2).toInt())
        tv.minWidth = (d * 44).toInt()
        tv.isClickable = true
        tv.setBackgroundResource(R.drawable.bg_keycap)
        tv.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
        lp.marginStart = (d * 1).toInt()
        lp.marginEnd = (d * 1).toInt()
        box.addView(tv, lp)
        return tv
    }

    /** A key that repeats while held, as on a real keyboard. */
    @SuppressLint("ClickableViewAccessibility") // the click itself stays a click (performClick by the view)
    private fun repeating(label: String, vk: Int, spoken: String) {
        val tv = key(row, label) { press(vk, emptyList()) }
        tv.contentDescription = spoken
        val again = object : Runnable {
            override fun run() {
                press(vk, emptyList())
                tv.postDelayed(this, REPEAT_MS)
            }
        }
        tv.setOnLongClickListener { again.run(); true }
        tv.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) tv.removeCallbacks(again)
            false
        }
        tv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(again) }
        })
    }

    private companion object {
        const val REPEAT_MS = 60L
    }
}
