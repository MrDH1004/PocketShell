package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ImeBridge
import com.neststudio.pocketshell.core.RemoteKeys
import com.neststudio.pocketshell.core.ScreenProtocol
import com.neststudio.pocketshell.core.ScreenQuality
import com.neststudio.pocketshell.core.StreamUse
import com.neststudio.pocketshell.core.WheelAccumulator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlTest {
    /** Key order differs between org.json builds: compare as maps / lists. */
    private fun canon(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { canon(v.get(it)) }
        is JSONArray -> (0 until v.length()).map { canon(v.get(it)) }
        else -> v
    }

    private fun assertJson(expected: String, actual: String) = assertEquals(canon(JSONObject(expected)), canon(JSONObject(actual)))

    @Test
    fun wheelKeepsTheRemainderAndFollowsTheFinger() {
        val w = WheelAccumulator(pxPerNotch = 40f)
        w.add(0f, -10f) // finger up a quarter notch: scroll down
        assertEquals(0 to -30, w.take())
        w.add(0f, -50f)
        assertEquals(0 to -150, w.take())
        w.add(-20f, 0f) // finger left: scroll right
        assertEquals(60 to 0, w.take())
        w.add(0f, 0.1f)
        assertEquals(0 to 0, w.take()) // less than a unit stays for later
        w.reset()
        assertEquals(0 to 0, w.take())
    }

    // ---- keyboard

    /** What the PC's text field holds after everything the bridge sent. */
    private class Pc {
        val text = StringBuilder()
        var keys = 0
        val preview = ArrayList<String>()
        val out = ArrayList<ImeBridge.Out>()
        val bridge = ImeBridge({ o ->
            out += o
            when (o) {
                is ImeBridge.Out.Text -> text.append(o.text)
                is ImeBridge.Out.Key -> {
                    keys++
                    if (o.vk == RemoteKeys.VK_BACK && text.isNotEmpty()) text.setLength(text.offsetByCodePoints(text.length, -1))
                }
            }
        }, { preview += it })
    }

    @Test
    fun koreanGoesOutSyllableBySyllableAndNeverTakesAnythingBack() {
        val pc = Pc()
        // 안녕하세요, composed as one word by the keyboard.
        for (t in listOf("ㅇ", "아", "안", "안ㄴ", "안녀", "안녕", "안녕ㅎ", "안녕하", "안녕핫", "안녕하세", "안녕하셍", "안녕하세요")) {
            pc.bridge.setComposing(t)
            assertEquals(t.dropLast(1), pc.text.toString())
            assertEquals(t.takeLast(1), pc.preview.last())
        }
        pc.bridge.commit("안녕하세요")
        pc.bridge.commit(" ")
        assertEquals("안녕하세요 ", pc.text.toString())
        assertEquals(0, pc.keys)
        assertEquals("", pc.preview.last())
    }

    @Test
    fun koreanCommittedSyllableBySyllable() {
        val pc = Pc()
        pc.bridge.setComposing("한"); pc.bridge.commit("한")
        pc.bridge.setComposing("그"); pc.bridge.setComposing("글")
        pc.bridge.finishComposing() // keyboard closed
        assertEquals("한글", pc.text.toString())
        assertEquals(0, pc.keys)
    }

    @Test
    fun finalConsonantMovesToTheNextSyllable() {
        val pc = Pc()
        for (t in listOf("각", "가가")) pc.bridge.setComposing(t) // 각 + ㅏ
        pc.bridge.finishComposing()
        assertEquals("가가", pc.text.toString())
        assertEquals(0, pc.keys)
    }

    @Test
    fun theHeldSyllableGoesOutWhenTypingRestsAndIsReplacedIfItGrows() {
        val pc = Pc()
        pc.bridge.setComposing("날"); pc.bridge.setComposing("날씨")
        pc.bridge.rest()
        assertEquals("날씨", pc.text.toString())
        assertEquals("", pc.preview.last())
        pc.bridge.setComposing("날씬") // one more consonant after the pause
        assertEquals("날씬", pc.text.toString())
        assertEquals(1, pc.keys)
        pc.bridge.setComposing("날씨네")
        pc.bridge.commit("날씨네")
        assertEquals("날씨네", pc.text.toString())
    }

    @Test
    fun latinFollowsLetterByLetterAndAutocorrectReplacesOnlyWhatDiffers() {
        val pc = Pc()
        for (t in listOf("t", "te", "teh")) pc.bridge.setComposing(t)
        assertEquals("teh", pc.text.toString())
        pc.bridge.commit("the ")
        assertEquals("the ", pc.text.toString())
        assertEquals(2, pc.keys)
    }

    @Test
    fun backspaceInsideAComposition() {
        val pc = Pc()
        pc.bridge.setComposing("hello")
        pc.bridge.setComposing("hell")
        assertEquals("hell", pc.text.toString())
        pc.bridge.commit("hell")
        pc.bridge.setComposing("안녕")
        pc.bridge.setComposing("안녀") // the held syllable only: nothing to take back
        assertEquals("hell안", pc.text.toString())
        pc.bridge.setComposing("안")
        pc.bridge.setComposing("아")
        pc.bridge.setComposing("") // all of it deleted
        assertEquals("hell", pc.text.toString())
    }

    @Test
    fun emojiIsNeverSplit() {
        val pc = Pc()
        pc.bridge.setComposing("😀"); pc.bridge.setComposing("😁") // same first half of the surrogate pair
        assertEquals("😁", pc.text.toString())
        pc.bridge.commit("😁")
        pc.bridge.commit("👨‍👩‍👧")
        assertEquals("😁👨‍👩‍👧", pc.text.toString())
        for (o in pc.out) if (o is ImeBridge.Out.Text) {
            assertFalse(o.text.first().isLowSurrogate())
            assertFalse(o.text.last().isHighSurrogate())
        }
    }

    @Test
    fun japaneseReadingWaitsForItsConversion() {
        val pc = Pc()
        pc.bridge.setComposing("かんじ")
        assertEquals("", pc.text.toString())
        pc.bridge.commit("漢字")
        assertEquals("漢字", pc.text.toString())
        assertEquals(0, pc.keys)
    }

    /** Every prefix of a long fast text through a composing keyboard ends up on the PC exactly. */
    @Test
    fun fastTypingArrivesWhole() {
        val pc = Pc()
        val words = "빠르게 치는 글 typing FAST 그리고 숫자 123 😀 끝".split(' ')
        for ((i, w) in words.withIndex()) {
            for (n in 1..w.length) pc.bridge.setComposing(w.take(n))
            if (i % 3 == 0) pc.bridge.rest()
            pc.bridge.commit("$w ")
        }
        assertEquals(words.joinToString(" ") + " ", pc.text.toString())
    }

    @Test
    fun backspaceOutsideACompositionIsOnThePc() {
        val pc = Pc()
        pc.bridge.setComposing("가")
        pc.bridge.delete(1, 0) // the IME edits its composing text: nothing on the PC
        assertTrue(pc.out.isEmpty())
        pc.bridge.setComposing("")
        pc.bridge.delete(2, 1)
        assertEquals(
            listOf(ImeBridge.Out.Key(RemoteKeys.VK_BACK), ImeBridge.Out.Key(RemoteKeys.VK_BACK), ImeBridge.Out.Key(RemoteKeys.VK_DELETE)),
            pc.out,
        )
    }

    private fun bridge(): Triple<ImeBridge, MutableList<ImeBridge.Out>, MutableList<String>> {
        val out = ArrayList<ImeBridge.Out>()
        val preview = ArrayList<String>()
        return Triple(ImeBridge({ out += it }, { preview += it }), out, preview)
    }

    @Test
    fun withAModifierOnEveryCharacterGoesAtOnce() {
        val out = ArrayList<ImeBridge.Out>()
        val b = ImeBridge({ out += it }, {}, shortcut = { true })
        b.setComposing("ㅊ") // Ctrl is on, the Korean keyboard open
        assertEquals(listOf<ImeBridge.Out>(ImeBridge.Out.Text("ㅊ")), out)
    }

    @Test
    fun hardwareKeyboardCombinations() {
        val (b, out, _) = bridge()
        b.key(31, 0, setOf("ctrl")) // KEYCODE_C
        b.key(76, 0, setOf("ctrl", "shift")) // KEYCODE_SLASH
        b.key(21, 0, setOf("shift")) // Shift + left: select
        b.key(135, 0) // F5
        b.key(31, 'C'.code, setOf("shift")) // just a capital letter
        b.key(1000, 0, setOf("ctrl")) // unknown
        assertEquals(
            listOf(
                ImeBridge.Out.Key(0x43, setOf("ctrl")), ImeBridge.Out.Key(0xBF, setOf("ctrl", "shift")),
                ImeBridge.Out.Key(RemoteKeys.VK_LEFT, setOf("shift")), ImeBridge.Out.Key(0x74), ImeBridge.Out.Text("C"),
            ),
            out,
        )
    }

    @Test
    fun modifiersOnceLockedAndWinAlone() {
        val m = com.neststudio.pocketshell.core.StickyMods()
        m.tap("ctrl", 0)
        assertEquals(setOf("ctrl"), m.active)
        m.used()
        assertTrue(m.active.isEmpty())
        m.tap("ctrl", 1000); m.tap("ctrl", 1200) // double tap: stays
        assertTrue(m.isLocked("ctrl"))
        m.tap("shift", 1300)
        m.used()
        assertEquals(setOf("ctrl"), m.active)
        m.tap("ctrl", 5000)
        assertTrue(m.active.isEmpty())
        m.tap("alt", 6000); m.tap("alt", 7000) // two slow taps: on, off
        assertTrue(m.active.isEmpty())
        assertFalse(m.tap("win", 8000))
        assertTrue(m.tap("win", 8100)) // Win alone: the Start menu
        assertTrue(m.active.isEmpty())
    }

    @Test
    fun keyEventsFlushComposingFirst() {
        val (b, out, _) = bridge()
        b.setComposing("안")
        b.key(66, 0) // KEYCODE_ENTER
        b.key(67, 0) // KEYCODE_DEL
        b.key(29, 'a'.code) // KEYCODE_A from a hardware keyboard
        b.key(0, 0) // nothing
        assertEquals(
            listOf(ImeBridge.Out.Text("안"), ImeBridge.Out.Key(RemoteKeys.VK_RETURN), ImeBridge.Out.Key(RemoteKeys.VK_BACK), ImeBridge.Out.Text("a")),
            out,
        )
    }

    @Test
    fun typedCharacterKeyCommitsTheComposingTextFirst() {
        val (b, out, _) = bridge()
        b.setComposing("가")
        b.key(29, 'a'.code)
        assertEquals(listOf(ImeBridge.Out.Text("가"), ImeBridge.Out.Text("a")), out)
        assertEquals("", b.composing)
    }

    @Test
    fun stickyModifiersTurnALetterIntoAShortcut() {
        assertJson("""{"type":"key","vk":67,"mods":["ctrl"]}""", RemoteKeys.forText("c", setOf("ctrl")))
        assertJson("""{"type":"key","vk":86,"mods":["ctrl","shift"]}""", RemoteKeys.forText("V", linkedSetOf("shift", "ctrl")))
        assertJson("""{"type":"key","vk":69,"mods":["win"]}""", RemoteKeys.forText("e", setOf("win")))
        // Shift alone, no modifier, or text that is not one key: typed as is.
        assertJson("""{"type":"text","text":"A"}""", RemoteKeys.forText("A", setOf("shift")))
        assertJson("""{"type":"text","text":"c"}""", RemoteKeys.forText("c", emptySet()))
        assertJson("""{"type":"text","text":"한"}""", RemoteKeys.forText("한", setOf("ctrl")))
        assertJson("""{"type":"key","vk":67,"mods":["ctrl"]}""", RemoteKeys.forText("ㅊ", setOf("ctrl"))) // the C key
        assertEquals(listOf("ctrl", "alt", "win"), RemoteKeys.ordered(linkedSetOf("win", "alt", "ctrl")))
    }

    // ---- messages

    @Test
    fun messagesMatchTheHostSchema() {
        val click = JSONObject(ScreenProtocol.mouseMessage("click", 0.123456f, 1.5f, monitor = 1, button = "right", count = 2))
        assertEquals("mouse", click.getString("type"))
        assertEquals("click", click.getString("action"))
        assertEquals(0.1235, click.getDouble("x"), 1e-9)
        assertEquals(1.0, click.getDouble("y"), 1e-9) // clamped
        assertEquals(1, click.getInt("monitor"))
        assertEquals("right", click.getString("button"))
        assertEquals(2, click.getInt("count"))
        val wheel = JSONObject(ScreenProtocol.mouseMessage("wheel", 0.5f, 0.5f, 0, dx = 60, dy = -120))
        assertEquals(60, wheel.getInt("dx"))
        assertEquals(-120, wheel.getInt("dy"))
        assertFalse(wheel.has("button"))
        assertJson("""{"type":"key","vk":9}""", ScreenProtocol.keyMessage(RemoteKeys.VK_TAB))
        assertJson("""{"type":"text","text":"줄1\n줄2"}""", ScreenProtocol.textMessage("줄1\n줄2"))
        assertJson("""{"type":"control","on":true}""", ScreenProtocol.controlMessage(true))
        assertJson("""{"type":"monitor","index":2}""", ScreenProtocol.monitorMessage(2))
    }

    @Test
    fun parsesHelloWithMonitorsAndTheControlMessages() {
        val hello = ScreenProtocol.parseControl(
            """{"type":"hello","encoder":"hw","name":"x","width":1920,"height":1080,"fps":30,"monitor":"\\\\.\\DISPLAY2","index":1,""" +
                """"monitors":[{"index":0,"name":"\\\\.\\DISPLAY1","x":0,"y":0,"width":2560,"height":1440,"primary":true,"rotation":1},""" +
                """{"index":1,"name":"\\\\.\\DISPLAY2","x":-1920,"y":200,"width":1920,"height":1080,"primary":false,"rotation":1}]}""",
        ) as ScreenProtocol.Control.Hello
        assertEquals(1, hello.index)
        assertEquals(2, hello.monitors.size)
        assertEquals(ScreenProtocol.Monitor(1, "\\\\.\\DISPLAY2", -1920, 200, 1920, 1080, false), hello.monitors[1])
        assertEquals(
            ScreenProtocol.Control.Remote(allowed = true, active = false, message = "다른 기기가 조작 중"),
            ScreenProtocol.parseControl("""{"type":"control","allowed":true,"active":false,"message":"다른 기기가 조작 중"}"""),
        )
        assertEquals(
            ScreenProtocol.Control.Remote(allowed = true, active = true, message = null),
            ScreenProtocol.parseControl("""{"type":"control","allowed":true,"active":true,"message":null}"""),
        )
        assertEquals(ScreenProtocol.Control.Cursor(0.25f, 0.75f, true), ScreenProtocol.parseControl("""{"type":"cursor","x":0.25,"y":0.75,"visible":true}"""))
        assertEquals(ScreenProtocol.Control.Focus(true), ScreenProtocol.parseControl("""{"type":"focus","editable":true}"""))
        assertEquals(ScreenProtocol.Control.Notice("관리자"), ScreenProtocol.parseControl("""{"type":"notice","message":"관리자"}"""))
    }

    @Test
    fun useIsTheAverageOfTheLastSeconds() {
        val u = StreamUse()
        for (i in 0 until 100) u.add(10_000, 1000L + i * 100) // 100 KB a second
        assertEquals(6.0, u.mbPerMinute(10_900), 0.2)
        assertEquals(0.0, u.mbPerMinute(20_000), 0.0)
    }

    @Test
    fun screenUrlAsksForTheMonitorOnlyWhenNotTheFirst() {
        val q = ScreenQuality.Ask(1920, 30, 3000)
        assertEquals("max=1920&fps=30&kbps=3000&ack=1&maxfps=30&maxkbps=3000", ScreenProtocol.query(q))
        assertEquals("max=1920&fps=30&kbps=3000&ack=1&maxfps=30&maxkbps=3000&monitor=2", ScreenProtocol.query(q, 2))
    }

    @Test
    fun qualityFollowsTheChoiceTheNetworkAndTheDecoder() {
        assertEquals(ScreenQuality.Ask(1920, 30, 3000, 60, 12_000), ScreenQuality.AUTO.ask(2340, 2560, metered = false))
        assertEquals(ScreenQuality.Ask(1280, 15, 1000), ScreenQuality.AUTO.ask(2340, 2560, metered = true))
        // Mobile data: at most 7.5 MB a minute while the picture moves, whatever the phone and the connection could do.
        for (side in listOf(1280, 1920, 2340, 3200)) {
            val a = ScreenQuality.AUTO.ask(side, 3840, metered = true)
            assertTrue(a.maxKbps <= 1000 && a.kbps <= 1000 && a.maxFps <= 15 && a.maxSize <= 1280)
        }
        assertEquals(ScreenQuality.Ask(1280, 15, 1000), ScreenQuality.SAVING.ask(2340, 2560, metered = false))
        assertEquals(ScreenQuality.Ask(1920, 30, 8000, 60, 20_000), ScreenQuality.SHARP.ask(2340, 1920, metered = true)) // chosen on purpose
        assertEquals(ScreenQuality.AUTO, ScreenQuality.of("gone"))
    }

    @Test
    fun newMessagesAndWhatAnOlderPcSends() {
        assertJson("""{"type":"mouse","action":"click","x":0.5,"y":0.5,"monitor":0,"mods":["ctrl"]}""",
            ScreenProtocol.mouseMessage("click", 0.5f, 0.5f, 0, mods = listOf("ctrl")))
        assertJson("""{"type":"mouse","action":"down","x":0.5,"y":0.5,"monitor":0,"alive":true}""", ScreenProtocol.mouseMessage("down", 0.5f, 0.5f, 0, alive = true))
        assertJson("""{"type":"clip","action":"set","text":"가\n\"b\""}""", ScreenProtocol.clipSetMessage("가\n\"b\""))
        assertJson("""{"type":"clip","action":"get"}""", ScreenProtocol.clipGetMessage())
        // No features, no places: everything that needs them stays hidden.
        assertEquals(emptySet<String>(), (ScreenProtocol.parseControl("""{"type":"control","allowed":true,"active":true}""") as ScreenProtocol.Control.Remote).features)
        assertNull((ScreenProtocol.parseControl("""{"type":"focus","editable":true}""") as ScreenProtocol.Control.Focus).caret)
        val f = ScreenProtocol.parseControl("""{"type":"focus","editable":true,"caret":[0.5,0.25,0.01,0.02],"field":null}""") as ScreenProtocol.Control.Focus
        assertEquals(0.26f, f.caret!!.centerY, 1e-6f)
        assertNull(f.field)
        assertEquals(ScreenProtocol.Control.Clip("글", false, null), ScreenProtocol.parseControl("""{"type":"clip","text":"글","truncated":false,"error":null}"""))
        assertNull(ScreenProtocol.parseControl("""{"type":"caret","caret":null}"""))
        assertNull(ScreenProtocol.parseControl("""{"type":"something-newer"}"""))
    }

    @Test
    fun framesAreAcknowledged() {
        assertEquals("""{"type":"ack","ts":1234567}""", ScreenProtocol.ackMessage(1234567))
        assertEquals("""{"type":"ack","ts":5,"q":4}""", ScreenProtocol.ackMessage(5, 4))
        assertEquals(0L, ScreenProtocol.pingTime("""{"type":"ping","ts":0}"""))
        assertEquals(null, ScreenProtocol.pingTime("""{"type":"ping"}"""))
        assertEquals(null, ScreenProtocol.pingTime("""{"type":"cursor","x":0,"y":0}"""))
    }

    @Test
    fun pointerShapeIsOptional() {
        val old = ScreenProtocol.parseControl("""{"type":"cursor","x":0.5,"y":0.25,"visible":true}""")
        assertEquals(ScreenProtocol.Control.Cursor(0.5f, 0.25f, true), old)
        assertEquals("text", (ScreenProtocol.parseControl("""{"type":"cursor","x":0,"y":0,"visible":true,"shape":"text"}""") as ScreenProtocol.Control.Cursor).shape)
    }
}
