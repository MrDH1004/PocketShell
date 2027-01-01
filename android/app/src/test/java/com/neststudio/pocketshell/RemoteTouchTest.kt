package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.Fling
import com.neststudio.pocketshell.core.PointerSpeed
import com.neststudio.pocketshell.core.RemoteGestures
import com.neststudio.pocketshell.core.RemoteGestures.Finger
import com.neststudio.pocketshell.core.RemoteOut
import com.neststudio.pocketshell.core.RemoteViewport
import com.neststudio.pocketshell.core.TypingZoom
import com.neststudio.pocketshell.core.TapSnap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Gestures, the place of the picture, and the order of what is sent on PC 화면. */
class RemoteTouchTest {
    private class Recorder : RemoteGestures.Listener {
        val events = ArrayList<String>()
        var panX = 0f; var panY = 0f; var zoom = 1f; var scrolled = 0f; var scrolledX = 0f; var fling = 0f
        var buttonDown = false
        private fun add(s: String) { if (events.lastOrNull() != s) events += s }
        override fun tap(fingers: Int, x: Float, y: Float) { events += "tap$fingers ${x.toInt()},${y.toInt()}" }
        override fun held(x: Float, y: Float) { events += "held" }
        override fun holdRelease(x: Float, y: Float) { events += "right ${x.toInt()},${y.toInt()}" }
        override fun dragStart(x: Float, y: Float) { buttonDown = true; events += "dragStart ${x.toInt()},${y.toInt()}" }
        override fun dragMove(x: Float, y: Float, dx: Float, dy: Float, dtMs: Long) = add("drag")
        override fun dragEnd() { buttonDown = false; events += "dragEnd" }
        override fun move(dx: Float, dy: Float, dtMs: Long) { panX += dx; panY += dy; add("move") }
        override fun moveEnd(vx: Float, vy: Float) { fling = vy; events += "moveEnd" }
        override fun scrollStart(x: Float, y: Float) { events += "scrollStart ${x.toInt()},${y.toInt()}" }
        override fun scroll(dx: Float, dy: Float) { scrolled += dy; scrolledX += dx; add("scroll") }
        override fun scrollEnd(vx: Float, vy: Float) { fling = vy; events += "scrollEnd" }
        override fun pinch(x: Float, y: Float, factor: Float, dx: Float, dy: Float) { zoom *= factor; add("pinch") }
    }

    private val r = Recorder()
    private val g = RemoteGestures(slop = 10f, listener = r)

    private fun move(t: Long, vararg f: Triple<Int, Float, Float>) = g.move(f.map { Finger(it.first, it.second, it.third) }, t)
    private fun f(id: Int, x: Number, y: Number) = Triple(id, x.toFloat(), y.toFloat())

    // ---- gestures

    @Test
    fun oneTwoAndThreeFingerTaps() {
        g.down(0, 100f, 100f, 0); move(20, f(0, 103, 102)); g.up(0, 103f, 102f, 80)
        // Two fingers, not landing or lifting together, trembling a little: the middle of the two.
        g.down(0, 100f, 100f, 1000); g.down(1, 200f, 120f, 1040)
        move(1060, f(0, 104, 97), f(1, 197, 123)); g.up(1, 197f, 123f, 1110); g.up(0, 104f, 97f, 1180)
        g.down(0, 90f, 100f, 2000); g.down(1, 150f, 100f, 2010); g.down(2, 210f, 100f, 2030)
        g.up(0, 90f, 100f, 2100); g.up(2, 210f, 100f, 2110); g.up(1, 150f, 100f, 2120)
        assertEquals(listOf("tap1 100,100", "tap2 150,110", "tap3 150,100"), r.events)
        assertEquals(RemoteGestures.State.IDLE, g.state)
    }

    @Test
    fun fourFingersAndALongTwoFingerRestAreNothing() {
        for (i in 0..3) g.down(i, 100f * i, 100f, 0)
        for (i in 0..3) g.up(i, 100f * i, 100f, 50)
        g.down(0, 100f, 100f, 1000); g.down(1, 200f, 100f, 1010); g.up(0, 100f, 100f, 2000); g.up(1, 200f, 100f, 2010)
        assertTrue(r.events.toString(), r.events.isEmpty())
    }

    @Test
    fun holdThenReleaseOrDrag() {
        g.down(0, 50f, 60f, 0); g.holdElapsed(450); move(500, f(0, 54, 60)); g.up(0, 54f, 60f, 900)
        g.down(0, 50f, 60f, 2000); g.holdElapsed(2450); move(2500, f(0, 80, 60)); move(2550, f(0, 120, 90)); g.up(0, 120f, 90f, 3000)
        assertEquals(listOf("held", "right 50,60", "held", "dragStart 50,60", "drag", "dragEnd"), r.events)
    }

    @Test
    fun earlyHoldCallbackIsIgnoredAndLateReleaseIsStillAHold() {
        g.down(0, 10f, 10f, 1000)
        g.holdElapsed(1100) // posted for an earlier touch
        assertEquals(RemoteGestures.State.ONE, g.state)
        g.up(0, 10f, 10f, 1000 + RemoteGestures.HOLD_MS + 10) // the callback never ran, but the time says hold
        assertEquals(listOf("right 10,10"), r.events)
    }

    @Test
    fun aMoveIsNeverAClickAndCarriesItsSpeed() {
        g.down(0, 100f, 500f, 0)
        for (i in 1..10) move(i * 10L, f(0, 100, 500 - i * 20))
        g.holdElapsed(600) // too late: already moving
        g.up(0, 100f, 300f, 105)
        assertEquals(listOf("move", "moveEnd"), r.events)
        assertEquals(-200f, r.panY, 0.01f)
        assertEquals(-2000f, r.fling, 100f)
        // Stopped before lifting: no fling.
        g.down(0, 100f, 500f, 1000); move(1010, f(0, 100, 400)); move(1020, f(0, 100, 300)); g.up(0, 100f, 300f, 1400)
        assertEquals(0f, r.fling, 0f)
    }

    @Test
    fun aFingerThatSlidesOffAtTheVeryEndIsNotATap() {
        g.down(0, 100f, 100f, 0)
        g.up(0, 140f, 100f, 60) // no move event in between
        assertFalse(r.events.any { it.startsWith("tap") })
    }

    @Test
    fun twoFingersScrollWithoutWobbleAndLeaveNoClick() {
        g.down(0, 100f, 500f, 0); g.down(1, 200f, 510f, 30)
        // The left finger is ahead, both drift sideways a little.
        move(40, f(0, 101, 492), f(1, 200, 509)); move(50, f(0, 103, 480), f(1, 201, 500))
        for (i in 1..8) move(50 + i * 10L, f(0, 103 + i, 480 - i * 20), f(1, 201 + i % 3, 500 - i * 20))
        g.up(0, 111f, 320f, 135)
        move(150, f(1, 260, 200)) // the finger still down does nothing more
        g.up(1, 260f, 200f, 200)
        assertEquals(listOf("scrollStart 150,505", "scroll", "scrollEnd"), r.events)
        assertEquals(0f, r.scrolledX, 0f)
        assertEquals(-175f, r.scrolled, 1f)
        assertTrue(r.fling < -1000f)
    }

    @Test
    fun sidewaysScroll() {
        g.down(0, 300f, 500f, 0); g.down(1, 400f, 500f, 5)
        for (i in 1..6) move(i * 10L, f(0, 300 - i * 15, 500 + i), f(1, 400 - i * 15, 500 + i))
        assertEquals(-90f, r.scrolledX, 0.01f)
        assertEquals(0f, r.scrolled, 0f)
    }

    @Test
    fun pinchApartAndAroundARestingFinger() {
        g.down(0, 200f, 500f, 0); g.down(1, 300f, 500f, 10)
        for (i in 1..10) move(10 + i * 10L, f(0, 200 - i * 5, 500), f(1, 300 + i * 5, 500))
        g.up(1, 350f, 500f, 130); move(140, f(0, 20, 20)); g.up(0, 20f, 20f, 150)
        assertEquals(listOf("pinch"), r.events)
        assertTrue("${r.zoom}", r.zoom > 1.5f && r.zoom <= 2f)
        r.events.clear(); r.zoom = 1f
        g.down(0, 200f, 500f, 1000); g.down(1, 300f, 500f, 1010)
        for (i in 1..10) move(1010 + i * 10L, f(0, 200, 500), f(1, 300 + i * 10, 500))
        assertEquals(listOf("pinch"), r.events)
        assertTrue(r.zoom > 1.4f)
    }

    @Test
    fun aFirstFingerThatMovesEarlyStillScrollsWithTheSecond() {
        g.down(0, 100f, 500f, 0); move(20, f(0, 100, 485)); g.down(1, 200f, 490f, 40)
        for (i in 1..5) move(40 + i * 10L, f(0, 100, 485 - i * 20), f(1, 200, 490 - i * 20))
        g.up(0, 100f, 385f, 100); g.up(1, 200f, 390f, 110)
        assertEquals(listOf("move", "moveEnd", "scrollStart 150,487", "scroll", "scrollEnd"), r.events)
    }

    @Test
    fun anExtraFingerEndsADragAndNothingFollows() {
        g.down(0, 0f, 0f, 0); g.holdElapsed(450); move(500, f(0, 40, 0)); g.down(1, 200f, 200f, 520)
        assertFalse(r.buttonDown)
        move(540, f(0, 80, 0), f(1, 200, 300)); g.up(1, 200f, 300f, 560); g.up(0, 80f, 0f, 600)
        assertEquals(listOf("held", "dragStart 0,0", "drag", "dragEnd"), r.events)
        r.events.clear()
        g.down(0, 0f, 0f, 1000); g.holdElapsed(1450); g.down(1, 90f, 0f, 1460); g.up(0, 0f, 0f, 1470); g.up(1, 90f, 0f, 1480)
        assertEquals(listOf("held"), r.events) // no right click with a second finger
    }

    @Test
    fun cancelReleasesADragAndStopsTheRest() {
        g.down(0, 0f, 0f, 0); g.holdElapsed(450); move(500, f(0, 40, 0))
        g.cancel()
        assertFalse(r.buttonDown)
        move(540, f(0, 80, 0)); g.up(0, 80f, 0f, 600)
        assertEquals("dragEnd", r.events.last())
        g.down(0, 5f, 5f, 1000); g.up(0, 5f, 5f, 1050) // the next touch works
        assertEquals("tap1 5,5", r.events.last())
    }

    @Test
    fun aTouchThatStopsAFlingIsNoTapAndNoHold() {
        g.down(0, 5f, 5f, 0, quiet = true); g.up(0, 5f, 5f, 50)
        g.down(0, 5f, 5f, 1000, quiet = true); g.holdElapsed(1500); g.up(0, 5f, 5f, 1600)
        assertTrue(r.events.isEmpty())
    }

    /** Random fingers coming, moving and going: a pressed button is always let go, and clicks only come from still fingers. */
    @Test
    fun noiseNeverLeavesAButtonDownOrClicksAfterMoving() {
        val rnd = Random(7)
        repeat(3000) { round ->
            r.events.clear()
            var t = round * 10_000L
            val down = LinkedHashMap<Int, Pair<Float, Float>>()
            var moved = false
            var next = 0
            repeat(rnd.nextInt(3, 40)) {
                t += rnd.nextLong(1, 120)
                when (rnd.nextInt(6)) {
                    0 -> if (down.size < 5) { val p = rnd.nextFloat() * 1000 to rnd.nextFloat() * 2000; down[next] = p; g.down(next++, p.first, p.second, t) }
                    1 -> down.keys.randomOrNull(rnd)?.let { id -> val p = down.remove(id)!!; g.up(id, p.first, p.second, t) }
                    2 -> g.holdElapsed(t)
                    else -> if (down.isNotEmpty()) {
                        for (id in down.keys) if (rnd.nextBoolean()) {
                            down[id] = down[id]!!.let { it.first + rnd.nextInt(-60, 60) to it.second + rnd.nextInt(-60, 60) }
                            moved = true
                        }
                        g.move(down.map { Finger(it.key, it.value.first, it.value.second) }, t)
                    }
                }
                if (down.isEmpty()) assertFalse("round $round", r.buttonDown)
            }
            if (rnd.nextBoolean()) g.cancel() else for ((id, p) in down.toMap()) g.up(id, p.first, p.second, ++t)
            assertFalse("round $round", r.buttonDown)
            assertEquals(r.events.count { it.startsWith("dragStart") }, r.events.count { it == "dragEnd" })
            assertEquals("round $round", RemoteGestures.State.IDLE, g.state)
            if (!moved) assertFalse(r.events.any { it == "scroll" || it == "pinch" || it == "move" })
        }
    }

    @Test
    fun aQuickSecondTapLandsOnTheFirst() {
        val s = TapSnap(30f)
        assertEquals(100f to 100f, s.place(100f, 100f, 0))
        assertEquals(100f to 100f, s.place(112f, 108f, 250))
        assertEquals(112f to 108f, s.place(112f, 108f, 400)) // a third one starts over
        assertEquals(300f to 100f, s.place(300f, 100f, 500)) // far away
    }

    @Test
    fun flingSlowsDownAndStops() {
        val fl = Fling()
        fl.start(0f, -3000f, 0, minSpeed = 500f)
        var t = 0L
        var sum = 0f
        while (true) { t += 16; sum += (fl.step(t) ?: break).second }
        assertEquals(-975f, sum, 20f) // speed x decay time
        assertTrue(t in 1000..2000)
        fl.start(0f, 100f, 0, minSpeed = 500f)
        assertFalse(fl.running)
    }

    @Test
    fun slowPointerIsFineFastPointerIsFar() {
        assertEquals(0.7f, PointerSpeed.gain(1f, 0f, 16, 3f), 0.001f)
        assertEquals(2.4f, PointerSpeed.gain(100f, 0f, 16, 3f), 0.001f)
    }

    // ---- the picture

    /** 2560x1440 monitor on a 1080x2340 phone (density 2.6). */
    private fun typingView() = RemoteViewport().apply { setView(1080f, 2340f, 0f, 220f, 0f, 190f); setContent(1920, 1080, 2560) }

    @Test
    fun typingMakesLettersReadableAndComesBack() {
        val v = typingView()
        val t = TypingZoom(v, 2.6f)
        val start = v.pose
        assertNull(t.look(0.3f, 0.9f, 0.014f, 0.1f)) // no keyboard
        t.opened(); v.setCovered(1000f)
        val to = t.look(0.12f, 0.9f, 20f / 1440f, 0.1f)!!
        val end = v.poseOf(to)
        assertEquals(start.zoom, v.pose.zoom, 0f) // not there yet
        // Mid-way the touch mapping follows what is drawn.
        v.glide(v.pose, end, 0.5f)
        val mid = v.toView(0.12f, 0.9f)!!
        val back = v.toPc(mid.first, mid.second)!!
        assertEquals(0.12f, back.first, 1e-4f); assertEquals(0.9f, back.second, 1e-4f)
        v.glide(v.pose, end, 1f)
        assertEquals(17 * 2.6f, v.scale * 20f, 0.5f)
        val p = v.toView(0.12f, 0.9f)!!
        assertTrue("caret $p", p.first in 0f..1080f && p.second in 220f..1340f)
        assertEquals(12 * 2.6f, v.toView(0.1f, 0.9f)!!.first, 1f) // the field's start at the edge
        assertNull(t.look(0.5f, 0.5f, 20f / 1440f, null)) // zoomed already
        assertEquals(1f, t.own().zoom, 0f)
        v.setCovered(0f)
        v.show(t.closed()!!)
        assertEquals(start, v.pose)
        assertNull(t.closed())
    }

    @Test
    fun typingLeavesAViewThatIsLargeEnoughOrTheUsers() {
        val v = typingView()
        v.zoomBy(6f, 540f, 1200f)
        val t = TypingZoom(v, 2.6f)
        t.opened()
        assertNull(t.look(0.5f, 0.5f, 20f / 1440f, null))
        assertNull(t.closed())

        v.fitTo(RemoteViewport.Fit.SCREEN)
        t.opened()
        v.show(t.look(0.5f, 0.5f, null, null)!!)
        t.userZoomed(); v.zoomBy(0.7f, 500f, 500f)
        assertNull(t.look(0.5f, 0.5f, null, null))
        assertNull(t.closed())
        t.opened() // next time it works again
        v.fitTo(RemoteViewport.Fit.SCREEN)
        assertNotNull(t.look(0.5f, 0.5f, null, null))
    }

    @Test
    fun typingComesBackToTheSameLetterSizeAfterARotation() {
        val v = typingView()
        v.zoomBy(2f, 540f, 1200f)
        val scale = v.scale
        val t = TypingZoom(v, 2.6f)
        t.opened()
        v.show(t.look(0.5f, 0.5f, null, null)!!)
        v.setView(2340f, 1080f, 0f, 0f, 0f, 0f)
        v.show(t.closed()!!)
        assertEquals(scale, v.scale, 1e-3f)
    }

    @Test
    fun aLongLineKeepsItsEndInView() {
        val v = typingView()
        val t = TypingZoom(v, 2.6f)
        t.opened(); v.setCovered(1000f)
        v.show(t.look(0.55f, 0.5f, 20f / 1440f, 0.05f)!!)
        assertEquals(648f, v.toView(0.55f, 0.5f)!!.first, 2f)
    }

    @Test
    fun rotationKeepsTheSizeOfAZoomedPicture() {
        val v = RemoteViewport().apply { setView(1080f, 2340f, 0f, 250f, 0f, 190f); setContent(1920, 1080, 2560) }
        v.setView(2340f, 1080f, 0f, 0f, 0f, 0f)
        assertEquals(1f, v.zoom, 1e-3f) // whole stays whole
        v.setView(1080f, 2340f, 0f, 250f, 0f, 190f)
        v.zoomBy(3f, 540f, 1200f)
        val w = v.width
        v.setView(2340f, 1080f, 0f, 0f, 0f, 0f)
        assertEquals(w, v.width, 1f)
    }

    private fun portrait() = RemoteViewport().apply {
        setView(1080f, 2340f, 0f, 200f, 0f, 200f)
        setContent(1920, 1080, 2560)
    }

    private fun assertPoint(ex: Float, ey: Float, p: Pair<Float, Float>?) {
        assertNotNull(p)
        assertEquals(ex, p!!.first, 1e-3f)
        assertEquals(ey, p.second, 1e-3f)
    }

    @Test
    fun pictureIsCenteredBetweenTheBars() {
        val v = portrait()
        assertEquals(1080f, v.width, 0.1f)
        assertEquals(607.5f, v.height, 0.1f)
        assertPoint(0.5f, 0.5f, v.toPc(540f, 1170f))
        assertPoint(0f, 0f, v.toPc(0f, 1170f - 303.75f))
        assertNull(v.toPc(540f, 300f)) // above the picture
        assertPoint(0.5f, 0f, v.toPc(540f, 300f, clamp = true))
        assertFalse(v.canPan)
        assertNull(RemoteViewport().toPc(1f, 1f))
        // A monitor standing upright: bars left and right.
        v.setView(2340f, 1080f, 0f, 0f, 0f, 0f); v.setContent(1080, 1920, 1080)
        assertPoint(0.5f, 1f, v.toPc(1170f, 1080f))
        assertNull(v.toPc(10f, 500f))
    }

    @Test
    fun zoomKeepsThePointUnderTheFingersAndPanStopsAtTheEdges() {
        val v = portrait()
        v.zoomBy(2.5f, 540f, 1170f)
        val at = v.toPc(700f, 1200f)!!
        v.zoomBy(1.6f, 700f, 1200f)
        assertPoint(at.first, at.second, v.toPc(700f, 1200f))
        assertEquals(4f, v.zoom, 1e-3f)
        assertTrue(v.canPan)
        v.panBy(99999f, 99999f)
        assertPoint(0f, 0f, v.toPc(0f, 200f)) // the PC's top-left corner under the top bar
        v.panBy(-99999f, -99999f)
        assertPoint(1f, 1f, v.toPc(1080f, 2140f))
        v.zoomBy(0.01f, 0f, 0f)
        assertEquals(1f, v.zoom, 0f)
        v.zoomBy(100f, 0f, 0f)
        assertEquals(RemoteViewport.MAX_ZOOM, v.zoom, 1e-3f)
    }

    @Test
    fun toViewIsTheInverseAtAnyZoom() {
        val v = portrait()
        v.zoomBy(3.3f, 200f, 900f); v.panBy(-130f, 44f)
        for ((x, y) in listOf(0.1f to 0.2f, 0.5f to 0.5f, 0.93f to 0.07f)) {
            val p = v.toView(x, y)!!
            assertPoint(x, y, v.toPc(p.first, p.second))
        }
    }

    @Test
    fun theKeyboardDoesNotCoverWhatIsTypedInto() {
        val v = portrait()
        v.zoomBy(3f, 540f, 1170f)
        v.setCovered(1100f) // keyboard and key row
        val bottom = 2340f - 1100f
        assertTrue(v.ensureVisible(0.5f, 0.98f, 100f))
        val p = v.toView(0.5f, 0.98f)!!
        assertTrue("$p", p.second <= bottom - 30f && p.second >= 200f)
        assertFalse(v.ensureVisible(0.5f, 0.98f, 100f)) // already there: no more moving
        // Landscape, whole picture: only a strip is left, the picture moves up without changing its size.
        v.setCovered(0f); v.setView(2340f, 1080f, 0f, 0f, 0f, 0f); v.fitTo(RemoteViewport.Fit.SCREEN)
        val h = v.height
        v.setCovered(700f)
        v.ensureVisible(0.3f, 0.9f, 100f)
        assertEquals(h, v.height, 0f)
        assertTrue(v.toView(0.3f, 0.9f)!!.second < 380f)
        v.setCovered(0f) // closed: back to the whole picture
        assertEquals(0f, v.y, 0f)
    }

    @Test
    fun fitFillAndRealSize() {
        val v = portrait()
        v.fitTo(RemoteViewport.Fit.FILL)
        assertEquals(1940f, v.height, 0.5f)
        v.fitTo(RemoteViewport.Fit.ACTUAL)
        assertEquals(2560f, v.width, 0.5f) // one PC pixel (of 2560) = one phone pixel
        v.fitTo(RemoteViewport.Fit.SCREEN)
        assertEquals(1080f, v.width, 0.5f)
    }

    @Test
    fun rotationAndMonitorSwitchKeepWhatIsLookedAt() {
        val v = portrait()
        v.zoomBy(3f, 540f, 1170f); v.panBy(300f, -100f)
        val look = v.look()
        v.setView(2340f, 1080f, 0f, 0f, 0f, 0f)
        assertEquals(look.cx, v.look().cx, 0.01f)
        v.setContent(1080, 1920, 1080); v.show(RemoteViewport.Look(1f, 0.5f, 0.5f)) // another monitor
        v.setContent(1920, 1080, 2560); v.show(look)
        assertEquals(3f, v.zoom, 1e-3f)
        assertEquals(look.cx, v.look().cx, 0.01f)
    }

    @Test
    fun draggingAtTheEdgePullsThePicture() {
        val v = portrait()
        assertEquals(0f to 0f, v.edgePull(540f, 1000f, 100f))
        assertTrue(v.edgePull(20f, 1000f, 100f).first > 0.5f) // at the left: the picture comes in from the left
        assertTrue(v.edgePull(1070f, 2130f, 100f).let { it.first < 0f && it.second < 0f })
    }

    // ---- sending

    @Test
    fun movesAreMergedAndNeverOvertakeAClick() {
        val sent = ArrayList<String>()
        val o = RemoteOut(16) { sent += it }
        o.move("m1", 0); o.move("m2", 4); o.move("m3", 8)
        assertEquals(listOf("m1"), sent)
        o.tick(16)
        assertEquals(listOf("m1", "m3"), sent)
        o.move("m4", 20)
        o.now("click", 21) // the move still waiting goes first
        o.tick(40)
        assertEquals(listOf("m1", "m3", "m4", "click"), sent)
    }

    @Test
    fun aRestingDragReportsIn() {
        val sent = ArrayList<String>()
        val o = RemoteOut(16) { sent += it }
        o.keepAlive(0, 1000)
        assertTrue(sent.isEmpty()) // nothing to repeat
        o.move("m", 100); o.keepAlive(600, 1000); o.keepAlive(1100, 1000); o.keepAlive(1200, 1000)
        assertEquals(listOf("m", "m"), sent)
        o.clear(); o.keepAlive(9000, 1000)
        assertEquals(2, sent.size)
    }
}
