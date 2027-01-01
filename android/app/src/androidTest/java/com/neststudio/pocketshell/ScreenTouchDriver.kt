package com.neststudio.pocketshell

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.neststudio.pocketshell.ui.ScreenActivity
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Fingers for device checks of PC 화면 (adb `input` has only one): run with `-e drive 1` in a test app (`-PtestApp=...`)
 * paired with a RemoteTest dev host. Opens PC 화면 and does each line written to the app's `files/cmd`:
 * `tap n x y`, `hold x y ms`, `swipe n x y dx dy ms`, `pinch x y from to ms`, `drag x y dx dy ms`, `dragsecond x y`,
 * `double x y gapMs`, `wait ms`, `clipsave` / `cliprestore` (the phone's clipboard around a check, never logged), `quit`. Never runs in the installed app: control starts by itself and would act on the user's PC.
 */
@RunWith(AndroidJUnit4::class)
class ScreenTouchDriver {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val clipboard by lazy { ctx.getSystemService(ClipboardManager::class.java) }
    private var saved: ClipData? = null

    @Test fun drive() {
        assumeTrue("pass -e drive 1", InstrumentationRegistry.getArguments().getString("drive") == "1")
        check(ctx.packageName != "com.neststudio.pocketshell") { "only in a test app" }
        val file = File(ctx.filesDir, "cmd").apply { delete() }
        ctx.startActivity(ScreenActivity.intent(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val end = SystemClock.uptimeMillis() + 40 * 60_000
        while (SystemClock.uptimeMillis() < end) {
            if (!file.exists()) { SystemClock.sleep(30); continue }
            SystemClock.sleep(20)
            val lines = file.readLines()
            file.delete()
            for (l in lines) {
                if (l == "quit") return
                val w = l.trim().split(' ')
                val a = w.drop(1).map { it.toFloat() }
                runCatching { act(w[0], a) }.onSuccess { Log.i(TAG, "done $l") }.onFailure { Log.w(TAG, "failed $l", it) }
            }
        }
    }

    private fun act(what: String, a: List<Float>) {
        when (what) {
            "tap" -> { val n = a[0].toInt(); val p = spread(n, a[1], a[2]); touch(List(n) { listOf(p[it]) }, 60) }
            "double" -> { touch(listOf(listOf(a[0] to a[1])), 40); SystemClock.sleep(a[2].toLong()); touch(listOf(listOf(a[0] + 12 to a[1] - 9)), 40) }
            "hold" -> touch(listOf(listOf(a[0] to a[1])), a[2].toLong())
            "swipe" -> { val n = a[0].toInt(); touch(spread(n, a[1], a[2]).map { it.along(a[3], a[4], steps(a[5])) }, 0) }
            "drag" -> touch(listOf(listOf(a[0] to a[1])), 600, (a[0] to a[1]).along(a[2], a[3], steps(a[4])))
            "pinch" -> { val k = steps(a[4]); touch(listOf(-1, 1).map { s -> (a[0] + s * a[2] to a[1]).along(s * (a[3] - a[2]), 0f, k) }, 0) }
            "dragsecond" -> {
                val t = SystemClock.uptimeMillis()
                send(t, MotionEvent.ACTION_DOWN, listOf(a[0] to a[1])); SystemClock.sleep(600)
                for (k in 1..10) { send(t, MotionEvent.ACTION_MOVE, listOf(a[0] + k * 12 to a[1])); SystemClock.sleep(8) }
                val two = listOf(a[0] + 120 to a[1], a[0] + 320 to a[1] + 200)
                send(t, pointer(MotionEvent.ACTION_POINTER_DOWN, 1), two); SystemClock.sleep(60)
                send(t, pointer(MotionEvent.ACTION_POINTER_UP, 1), two); send(t, MotionEvent.ACTION_UP, two.take(1))
            }
            "wait" -> SystemClock.sleep(a[0].toLong())
            "clipsave" -> inst.runOnMainSync { saved = clipboard.primaryClip }
            "cliprestore" -> inst.runOnMainSync { saved?.let { clipboard.setPrimaryClip(it) } ?: clipboard.clearPrimaryClip() }
            else -> error("unknown")
        }
    }

    private fun steps(ms: Float) = (ms / 8).toInt().coerceAtLeast(2)
    private fun spread(n: Int, x: Float, y: Float) = List(n) { x + (it - (n - 1) / 2f) * 170 to y + it * 14 }
    private fun Pair<Float, Float>.along(dx: Float, dy: Float, n: Int) = List(n + 1) { first + dx * it / n to second + dy * it / n }
    private fun pointer(action: Int, i: Int) = action or (i shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    /** [paths] = one per finger, same length; [still] = ms at the start; [then] = one finger's way after it. */
    private fun touch(paths: List<List<Pair<Float, Float>>>, still: Long, then: List<Pair<Float, Float>>? = null) {
        val t = SystemClock.uptimeMillis()
        val n = paths.size
        for (i in 0 until n) {
            send(t, if (i == 0) MotionEvent.ACTION_DOWN else pointer(MotionEvent.ACTION_POINTER_DOWN, i), List(i + 1) { paths[it][0] })
            if (i < n - 1) SystemClock.sleep(12)
        }
        SystemClock.sleep(still)
        for (k in 1 until paths[0].size) { send(t, MotionEvent.ACTION_MOVE, paths.map { it[k] }); SystemClock.sleep(8) }
        then?.forEach { send(t, MotionEvent.ACTION_MOVE, listOf(it)); SystemClock.sleep(8) }
        val last = then?.last()?.let { listOf(it) } ?: paths.map { it.last() }
        for (i in n - 1 downTo 0) send(t, if (i == 0) MotionEvent.ACTION_UP else pointer(MotionEvent.ACTION_POINTER_UP, i), last.take(i + 1))
    }

    private fun send(down: Long, action: Int, at: List<Pair<Float, Float>>) {
        val props = Array(at.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(at.size) { MotionEvent.PointerCoords().apply { x = at[it].first; y = at[it].second; pressure = 1f; size = 1f } }
        val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        inst.sendPointerSync(e)
        e.recycle()
    }

    private companion object { const val TAG = "ScreenTouchDriver" }
}
