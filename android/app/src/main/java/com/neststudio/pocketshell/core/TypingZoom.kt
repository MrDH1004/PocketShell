package com.neststudio.pocketshell.core

/**
 * 입력할 때 확대 (PC 화면): with the keyboard open for a PC text field, letters too small to read are made readable, and the
 * former view comes back when the keyboard closes. Once the user changes the zoom, the view is the user's until then.
 */
class TypingZoom(private val view: RemoteViewport, private val density: Float) {
    private var before: RemoteViewport.Look? = null
    private var beforeScale = 0f
    private var open = false
    private var hands = false
    /** Zoomed by this, not by the user. */
    var active = false
        private set

    /** The keyboard comes up: call before it covers the picture. */
    fun opened() {
        if (open) return
        open = true
        hands = false
        before = view.look()
        beforeScale = view.scale
    }

    /** The user pinched or picked a size. */
    fun userZoomed() {
        hands = true
        active = false
    }

    /**
     * Where to go for typing at ([atX], [atY]) (0..1), null = large enough already or not ours to change.
     * [line] = height of a text line (0..1, null = unknown), [fieldX] = the field's left edge.
     */
    fun look(atX: Float, atY: Float, line: Float?, fieldX: Float?): RemoteViewport.Look? {
        if (!open || hands || active || !view.valid) return null
        // A caret can be reported as a dot or as tall as the window: a usual line then.
        val linePx = line?.let { view.pcHeight(it) }?.takeIf { it in 10f..60f } ?: USUAL_LINE
        val z = view.zoomFor(LINE_DP * density / linePx)
        if (view.zoom >= z * ENOUGH) return null
        active = true
        return view.lookAt(z, atX, atY, fieldX, 12 * density)
    }

    /** The keyboard is gone (or the switch is off): the former view, null = stay. */
    fun closed(): RemoteViewport.Look? {
        val back = if (active) former() else null
        open = false
        active = false
        return back
    }

    /** The view to remember for this monitor: not the one made for typing. */
    fun own(): RemoteViewport.Look = if (active) former() else view.look()

    /** Letters as large as before, also when the phone was turned meanwhile; the whole picture stays the whole one. */
    private fun former(): RemoteViewport.Look {
        val b = before ?: return view.look()
        return if (b.zoom <= 1f) b else b.copy(zoom = view.zoomFor(beforeScale))
    }

    companion object {
        /** Readable: a text line this tall on the phone. */
        const val LINE_DP = 17f
        /** PC pixels of a text line when the PC does not tell. */
        const val USUAL_LINE = 19f
        /** This much of it is good enough: no jump for a little more. */
        const val ENOUGH = 0.8f
    }
}
