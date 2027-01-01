package com.neststudio.pocketshell.core

/** Finger scrolling → wheel deltas (120 = one notch), keeping the remainder between messages. */
class WheelAccumulator(private val pxPerNotch: Float) {
    private var x = 0f
    private var y = 0f

    fun add(dx: Float, dy: Float) {
        x += dx
        y += dy
    }

    /**
     * Whole wheel units so far as (horizontal, vertical); finger up = content up = scroll down (negative wheel), finger
     * left = scroll right (positive horizontal wheel).
     */
    fun take(): Pair<Int, Int> {
        val h = (-x / pxPerNotch * 120f).toInt()
        val v = (y / pxPerNotch * 120f).toInt()
        x += h * pxPerNotch / 120f
        y -= v * pxPerNotch / 120f
        return h to v
    }

    fun reset() {
        x = 0f
        y = 0f
    }
}

/** Windows virtual-key codes the phone sends, and sticky modifiers applied to the next key or typed character. */
object RemoteKeys {
    const val VK_BACK = 0x08
    const val VK_TAB = 0x09
    const val VK_RETURN = 0x0D
    const val VK_ESCAPE = 0x1B
    const val VK_PRIOR = 0x21
    const val VK_NEXT = 0x22
    const val VK_END = 0x23
    const val VK_HOME = 0x24
    const val VK_LEFT = 0x25
    const val VK_UP = 0x26
    const val VK_RIGHT = 0x27
    const val VK_DOWN = 0x28
    const val VK_HANGUL = 0x15
    const val VK_SNAPSHOT = 0x2C
    const val VK_DELETE = 0x2E
    const val VK_LWIN = 0x5B
    const val VK_F1 = 0x70

    /** A ready combination of the key row. */
    data class Combo(val label: String, val keys: String, val vk: Int, val mods: List<String>)

    /** Ctrl+Alt+Del is not here: Windows does not take it from a program. */
    val COMBOS = listOf(
        Combo("복사", "Ctrl+C", 0x43, listOf("ctrl")),
        Combo("붙여넣기", "Ctrl+V", 0x56, listOf("ctrl")),
        Combo("잘라내기", "Ctrl+X", 0x58, listOf("ctrl")),
        Combo("실행 취소", "Ctrl+Z", 0x5A, listOf("ctrl")),
        Combo("모두 선택", "Ctrl+A", 0x41, listOf("ctrl")),
        Combo("저장", "Ctrl+S", 0x53, listOf("ctrl")),
        Combo("창 전환", "Alt+Tab", VK_TAB, listOf("alt")),
        Combo("바탕 화면", "Win+D", 0x44, listOf("win")),
        Combo("창 닫기", "Alt+F4", VK_F1 + 3, listOf("alt")),
        Combo("작업 관리자", "Ctrl+Shift+Esc", VK_ESCAPE, listOf("ctrl", "shift")),
        Combo("화면 캡처", "PrtScr", VK_SNAPSHOT, emptyList()),
    )

    /** Android KeyEvent key codes (the IME's own key events) → VK; null for keys without a mapping. */
    fun vkForKeyCode(keyCode: Int): Int? = when (keyCode) {
        67 -> VK_BACK          // KEYCODE_DEL
        112 -> VK_DELETE       // KEYCODE_FORWARD_DEL
        66, 160 -> VK_RETURN   // KEYCODE_ENTER, KEYCODE_NUMPAD_ENTER
        61 -> VK_TAB
        111 -> VK_ESCAPE
        21 -> VK_LEFT
        19 -> VK_UP
        22 -> VK_RIGHT
        20 -> VK_DOWN
        122 -> VK_HOME         // KEYCODE_MOVE_HOME
        123 -> VK_END          // KEYCODE_MOVE_END
        92 -> VK_PRIOR         // KEYCODE_PAGE_UP
        93 -> VK_NEXT          // KEYCODE_PAGE_DOWN
        124 -> 0x2D            // KEYCODE_INSERT
        117, 118 -> VK_LWIN    // KEYCODE_META_LEFT / RIGHT
        120 -> VK_SNAPSHOT     // KEYCODE_SYSRQ
        in 131..142 -> VK_F1 + keyCode - 131 // KEYCODE_F1..F12
        else -> null
    }

    /** A hardware keyboard's key pressed together with Ctrl / Alt / Win → VK (letters, digits, punctuation too). */
    fun vkForChord(keyCode: Int): Int? = vkForKeyCode(keyCode) ?: when (keyCode) {
        in 29..54 -> 0x41 + keyCode - 29 // KEYCODE_A..Z
        in 7..16 -> 0x30 + keyCode - 7   // KEYCODE_0..9
        62 -> 0x20                       // KEYCODE_SPACE
        55 -> 0xBC; 56 -> 0xBE; 76 -> 0xBF; 74 -> 0xBA; 75 -> 0xDE // , . / ; '
        69 -> 0xBD; 70 -> 0xBB; 71 -> 0xDB; 72 -> 0xDD; 73 -> 0xDC; 68 -> 0xC0 // - = [ ] \ `
        else -> null
    }

    /** Jamo → the Latin key it sits on (two-set layout), so Ctrl + ㅊ is Ctrl+C with a Korean keyboard open. */
    private val JAMO = "ㅂqㅃqㅈwㅉwㄷeㄸeㄱrㄲrㅅtㅆtㅛyㅕuㅑiㅐoㅒoㅔpㅖpㅁaㄴsㅇdㄹfㅎgㅗhㅓjㅏkㅣlㅋzㅌxㅊcㅍvㅠbㅜnㅡm".chunked(2).associate { it[0] to it[1] }

    /**
     * What to send for typed [text] while [mods] are on: one letter / digit with a modifier becomes that key with the
     * modifiers (Ctrl+C, Alt+F4 needs the F key row, Win+E), anything else is plain text (modifiers do not apply).
     * Shift alone does not turn a character into a key (the character is already the shifted one).
     */
    fun forText(text: String, mods: Set<String>): String {
        val active = mods - "shift"
        if (active.isNotEmpty() && text.length == 1) {
            val c = JAMO[text[0]] ?: text[0]
            val vk = when (c) {
                in 'a'..'z' -> c.code - 'a'.code + 0x41
                in 'A'..'Z' -> c.code - 'A'.code + 0x41
                in '0'..'9' -> c.code
                ' ' -> 0x20
                '+', '=' -> 0xBB
                '-' -> 0xBD
                else -> null
            }
            if (vk != null) return ScreenProtocol.keyMessage(vk, ordered(mods))
        }
        return ScreenProtocol.textMessage(text)
    }

    /** ctrl, alt, shift, win: the order they are pressed on the PC. */
    fun ordered(mods: Set<String>): List<String> = listOf("ctrl", "alt", "shift", "win").filter { it in mods }
}

/** Ctrl / Alt / Shift / Win on the key row: a tap = for the next key, a double tap = until tapped again. */
class StickyMods {
    private val once = LinkedHashSet<String>()
    private val locked = LinkedHashSet<String>()
    private var lastTap: Pair<String, Long>? = null

    val active: Set<String> get() = locked + once
    fun isLocked(mod: String) = mod in locked

    /** True when Win was tapped a second time: that is the Win key alone (Start menu), not a lock. */
    fun tap(mod: String, now: Long): Boolean {
        val double = lastTap?.let { it.first == mod && now - it.second <= DOUBLE_MS } == true
        lastTap = mod to now
        when {
            mod in locked -> locked.remove(mod)
            mod !in once -> once.add(mod)
            mod == "win" -> { once.remove(mod); return active.isEmpty() }
            double -> { once.remove(mod); locked.add(mod) }
            else -> once.remove(mod)
        }
        return false
    }

    /** A key or a click went out with them. */
    fun used() = once.clear()

    fun clear() { once.clear(); locked.clear(); lastTap = null }

    private companion object { const val DOUBLE_MS = 400L }
}

/**
 * Between the phone's IME and the PC. The IME keeps the word being typed in a composing text it may still change; the
 * PC gets what will not change any more: Latin text at once (so a search on the PC follows), Korean up to the syllable
 * still being put together (shown by [preview] until then). When the IME does change something already sent
 * (autocorrect, backspace inside the word), the PC gets Backspaces for the part that differs and the new text.
 * The held syllable also goes out when typing rests ([rest]), on a key, or when the keyboard closes.
 * [shortcut] = a modifier is on: every character goes out at once.
 */
class ImeBridge(private val send: (Out) -> Unit, private val preview: (String) -> Unit, private val shortcut: () -> Boolean = { false }) {
    sealed class Out {
        data class Text(val text: String) : Out()
        data class Key(val vk: Int, val mods: Set<String> = emptySet()) : Out()
    }

    var composing = ""
        private set
    /** The part of [composing] that is on the PC. */
    private var sent = ""

    val waiting: Boolean get() = composing != sent

    fun setComposing(text: String) {
        composing = text
        val sure = if (shortcut()) text else text.substring(0, settled(text))
        // The held syllable went out while typing rested and now changes: replace it there instead of taking it back.
        type(if (sure.startsWith(sent)) sure else text)
        preview(if (waiting) composing.removePrefix(sent) else "")
    }

    /** The IME's final text for the composing region (or new text); replaces the composing text. */
    fun commit(text: String) {
        type(text)
        forget()
    }

    /** The IME ends composing as is (focus moves, a key is pressed). */
    fun finishComposing() = commit(composing)

    /** Typing rests: the PC gets the held syllable too. It may still grow: then it is replaced there. */
    fun rest() {
        type(composing)
        preview("")
    }

    /** The composing text is done with (sent, or used up by a shortcut). */
    fun forget() {
        composing = ""
        sent = ""
        preview("")
    }

    private fun type(target: String) {
        var same = sent.commonPrefixWith(target).length
        if (same > 0 && same < sent.length && sent[same - 1].isHighSurrogate()) same--
        repeat(sent.codePointCount(same, sent.length)) { send(Out.Key(RemoteKeys.VK_BACK)) }
        if (target.length > same) send(Out.Text(target.substring(same)))
        sent = target
    }

    /** How much of a composing text is final: all but the last Hangul syllable; nothing of a kana reading (it becomes kanji). */
    private fun settled(text: String): Int = when {
        text.any { it in '\u3040'..'\u30FF' } -> 0
        text.isNotEmpty() && (text.last() in '가'..'힣' || text.last() in '\u3131'..'\u318E' || text.last() in '\u1100'..'\u11FF') -> text.length - 1
        else -> text.length
    }

    /** deleteSurroundingText with nothing composed: the text is on the PC, delete it there. */
    fun delete(before: Int, after: Int) {
        if (composing.isNotEmpty()) return
        repeat(before.coerceIn(0, 64)) { send(Out.Key(RemoteKeys.VK_BACK)) }
        repeat(after.coerceIn(0, 64)) { send(Out.Key(RemoteKeys.VK_DELETE)) }
    }

    /** A key event from the IME (Backspace / Enter on many keyboards) or a hardware keyboard with [mods] held. */
    fun key(keyCode: Int, unicodeChar: Int, mods: Set<String> = emptySet()) {
        val chord = mods - "shift"
        val vk = if (chord.isNotEmpty()) RemoteKeys.vkForChord(keyCode) else RemoteKeys.vkForKeyCode(keyCode)
        if (vk != null) {
            finishComposing()
            send(Out.Key(vk, mods))
        } else if (unicodeChar > 0 && chord.isEmpty()) {
            finishComposing() // the composing text comes first, then the typed character
            commit(String(Character.toChars(unicodeChar)))
        }
    }
}
