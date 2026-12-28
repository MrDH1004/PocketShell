package com.neststudio.pocketshell

import android.content.Intent
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.ui.FileViewerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * Device check against a paired PC for the image viewer's swipe vs. zoom: run with `-e image <PC path>` of an image
 * in a folder of several images (not the last one). Opens it, pinches it open, swipes left (zoomed: must stay on the
 * same image), pinches back to 1x, swipes left again (must move to the next image). Logs each title
 * ("ImageNavZoomTest"). Skipped without the argument or when the viewer shows no prev / next.
 */
@RunWith(AndroidJUnit4::class)
class ImageNavZoomTest {
    @Test
    fun swipeChangesImageOnlyWhenNotZoomed() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val path = InstrumentationRegistry.getArguments().getString("image")
        assumeTrue("pass -e image <PC path>", !path.isNullOrBlank())
        val device = UiDevice.getInstance(inst)
        val ctx = inst.targetContext
        ctx.startActivity(
            FileViewerActivity.intent(ctx, path!!, PcPath.name(path), -1).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        val position = device.wait(Until.findObject(By.text(Pattern.compile("\\d+ / \\d+"))), 15_000)
        assumeTrue("image viewer with prev / next not shown", position != null)
        fun title() = device.findObject(By.text(Pattern.compile(".+\\.(png|jpe?g|gif|webp|bmp|heic|heif)", Pattern.CASE_INSENSITIVE)))?.text
        fun image() = device.findObject(By.clazz("android.widget.ImageView"))
        fun swipeLeft() {
            device.swipe(device.displayWidth * 4 / 5, device.displayHeight / 2, device.displayWidth / 5, device.displayHeight / 2, 8)
            Thread.sleep(2000)
        }
        val start = title()
        Log.i(TAG, "start: $start")
        image().pinchOpen(0.6f, 800)
        Thread.sleep(1000)
        swipeLeft()
        val zoomed = title()
        Log.i(TAG, "swipe while zoomed: $zoomed")
        assertEquals("zoomed in: a swipe pans, the image stays", start, zoomed)
        image().pinchClose(0.8f, 800)
        Thread.sleep(1000)
        image().pinchClose(0.8f, 800)
        Thread.sleep(1000)
        swipeLeft()
        val after = title()
        Log.i(TAG, "swipe at 1x: $after")
        assertNotEquals("at 1x a swipe moves to the next image", start, after)
    }

    private companion object {
        const val TAG = "ImageNavZoomTest"
    }
}
