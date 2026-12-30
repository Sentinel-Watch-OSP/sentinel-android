package com.samourai.sentinel.ui.collectionDetails.send

import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Locale

/**
 * #711: the fingerprint under the review QR. It is SHA-256 of the
 * reviewed PSBT bytes, first 6 bytes as 12 lowercase hex chars in two
 * space-separated groups - so a glance answers whether the QR still
 * encodes the spend that was reviewed.
 *
 * The bytes here are counting bytes, not from any wallet.
 */
class PsbtFingerprintTest {

    private val bytes = ByteArray(600) { (it * 31 + 7).toByte() }

    /** Expected value computed independently of the production fun. */
    private fun expected(input: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        val hex = digest.take(6).joinToString("") {
            String.format(Locale.US, "%02x", it.toInt() and 0xFF)
        }
        return hex.substring(0, 6) + " " + hex.substring(6)
    }

    @Test
    fun `fingerprint is sha256 first six bytes in two groups`() {
        assertEquals(expected(bytes), psbtFingerprint(bytes))
    }

    @Test
    fun `fingerprint changes when the reviewed bytes change`() {
        val other = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertTrue(psbtFingerprint(bytes) != psbtFingerprint(other))
    }

    @Test
    fun `the fingerprint matches the bytes the QR encodes`() {
        // The same ride the review QR takes: the reviewed bytes go
        // into the UR, and the UR hands those bytes back out.
        val ur = UR.fromBytes(RegistryType.CRYPTO_PSBT.type, bytes)
        assertTrue(ur.toBytes().contentEquals(bytes))
        assertEquals(psbtFingerprint(bytes), psbtFingerprint(ur.toBytes()))
    }

    @Test
    fun `no review means no fingerprint`() {
        assertNull(psbtFingerprint(null))
        assertNull(psbtFingerprint(ByteArray(0)))
    }

    @Test
    fun `the format is six and six lowercase hex, space separated`() {
        val fp = psbtFingerprint(bytes)!!
        assertEquals(13, fp.length)
        assertEquals(' ', fp[6])
        val hexChars: Set<Char> = ('0'..'9').toSet() + ('a'..'f').toSet()
        assertTrue(fp.substring(0, 6).all { it in hexChars })
        assertTrue(fp.substring(7).all { it in hexChars })
    }
}
