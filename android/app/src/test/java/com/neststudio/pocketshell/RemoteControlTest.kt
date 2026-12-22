package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ImeBridge
import com.neststudio.pocketshell.core.RemoteKeys
import com.neststudio.pocketshell.core.ScreenGeometry
import com.neststudio.pocketshell.core.ScreenProtocol
import com.neststudio.pocketshell.core.Throttle
import com.neststudio.pocketshell.core.TouchGestures
import com.neststudio.pocketshell.core.WheelAccumulator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private fun assertPoint(ex: Float, ey: Float, p: Pair<Float, Float>?, eps: Float = 1e-4f) {
        assertNotNull(p)
        assertEquals(ex, p!!.first, eps)
        assertEquals(ey, p.second, eps)
    }

    // ---- touch → PC mapping

    @Test
    fun landscapeVideoInPortraitViewIsLetterboxedTopAndBottom() {
        // 1080x2000 view, 1920x1080 video: fit width (scale 0.5625), picture 1080x607.5 centered vertically.
        val g = ScreenGeometry(1080f, 2000f, 1920, 1080)
        val top = (2000f - 607.5f) / 2f
        assertPoint(0f, 0f, g.toPc(0f, top))
        assertPoint(0.5f, 0.5f, g.toPc(540f, 1000f))
        assertPoint(1f, 1f, g.toPc(1080f, top + 607.5f))
        assertNull(g.toPc(540f, 100f)) // black bar above the picture
        assertPoint(0.5f, 0f, g.toPc(540f, 100f, clamp = true))
    }

    @Test
    fun portraitMonitorInLandscapeViewIsPillarboxed() {
        // A monitor rotated to portrait streams as a portrait picture (the PC turns it): bars left and right.
        val g = ScreenGeometry(2000f, 1000f, 1080, 1920)
        val pw = 1080f * (1000f / 1920f)
        val left = (2000f - pw) / 2f
        assertPoint(0f, 0f, g.toPc(left, 0f))
        assertPoint(1f, 0.5f, g.toPc(left + pw, 500f))
        assertNull(g.toPc(10f, 500f))
    }

    @Test
    fun zoomAndPanAreUndone() {
        // Zoomed 2x and moved so the view's top-left shows content point (270, 500) of the 1080x2000 view.
        val g = ScreenGeometry(1080f, 2000f, 1920, 1080, scale = 2f, tx = -540f, ty = -1000f)
        val top = (2000f - 607.5f) / 2f
        assertPoint(0.5f, (800f - top) / 607.5f, g.toPc(540f, 600f)) // content y (600 + 1000) / 2
        assertNull(g.toPc(540f, 0f)) // content y 500: the black bar above the picture
        assertPoint(0.5f, 0.5f, g.toPc(540f, 1000f)) // the view's center still shows the picture's center
        assertPoint(0.25f, 0.5f, g.toPc(0f, 1000f))
    }

    @Test
    fun toViewIsTheInverse() {
        val g = ScreenGeometry(1080f, 2000f, 2560, 1440, scale = 3f, tx = -700f, ty = -1500f)
        for ((x, y) in listOf(0.1f to 0.2f, 0.5f to 0.5f, 0.93f to 0.07f)) {
            val v = g.toView(x, y)!!
            assertPoint(x, y, g.toPc(v.first, v.second))
        }
        assertNull(ScreenGeometry(0f, 0f, 1920, 1080).toPc(1f, 1f)) // not laid out yet
        assertNull(ScreenGeometry(1080f, 2000f, 0, 0).toView(0.5f, 0.5f)) // no hello yet
    }

    // ---- gestures

    private class Recorder : TouchGestures.Listener {
        val events = ArrayList<String>()
        override fun tap(x: Float, y: Float) { events += "tap ${x.toInt()},${y.toInt()}" }
        override fun held() { events += "held" }
        override fun rightClick(x: Float, y: Float) { events += "right ${x.toInt()},${y.toInt()}" }
        override fun dragStart(x: Float, y: Float) { events += "dragStart ${x.toInt()},${y.toInt()}" }
        override fun dragMove(x: Float, y: Float) { events += "dragMove ${x.toInt()},${y.toInt()}" }
        override fun dragEnd(x: Float, y: Float) { events += "dragEnd ${x.toInt()},${y.toInt()}" }
        override fun scroll(dx: Float, dy: Float) { events += "scroll ${dx.toInt()},${dy.toInt()}" }
    }

    private fun gestures(): Pair<TouchGestures, Recorder> {
        val r = Recorder()
        return TouchGestures(slop = 10f, listener = r) to r
    }

    @Test
    fun tapIsAClickAndAQuickSecondTapLandsOnTheFirst() {
        val (g, r) = gestures()
        g.down(100f, 100f, 0); g.move(103f, 102f); g.up(103f, 102f, 80)
        g.down(112f, 108f, 250); g.up(112f, 108f, 300) // within the double-click time and near: snapped
        g.down(112f, 108f, 2000); g.up(112f, 108f, 2050) // much later: where it is
        assertEquals(listOf("tap 100,100", "tap 100,100", "tap 112,108"), r.events)
    }

    @Test
    fun farSecondTapIsNotSnapped() {
        val (g, r) = gestures()
        g.down(100f, 100f, 0); g.up(100f, 100f, 50)
        g.down(300f, 100f, 200); g.up(300f, 100f, 250)
        assertEquals(listOf("tap 100,100", "tap 300,100"), r.events)
    }

    @Test
    fun holdThenReleaseIsARightClick() {
        val (g, r) = gestures()
        g.down(50f, 60f, 0)
        g.holdElapsed(TouchGestures.HOLD_MS)
        g.move(54f, 60f) // within slop
        g.up(54f, 60f, 900)
        assertEquals(listOf("held", "right 50,60"), r.events)
    }

    @Test
    fun holdThenMoveIsADragFromTheDownPoint() {
        val (g, r) = gestures()
        g.down(50f, 60f, 0)
        g.holdElapsed(TouchGestures.HOLD_MS)
        g.move(80f, 60f)
        g.move(120f, 90f)
        g.up(120f, 90f, 1500)
        assertEquals(listOf("held", "dragStart 50,60", "dragMove 80,60", "dragMove 120,90", "dragEnd 120,90"), r.events)
    }

    @Test
    fun quickSwipeScrollsAndNeverClicks() {
        val (g, r) = gestures()
        g.down(100f, 500f, 0)
        g.move(100f, 480f) // beyond slop: scroll from the down point
        g.move(100f, 450f)
        g.holdElapsed(TouchGestures.HOLD_MS) // too late: already scrolling
        g.up(100f, 450f, 600)
        assertEquals(listOf("scroll 0,-20", "scroll 0,-30"), r.events)
    }

    @Test
    fun earlyHoldCallbackIsIgnoredAndLateReleaseIsStillARightClick() {
        val (g, r) = gestures()
        g.down(10f, 10f, 1000)
        g.holdElapsed(1100) // posted too early (not HOLD_MS yet)
        assertEquals(TouchGestures.State.PENDING, g.state)
        g.up(10f, 10f, 1000 + TouchGestures.HOLD_MS + 10) // the callback never ran, but the time says hold
        assertEquals(listOf("right 10,10"), r.events)
    }

    @Test
    fun secondFingerCancelsAndReleasesADrag() {
        val (g, r) = gestures()
        g.down(0f, 0f, 0); g.holdElapsed(500); g.move(40f, 0f)
        g.cancel()
        g.move(80f, 0f) // the remaining finger does nothing
        g.up(80f, 0f, 900)
        assertEquals(listOf("held", "dragStart 0,0", "dragMove 40,0", "dragEnd 40,0"), r.events)

        val (g2, r2) = gestures()
        g2.down(0f, 0f, 0); g2.cancel(); g2.up(0f, 0f, 50) // pinch started right away: no tap
        assertTrue(r2.events.isEmpty())
    }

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

    @Test
    fun throttleLetsOneThroughPerInterval() {
        val t = Throttle(20)
        assertTrue(t.ready(0))
        assertFalse(t.ready(10))
        assertTrue(t.ready(20))
        t.reset()
        assertTrue(t.ready(21))
    }

    // ---- keyboard

    private fun bridge(): Triple<ImeBridge, MutableList<ImeBridge.Out>, MutableList<String>> {
        val out = ArrayList<ImeBridge.Out>()
        val preview = ArrayList<String>()
        return Triple(ImeBridge({ out += it }, { preview += it }), out, preview)
    }

    @Test
    fun koreanComposingStaysOnThePhoneUntilCommitted() {
        val (b, out, preview) = bridge()
        b.setComposing("ㅎ"); b.setComposing("하"); b.setComposing("한")
        assertTrue(out.isEmpty())
        b.commit("한") // next syllable starts
        b.setComposing("ㄱ"); b.setComposing("그"); b.setComposing("글")
        b.finishComposing() // focus moves away / keyboard closed
        assertEquals(listOf(ImeBridge.Out.Text("한"), ImeBridge.Out.Text("글")), out)
        assertEquals(listOf("ㅎ", "하", "한", "", "ㄱ", "그", "글", ""), preview)
    }

    @Test
    fun backspaceWhileComposingIsLocalAndOtherwiseOnThePc() {
        val (b, out, _) = bridge()
        b.setComposing("가")
        b.delete(1, 0) // the IME edits its composing text: nothing on the PC
        assertTrue(out.isEmpty())
        b.setComposing("")
        b.delete(2, 1)
        assertEquals(
            listOf(ImeBridge.Out.Key(RemoteKeys.VK_BACK), ImeBridge.Out.Key(RemoteKeys.VK_BACK), ImeBridge.Out.Key(RemoteKeys.VK_DELETE)),
            out,
        )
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
    fun screenUrlAsksForTheMonitorOnlyWhenNotTheFirst() {
        assertEquals("max=1920&fps=30", ScreenProtocol.query(1920, 30))
        assertEquals("max=1920&fps=30&monitor=2", ScreenProtocol.query(1920, 30, 2))
    }
}
