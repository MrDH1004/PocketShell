package com.neststudio.pocketshell

import android.content.Intent
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device check against a paired PC: opens the 챗 whose title starts with the instrumentation argument `chat` (the first
 * screen must be in 챗 mode), pinches its text with real two-finger gestures (`steps`, default "out,in") and logs the
 * last row's height after each ("AiChatPinchTest" tag); `shots` = a directory on the device for screenshots. Skipped
 * without the argument or when the chat is not listed.
 */
@RunWith(AndroidJUnit4::class)
class AiChatPinchTest {
    @Test
    fun pinchZoomsTheChatText() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val title = InstrumentationRegistry.getArguments().getString("chat")
        assumeTrue("pass -e chat <title prefix>", !title.isNullOrBlank())
        val device = UiDevice.getInstance(inst)
        val ctx = inst.targetContext
        ctx.startActivity(ctx.packageManager.getLaunchIntentForPackage(PKG)!!.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        val row = device.wait(Until.findObject(By.res(PKG, "title").textStartsWith(title!!)), 15_000)
        assumeTrue("chat $title not listed", row != null)
        row.click()
        val list = device.wait(Until.findObject(By.res(PKG, "chatList")), 10_000)
        assumeTrue("chat not shown", list != null)
        Thread.sleep(3000)
        val shots = InstrumentationRegistry.getArguments().getString("shots")
        fun shot(n: String) { if (shots != null) device.takeScreenshot(java.io.File(shots, "$n.png")) }
        fun height() = device.findObject(By.res(PKG, "chatList"))?.children?.lastOrNull()?.visibleBounds?.height()
        Log.i(TAG, "before: last row height ${height()}")
        shot("chatpinch0")
        // `steps`: the gestures in order, e.g. "out,in" (default) or "out" to leave it zoomed for a reopen check.
        val steps = (InstrumentationRegistry.getArguments().getString("steps") ?: "out,in").split(',')
        for ((i, step) in steps.withIndex()) {
            val chat = device.findObject(By.res(PKG, "chatList"))
            if (step.trim() == "in") chat.pinchClose(0.6f, 1500) else chat.pinchOpen(0.6f, 1500)
            Thread.sleep(1500)
            Log.i(TAG, "after pinch $step: last row height ${height()}")
            shot("chatpinch${i + 1}")
        }
    }

    private companion object {
        const val TAG = "AiChatPinchTest"
        const val PKG = "com.neststudio.pocketshell"
    }
}
