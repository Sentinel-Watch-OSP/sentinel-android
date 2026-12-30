package com.samourai.wallet.crypto

import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM. The returned blob is a 12-byte nonce followed by
 * ciphertext and the 16-byte authentication tag.
 */
object AesGcm {

    const val KEY_LEN = 32
    const val NONCE_LEN = 12
    const val TAG_BITS = 128

    private val random = SecureRandom()

    /**
     * Called with the key copy after [WipableAesKey.wipe] has zeroed it.
     * Production leaves this null. The array is already zeros.
     */
    @Volatile
    var afterKeyCopyWiped: ((ByteArray) -> Unit)? = null

    fun encrypt(key: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == KEY_LEN) { "AES-256 key required" }
        val nonce = ByteArray(NONCE_LEN)
        random.nextBytes(nonce)
        val owned = key.copyOf()
        val spec = WipableAesKey(owned)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(TAG_BITS, nonce))
            val body = cipher.doFinal(plaintext)
            return nonce + body
        } finally {
            spec.wipe()
            nonce.fill(0)
        }
    }

    fun decrypt(key: ByteArray, blob: ByteArray): ByteArray {
        require(key.size == KEY_LEN) { "AES-256 key required" }
        if (blob.size < NONCE_LEN + TAG_BITS / 8) {
            throw AuthTagException(IllegalArgumentException("ciphertext too short"))
        }
        val nonce = blob.copyOfRange(0, NONCE_LEN)
        val body = blob.copyOfRange(NONCE_LEN, blob.size)
        val owned = key.copyOf()
        val spec = WipableAesKey(owned)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, spec, GCMParameterSpec(TAG_BITS, nonce))
            return cipher.doFinal(body)
        } catch (e: AEADBadTagException) {
            throw AuthTagException(e)
        } catch (e: BadPaddingException) {
            throw AuthTagException(e)
        } finally {
            spec.wipe()
            nonce.fill(0)
            body.fill(0)
        }
    }
}

/**
 * AES key whose bytes we allocated. [wipe] zeros them after Cipher is done.
 * [getEncoded] returns a clone so a caller cannot keep the live array.
 */
class WipableAesKey(private val bytes: ByteArray) : javax.crypto.SecretKey {
    override fun getAlgorithm(): String = "AES"
    override fun getFormat(): String = "RAW"
    override fun getEncoded(): ByteArray = bytes.clone()
    fun wipe() {
        bytes.fill(0)
        AesGcm.afterKeyCopyWiped?.invoke(bytes)
    }
    fun isWiped(): Boolean = bytes.all { it == 0.toByte() }
}

/** GCM authentication failed, or the blob was too short to authenticate. */
class AuthTagException(cause: Throwable? = null) : Exception("Authentication check failed", cause)
