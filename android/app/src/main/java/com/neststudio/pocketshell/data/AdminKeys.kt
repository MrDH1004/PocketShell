package com.neststudio.pocketshell.data

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.neststudio.pocketshell.core.AdminTerminal
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The phone's key for admin terminals, one per paired PC, in the Android Keystore: it cannot leave the phone and signs
 * only after the phone's owner confirmed (fingerprint or screen lock). The system drops it when the screen lock is removed.
 */
class AdminKeys(pairingId: String) {
    private val alias = "admin-terminal-" + MessageDigest.getInstance("SHA-256").digest(pairingId.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** Public key (SubjectPublicKeyInfo), null without a key. */
    fun publicKey(): ByteArray? = try {
        store.getCertificate(alias)?.publicKey?.encoded
    } catch (e: GeneralSecurityException) {
        null
    }

    fun code(): String? = publicKey()?.let(AdminTerminal::keyCode)

    /** Replaces the key. Needs a screen lock. */
    fun create(): ByteArray {
        delete()
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 0 seconds: each signature needs its own confirmation.
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
        } else {
            // Before Android 11 the screen lock cannot confirm a single signature, only the next few seconds.
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(OLD_ANDROID_SECONDS)
        }
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            initialize(spec.build())
            generateKeyPair()
        }
        return publicKey() ?: throw GeneralSecurityException("key not stored")
    }

    fun delete() {
        try {
            store.deleteEntry(alias)
        } catch (e: GeneralSecurityException) {
            // nothing there
        }
    }

    /**
     * Ready to sign once the user has confirmed; null (and the key dropped) when the system made the key useless.
     * Before Android 11 call it after the confirmation.
     */
    fun signature(): Signature? = try {
        (store.getKey(alias, null) as? PrivateKey)?.let { k -> Signature.getInstance("SHA256withECDSA").apply { initSign(k) } }
    } catch (e: KeyPermanentlyInvalidatedException) {
        delete()
        null
    } catch (e: java.security.UnrecoverableKeyException) {
        delete()
        null
    }

    private companion object {
        const val OLD_ANDROID_SECONDS = 10
    }
}
