package com.neststudio.pocketshell.ui

import android.content.Context
import android.os.Build
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.neststudio.pocketshell.core.ImeBridge

/**
 * Invisible text target for the phone's keyboard in PC 화면 조작: everything the IME does goes to [bridge] (what
 * goes to the PC when, see there). Same input type as the terminal (Korean IMEs compose).
 */
class RemoteKeyInput @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var bridge: ImeBridge? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // A pen on the picture points at the PC; without this it starts the keyboard's handwriting.
        if (Build.VERSION.SDK_INT >= 33) isAutoHandwritingEnabled = false
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING // may be a password on the PC
        return Connection()
    }

    /** Hardware keyboard keys (Bluetooth / USB keyboard) while focused, Ctrl / Alt / Win combinations included. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val b = bridge ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            // The phone's own keys stay with the phone.
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return super.onKeyDown(keyCode, event)
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> { metaAlone = true; return true }
        }
        if (KeyEvent.isModifierKey(keyCode)) return super.onKeyDown(keyCode, event)
        metaAlone = false
        b.key(keyCode, event.unicodeChar, modsOf(event))
        return true
    }

    private var metaAlone = false

    /** The Win key pressed and released by itself opens the Start menu. */
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT) && metaAlone) {
            metaAlone = false
            bridge?.key(KeyEvent.KEYCODE_META_LEFT, 0)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun modsOf(event: KeyEvent): Set<String> = buildSet {
        if (event.isCtrlPressed) add("ctrl")
        // The right Alt key types characters on many layouts.
        if (event.metaState and KeyEvent.META_ALT_LEFT_ON != 0) add("alt")
        if (event.isShiftPressed) add("shift")
        if (event.isMetaPressed) add("win")
    }

    private inner class Connection : BaseInputConnection(this, true) {
        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            bridge?.commit(text.toString())
            editable?.clear()
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            super.setComposingText(text, newCursorPosition)
            bridge?.setComposing(text.toString())
            return true
        }

        override fun finishComposingText(): Boolean {
            super.finishComposingText()
            bridge?.finishComposing()
            editable?.clear()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val b = bridge ?: return true
            if (b.composing.isEmpty()) b.delete(beforeLength, afterLength) else super.deleteSurroundingText(beforeLength, afterLength)
            return true
        }

        // Code points: one per character on the PC too (a surrogate pair is one Backspace there).
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
            deleteSurroundingText(beforeLength, afterLength)

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) bridge?.key(event.keyCode, event.unicodeChar, modsOf(event))
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            bridge?.key(KeyEvent.KEYCODE_ENTER, 0)
            return true
        }
    }
}
