package com.neststudio.pocketshell

import android.app.Activity
import android.content.Intent
import android.text.Spanned
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.ui.FileViewerActivity
import com.neststudio.pocketshell.ui.MdView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device check of the markdown viewer against a paired test PC: run with `-e md <PC path>` of a writable markdown file
 * of a few screens (its first line gets a mark and is saved back). `-e big <PC path>` also times a large one. Logs to
 * "MdViewerTest", pictures in the app's external files folder. Skipped without the arguments.
 */
@RunWith(AndroidJUnit4::class)
class MdViewerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val device = UiDevice.getInstance(inst)
    private val ctx = inst.targetContext
    private lateinit var path: String

    @Before fun argument() {
        path = args.getString("md").orEmpty()
        assumeTrue("pass -e md <PC path>", path.isNotBlank())
    }

    private fun open(p: String) = ctx.startActivity(FileViewerActivity.intent(ctx, p, PcPath.name(p), -1)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))

    private fun <T> ui(f: () -> T): T { var r: Result<T>? = null; inst.runOnMainSync { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun viewer(): Activity? = ui { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() as? FileViewerActivity }
    private fun <T : View> find(c: Class<T>): T? = viewer()?.let { a -> ui { find(a.window.decorView, c) } }
    private fun <T : View> find(v: View, c: Class<T>): T? {
        if (c.isInstance(v) && v.isShown) return c.cast(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), c)?.let { return it }
        return null
    }
    private fun until(what: String, ms: Long = 15_000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok()) { assertTrue("timeout: $what", System.currentTimeMillis() < end); Thread.sleep(50) }
    }
    private fun tap(desc: String) = device.wait(Until.findObject(By.desc(desc)), 5000).also { assertNotNull(desc, it) }.click()
    private fun shot(name: String) { Thread.sleep(600); device.takeScreenshot(File(ctx.getExternalFilesDir(null), "$name.png")) }
    private fun rendered() = until("rendered") { find(MdView::class.java)?.let { m -> ui { (find(m, RecyclerView::class.java)?.childCount ?: 0) > 0 } } == true }
    private fun editor(): EditText { until("editor") { find(EditText::class.java) != null }; return find(EditText::class.java)!! }
    private fun top() = ui { find(viewerNow().window.decorView, MdView::class.java)!!.topLine() }
    private fun viewerNow() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first() as FileViewerActivity
    private fun editorTop(e: EditText) = ui { e.layout.getLineForVertical(e.scrollY) }
    private fun bar() = device.hasObject(By.text(ctx.getString(R.string.edit_unsaved_bar)))

    @Test fun pencilEyeBackSaveAndRecreate() {
        open(path)
        rendered()
        Thread.sleep(1000)
        // Read somewhere in the middle: the editor opens there, and the view comes back there.
        device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4, device.displayWidth / 2, device.displayHeight / 4, 30)
        device.waitForIdle(); Thread.sleep(800)
        val line = top()
        tap("편집")
        var e = editor()
        Thread.sleep(500)
        Log.i(TAG, "view line $line -> editor line ${editorTop(e)}")
        assertTrue(kotlin.math.abs(editorTop(e) - line) <= 2)
        shot("edit")

        // Korean typing: the composing text outlives the coloring.
        val mark = "한글"
        ui {
            e.setSelection(e.length())
            val ic = e.onCreateInputConnection(EditorInfo())!!
            ic.setComposingText("ㅎ", 1); ic.setComposingText("하", 1); ic.setComposingText("한", 1)
        }
        Thread.sleep(900)
        ui {
            val t = e.text
            assertEquals("composing", 1, BaseInputConnection.getComposingSpanEnd(t) - BaseInputConnection.getComposingSpanStart(t))
            val ic = e.onCreateInputConnection(EditorInfo())!!
            ic.setComposingText("한그", 1); ic.setComposingText(mark, 1); ic.finishComposingText()
            assertTrue(e.text.endsWith(mark))
        }

        // Eye: the edited text, marked as not saved. Pencil: the same editor, same place.
        val at = ui { e.scrollY }
        tap("보기")
        rendered()
        Thread.sleep(800)
        assertTrue(bar())
        shot("unsaved")
        tap("편집")
        e = editor()
        Thread.sleep(600)
        assertTrue(ui { e.text.endsWith(mark) })
        assertEquals(at, ui { e.scrollY })

        // Recreated (as after the process was dropped): mode and edits are there.
        ui { viewerNow().recreate() }
        Thread.sleep(1500)
        e = editor()
        assertTrue(ui { e.text.endsWith(mark) })

        // Rotation.
        try {
            device.setOrientationLeft(); Thread.sleep(1500)
            e = editor()
            assertTrue(ui { e.text.endsWith(mark) })
            shot("rotated")
        } finally {
            device.setOrientationNatural(); device.unfreezeRotation()
        }
        Thread.sleep(1000)

        // Back: the view first, then the question; Cancel stays.
        device.pressBack()
        rendered()
        assertTrue(bar())
        ui { viewerNow().recreate() }
        Thread.sleep(1500)
        rendered()
        assertTrue(bar())
        device.pressBack()
        val cancel = device.wait(Until.findObject(By.text(ctx.getString(R.string.cancel))), 5000)
        assertNotNull("asks before leaving", cancel)
        cancel.click()
        Thread.sleep(500)
        assertTrue(bar())

        // Save from the bar; then Back just closes.
        device.findObject(By.text(ctx.getString(R.string.edit_save))).click()
        until("saved") { !bar() }
        val a = viewer()!!
        device.pressBack()
        until("closed") { a.isFinishing }
        until("no draft left") { File(ctx.filesDir, "edit-drafts").listFiles().orEmpty().isEmpty() }

        // And the PC has it.
        open(path)
        rendered()
        tap("편집")
        e = editor()
        assertTrue(ui { e.text.endsWith(mark) })
        assertFalse(bar())
        ui { e.text.delete(e.length() - mark.length, e.length()) }
        tap("저장")
        Thread.sleep(1500)
        device.pressBack(); rendered(); device.pressBack()
    }

    @Test fun colorsInTheEditorAreOnlyOnTheShownLines() {
        open(path)
        rendered()
        tap("편집")
        val e = editor()
        Thread.sleep(800)
        val n = ui { (e.text as Spanned).getSpans(0, e.length(), android.text.style.CharacterStyle::class.java).count { it.javaClass.name.contains("MdSourceColors") } }
        Log.i(TAG, "editor colors: $n")
        assertTrue(n in 1..2000)
        device.pressBack(); rendered(); device.pressBack()
    }

    /** Time to the first rows, to the end, and the longest stall of the main thread meanwhile and while scrolling. */
    @Test fun largeFile() {
        for (big in args.getString("big").orEmpty().split(',').filter { it.isNotBlank() }) {
            var stall = 0L
            var last = System.nanoTime()
            val beat = object : Runnable {
                val h = android.os.Handler(android.os.Looper.getMainLooper())
                override fun run() { val now = System.nanoTime(); stall = maxOf(stall, (now - last) / 1_000_000); last = now; h.postDelayed(this, 5) }
            }
            open(big)
            val t0 = System.currentTimeMillis()
            until("viewer") { find(MdView::class.java) != null || find(TextView::class.java)?.let { ui { it.length() > 2000 } } == true }
            val t1 = System.currentTimeMillis()
            ui { last = System.nanoTime(); beat.h.post(beat) }
            if (big.contains("deep")) { Thread.sleep(3000); Log.i(TAG, "$big: as text ${find(MdView::class.java) == null}"); shot("deep"); ui { beat.h.removeCallbacks(beat) }; continue }
            rendered()
            val first = System.currentTimeMillis()
            val list = find(RecyclerView::class.java)!!
            var count = -1
            until("all", 120_000) { Thread.sleep(700); val c = ui { list.adapter!!.itemCount }; (c == count).also { count = c } }
            val done = System.currentTimeMillis() - 1400
            val stallLoad = stall
            stall = 0
            repeat(6) { device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 6); Thread.sleep(300) }
            val stallScroll = stall
            stall = 0
            ui { list.scrollToPosition(count / 2) }
            Thread.sleep(800)
            shot("big-" + PcPath.name(big).substringBefore('.'))
            Log.i(TAG, "$big: open ${t1 - t0} ms, first rows +${first - t1} ms, all $count rows +${done - t1} ms, longest main-thread stall loading $stallLoad ms, scrolling $stallScroll ms, jump $stall ms")
            ui { beat.h.removeCallbacks(beat) }
            assertTrue("stall", maxOf(stallLoad, stallScroll) < 1000)
        }
    }

    private companion object { const val TAG = "MdViewerTest" }
}
