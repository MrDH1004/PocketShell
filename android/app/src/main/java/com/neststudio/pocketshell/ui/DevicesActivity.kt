package com.neststudio.pocketshell.ui

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.DeviceList
import com.neststudio.pocketshell.core.PairedDevice
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.net.TailscaleControl
import com.neststudio.pocketshell.notify.AgentWatchService
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

/**
 * 연결된 기기: every device paired with a PC, connected now or last seen when. 연결 해제 asks for the phone's own lock
 * (fingerprint, PIN, pattern) every time; a phone without one, or a PC older than 0.2.231, is sent to the PC's tray.
 */
class DevicesActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var list: LinearLayout
    private lateinit var message: TextView
    private var last: DeviceList? = null
    private var showRevoked = false
    private var auto: Job? = null
    private lateinit var pcId: String
    /** What the rows on screen were made of: the same again = leave them (a finger may be on one). */
    private var shown: List<Any>? = null
    /** Waiting for the phone's lock: id and name of the device to disconnect. */
    private var confirming: Pair<String, String>? = null
    /** Its DELETE is on the way. */
    private var revoking: String? = null
    private var dialog: AlertDialog? = null

    private val confirmLock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val (id, name) = confirming ?: return@registerForActivityResult
        confirming = null
        if (!::api.isInitialized) return@registerForActivityResult
        if (r.resultCode == RESULT_OK) revoke(id, name)
        else Toast.makeText(this, R.string.devices_revoke_not_confirmed, Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as PkshellApp
        val pc = intent.getStringExtra(EXTRA_PC_ID)?.let { app.store.get(it) }
        if (pc == null || pc.share != null) { // guests: the PC refuses them anyway
            finish()
            return
        }
        api = app.apiFor(pc)
        pcId = pc.id
        savedInstanceState?.getStringArray(STATE_CONFIRMING)?.let { confirming = it[0] to it[1] }
        showRevoked = savedInstanceState?.getBoolean(STATE_REVOKED) ?: false
        setContentView(R.layout.activity_devices)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = false)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setTitle(R.string.devices_title)
            subtitle = pc.displayName
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationContentDescription(R.string.back)
            setNavigationOnClickListener { finish() }
            menu.add(0, 1, 0, R.string.refresh).setIcon(R.drawable.ic_refresh).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { watch(); true }
        }
        list = findViewById(R.id.list)
        message = findViewById(R.id.message)
        WideScreen.limitWidth(findViewById(R.id.content), 840)
        say(getString(R.string.devices_loading))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_REVOKED, showRevoked)
        confirming?.let { outState.putStringArray(STATE_CONFIRMING, arrayOf(it.first, it.second)) }
    }

    override fun onResume() {
        super.onResume()
        if (::api.isInitialized) watch()
    }

    override fun onPause() {
        super.onPause()
        auto?.cancel()
        auto = null
    }

    /** Reads the list now and every few seconds while the screen is on show. */
    private fun watch() {
        auto?.cancel()
        auto = lifecycleScope.launch {
            while (true) {
                load()
                delay(REFRESH_MS)
            }
        }
    }

    private suspend fun load() {
        try {
            last = DeviceList.parse(api.devices(), Instant.now())
            say(null)
            show()
        } catch (e: ApiException) {
            // Before 0.2.230 the list was for the PC's own token only: the same 401 as an unpaired phone, told by its text.
            say(if (e.code == 401 && e.body.contains("local token")) getString(R.string.devices_old_host) else failure(R.string.devices_failed, e))
        } catch (e: IOException) {
            say(failure(R.string.devices_failed, e))
        } catch (e: JSONException) {
            say(failure(R.string.devices_failed, e))
        }
    }

    /** No answer from the PC: ErrorText's hint speaks of pulling down, which this screen does not have. */
    private fun failure(action: Int, e: Exception): String =
        if (e is ApiException || e is JSONException) ErrorText.of(this, action, e)
        else getString(R.string.err_format, getString(action), getString(R.string.retry_connect_hint)) + ErrorText.cause(this, e.message)

    private fun say(text: String?) {
        message.text = text
        message.visibility = if (text == null) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.hint).apply {
            visibility = if (last == null) View.GONE else View.VISIBLE
            setText(if (last?.canRevoke == true) R.string.devices_hint_revoke else R.string.devices_hint)
        }
    }

    private fun show() {
        val l = last ?: return
        val now = listOf(l.devices.map { it.copy(lastSeen = null) to status(l, it) }, l.canRevoke, showRevoked, revoking.orEmpty())
        if (now == shown) return
        shown = now
        list.removeAllViews()
        for (d in l.active) list.addView(row(l, d))
        val revoked = l.revoked
        if (revoked.isEmpty()) return
        list.addView((LayoutInflater.from(this).inflate(R.layout.item_section, list, false) as TextView).apply {
            text = getString(if (showRevoked) R.string.devices_revoked_hide else R.string.devices_revoked_show, revoked.size)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setOnClickListener {
                showRevoked = !showRevoked
                show()
            }
        })
        if (showRevoked) for (d in revoked) list.addView(row(l, d))
    }

    private fun status(l: DeviceList, d: PairedDevice): String = when {
        d.self -> getString(R.string.devices_in_use)
        d.connected -> getString(R.string.devices_connected)
        else -> l.seen(d, zone)?.let { getString(R.string.devices_seen, it) } ?: getString(R.string.devices_unknown)
    }

    private fun paired(d: PairedDevice): String? = DeviceList.paired(d, zone).ifEmpty { null }?.let { getString(R.string.devices_paired, it) }

    private val zone: ZoneId get() = ZoneId.systemDefault()

    private fun row(l: DeviceList, d: PairedDevice): View {
        val v = LayoutInflater.from(this).inflate(R.layout.item_device, list as ViewGroup, false)
        val here = d.connected || d.self // this phone has just been answered, with or without a socket open
        v.findViewById<View>(R.id.stateDot).backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, if (here) R.color.live else R.color.text_muted))
        v.findViewById<TextView>(R.id.name).text = d.name
        v.findViewById<View>(R.id.self).visibility = if (d.self) View.VISIBLE else View.GONE
        v.findViewById<TextView>(R.id.status).apply {
            text = status(l, d)
            setTextColor(ContextCompat.getColor(context, if (here) R.color.live else R.color.text_secondary))
        }
        v.findViewById<TextView>(R.id.detail).text = listOfNotNull(
            paired(d),
            if (d.guest) getString(R.string.devices_guest, d.sessionTitle).trim() else null,
        ).joinToString(" · ")
        if (d.revoked) v.alpha = 0.6f
        if (l.canRevoke && !d.revoked) v.findViewById<Button>(R.id.revoke).apply {
            visibility = View.VISIBLE
            contentDescription = getString(R.string.devices_revoke_desc, d.name)
            if (revoking == d.id) setText(R.string.devices_revoking)
            isEnabled = revoking == null
            setOnClickListener { ask(l, d) }
        }
        return v
    }

    private fun ask(l: DeviceList, d: PairedDevice) {
        if (dialog?.isShowing == true || confirming != null || revoking != null) return // a second tap
        if (!hasLock()) return noLock()
        val what = listOfNotNull(status(l, d), paired(d)).joinToString(" · ")
        dialog = AlertDialog.Builder(this)
            .setTitle(if (d.self) R.string.devices_revoke_self_title else R.string.devices_revoke_title)
            .setMessage(getString(if (d.self) R.string.devices_revoke_self_ask else if (d.guest) R.string.devices_revoke_ask_guest else R.string.devices_revoke_ask, d.name, what))
            .setPositiveButton(R.string.devices_revoke) { _, _ -> confirm(d) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun hasLock(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    private fun noLock() {
        dialog = AlertDialog.Builder(this).setTitle(R.string.devices_no_lock_title).setMessage(R.string.devices_no_lock)
            .setPositiveButton(R.string.confirm, null).show()
    }

    /**
     * The system's own lock prompt. The older call rather than BiometricPrompt: that one takes "fingerprint or PIN" only
     * from Android 11, this one works from our minSdk and answers as an activity result, so a rotation cannot lose it.
     */
    @Suppress("DEPRECATION")
    private fun confirm(d: PairedDevice) {
        val prompt = getSystemService(KeyguardManager::class.java)
            ?.createConfirmDeviceCredentialIntent(getString(R.string.devices_revoke_title), getString(R.string.devices_revoke_auth, d.name))
            ?: return noLock() // null: no lock set
        confirming = d.id to d.name
        try {
            TailscaleControl.holdForPicker()
            confirmLock.launch(prompt)
        } catch (e: ActivityNotFoundException) {
            confirming = null
            noLock()
        }
    }

    private fun revoke(id: String, name: String) {
        if (revoking != null) return
        val self = last?.devices?.firstOrNull { it.id == id }?.self ?: ((application as PkshellApp).store.get(pcId)?.deviceId == id)
        revoking = id
        show()
        lifecycleScope.launch {
            // Confirmed: leaving the screen does not stop it half way (this phone cut off but still listing the PC).
            val error = withContext(NonCancellable) {
                try {
                    api.revokeDevice(id)
                    null
                } catch (e: ApiException) {
                    // Gone already; for this phone a 401 says the same (the reply to a first try was lost).
                    if (e.code == 404 || (self && e.code == 401)) null else e
                } catch (e: IOException) {
                    e
                }.also { if (it == null && self) forgetPc() }
            }
            revoking = null
            if (error == null && self) return@launch
            if (isFinishing || isDestroyed) return@launch
            show()
            if (error == null) Toast.makeText(this@DevicesActivity, getString(R.string.devices_revoke_done, name), Toast.LENGTH_SHORT).show()
            else dialog = AlertDialog.Builder(this@DevicesActivity).setTitle(R.string.devices_revoke_title)
                .setMessage(failure(R.string.devices_revoke_failed, error)).setPositiveButton(R.string.confirm, null).show()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) watch()
        }
    }

    /** This phone is out: the PC leaves the list and every screen of it closes, so nothing tries to reconnect. */
    private fun forgetPc() {
        val app = application as PkshellApp
        app.unpair(pcId)
        UiPrefs(this).lastScreen = null
        AgentWatchService.apply(this)
        Toast.makeText(app, R.string.devices_revoke_self_done, Toast.LENGTH_LONG).show()
        startActivity(Intent(this, PcListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    companion object {
        private const val EXTRA_PC_ID = "pcId"
        private const val STATE_REVOKED = "revoked"
        private const val STATE_CONFIRMING = "confirming"
        private const val REFRESH_MS = 5000L

        fun intent(context: Context, pcId: String): Intent = Intent(context, DevicesActivity::class.java).putExtra(EXTRA_PC_ID, pcId)
    }
}
