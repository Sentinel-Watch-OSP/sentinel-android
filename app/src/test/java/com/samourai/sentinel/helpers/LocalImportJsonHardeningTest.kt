package com.samourai.sentinel.helpers

import android.app.Application
import com.samourai.sentinel.util.ExportImportUtil
import com.samourai.sentinel.util.PairingImportFailure
import com.samourai.sentinel.util.readSamouraiPairingPayload
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.BackupCodec
import com.samourai.wallet.crypto.BackupCorruptException
import com.samourai.wallet.util.CharSequenceX
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #575. Local import entry points (pairing envelope, decrypted pairing
 * plaintext, and both sentinel backup importers) must refuse a deeply
 * nested document before org.json sees it. Robolectric runs the AOSP
 * org.json copy, the parser a device uses, which overflows its stack on
 * these inputs when they are not screened first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalImportJsonHardeningTest {

    private val deepArray = "[".repeat(100_000) + "]".repeat(100_000)
    private val deepObject = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)

    @Test
    fun aDeepPairingEnvelopeIsUnrecognisedNotACrash() {
        for (doc in listOf(deepArray, deepObject)) {
            val outcome = readSamouraiPairingPayload(doc, PASSWORD)
            assertEquals(PairingImportFailure.UNRECOGNISED, outcome.failure)
            assertNull(outcome.collection)
        }
    }

    @Test
    fun aDeepDecryptedPairingPayloadIsNotJsonNotACrash() {
        for (doc in listOf(deepArray, deepObject)) {
            val outcome = readSamouraiPairingPayload(envelope(doc), PASSWORD)
            assertEquals(PairingImportFailure.NOT_JSON, outcome.failure)
            assertNull(outcome.collection)
        }
    }

    @Test
    fun anOversizePairingEnvelopeIsRefused() {
        // The encrypted envelope of a 2 MB plaintext is over the 1 MB cap,
        // so it is refused before it is parsed at all.
        val big = "[" + "0,".repeat(SafeJson.MAX_JSON_BYTES) + "0]"
        val outcome = readSamouraiPairingPayload(envelope(big), PASSWORD)
        assertEquals(PairingImportFailure.UNRECOGNISED, outcome.failure)
    }

    @Test
    fun malformedPairingPayloadIsNotJson() {
        val outcome = readSamouraiPairingPayload(envelope("{'a':1}"), PASSWORD)
        assertEquals(PairingImportFailure.NOT_JSON, outcome.failure)
    }

    @Test
    fun aValidPairingArrayStillReachesTheShapeCheck() {
        val outcome = readSamouraiPairingPayload(envelope("[1,2]"), PASSWORD)
        assertEquals(PairingImportFailure.UNRECOGNISED, outcome.failure)
    }

    @Test
    fun aDeepBackupPayloadIsCorruptWithAnUnscreenedFreeCause() {
        for (doc in listOf(deepArray, deepObject)) {
            val env = BackupCodec.encrypt(doc, PASSWORD, 55, 1L)
            try {
                ExportImportUtil().decryptSentinel(env, PASSWORD)
                fail("deep backup imported")
            } catch (e: BackupCorruptException) {
                val cause = e.cause
                assertNotNull(cause)
                assertTrue(cause is UnsafeJsonException)
                assertNull(cause!!.cause)
            }
        }
    }

    @Test
    fun aDeepLegacyBackupPayloadIsCorrupt() {
        val env = BackupCodec.encrypt(deepObject, PASSWORD, 55, 1L)
        try {
            ExportImportUtil().decryptSentinelLegacy(env, PASSWORD)
            fail("deep legacy backup imported")
        } catch (e: BackupCorruptException) {
            assertTrue(e.cause is UnsafeJsonException)
        }
    }

    @Test
    fun aShallowValidBackupStillImports() {
        val plain = JSONObject()
            .put("collections", org.json.JSONArray())
            .put("prefs", JSONObject())
            .toString()
        val env = BackupCodec.encrypt(plain, PASSWORD, 55, 1L)
        val (collections, prefs, dojo) = ExportImportUtil().decryptSentinel(env, PASSWORD)
        assertNotNull(collections)
        assertEquals(0, prefs.length())
        assertNull(dojo)
    }

    private fun envelope(inner: String): String {
        val encrypted = AESUtil.encrypt(inner, CharSequenceX(PASSWORD), AESUtil.DefaultPBKDF2Iterations)
        return JSONObject().put("payload", encrypted).put("version", "1.0.0").toString()
    }

    private companion object {
        const val PASSWORD = "correct horse"
    }
}
