package com.neststudio.pocketshell.ui

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.neststudio.pocketshell.core.ImeBridge

/**
 * Invisible text target for the phone's keyboard in PC 화면 조작: everything the IME does goes to [bridge] (composing
 * stays on the phone, committed text and keys go to the PC). Same input type as the terminal (Korean IMEs compose).
 */
class RemoteKeyInput @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var bridge: ImeBridge? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return Connection()
    }

    /** Hardware keyboard keys (Bluetooth keyboard) while focused. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val b = bridge ?: return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        b.key(keyCode, event.unicodeChar)
        return true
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
            if (event.action == KeyEvent.ACTION_DOWN) bridge?.key(event.keyCode, event.unicodeChar)
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            bridge?.key(KeyEvent.KEYCODE_ENTER, 0)
            return true
        }
    }
}
