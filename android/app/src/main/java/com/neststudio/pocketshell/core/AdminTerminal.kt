package com.neststudio.pocketshell.core

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Admin terminals (DESIGN.md §20), the phone's side: what is signed, and the seal on everything typed. The elevated part
 * on the PC trusts only these two; the PocketShell server in between just passes them on. Same bytes as the host's
 * AdminProtocol / AdminInput (shared test values).
 */
object AdminTerminal {
    private const val DOMAIN = "PocketShell admin request v1"
    private const val INPUT_INFO = "PocketShell admin input v1"
    const val OPEN = "open"
    const val ATTACH = "attach"

    /** Every field as int32 BE length + UTF-8. */
    fun canonical(op: String, nonce: String, device: String, shell: String, cwd: String, sid: String, expires: Long, pub: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (f in listOf(DOMAIN, op, nonce, device, shell, cwd, sid, expires.toString(), pub)) {
            val b = f.toByteArray(Charsets.UTF_8)
            out.write(ByteBuffer.allocate(4).putInt(b.size).array())
            out.write(b)
        }
        return out.toByteArray()
    }

    /** The code compared on phone and PC: first 8 bytes of the public key's SHA-256. */
    fun keyCode(spki: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(spki).take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")

    /** A fresh key pair for one session's input. */
    fun newInputPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    /** HKDF-SHA256 over the ECDH secret with the key [theirs] (base64) the PC answered with. */
    fun inputKey(mine: KeyPair, theirs: String, nonce: String): ByteArray {
        val other = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(theirs)))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(mine.private)
            doPhase(other, true)
            generateSecret()
        }
        val prk = hmac(nonce.toByteArray(Charsets.UTF_8), secret)
        return hmac(prk, INPUT_INFO.toByteArray(Charsets.UTF_8) + 1)
    }

    internal fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { update(it) }
        doFinal()
    }

    fun base64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

    /** Shells the PC opens as administrator (PowerShell 7 and Git Bash load files other programs can change). */
    val SHELLS = setOf("powershell", "cmd")
}

/** Seals typed bytes: epoch, number, HMAC, data. One per session, in memory only: gone with the app's process. */
class AdminSealer(private val key: ByteArray) {
    private var epoch = 0
    private var seq = 0

    /** A new connection: numbers start over under a higher epoch, so nothing typed on the old one can come late. */
    fun newConnection() {
        epoch++
        seq = 0
    }

    fun seal(data: ByteArray): ByteArray {
        check(epoch > 0) { "no connection" }
        val head = ByteBuffer.allocate(8).putInt(epoch).putInt(seq++).array()
        return head + AdminTerminal.hmac(key, byteArrayOf('I'.code.toByte()), head, data) + data
    }
}

/** `GET /api/admin` (host ≥ 0.2.239; older hosts answer 404). */
data class AdminStatus(
    val state: String,
    /** Code of this phone's key that the PC has approved. */
    val code: String?,
    /** This phone asked and nobody has answered at the PC yet. */
    val pending: Boolean,
    /** This phone's id at the PC (part of what is signed). */
    val device: String,
) {
    enum class Step { OFF, UPDATE, NO_LOCK, REGISTER, READY }

    /** What stands between the user and an admin terminal. [myCode]: the code of the key this phone holds, null without one. */
    fun step(hasLock: Boolean, myCode: String?): Step = when {
        state == STATE_UPDATE -> Step.UPDATE
        state != STATE_READY -> Step.OFF
        !hasLock -> Step.NO_LOCK
        myCode == null || code != myCode -> Step.REGISTER
        else -> Step.READY
    }

    companion object {
        const val STATE_READY = "ready"
        const val STATE_UPDATE = "update"

        fun parse(text: String): AdminStatus {
            val o = JSONObject(text)
            return AdminStatus(
                o.optString("state", "off"),
                if (o.isNull("code")) null else o.optString("code").ifBlank { null },
                o.optBoolean("pending", false),
                o.optString("device", ""),
            )
        }

        /** The refusal's reason in an error body ("unknown-device", "signature", "off" …). */
        fun reason(body: String): String? = try {
            JSONObject(body).optString("reason").ifBlank { null }
        } catch (e: JSONException) {
            null
        }

        /** The PC does not accept this phone's key (any more): register again. */
        fun needsRegister(reason: String?): Boolean = reason == "unknown-device" || reason == "signature"
    }
}
