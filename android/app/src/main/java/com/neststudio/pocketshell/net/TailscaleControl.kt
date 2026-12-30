package com.neststudio.pocketshell.net

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Turns the Tailscale VPN on while PocketShell is on screen and off once it is left (UiPrefs.tailscaleAuto).
 * Uses Tailscale's public automation broadcast (com.tailscale.ipn/.IPNReceiver, CONNECT_VPN / DISCONNECT_VPN).
 * Tailscale not installed → nothing is sent and the app keeps using LAN / public addresses (HostOrder).
 * Android's "VPN 항상 켜기" for Tailscale must be off, or the system turns the VPN right back on.
 */
class TailscaleControl(private val app: Application, private val enabled: () -> Boolean) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private var started = 0
    private val disconnect: Runnable = object : Runnable {
        override fun run() {
            // Music from the PC plays on after leaving: the VPN stays until it ends.
            if (com.neststudio.pocketshell.ui.AudioService.running != null) main.postDelayed(this, OFF_DELAY_MS)
            else log("off after leaving: sent=${send(app, connect = false)}")
        }
    }

    private fun log(what: String) = com.neststudio.pocketshell.DiagLog.add("tailscale: $what")

    override fun onActivityStarted(activity: Activity) {
        log("started ${activity.javaClass.simpleName} (count $started, auto=${enabled()})")
        if (started++ == 0) {
            holdUntil = 0
            main.removeCallbacks(disconnect)
            if (enabled()) log("on (app opened): sent=${send(app, connect = true)}")
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (started > 0) started--
        log("stopped ${activity.javaClass.simpleName} (count $started)")
        // Rotation restarts the activity; the delay also covers pickers/share sheets the app opens itself (picking a
        // file from Downloads easily takes longer than a few seconds, and the upload starts right after).
        if (started == 0 && !activity.isChangingConfigurations && enabled()) {
            // A picker the app opened (file, photo, save location, voice) keeps the VPN for as long as it is up:
            // turning it off there made the upload right after the pick fail while Tailscale was starting again.
            val held = holdUntil - android.os.SystemClock.uptimeMillis()
            if (held > 0) log("leaving for a picker: off in ${held / 1000}s at the latest")
            main.postDelayed(disconnect, maxOf(OFF_DELAY_MS, held))
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    /**
     * Back from the lock screen the activity may only be resumed (no start), and the VPN may have dropped while the
     * phone slept: whenever an activity comes to the front and Tailscale is not up, turn it on again.
     */
    override fun onActivityResumed(activity: Activity) {
        val on = NetworkState.snapshot(app).tailscaleOn
        log("resumed ${activity.javaClass.simpleName} (tailscale=$on, auto=${enabled()})")
        if (!enabled()) return
        main.removeCallbacks(disconnect)
        if (!on) log("on (resumed, was off): sent=${send(app, connect = true)}")
    }
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    companion object {
        private const val TAG = "TailscaleControl"
        const val PACKAGE = "com.tailscale.ipn"
        private const val RECEIVER = "com.tailscale.ipn.IPNReceiver"
        private const val ACTION_CONNECT = "com.tailscale.ipn.CONNECT_VPN"
        private const val ACTION_DISCONNECT = "com.tailscale.ipn.DISCONNECT_VPN"
        private const val OFF_DELAY_MS = 30_000L

        /** Longest a picker keeps the VPN on (a forgotten picker must not keep it on for ever). */
        private const val PICKER_HOLD_MS = 10 * 60_000L

        /** How long after turning Tailscale on failed requests are retried (the tunnel is still coming up). */
        private const val SETTLE_MS = 15_000L

        @Volatile private var holdUntil = 0L
        @Volatile private var connectedAt = 0L

        /** Call right before opening a system picker for a result: the VPN stays on while the user picks. */
        fun holdForPicker() {
            holdUntil = android.os.SystemClock.uptimeMillis() + PICKER_HOLD_MS
        }

        /** True for a short while after the app turned Tailscale on: connections may fail until the tunnel is up. */
        fun settling(): Boolean = connectedAt != 0L && android.os.SystemClock.uptimeMillis() - connectedAt < SETTLE_MS

        fun installed(context: Context): Boolean = try {
            context.packageManager.getPackageInfo(PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

        /** Returns false when Tailscale is not installed (or the broadcast could not be sent). */
        fun send(context: Context, connect: Boolean): Boolean {
            if (!installed(context)) return false
            val intent = Intent(if (connect) ACTION_CONNECT else ACTION_DISCONNECT)
                .setClassName(PACKAGE, RECEIVER)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES) // wake Tailscale even when it was force-stopped
            return try {
                context.sendBroadcast(intent)
                if (connect) connectedAt = android.os.SystemClock.uptimeMillis()
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "Tailscale broadcast refused", e)
                false
            }
        }
    }
}
