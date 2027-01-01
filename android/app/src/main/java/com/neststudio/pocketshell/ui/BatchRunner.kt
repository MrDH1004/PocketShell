package com.neststudio.pocketshell.ui

import android.os.SystemClock
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.MaybeDeliveredException
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.RunGate
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/** Runs a PC .bat / .cmd file (0.2.235+): a new PowerShell session in its folder, opened in the terminal. Back returns to the screen it was started from. */
object BatchRunner {
    private const val SLOW_MS = 700L
    private val gate = RunGate { SystemClock.elapsedRealtime() }

    /** Not on someone else's PC: a share guest is refused there. */
    fun offered(activity: AppCompatActivity): Boolean = (activity.application as PkshellApp).pairing()?.let { it.share == null } == true

    fun run(activity: AppCompatActivity, api: ApiClient, path: String) {
        if (!gate.take()) return
        // A finished or cancelled (screen gone) start lets the next one through, whatever way it ended.
        activity.lifecycleScope.launch {
            val slow = launch {
                delay(SLOW_MS)
                Toast.makeText(activity, activity.getString(R.string.batch_starting, PcPath.name(path)), Toast.LENGTH_SHORT).show()
            }
            try {
                val s = api.runBatch(path, UiPrefs(activity).lastGrid)
                activity.startActivity(TerminalActivity.intent(activity, s))
            } catch (e: MaybeDeliveredException) {
                failed(activity, activity.getString(R.string.batch_unknown), R.string.batch_unknown_title)
            } catch (e: ApiException) {
                // No such address on an older PC: an empty 404 (a missing file comes with a reason).
                failed(activity, if (e.code == 404 && e.body.isEmpty()) activity.getString(R.string.batch_host_old)
                    else e.message?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.err_hint_rejected))
            } catch (e: IOException) {
                failed(activity, activity.getString(R.string.retry_connect_hint) + ErrorText.cause(activity, e.message))
            } catch (e: JSONException) {
                failed(activity, activity.getString(R.string.err_hint_update_pc))
            } finally {
                slow.cancel()
            }
        }.invokeOnCompletion { gate.free() }
    }

    private fun failed(activity: AppCompatActivity, text: String, title: Int = R.string.batch_failed) {
        if (activity.isFinishing) return
        AlertDialog.Builder(activity).setTitle(title).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }
}
