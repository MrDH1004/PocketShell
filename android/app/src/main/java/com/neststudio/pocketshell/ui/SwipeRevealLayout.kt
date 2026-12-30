package com.neststudio.pocketshell.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.core.content.ContextCompat
import com.neststudio.pocketshell.R
import kotlin.math.abs

/**
 * A 최근 row: the card slides left and uncovers a trash button behind it. The swipe itself does nothing else. Vertical
 * drags stay with the list, and a touch that starts in the system's back-gesture edge is left alone.
 */
@SuppressLint("ViewConstructor")
class SwipeRevealLayout(context: Context, val card: View) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val reveal = 72 * d
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    val trash = ImageButton(context).apply {
        setImageResource(R.drawable.ic_delete)
        imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.diff_del))
        setBackgroundResource(R.drawable.bg_trash)
        contentDescription = context.getString(R.string.recent_clean_one)
        visibility = INVISIBLE // also keeps it from screen readers until it shows
    }

    /** False while selecting, for a row that cannot be cleaned, and for hosts without the clean-up. */
    var swipeable = false
        set(value) {
            field = value
            if (!value) setOpen(false, animate = false)
        }
    var isOpen = false
        private set

    /** The user opened (true) or closed the row. */
    var onOpenChanged: (Boolean) -> Unit = {}
    /** A finger is moving the card: the list should not be rebuilt right now. */
    var dragging = false
        private set

    private var tracking = false
    private var closing = false
    private var downX = 0f
    private var downY = 0f
    private var startOffset = 0f
    private var velocity: VelocityTracker? = null
    private var glide: ValueAnimator? = null

    init {
        val m = card.layoutParams as MarginLayoutParams
        layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addView(trash, LayoutParams((reveal - 8 * d).toInt(), LayoutParams.MATCH_PARENT, Gravity.END).apply {
            topMargin = m.topMargin
            bottomMargin = m.bottomMargin
            marginEnd = m.marginEnd
        })
        addView(card, LayoutParams(m))
    }

    fun setOpen(open: Boolean, animate: Boolean) {
        glide?.cancel()
        isOpen = open
        val to = if (open) -reveal else 0f
        if (!animate || card.translationX == to) return move(to)
        glide = ValueAnimator.ofFloat(card.translationX, to).apply {
            duration = 180
            addUpdateListener { move(it.animatedValue as Float) }
            start()
        }
    }

    private fun move(x: Float) {
        card.translationX = x
        trash.visibility = if (x < 0) VISIBLE else INVISIBLE
    }

    private fun inBackGestureEdge(rawX: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        @Suppress("DEPRECATION") // the replacement needs API 30
        val edges = rootWindowInsets?.systemGestureInsets ?: return false
        return rawX < edges.left || rawX > rootView.width - edges.right
    }

    private fun startsDrag(e: MotionEvent): Boolean {
        val dx = e.x - downX
        return tracking && (dx < 0 || startOffset < 0) && abs(dx) > slop && abs(dx) > 1.5f * abs(e.y - downY)
    }

    private fun beginDrag(e: MotionEvent) {
        dragging = true
        downX = e.x // from here on, so the card does not jump by the slop
        parent.requestDisallowInterceptTouchEvent(true)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                glide?.cancel()
                dragging = false
                downX = e.x
                downY = e.y
                startOffset = card.translationX
                tracking = swipeable && !inBackGestureEdge(e.rawX)
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                // Open: a tap on the card closes it again instead of opening the session.
                closing = isOpen && e.x < card.right + card.translationX
                return closing
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (startsDrag(e)) {
                    beginDrag(e)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> settle(isOpen) // may have been caught mid-glide
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility") // the card and the button carry the clicks
    override fun onTouchEvent(e: MotionEvent): Boolean {
        velocity?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> return closing
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && startsDrag(e)) beginDrag(e)
                if (dragging) move((startOffset + e.x - downX).coerceIn(-reveal * 1.15f, 0f))
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    velocity?.computeCurrentVelocity(1000)
                    val vx = velocity?.xVelocity ?: 0f
                    settle(if (abs(vx) > 400 * d) vx < 0 else card.translationX < -reveal / 2)
                } else {
                    settle(false)
                }
            }
            MotionEvent.ACTION_CANCEL -> settle(isOpen && dragging)
        }
        return true
    }

    private fun settle(open: Boolean) {
        velocity?.recycle()
        velocity = null
        dragging = false
        closing = false
        val changed = open != isOpen
        setOpen(open, animate = true)
        if (changed) onOpenChanged(open)
    }
}
