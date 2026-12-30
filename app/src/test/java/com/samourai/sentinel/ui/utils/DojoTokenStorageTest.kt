package com.samourai.sentinel.ui.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AtRestSealer
import com.samourai.sentinel.core.access.AtRestSealers
import com.samourai.sentinel.core.access.DojoTokenStore
import com.samourai.sentinel.core.access.SealKeyLostException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * #757: the Dojo access and refresh tokens are held in the sealed
 * [DojoTokenStore], never in SharedPreferences. A paired Dojo stays signed
 * in across the upgrade (legacy cleartext keys are adopted, then removed),
 * and unpair / erase wipes the sealed copy.
 *
 * The device seal is an Android Keystore key, which Robolectric does not
 * provide; [SoftSealer] is a real AES-GCM seal with a software key so the
 * sealed file path runs for real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DojoTokenStorageTest {

    private lateinit var context: Context
    private lateinit var prefs: PrefsUtil
    private lateinit var tokenFile: File
    private val sealer = SoftSealer()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DojoTokenStore.installForTest(context, sealer)
        tokenFile = File(context.noBackupFilesDir, DojoTokenStore.FILE_NAME)
        prefs = PrefsUtil(context)
        prefs.clearAll()
    }

    @After
    fun tearDown() {
        prefs.clearAll()
        DojoTokenStore.dropCachedForTest(context)
    }

    private fun prefsFileText(): String {
        val dir = File(context.applicationInfo.dataDir, "shared_prefs")
        return dir.listFiles().orEmpty().joinToString("\n") { it.readText() }
    }

    private fun legacyPrefs() =
        context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)

    @Test
    fun storesReadsAndUpdatesTokensWithoutTouchingPreferences() {
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)

        prefs.authorization = "access-1"
        prefs.refreshToken = "refresh-1"
        assertEquals("access-1", prefs.authorization)
        assertEquals("refresh-1", prefs.refreshToken)

        prefs.authorization = "access-2"
        assertEquals("access-2", prefs.authorization)
        assertEquals("refresh-1", prefs.refreshToken)

        // Nothing readable in the preferences file, in memory or on disk.
        assertFalse(legacyPrefs().contains("authorization"))
        assertFalse(legacyPrefs().contains("refreshToken"))
        val onDisk = prefsFileText()
        assertFalse(onDisk.contains("access-2"))
        assertFalse(onDisk.contains("refresh-1"))
    }

    @Test
    fun sealedFileHoldsNoPlaintextAndSurvivesRestart() {
        prefs.authorization = "access-secret-AAA"
        prefs.refreshToken = "refresh-secret-BBB"

        assertTrue(tokenFile.isFile)
        val raw = tokenFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(raw.contains("access-secret-AAA"))
        assertFalse(raw.contains("refresh-secret-BBB"))

        // A new process: the cached instance is gone, the file is all there is.
        DojoTokenStore.installForTest(context, sealer)
        val reopened = PrefsUtil(context)
        assertEquals("access-secret-AAA", reopened.authorization)
        assertEquals("refresh-secret-BBB", reopened.refreshToken)
    }

    @Test
    fun legacyCleartextTokensAreMigratedThenRemoved() {
        legacyPrefs().edit()
            .putString("authorization", "legacy-access")
            .putString("refreshToken", "legacy-refresh")
            .putString("selectedCurrency", "EUR")
            .commit()
        assertTrue(legacyPrefs().contains("authorization"))

        // First read after the upgrade signs in with the old tokens.
        DojoTokenStore.installForTest(context, sealer)
        val upgraded = PrefsUtil(context)
        assertEquals("legacy-access", upgraded.authorization)
        assertEquals("legacy-refresh", upgraded.refreshToken)

        // Cleartext keys are gone, other prefs untouched, tokens sealed on disk.
        assertFalse(legacyPrefs().contains("authorization"))
        assertFalse(legacyPrefs().contains("refreshToken"))
        assertEquals("EUR", upgraded.selectedCurrency)
        assertFalse(prefsFileText().contains("legacy-access"))
        assertFalse(prefsFileText().contains("legacy-refresh"))
        assertTrue(tokenFile.isFile)

        // And they come back from the sealed file alone.
        DojoTokenStore.installForTest(context, sealer)
        assertEquals("legacy-access", PrefsUtil(context).authorization)
        assertEquals("legacy-refresh", PrefsUtil(context).refreshToken)
    }

    @Test
    fun migrationNeverOverwritesATokenAlreadyHeld() {
        prefs.authorization = "fresh-access"
        legacyPrefs().edit()
            .putString("authorization", "stale-access")
            .putString("refreshToken", "stale-refresh")
            .commit()

        assertEquals("fresh-access", prefs.authorization)
        // The refresh token slot was empty, so the legacy one fills it.
        assertEquals("stale-refresh", prefs.refreshToken)
        assertFalse(legacyPrefs().contains("authorization"))
        assertFalse(legacyPrefs().contains("refreshToken"))
    }

    @Test
    fun legacyOnlyAccessTokenMigrates() {
        legacyPrefs().edit().putString("authorization", "only-access").commit()
        assertEquals("only-access", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertFalse(legacyPrefs().contains("authorization"))
    }

    @Test
    fun clearAllWipesSealedTokensAndCleartextKeys() {
        prefs.authorization = "a"
        prefs.refreshToken = "r"
        assertTrue(tokenFile.isFile)

        prefs.clearAll()

        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertFalse(tokenFile.exists())
        DojoTokenStore.installForTest(context, sealer)
        assertEquals("", PrefsUtil(context).authorization)
    }

    @Test
    fun blankingBothTokensDeletesTheFile() {
        prefs.authorization = "a"
        prefs.refreshToken = "r"
        assertTrue(tokenFile.isFile)

        // What DojoUtility.clearDojo does when unpairing.
        prefs.authorization = ""
        prefs.refreshToken = ""

        assertFalse(tokenFile.exists())
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
    }

    @Test
    fun aBlobThatDoesNotOpenReadsAsNoTokensAndIsDeleted() {
        prefs.authorization = "a"
        prefs.refreshToken = "r"
        val bytes = tokenFile.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        tokenFile.writeBytes(bytes)

        DojoTokenStore.installForTest(context, sealer)
        val reopened = PrefsUtil(context)
        assertEquals("", reopened.authorization)
        assertEquals("", reopened.refreshToken)
        assertFalse(tokenFile.exists())
    }

    /** #790: a vendor keystore Error in the shared probe must not crash token access. */
    @Test
    fun aKeystoreErrorInTheProbeKeepsTokensInMemoryWithoutACrash() {
        for (error in listOf<Throwable>(
            UnsatisfiedLinkError("synthetic"),
            NoClassDefFoundError("synthetic"),
            ExceptionInInitializerError("synthetic"),
        )) {
            DojoTokenStore.installForTest(context, AtRestSealers.probe { throw error })
            val p = PrefsUtil(context)
            p.authorization = "mem-access"
            assertEquals("mem-access", p.authorization)
            assertFalse(tokenFile.exists())
        }
    }

    /** #790: a lost keystore key reads as no tokens and drops the blob, as before. */
    @Test
    fun aLostKeystoreKeyReadsAsNoTokensAndIsDeleted() {
        prefs.authorization = "a"
        assertTrue(tokenFile.exists())
        DojoTokenStore.installForTest(context, object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = sealer.seal(plain)
            override fun open(sealed: ByteArray): ByteArray = throw SealKeyLostException()
        })
        assertEquals("", PrefsUtil(context).authorization)
        assertFalse(tokenFile.exists())
    }

    /** #790: a linkage or assertion error after a good probe is handled like any other keystore failure. */
    @Test
    fun aLinkageOrAssertionErrorAfterAGoodProbeIsHandledNotACrash() {
        for (error in listOf<Throwable>(UnsatisfiedLinkError("synthetic"), AssertionError("synthetic"))) {
            // Seal side: the tokens stay in memory and nothing is written.
            DojoTokenStore.installForTest(context, object : AtRestSealer {
                override val seals: Boolean = true
                override fun seal(plain: ByteArray): ByteArray = throw error
                override fun open(sealed: ByteArray): ByteArray = sealer.open(sealed)
            })
            val sealing = PrefsUtil(context)
            sealing.authorization = "mem-access"
            assertEquals("mem-access", sealing.authorization)
            assertFalse(tokenFile.exists())

            // Open side: the blob reads as no tokens and is dropped.
            DojoTokenStore.installForTest(context, sealer)
            PrefsUtil(context).authorization = "a"
            assertTrue(tokenFile.exists())
            DojoTokenStore.installForTest(context, object : AtRestSealer {
                override val seals: Boolean = true
                override fun seal(plain: ByteArray): ByteArray = sealer.seal(plain)
                override fun open(sealed: ByteArray): ByteArray = throw error
            })
            assertEquals("", PrefsUtil(context).authorization)
            assertFalse(tokenFile.exists())
        }
    }

    /** #790: an out-of-memory error is not a keystore failure and is not swallowed. */
    @Test
    fun aProcessLevelErrorFromTheKeystoreIsNotSwallowed() {
        DojoTokenStore.installForTest(context, object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = throw OutOfMemoryError("synthetic")
            override fun open(sealed: ByteArray): ByteArray = sealer.open(sealed)
        })
        try {
            PrefsUtil(context).authorization = "x"
            org.junit.Assert.fail("the error was swallowed")
        } catch (e: OutOfMemoryError) {
            // expected
        }
    }

    @Test
    fun withoutAKeystoreSealTokensStayInMemoryAndNeverHitDisk() {
        DojoTokenStore.installForTest(context, NoSeal)
        val p = PrefsUtil(context)
        legacyPrefs().edit().putString("refreshToken", "legacy-refresh").commit()

        p.authorization = "mem-access"
        assertEquals("mem-access", p.authorization)
        assertEquals("legacy-refresh", p.refreshToken)
        assertFalse(tokenFile.exists())
        assertFalse(legacyPrefs().contains("refreshToken"))
        assertFalse(prefsFileText().contains("mem-access"))
        assertFalse(prefsFileText().contains("legacy-refresh"))
    }

    @Test
    fun tokensStillStayOutOfBackupAndImport() {
        prefs.authorization = "access-token"
        prefs.refreshToken = "refresh-token"
        val exported = prefs.export()
        assertFalse(exported.has("authorization"))
        assertFalse(exported.has("refreshToken"))
        assertFalse(exported.toString().contains("access-token"))

        prefs.import(
            org.json.JSONObject().put("authorization", "x").put("refreshToken", "y")
        )
        assertEquals("access-token", prefs.authorization)
        assertEquals("refresh-token", prefs.refreshToken)
    }

    @Test
    fun tokenWritesStillNotifyListeners() {
        val seen = mutableListOf<String>()
        prefs.addListener(object : Preferences.SharedPrefsListener {
            override fun onSharedPrefChanged(property: kotlin.reflect.KProperty<*>) {
                seen.add(property.name)
            }
        })
        prefs.authorization = "a"
        prefs.refreshToken = "r"
        assertEquals(listOf("authorization", "refreshToken"), seen)
    }

    @Test
    fun oversizeTokenIsHeldInMemoryButNeverPersisted() {
        val huge = "x".repeat(DojoTokenStore.MAX_TOKEN_BYTES + 1)
        prefs.authorization = huge
        assertEquals(huge, prefs.authorization)
        assertFalse(tokenFile.exists())
        assertNotEquals("", prefs.authorization)
    }

    private object NoSeal : AtRestSealer {
        override val seals = false
        override fun seal(plain: ByteArray) = plain.copyOf()
        override fun open(sealed: ByteArray) = sealed.copyOf()
    }

    /** AES-GCM like AndroidKeystoreSealer (12-byte IV, then ciphertext and tag), software key. */
    private class SoftSealer : AtRestSealer {
        override val seals = true
        private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")

        override fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + c.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(0, 12)))
            return c.doFinal(sealed.copyOfRange(12, sealed.size))
        }
    }
}
