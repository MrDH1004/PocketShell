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
    private val disconnect = Runnable { log("off after leaving: sent=${send(app, connect = false)}") }

    private fun log(what: String) = com.neststudio.pocketshell.DiagLog.add("tailscale: $what")

    override fun onActivityStarted(activity: Activity) {
        log("started ${activity.javaClass.simpleName} (count $started, auto=${enabled()})")
        if (started++ == 0) {
            main.removeCallbacks(disconnect)
            if (enabled()) log("on (app opened): sent=${send(app, connect = true)}")
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (started > 0) started--
        log("stopped ${activity.javaClass.simpleName} (count $started)")
        // Rotation restarts the activity; the delay also covers pickers/share sheets the app opens itself (picking a
        // file from Downloads easily takes longer than a few seconds, and the upload starts right after).
        if (started == 0 && !activity.isChangingConfigurations && enabled()) main.postDelayed(disconnect, OFF_DELAY_MS)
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
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "Tailscale broadcast refused", e)
                false
            }
        }
    }
}
