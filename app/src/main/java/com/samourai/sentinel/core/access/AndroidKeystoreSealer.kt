package com.samourai.sentinel.core.access

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Non-exportable AES-GCM key in the Android Keystore.
 * The sealed blob is a 12-byte IV followed by ciphertext and tag.
 * The key is created by the first [seal], never by [open].
 */
@RequiresApi(Build.VERSION_CODES.M)
class AndroidKeystoreSealer(private val alias: String = ALIAS) : AtRestSealer {

    override val seals: Boolean = true

    override fun seal(plain: ByteArray): ByteArray {
        synchronized(gate) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: generateKey())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_LEN) {
                throw IllegalStateException("Unexpected keystore IV")
            }
            return iv + cipher.doFinal(plain)
        }
    }

    /**
     * Never creates a key: a value sealed under a key that is gone can
     * not be opened by a new one. A missing key is [SealKeyLostException].
     * A tag that no longer verifies is [SealDamagedException]: the cause
     * may be the key or the stored bytes, so it is reported separately.
     * Other keystore failures keep their own type, so a caller can still
     * treat them as transient.
     */
    override fun open(sealed: ByteArray): ByteArray {
        synchronized(gate) {
            return openSealed(existingKey(), sealed)
        }
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(alias, null) as? SecretKey
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "sentinel_payload_seal"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        /** Alias suffix for the round trip in [AtRestSealers.deviceDefault]. */
        const val PROBE_SUFFIX = "_probe"
        private val gate = Any()

        /** Opens [sealed] (IV, then ciphertext and tag) with [key]; see [open]. */
        internal fun openSealed(key: SecretKey?, sealed: ByteArray): ByteArray {
            if (sealed.size < IV_LEN + 16) {
                throw IllegalArgumentException("Sealed blob is too short")
            }
            if (key == null) {
                throw SealKeyLostException()
            }
            val iv = sealed.copyOfRange(0, IV_LEN)
            val body = sealed.copyOfRange(IV_LEN, sealed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return try {
                cipher.doFinal(body)
            } catch (e: AEADBadTagException) {
                throw SealDamagedException(e)
            }
        }
    }
}
