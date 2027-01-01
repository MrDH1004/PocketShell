package com.neststudio.pocketshell.ui

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AdminSealer
import com.neststudio.pocketshell.core.AdminStatus
import com.neststudio.pocketshell.core.AdminTerminal
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.data.AdminKeys
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Opening an admin terminal from this phone (DESIGN.md §20): explains what is missing, registers the phone, asks for the
 * fingerprint or screen lock and signs the PC's challenge. Make it while the activity is created (activity result).
 */
class AdminFlow(private val activity: AppCompatActivity) {
    private var confirming: CancellableContinuation<Boolean>? = null
    private val confirmLock = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        confirming?.takeIf { it.isActive }?.resume(r.resultCode == Activity.RESULT_OK)
        confirming = null
    }

    fun hasLock(): Boolean = activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /** A new admin session, or null when the user stopped or was told why not. */
    suspend fun open(api: ApiClient, pcId: String, shell: String, title: String?, grid: Pair<Int, Int>?, command: String? = null): SessionInfo? {
        val (answer, _) = signed(api, pcId, AdminTerminal.OPEN, shell, "", command) { body ->
            if (!title.isNullOrBlank()) body.put("title", title)
            if (grid != null) body.put("cols", grid.first).put("rows", grid.second)
            api.adminOpen(body)
        } ?: return null
        val s = SessionInfo.fromJson(answer.json.getJSONObject("session"))
        sealers[s.id] = answer.sealer
        if (command != null) pending[s.id] = command to android.os.SystemClock.elapsedRealtime()
        return s
    }

    /** Typing rights for a running admin session this phone opened before its app was restarted. */
    suspend fun attach(api: ApiClient, pcId: String, sessionId: String, adminSid: String): AdminSealer? {
        val (answer, _) = signed(api, pcId, AdminTerminal.ATTACH, "", adminSid) { api.adminAttach(sessionId, it) } ?: return null
        sealers[sessionId] = answer.sealer
        return answer.sealer
    }

    private class Answer(val json: JSONObject, val sealer: AdminSealer)

    private suspend fun signed(
        api: ApiClient, pcId: String, op: String, shell: String, sid: String, command: String? = null, send: suspend (JSONObject) -> JSONObject,
    ): Pair<Answer, AdminStatus>? {
        val keys = AdminKeys(pcId)
        while (true) {
            val status = ready(api, keys) ?: return null
            val challenge = api.adminChallenge()
            val nonce = challenge.getString("nonce")
            val expires = challenge.getLong("expires")
            val pair = AdminTerminal.newInputPair()
            val pub = AdminTerminal.base64(pair.public.encoded)
            val signature = when (val r = sign(keys, AdminTerminal.canonical(op, nonce, status.device, shell, "", sid, expires, pub), command)) {
                is Signed.Done -> r.signature
                Signed.Cancelled -> return null
                Signed.KeyGone -> {
                    if (!ask(R.string.admin_register_title, activity.getString(R.string.admin_key_gone), R.string.confirm)) return null
                    continue // the key is deleted: registers again
                }
            }
            val body = JSONObject().put("shell", shell).put("nonce", nonce).put("expires", expires).put("pub", pub).put("sig", AdminTerminal.base64(signature))
            val answer = try {
                send(body)
            } catch (e: ApiException) {
                if (!AdminStatus.needsRegister(AdminStatus.reason(e.body))) throw e
                keys.delete()
                continue
            }
            return Answer(answer, AdminSealer(AdminTerminal.inputKey(pair, answer.getString("pub"), nonce))) to status
        }
    }

    /** Walks the user through what is missing; the status once everything is there, null when it stopped. */
    private suspend fun ready(api: ApiClient, keys: AdminKeys): AdminStatus? {
        while (true) {
            val status = api.adminStatus()
            when (status.step(hasLock(), keys.code())) {
                AdminStatus.Step.READY -> return status
                AdminStatus.Step.OFF -> return stop(R.string.admin_off_title, R.string.admin_off)
                AdminStatus.Step.UPDATE -> return stop(R.string.admin_update_title, R.string.admin_update)
                AdminStatus.Step.NO_LOCK -> return stop(R.string.admin_no_lock_title, R.string.admin_no_lock)
                AdminStatus.Step.REGISTER -> if (!register(api, keys, status.pending)) return null
            }
        }
    }

    private suspend fun stop(title: Int, text: Int): AdminStatus? {
        ask(title, activity.getString(text), R.string.confirm, cancel = false)
        return null
    }

    /** Sends this phone's key to the PC and waits for the approval there, showing the code to compare. */
    private suspend fun register(api: ApiClient, keys: AdminKeys, pending: Boolean): Boolean {
        if (!(pending && keys.publicKey() != null) && !ask(R.string.admin_register_title, activity.getString(R.string.admin_register_ask), R.string.admin_register)) return false
        val key = try {
            keys.publicKey() ?: keys.create()
        } catch (e: GeneralSecurityException) {
            throw IOException(activity.getString(R.string.admin_key_failed, e.message), e)
        }
        api.adminRegister(AdminTerminal.base64(key))
        val code = AdminTerminal.keyCode(key)
        var open = true
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.admin_wait_title)
            .setMessage(activity.getString(R.string.admin_wait, code))
            .setNegativeButton(R.string.admin_wait_later, null)
            .setOnDismissListener { open = false }
            .show()
        try {
            while (open) {
                delay(WAIT_POLL_MS)
                val s = try {
                    api.adminStatus()
                } catch (e: IOException) {
                    continue // the phone may be locked while the user is at the PC
                }
                if (s.code == code) return true
                if (s.state != AdminStatus.STATE_READY) return true // switched off meanwhile: says so
                if (!s.pending && open) {
                    dialog.dismiss()
                    ask(R.string.admin_register_title, activity.getString(R.string.admin_declined), R.string.confirm, cancel = false)
                    return false
                }
            }
            return false
        } finally {
            dialog.dismiss()
        }
    }

    private suspend fun ask(title: Int, text: String, yes: Int, cancel: Boolean = true): Boolean = suspendCancellableCoroutine { c ->
        val b = AlertDialog.Builder(activity).setTitle(title).setMessage(text)
            .setPositiveButton(yes) { _, _ -> if (c.isActive) c.resume(true) }
            .setOnDismissListener { if (c.isActive) c.resume(false) }
        if (cancel) b.setNegativeButton(R.string.cancel, null)
        val d = b.show()
        c.invokeOnCancellation { d.dismiss() }
    }

    private sealed class Signed {
        class Done(val signature: ByteArray) : Signed()
        data object Cancelled : Signed()
        data object KeyGone : Signed()
    }

    /** [command]: shown with the question, when one will be typed in the new terminal. */
    private suspend fun sign(keys: AdminKeys, data: ByteArray, command: String?): Signed {
        try {
            val ready = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val s = keys.signature() ?: return Signed.KeyGone
                biometric(s, command) ?: return Signed.Cancelled
            } else {
                if (!confirmOld(command)) return Signed.Cancelled
                keys.signature() ?: return Signed.KeyGone
            }
            ready.update(data)
            return Signed.Done(ready.sign())
        } catch (e: GeneralSecurityException) {
            throw IOException(activity.getString(R.string.admin_key_failed, e.message), e)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun biometric(s: java.security.Signature, command: String?): java.security.Signature? = suspendCancellableCoroutine { c ->
        val cancel = CancellationSignal()
        c.invokeOnCancellation { cancel.cancel() }
        TailscaleControl.holdForPicker()
        BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.admin_auth_title))
            .setSubtitle(activity.getString(R.string.admin_auth))
            .apply { if (command != null) setDescription(command) }
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()
            .authenticate(BiometricPrompt.CryptoObject(s), cancel, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (c.isActive) c.resume(result.cryptoObject?.signature)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    if (c.isActive) c.resume(null)
                }
            })
    }

    @Suppress("DEPRECATION")
    private suspend fun confirmOld(command: String?): Boolean {
        val prompt = activity.getSystemService(KeyguardManager::class.java)
            ?.createConfirmDeviceCredentialIntent(activity.getString(R.string.admin_auth_title), listOfNotNull(activity.getString(R.string.admin_auth), command).joinToString("\n\n")) ?: return false
        return suspendCancellableCoroutine { c ->
            confirming = c
            TailscaleControl.holdForPicker()
            confirmLock.launch(prompt)
        }
    }

    companion object {
        private const val WAIT_POLL_MS = 2000L
        /** Input keys of the admin sessions this app process opened. Never written anywhere. */
        private val sealers = ConcurrentHashMap<String, AdminSealer>()

        /** What the user confirmed to run in a session just opened: typed there once, sealed like everything else. The PC never gets it in the request. */
        private val pending = ConcurrentHashMap<String, Pair<String, Long>>()

        fun hasPending(sessionId: String): Boolean = pending.containsKey(sessionId)
        /** Once, and only while it was confirmed just now. */
        fun takePending(sessionId: String): String? = pending.remove(sessionId)?.takeIf { android.os.SystemClock.elapsedRealtime() - it.second < 60_000 }?.first
        fun sealer(sessionId: String): AdminSealer? = sealers[sessionId]
        fun forget(sessionId: String) { sealers.remove(sessionId); pending.remove(sessionId) }
    }
}
