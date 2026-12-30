package com.samourai.sentinel.crypto

import com.samourai.sentinel.util.ExportImportUtil
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.AesGcm
import com.samourai.wallet.crypto.Argon2Kdf
import com.samourai.wallet.crypto.AuthTagException
import com.samourai.wallet.crypto.BackupCodec
import com.samourai.wallet.crypto.BackupCorruptException
import com.samourai.wallet.crypto.BackupDecryptException
import com.samourai.wallet.crypto.DecryptionException
import com.samourai.wallet.crypto.PKCS5S2ParametersGeneratorKtx
import com.samourai.wallet.util.CharSequenceX
import org.bouncycastle.crypto.PBEParametersGenerator
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.paddings.ISO10126d2Padding
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.util.encoders.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.SecureRandom

/**
 * Runs the backup and payload ciphers: current envelope, authentication
 * failure, and the previous envelope (including the v2 iteration count
 * shared by both sentinel importers).
 */
class BackupFormatTest {

    @Test
    fun aesGcmRoundTripAndRejectsTamperOrWrongKey() {
        val key = ByteArray(AesGcm.KEY_LEN).also { random.nextBytes(it) }
        val plain = """{"collections":[{"id":"1"}]}""".toByteArray(Charsets.UTF_8)
        val blob = AesGcm.encrypt(key, plain)
        assertArrayEquals(plain, AesGcm.decrypt(key, blob))

        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 0x01).toByte()
        try {
            AesGcm.decrypt(key, blob)
            fail("tampered ciphertext opened")
        } catch (e: AuthTagException) {
            assertTrue(e.cause != null)
        }

        val other = ByteArray(AesGcm.KEY_LEN).also { random.nextBytes(it) }
        val again = AesGcm.encrypt(key, plain)
        try {
            AesGcm.decrypt(other, again)
            fail("wrong key opened")
        } catch (e: AuthTagException) {
            assertTrue(e.message != null)
        }
    }

    @Test
    fun currentBackupRoundTripsAndRejectsTamper() {
        val env = BackupCodec.encrypt(SENTINEL_PLAIN, PASSWORD, 55, 1L)
        val json = JSONObject(env)
        assertEquals(BackupCodec.FORMAT_AES_GCM, json.getInt("format"))
        assertEquals(55, json.getInt("version"))
        assertEquals(1L, json.getLong("time"))
        assertEquals("argon2id", json.getString("kdf"))
        assertFalse(json.getString("payload").contains("selectedCurrency"))

        assertEquals(SENTINEL_PLAIN, BackupCodec.decryptEnvelope(env, PASSWORD))
        val imported = ExportImportUtil().decryptSentinel(env, PASSWORD)
        assertEquals("USD", imported.second.getString("selectedCurrency"))
        assertTrue(imported.first != null && imported.first!!.isEmpty())
        assertFalse(imported.second.has("pinHash"))

        val tampered = JSONObject(env)
        val blob = Base64.decode(tampered.getString("payload"))
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 0x01).toByte()
        tampered.put("payload", Base64.toBase64String(blob))
        try {
            BackupCodec.decryptEnvelope(tampered.toString(), PASSWORD)
            fail("tampered backup opened")
        } catch (e: BackupDecryptException) {
            assertTrue(e.cause is AuthTagException)
        }

        try {
            BackupCodec.decryptEnvelope(env, "not-the-password")
            fail("wrong password opened")
        } catch (e: BackupDecryptException) {
            assertTrue(e.cause is AuthTagException)
        }
    }

    @Test
    fun legacyV2EnvelopeUsesExportIterationCount() {
        val opened = BackupCodec.decryptEnvelope(legacyEnvelope(SENTINEL_PLAIN, 42, AESUtil.DefaultPBKDF2HMACSHA256Iterations, sha256 = true), PASSWORD)
        assertEquals(SENTINEL_PLAIN, opened)
        val imported = ExportImportUtil().decryptSentinel(
            legacyEnvelope(SENTINEL_PLAIN, 42, AESUtil.DefaultPBKDF2HMACSHA256Iterations, sha256 = true),
            PASSWORD
        )
        assertEquals("USD", imported.second.getString("selectedCurrency"))

        val mismatched = try {
            BackupCodec.decryptEnvelope(
                legacyEnvelope(SENTINEL_PLAIN, 42, AESUtil.DefaultPBKDF2Iterations, sha256 = true),
                PASSWORD
            )
        } catch (e: BackupDecryptException) {
            null
        }
        assertNotEquals(SENTINEL_PLAIN, mismatched)
    }

    @Test
    fun legacyV1EnvelopeStillOpens() {
        val env = legacyEnvelope(SENTINEL_PLAIN, 1, AESUtil.DefaultPBKDF2Iterations, sha256 = false)
        assertEquals(SENTINEL_PLAIN, BackupCodec.decryptEnvelope(env, PASSWORD))
        val imported = ExportImportUtil().decryptSentinel(env, PASSWORD)
        assertEquals("USD", imported.second.getString("selectedCurrency"))
    }

    @Test
    fun legacySentinelXpubBackupImports() {
        val inner = JSONObject()
            .put("xpubs", JSONArray().put(JSONObject().put(XPUB, "Savings")))
            .toString()
        val env = legacyEnvelope(inner, 42, AESUtil.DefaultPBKDF2HMACSHA256Iterations, sha256 = true)
        val parsed = ExportImportUtil().decryptSentinelLegacy(env, PASSWORD)
        assertEquals(1, parsed.first.size)
        assertEquals(XPUB, parsed.first[0].pubKey)
        assertEquals("Savings", parsed.first[0].label)
        assertEquals(null, parsed.second)
    }

    @Test
    fun truncatedAndCorruptLegacyV2EnvelopesFailValidation() {
        val env = legacyEnvelope(SENTINEL_PLAIN, 2, AESUtil.DefaultPBKDF2HMACSHA256Iterations, sha256 = true)
        BackupCodec.validateEnvelope(JSONObject(env))

        // SET-06 style: outer JSON closed, payload cut in half
        val half = env.substring(0, env.length / 2) + "\"}"
        try {
            BackupCodec.validateEnvelope(JSONObject(half))
            fail("truncated legacy v2 envelope accepted")
        } catch (_: BackupCorruptException) {
        }

        // Multiple-of-4 base64 length that is not 16-byte AES block aligned
        val json = JSONObject(env)
        val payload = json.getString("payload").replace("\n", "")
        val misalignedLen = ((payload.length / 2) / 4) * 4
        json.put("payload", payload.substring(0, misalignedLen))
        val rawBytes = Base64.decode(json.getString("payload"))
        assertTrue(rawBytes.size % 16 != 0 || rawBytes.size < 32)
        try {
            BackupCodec.validateEnvelope(json)
            fail("misaligned legacy v2 envelope accepted")
        } catch (_: BackupCorruptException) {
        }

        // Valid base64 & multiple of 16 bytes, but missing OpenSSL Salted__ header
        val badHeader = ByteArray(32).also { random.nextBytes(it) }
        badHeader[0] = 0
        try {
            BackupCodec.validateEnvelope(
                JSONObject(env).put("payload", Base64.toBase64String(badHeader))
            )
            fail("un-salted legacy v2 envelope accepted")
        } catch (_: BackupCorruptException) {
        }
    }

    @Test
    fun truncatedAndCorruptFormat3EnvelopesFailValidation() {
        val env = BackupCodec.encrypt(SENTINEL_PLAIN, PASSWORD, 55, 1L)
        BackupCodec.validateEnvelope(JSONObject(env))

        val truncatedPayload = JSONObject(env).apply {
            val raw = getString("payload")
            put("payload", raw.substring(0, (raw.length / 2) - 1))
        }
        try {
            BackupCodec.validateEnvelope(truncatedPayload)
            fail("truncated format 3 envelope accepted")
        } catch (_: BackupCorruptException) {
        }

        // Too short for nonce + 16-byte GCM tag (28 bytes)
        val tooShort = JSONObject(env).put("payload", Base64.toBase64String(ByteArray(20)))
        try {
            BackupCodec.validateEnvelope(tooShort)
            fail("too-short GCM payload accepted")
        } catch (_: BackupCorruptException) {
        }

        // Corrupted base64 character
        val badChar = JSONObject(env).apply {
            val raw = getString("payload")
            put("payload", "!" + raw.substring(1))
        }
        try {
            BackupCodec.validateEnvelope(badChar)
            fail("corrupt base64 payload accepted")
        } catch (_: BackupCorruptException) {
        }

        // Unknown format number
        val badFormat = JSONObject(env).put("format", 99)
        try {
            BackupCodec.validateEnvelope(badFormat)
            fail("unsupported format accepted")
        } catch (_: BackupCorruptException) {
        }
    }

    @Test
    fun truncatedLegacyV1EnvelopeFailsValidation() {
        val env = legacyEnvelope(SENTINEL_PLAIN, 1, AESUtil.DefaultPBKDF2Iterations, sha256 = false)
        BackupCodec.validateEnvelope(JSONObject(env))

        val shortV1 = JSONObject(env).put("payload", Base64.toBase64String(ByteArray(16)))
        try {
            BackupCodec.validateEnvelope(shortV1)
            fail("single-block v1 envelope without ciphertext accepted")
        } catch (_: BackupCorruptException) {
        }
    }

    @Test
    fun decryptedTruncatedInnerJsonReportsBackupCorruptNotWrongPassword() {
        val truncatedInner = """{"collections":[{"id":"1""""
        val gcmEnv = BackupCodec.encrypt(truncatedInner, PASSWORD, 55, 1L)
        BackupCodec.validateEnvelope(JSONObject(gcmEnv))
        try {
            ExportImportUtil().decryptSentinel(gcmEnv, PASSWORD)
            fail("truncated inner JSON imported")
        } catch (_: BackupCorruptException) {
        }

        val cbcEnv = legacyEnvelope(
            truncatedInner,
            2,
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
            sha256 = true,
        )
        BackupCodec.validateEnvelope(JSONObject(cbcEnv))
        try {
            ExportImportUtil().decryptSentinel(cbcEnv, PASSWORD)
            fail("truncated legacy inner JSON imported")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }
    }

    @Test
    fun wrongPasswordAndCiphertextTamperStillThrowNonCorruptBackupDecryptException() {
        val cbcEnv = legacyEnvelope(
            SENTINEL_PLAIN,
            2,
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
            sha256 = true,
        )
        try {
            ExportImportUtil().decryptSentinel(cbcEnv, "wrong-password")
            fail("wrong password opened legacy v2")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }

        val tampered = JSONObject(cbcEnv)
        val raw = Base64.decode(tampered.getString("payload").replace("\n", ""))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0xFF).toByte()
        tampered.put("payload", Base64.toBase64String(raw))
        try {
            ExportImportUtil().decryptSentinel(tampered.toString(), PASSWORD)
            fail("tampered legacy v2 opened")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }
    }

    @Test
    fun legacyV1AndV2PostDecryptFailuresReportWrongPasswordNotCorrupt() {
        val truncatedInner = """{"collections":[{"""
        val v1Truncated = legacyEnvelope(
            truncatedInner,
            1,
            AESUtil.DefaultPBKDF2Iterations,
            sha256 = false,
        )
        try {
            ExportImportUtil().decryptSentinel(v1Truncated, PASSWORD)
            fail("truncated v1 inner JSON imported")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }

        val missingPrefsInner = """{"collections":[]}"""
        val v2MissingPrefs = legacyEnvelope(
            missingPrefsInner,
            2,
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
            sha256 = true,
        )
        try {
            ExportImportUtil().decryptSentinel(v2MissingPrefs, PASSWORD)
            fail("v2 backup missing prefs imported")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }

        val v2LegacyBadJson = legacyEnvelope(
            "{not-json",
            2,
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
            sha256 = true,
        )
        try {
            ExportImportUtil().decryptSentinelLegacy(v2LegacyBadJson, PASSWORD)
            fail("legacy xpub backup with invalid JSON imported")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }

        val gcmMissingPrefs = BackupCodec.encrypt(missingPrefsInner, PASSWORD, 55, 1L)
        try {
            ExportImportUtil().decryptSentinel(gcmMissingPrefs, PASSWORD)
            fail("format 3 backup missing prefs imported")
        } catch (_: BackupCorruptException) {
        }
    }

    @Test
    fun validV1AndV2BackupsContainingReplacementCharacterImportCleanly() {
        val replacementLabel = "bad\uFFFDname"
        val plainWithReplacement =
            """{"collections":[],"prefs":{"selectedCurrency":"USD","label":"$replacementLabel"}}"""
        val v1Env = legacyEnvelope(
            plainWithReplacement,
            1,
            AESUtil.DefaultPBKDF2Iterations,
            sha256 = false,
        )
        assertEquals(plainWithReplacement, BackupCodec.decryptEnvelope(v1Env, PASSWORD))
        val v1Imported = ExportImportUtil().decryptSentinel(v1Env, PASSWORD)
        assertEquals(replacementLabel, v1Imported.second.getString("label"))

        val v2Env = legacyEnvelope(
            plainWithReplacement,
            2,
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
            sha256 = true,
        )
        assertEquals(plainWithReplacement, BackupCodec.decryptEnvelope(v2Env, PASSWORD))
        val v2Imported = ExportImportUtil().decryptSentinel(v2Env, PASSWORD)
        assertEquals(replacementLabel, v2Imported.second.getString("label"))
    }

    @Test
    fun legacyV1AndV2InvalidUtf8BytesAfterDecryptThrowWrongPassword() {
        val badUtf8 = byteArrayOf(0x7B, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0x7D)

        val v1RawCipher = encryptLegacyV1RawBytes(badUtf8, PASSWORD, AESUtil.DefaultPBKDF2Iterations)
        try {
            AESUtil.decrypt(v1RawCipher, CharSequenceX(PASSWORD), AESUtil.DefaultPBKDF2Iterations)
            fail("AESUtil.decrypt accepted invalid UTF-8 bytes")
        } catch (_: DecryptionException) {
        }
        val v1Env = JSONObject()
            .put("version", 1)
            .put("time", 1L)
            .put("payload", v1RawCipher)
            .toString()
        try {
            BackupCodec.decryptEnvelope(v1Env, PASSWORD)
            fail("BackupCodec accepted invalid UTF-8 bytes in legacy v1")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }

        val v2RawCipher = encryptLegacyV2RawBytes(
            badUtf8,
            PASSWORD,
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )
        val v2Env = JSONObject()
            .put("version", 2)
            .put("time", 1L)
            .put("payload", v2RawCipher)
            .toString()
        try {
            BackupCodec.decryptEnvelope(v2Env, PASSWORD)
            fail("BackupCodec accepted invalid UTF-8 bytes in legacy v2")
        } catch (e: BackupDecryptException) {
            assertFalse(e is BackupCorruptException)
        }
    }

    @Test
    fun wrappedBase64WithSpacesTabsCrAndLfValidatesAndDecrypts() {
        val gcmEnv = JSONObject(BackupCodec.encrypt(SENTINEL_PLAIN, PASSWORD, 55, 1L)).apply {
            put("salt", wrapWithWhitespace(getString("salt")))
            put("payload", wrapWithWhitespace(getString("payload")))
        }.toString()
        BackupCodec.validateEnvelope(JSONObject(gcmEnv))
        assertEquals(SENTINEL_PLAIN, BackupCodec.decryptEnvelope(gcmEnv, PASSWORD))
        assertEquals(
            "USD",
            ExportImportUtil().decryptSentinel(gcmEnv, PASSWORD).second.getString("selectedCurrency"),
        )

        val v2Env = JSONObject(
            legacyEnvelope(SENTINEL_PLAIN, 2, AESUtil.DefaultPBKDF2HMACSHA256Iterations, sha256 = true),
        ).apply {
            put("payload", wrapWithWhitespace(getString("payload")))
        }.toString()
        BackupCodec.validateEnvelope(JSONObject(v2Env))
        assertEquals(SENTINEL_PLAIN, BackupCodec.decryptEnvelope(v2Env, PASSWORD))

        val nonAsciiSpace = JSONObject(BackupCodec.encrypt(SENTINEL_PLAIN, PASSWORD, 55, 1L)).apply {
            val raw = getString("payload")
            put("payload", raw.substring(0, 8) + "\u00A0" + raw.substring(8))
        }
        try {
            BackupCodec.validateEnvelope(nonAsciiSpace)
            fail("non-ASCII whitespace accepted in Base64 payload")
        } catch (_: BackupCorruptException) {
        }
    }

    @Test
    fun format3RejectsArgon2ParametersAboveExportProfile() {
        val base = JSONObject(BackupCodec.encrypt(SENTINEL_PLAIN, PASSWORD, 55, 1L))
        assertEquals(Argon2Kdf.BACKUP_MEMORY_KIB, base.getInt("memoryKiB"))
        assertEquals(Argon2Kdf.BACKUP_ITERATIONS, base.getInt("iterations"))
        assertEquals(Argon2Kdf.BACKUP_PARALLELISM, base.getInt("parallelism"))

        val invalidProfiles = listOf(
            "memoryKiB" to (Argon2Kdf.BACKUP_MEMORY_KIB + 1),
            "memoryKiB" to (256 * 1024),
            "memoryKiB" to (8 * 1024 - 1),
            "iterations" to (Argon2Kdf.BACKUP_ITERATIONS + 1),
            "iterations" to 0,
            "parallelism" to (Argon2Kdf.BACKUP_PARALLELISM + 1),
            "parallelism" to 0,
        )
        for ((field, badValue) in invalidProfiles) {
            val mutated = JSONObject(base.toString()).put(field, badValue)
            try {
                BackupCodec.validateEnvelope(mutated)
                fail("validateEnvelope accepted $field=$badValue")
            } catch (_: BackupCorruptException) {
            }
            try {
                BackupCodec.decryptEnvelope(mutated.toString(), PASSWORD)
                fail("decryptEnvelope accepted $field=$badValue")
            } catch (_: BackupCorruptException) {
            }
        }
    }

    private fun wrapWithWhitespace(raw: String): String {
        val mid = raw.length / 2
        return " \t\r\n" + raw.substring(0, 4) + " " + raw.substring(4, mid) +
            "\t\r\n  " + raw.substring(mid) + "\t \r\n"
    }

    private fun encryptLegacyV1RawBytes(plainBytes: ByteArray, password: String, iterations: Int): String {
        val iv = ByteArray(16).also { random.nextBytes(it) }
        val generator = PKCS5S2ParametersGenerator()
        generator.init(PBEParametersGenerator.PKCS5PasswordToUTF8Bytes(password.toCharArray()), iv, iterations)
        val keyParam = generator.generateDerivedParameters(256) as KeyParameter
        val cipher = PaddedBufferedBlockCipher(CBCBlockCipher(AESEngine()), ISO10126d2Padding())
        cipher.init(true, ParametersWithIV(keyParam, iv))
        val out = ByteArray(cipher.getOutputSize(plainBytes.size))
        var len = cipher.processBytes(plainBytes, 0, plainBytes.size, out, 0)
        len += cipher.doFinal(out, len)
        val combined = ByteArray(iv.size + len)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(out, 0, combined, iv.size, len)
        return Base64.toBase64String(combined)
    }

    private fun encryptLegacyV2RawBytes(plainBytes: ByteArray, password: String, iterations: Int): String {
        val salt = ByteArray(8).also { random.nextBytes(it) }
        val generator = PKCS5S2ParametersGeneratorKtx(SHA256Digest())
        generator.init(password.toByteArray(), salt, iterations)
        val derived = (generator.generateDerivedMacParametersKtx(48 * 8) as KeyParameter).key
        val key = derived.copyOfRange(0, 32)
        val iv = derived.copyOfRange(32, 48)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val cipherText = cipher.doFinal(plainBytes)
        val salted = "Salted__".toByteArray(Charsets.US_ASCII) + salt + cipherText
        return Base64.toBase64String(salted)
    }

    private fun legacyEnvelope(plain: String, version: Int, iterations: Int, sha256: Boolean): String {
        val password = CharSequenceX(PASSWORD)
        val payload = if (sha256) {
            AESUtil.encryptSHA256(plain, password, iterations)
        } else {
            AESUtil.encrypt(plain, password, iterations)
        }
        return JSONObject()
            .put("version", version)
            .put("time", 1L)
            .put("payload", payload)
            .toString()
    }

    companion object {
        private const val PASSWORD = "correct horse"
        private const val SENTINEL_PLAIN =
            """{"collections":[],"prefs":{"selectedCurrency":"USD"}}"""
        private const val XPUB =
            "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8"
        private val random = SecureRandom()
    }
}
