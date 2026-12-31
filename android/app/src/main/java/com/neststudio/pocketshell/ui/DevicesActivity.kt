package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.DeviceList
import com.neststudio.pocketshell.core.PairedDevice
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

/**
 * 연결된 기기: every device paired with a PC, connected now or last seen when. Looking only: the PC lets no device cut
 * another one off (`DELETE /api/devices` takes the PC's own token), so the screen says where to do that on the PC.
 */
class DevicesActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var list: LinearLayout
    private lateinit var message: TextView
    private var last: DeviceList? = null
    private var showRevoked = false
    private var auto: Job? = null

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
            say(if (e.code == 401 && e.body.contains("local token")) getString(R.string.devices_old_host) else ErrorText.of(this, R.string.devices_failed, e))
        } catch (e: IOException) {
            say(ErrorText.of(this, R.string.devices_failed, e))
        } catch (e: JSONException) {
            say(ErrorText.of(this, R.string.devices_failed, e))
        }
    }

    private fun say(text: String?) {
        message.text = text
        message.visibility = if (text == null) View.GONE else View.VISIBLE
        findViewById<View>(R.id.hint).visibility = if (last == null) View.GONE else View.VISIBLE
    }

    private fun show() {
        val l = last ?: return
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

    private fun row(l: DeviceList, d: PairedDevice): View {
        val zone = ZoneId.systemDefault()
        val v = LayoutInflater.from(this).inflate(R.layout.item_device, list as ViewGroup, false)
        val here = d.connected || d.self // this phone has just been answered, with or without a socket open
        v.findViewById<View>(R.id.stateDot).backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, if (here) R.color.live else R.color.text_muted))
        v.findViewById<TextView>(R.id.name).text = d.name
        v.findViewById<View>(R.id.self).visibility = if (d.self) View.VISIBLE else View.GONE
        v.findViewById<TextView>(R.id.status).apply {
            text = when {
                d.self -> getString(R.string.devices_in_use)
                d.connected -> getString(R.string.devices_connected)
                else -> l.seen(d, zone)?.let { getString(R.string.devices_seen, it) } ?: getString(R.string.devices_unknown)
            }
            setTextColor(ContextCompat.getColor(context, if (here) R.color.live else R.color.text_secondary))
        }
        v.findViewById<TextView>(R.id.detail).text = listOfNotNull(
            DeviceList.paired(d, zone).ifEmpty { null }?.let { getString(R.string.devices_paired, it) },
            if (d.guest) getString(R.string.devices_guest, d.sessionTitle).trim() else null,
        ).joinToString(" · ")
        if (d.revoked) v.alpha = 0.6f
        return v
    }

    companion object {
        private const val EXTRA_PC_ID = "pcId"
        private const val STATE_REVOKED = "revoked"
        private const val REFRESH_MS = 5000L

        fun intent(context: Context, pcId: String): Intent = Intent(context, DevicesActivity::class.java).putExtra(EXTRA_PC_ID, pcId)
    }
}
