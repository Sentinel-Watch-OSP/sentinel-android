package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadReadException
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.TestPayloadRecordIo
import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.AesGcm
import com.samourai.wallet.crypto.AuthTagException
import com.samourai.wallet.util.CharSequenceX
import org.bouncycastle.util.encoders.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Previous PIN verifier plus previous payload bytes, rewritten on unlock
 * into the current data-key format without dropping the plaintext.
 */
class PinStorageMigrationTest {

    private val access = AccessFactory.getInstance(null)

    @Before
    fun reset() {
        // #290: plain JVM has no SystemClock; the idle clock is stubbed.
        AccessFactory.setClockForTest { 0L }
        clearAccess()
    }

    @After
    fun cleanup() {
        PinVault.beforePinDeriveForTest = null
        clearAccess()
        AccessFactory.setClockForTest(null)
    }

    @Test
    fun migratesLegacyPinAndPayloadThenRejectsTamper() {
        val dir = tempDir()
        val collections = TestPayloadRecordIo().record("collections.payload", dir)
        val dojo = TestPayloadRecordIo().record("dojo.payload", dir)
        val collectionsPlain = """{"collections":[{"id":"wallet-1"}]}"""
        val dojoPlain = """{"pairing":{"url":"http://dojo.example","apikey":"node-key"}}"""

        writeLegacy(collections, collectionsPlain)
        writeLegacy(dojo, dojoPlain)
        assertTrue(collections.file.readText().startsWith("U2FsdGVkX1"))
        assertTrue(dojo.file.readText().startsWith("U2FsdGVkX1"))

        val store = MemoryPinMaterialStore()
        store.pinHash = legacyPinHash(PIN)
        store.pinEnabled = true
        val vault = PinVault(store, access, NoAtRestSealer)

        assertEquals(UnlockResult.WrongPin, vault.unlock("00000", listOf(collections, dojo)))
        assertEquals(legacyPinHash(PIN), store.pinHash)
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
        assertTrue(collections.file.readText().startsWith("U2FsdGVkX1"))
        assertTrue(access.dataKey == null)

        assertEquals(UnlockResult.Success, vault.unlock(PIN, listOf(collections, dojo)))
        assertTrue(store.pinHash.isNullOrBlank())
        assertFalse(store.pinKeyMaterial.isNullOrBlank())
        assertFalse(store.pinKeyMaterial!!.contains(PIN))
        assertTrue(PayloadCipher.isModern(collections.file.readText()))
        assertTrue(PayloadCipher.isModern(dojo.file.readText()))
        assertEquals(collectionsPlain, collections.decrypt(collections.file.readText()))
        assertEquals(dojoPlain, dojo.decrypt(dojo.file.readText()))

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, listOf(collections, dojo)))
        assertEquals(collectionsPlain, collections.decrypt(collections.file.readText()))
        assertEquals(dojoPlain, dojo.decrypt(dojo.file.readText()))

        val beforeTamper = collections.file.readText()
        val blob = Base64.decode(beforeTamper.removePrefix(PayloadCipher.PREFIX))
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 0x01).toByte()
        collections.file.writeText(PayloadCipher.PREFIX + Base64.toBase64String(blob))
        try {
            collections.decrypt(collections.file.readText())
            fail("tampered payload opened")
        } catch (e: AuthTagException) {
            assertTrue(e.cause != null)
        }
        collections.file.writeText(beforeTamper)

        try {
            collections.decrypt("""{"swapped":true}""")
            fail("plaintext was accepted while a data key is unlocked")
        } catch (e: PayloadReadException) {
            assertTrue(e.message != null)
        }

        val good = store.pinKeyMaterial!!
        val wrap = JSONObject(good)
        val wrapped = Base64.decode(wrap.getString("wrap"))
        wrapped[wrapped.size - 1] = (wrapped[wrapped.size - 1].toInt() xor 0x01).toByte()
        wrap.put("wrap", Base64.toBase64String(wrapped))
        store.pinKeyMaterial = wrap.toString()
        clearAccess()
        assertEquals(UnlockResult.WrongPin, PinVault(store, access, NoAtRestSealer).unlock(PIN, listOf(collections, dojo)))
        assertEquals(beforeTamper, collections.file.readText())
        store.pinKeyMaterial = good
    }

    @Test
    fun enableDoesNotStoreVerifierAndDisableWritesPlaintext() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val plain = """{"collections":[{"id":"fresh"}]}"""
        record.file.parentFile?.mkdirs()
        record.file.writeText(plain)

        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)
        assertTrue(store.pinHash.isNullOrBlank())
        assertTrue(store.pinEnabled == true)
        assertTrue(vault.upgradeExisting(listOf(record)))
        assertTrue(PayloadCipher.isModern(record.file.readText()))
        assertEquals(plain, record.decrypt(record.file.readText()))

        clearAccess()
        assertEquals(UnlockResult.Success, vault.unlock(PIN, listOf(record)))

        assertFalse(vault.disable("00000", listOf(record)))
        assertTrue(PayloadCipher.isModern(record.file.readText()))
        assertFalse(store.pinKeyMaterial.isNullOrBlank())

        assertTrue(vault.disable(PIN, listOf(record)))
        assertEquals(plain, record.file.readText())
        assertFalse(File(dir, "collections.payload.bak").exists())
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
        assertTrue(store.pinHash.isNullOrBlank())
        assertTrue(store.pinEnabled != true)
        assertTrue(access.dataKey == null)
        assertEquals(plain, record.decrypt(record.file.readText()))
    }

    @Test
    fun unlockRewritesPlaintextLeftAfterThePinWasSaved() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val plain = """{"collections":[{"id":"pending"}]}"""
        record.file.parentFile?.mkdirs()
        record.file.writeText(plain)

        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)
        assertFalse(PayloadCipher.isModern(record.file.readText()))

        clearAccess()
        assertEquals(UnlockResult.Success, vault.unlock(PIN, listOf(record)))
        assertTrue(PayloadCipher.isModern(record.file.readText()))
        assertEquals(plain, record.decrypt(record.file.readText()))
    }

    @Test
    fun secondEnableKeepsThePayloadReadable() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val plain = """{"collections":[{"id":"again"}]}"""
        record.file.parentFile?.mkdirs()
        record.file.writeText(plain)

        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)
        assertTrue(vault.upgradeExisting(listOf(record)))
        val firstKey = access.dataKey!!.copyOf()

        vault.enable(PIN)
        assertTrue(access.dataKey!!.contentEquals(firstKey))
        assertEquals(plain, record.decrypt(record.file.readText()))
        firstKey.fill(0)
    }

    @Test
    fun enableRefusesADifferentPinWhileThePreviousVerifierRemains() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val plain = """{"collections":[{"id":"legacy-enable"}]}"""
        writeLegacy(record, plain)
        val previous = record.file.readText()

        val store = MemoryPinMaterialStore()
        store.pinHash = legacyPinHash(PIN)
        store.pinEnabled = true
        val vault = PinVault(store, access, NoAtRestSealer)

        var rejected = false
        try {
            vault.enable("99999")
        } catch (e: Exception) {
            rejected = true
        }
        assertTrue(rejected)
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
        assertEquals(legacyPinHash(PIN), store.pinHash)
        assertEquals(previous, record.file.readText())

        vault.enable(PIN)
        assertTrue("verifier drops once the wrap is stored", store.pinHash.isNullOrBlank())
        assertFalse(store.pinKeyMaterial.isNullOrBlank())
        assertTrue(vault.upgradeExisting(listOf(record)))
        vault.markPayloadsCurrent()
        assertTrue(store.pinHash.isNullOrBlank())
        assertEquals(plain, record.decrypt(record.file.readText()))
    }

    @Test
    fun legacyVerifierIsClearedWhenAPayloadRewriteFails() {
        val io = TestPayloadRecordIo()
        val dir = tempDir()
        val record = io.record("collections.payload", dir)
        val plain = """{"collections":[{"id":"stuck"}]}"""
        writeLegacy(record, plain)
        val before = record.file.readText()
        io.hook = { _, _ -> throw IOException("No space left on device") }

        val store = MemoryPinMaterialStore()
        store.pinHash = legacyPinHash(PIN)
        store.pinEnabled = true
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, listOf(record)))
        val wrap = store.pinKeyMaterial
        val key = access.dataKey!!.copyOf()
        assertFalse(wrap.isNullOrBlank())
        assertTrue(store.pinHash.isNullOrBlank())
        assertEquals(before, record.file.readText())

        clearAccess()
        io.hook = null
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, listOf(record)))
        assertEquals(wrap, store.pinKeyMaterial)
        assertTrue(key.contentEquals(access.dataKey))
        assertEquals(plain, record.decrypt(record.file.readText()))
        key.fill(0)
    }

    @Test
    fun storedWrapIsOpenedAndALeftoverHashDoesNotReplaceIt() {
        val store = MemoryPinMaterialStore()
        PinVault(store, access, NoAtRestSealer).enable(PIN)
        val wrap = store.pinKeyMaterial
        val key = access.dataKey!!.copyOf()
        clearAccess()
        store.pinHash = legacyPinHash(OTHER_PIN)

        val vault = PinVault(store, access, NoAtRestSealer)
        assertEquals(UnlockResult.WrongPin, vault.unlock(OTHER_PIN))
        assertEquals(wrap, store.pinKeyMaterial)
        assertEquals(legacyPinHash(OTHER_PIN), store.pinHash)
        assertNull(access.dataKey)

        assertEquals(UnlockResult.Success, vault.unlock(PIN))
        assertEquals(wrap, store.pinKeyMaterial)
        assertTrue(key.contentEquals(access.dataKey))
        assertTrue(store.pinHash.isNullOrBlank())
        key.fill(0)
    }

    @Test
    fun rewrapClearsALeftoverVerifierAndKeepsTheDataKey() {
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)
        val key = access.dataKey!!.copyOf()
        val wrap = store.pinKeyMaterial
        store.pinHash = legacyPinHash(OTHER_PIN)

        vault.enable(PIN)
        assertTrue(key.contentEquals(access.dataKey))
        assertTrue(store.pinHash.isNullOrBlank())
        assertFalse(store.pinKeyMaterial.isNullOrBlank())
        assertFalse(store.pinKeyMaterial == wrap)

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN))
        assertTrue(key.contentEquals(access.dataKey))
        key.fill(0)
    }

    @Test
    fun firstPinSetDoesNotReplaceAWrapSavedDuringDerivation() {
        val donor = MemoryPinMaterialStore()
        PinVault(donor, access, NoAtRestSealer).enable(PIN)
        val savedWrap = donor.pinKeyMaterial
        val savedKey = access.dataKey!!.copyOf()
        clearAccess()

        val store = MemoryPinMaterialStore()
        store.pinHash = legacyPinHash(PIN)
        store.pinEnabled = true
        PinVault.beforePinDeriveForTest = { store.pinKeyMaterial = savedWrap }
        var rejected = false
        try {
            PinVault(store, access, NoAtRestSealer).enable(PIN)
        } catch (e: Exception) {
            rejected = true
        } finally {
            PinVault.beforePinDeriveForTest = null
        }
        assertTrue(rejected)
        assertEquals(savedWrap, store.pinKeyMaterial)
        assertEquals(legacyPinHash(PIN), store.pinHash)
        assertNull(access.dataKey)
        assertNull(access.pin)

        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN))
        assertTrue(savedKey.contentEquals(access.dataKey))
        savedKey.fill(0)
    }

    @Test
    fun aStoredWrapThatDoesNotOpenIsRestoredAndTheVerifierStays() {
        val store = MemoryPinMaterialStore()
        store.pinHash = legacyPinHash(PIN)
        store.pinEnabled = true
        val result = PinVault(store, access, OpenOnceThenFailSealer()).unlock(PIN)
        assertTrue(result is UnlockResult.Unavailable)
        assertEquals(legacyPinHash(PIN), store.pinHash)
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
        assertNull(access.dataKey)
        assertNull(access.pin)
        assertFalse(access.isPinProtected)
    }

    @Test
    fun markPayloadsCurrentLeavesTheVerifierWhenNoWrapIsStored() {
        val store = MemoryPinMaterialStore()
        store.pinHash = legacyPinHash(PIN)
        PinVault(store, access, NoAtRestSealer).markPayloadsCurrent()
        assertEquals(legacyPinHash(PIN), store.pinHash)
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
    }

    @Test
    fun legacyCompareAcceptsOnlyTheSamePinDigest() {
        val hash = legacyPinHash(PIN)
        assertTrue(access.validateHash(PIN, hash))
        assertTrue(access.validateHash(PIN, hash.uppercase()))
        assertFalse(access.validateHash(OTHER_PIN, hash))
        assertFalse(access.validateHash(PIN, hash.dropLast(2)))
        assertFalse(access.validateHash(PIN, "zz" + hash.drop(2)))
        assertFalse(access.validateHash(PIN, ""))
        val missing: String? = null
        assertFalse(access.validateHash(PIN, missing))
    }

    @Test
    fun writeRefusesPayloadWhenPinIsSetWithoutDataKey() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        access.pin = PIN
        access.setPinProtected(true)
        try {
            record.writeToFile("""{"collections":[]}""")
            fail("payload was written without a data key")
        } catch (e: PayloadReadException) {
            assertTrue(e.message!!.contains("data key"))
        }
        assertFalse(record.file.exists())
    }

    @Test
    fun sealedWrapOpensOnlyWithTheSameSealer() {
        val store = MemoryPinMaterialStore()
        val sealer = MemorySealer()
        val vault = PinVault(store, access, sealer)
        vault.enable(PIN)
        assertTrue(JSONObject(store.pinKeyMaterial).getBoolean("sealed"))

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer).unlock(PIN))

        clearAccess()
        val foreign = PinVault(store, access, MemorySealer())
        assertTrue(foreign.unlock(PIN) is UnlockResult.Unavailable)
        assertTrue(access.dataKey == null)
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private fun tempDir(): File {
        val dir = File.createTempFile("pin-storage-", "")
        dir.delete()
        dir.mkdirs()
        return dir
    }

    private fun writeLegacy(record: PayloadRecord, plain: String) {
        record.file.parentFile?.mkdirs()
        record.file.writeText(
            AESUtil.encryptSHA256(
                plain,
                CharSequenceX(PIN),
                AESUtil.DefaultPBKDF2HMACSHA256Iterations
            )
        )
    }

    private fun legacyPinHash(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return Hash(digest.digest(pin.toByteArray(Charsets.UTF_8))).toString()
    }

    /**
     * The first open is the one [PinVault] uses while building the wrap.
     * The next open is the check of the stored wrap, and it fails.
     * The store itself keeps the string that was written.
     */
    private class OpenOnceThenFailSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        private var opens = 0
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray {
            opens += 1
            if (opens > 1) {
                throw IllegalStateException("open failed")
            }
            return AesGcm.decrypt(key, sealed)
        }
    }

    private class MemorySealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray = AesGcm.decrypt(key, sealed)
    }

    companion object {
        private const val PIN = "12345"
        private const val OTHER_PIN = "99999"
    }
}
