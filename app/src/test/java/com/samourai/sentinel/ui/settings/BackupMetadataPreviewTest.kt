package com.samourai.sentinel.ui.settings

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * The at-a-glance metadata block on the import card. Envelopes are
 * inline shapes; the sensitive-looking values below are obvious
 * placeholders, never real key material.
 *
 * The date format is UTC-pinned so the date line cannot flake with
 * the runner's timezone.
 */
class BackupMetadataPreviewTest {

    private val dateFormat = SimpleDateFormat("MMM d, yyyy", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** 2026-05-12T00:00:00Z. */
    private val time = 1_778_544_000_000L

    private val blob = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVph" + "b".repeat(1400)
    private val salt = "c2FsdHNhbHRzYWx0c2E9"

    private fun currentEnvelope(network: String? = "mainnet", version: Int = 60000000) =
        JSONObject()
            .put("format", 3)
            .put("version", version)
            .put("time", time)
            .also { if (network != null) it.put("network", network) }
            .put("kdf", "argon2id")
            .put("salt", salt)
            .put("memoryKiB", 65536)
            .put("iterations", 3)
            .put("parallelism", 1)
            .put("payload", blob)

    @Test
    fun `current mainnet envelope lists its parameters`() {
        val text = backupMetadataPreview(currentEnvelope(), dateFormat)
        assertEquals(
            listOf(
                "Type: Sentinel backup",
                "Version: 6.0.0 (60000000)",
                "Network: Mainnet",
                "Created: May 12, 2026",
                "Encryption: AES-GCM",
                "Key derivation: Argon2id",
                "Parameters: 64 MiB memory, 3 iterations, parallelism 1",
                "Encrypted data: 1.1 KB",
            ).joinToString("\n"),
            text,
        )
    }

    @Test
    fun `testnet envelope and dojobay sequence version`() {
        val text = backupMetadataPreview(currentEnvelope("testnet", 50103005), dateFormat)
        assertTrue(text.contains("Network: Testnet"))
        assertFalse(text.contains("Mainnet"))
        assertTrue(text.contains("Version: 5.1.3.5 (50103005)"))
    }

    @Test
    fun `older sentinel envelope without format or kdf`() {
        val text = backupMetadataPreview(
            JSONObject().put("version", 55).put("time", time).put("payload", "R".repeat(72)),
            dateFormat,
        )
        assertEquals(
            listOf(
                "Type: Older Sentinel backup",
                "Version: 55",
                "Created: May 12, 2026",
                "Encryption: Legacy",
                "Encrypted data: 54 B",
            ).joinToString("\n"),
            text,
        )
    }

    @Test
    fun `samourai or ashigaru envelope`() {
        val text = backupMetadataPreview(
            JSONObject().put("external", true).put("payload", "R".repeat(72)),
            dateFormat,
        )
        assertEquals("Type: Samourai or Ashigaru backup\nEncrypted data: 54 B", text)
    }

    @Test
    fun `decrypted backup shows counts only`() {
        val collections = JSONArray()
            .put(JSONObject().put("label", "Savings label").put("pubs", JSONArray().put(JSONObject().put("pubKey", PLACEHOLDER_XPUB)).put(JSONObject())))
            .put(JSONObject().put("pubs", JSONArray().put(JSONObject())))
            .put(JSONObject())
        val inner = JSONObject()
            .put("collections", collections)
            .put("prefs", JSONObject().put("testnet", true))
            .put("dojo", JSONObject().put("url", PLACEHOLDER_ONION))
        val text = backupMetadataPreview(inner, dateFormat)
        assertEquals(
            listOf(
                "Type: Unencrypted backup",
                "Collections: 3",
                "Public keys: 3",
                "Preferences: included",
                "Dojo pairing: included",
            ).joinToString("\n"),
            text,
        )
        // prefs.testnet is not a declared network; it is not read.
        assertFalse(text.contains("Savings"))
    }

    @Test
    fun `sensitive values never reach the preview or the details`() {
        val crafted = currentEnvelope()
            .put("network", PLACEHOLDER_ONION)
            .put("version", PLACEHOLDER_XPUB)
            .put("kdf", PLACEHOLDER_TOKEN)
            .put("note", PLACEHOLDER_DESCRIPTOR)
            .put("xpub", PLACEHOLDER_ZPUB)
            .put("passphrase", PLACEHOLDER_PASSPHRASE)
            .put("dojo", PLACEHOLDER_ONION)
            .put("apiKey", PLACEHOLDER_TOKEN)
            .put("time", PLACEHOLDER_YPUB)
        val legacyCrafted = JSONObject()
            .put("version", PLACEHOLDER_TPUB)
            .put("payload", blob)
            .put("extra", PLACEHOLDER_XPUB)
        for (json in listOf(crafted, legacyCrafted, currentEnvelope())) {
            for (out in listOf(backupMetadataPreview(json, dateFormat), backupEnvelopeDump(json))) {
                for (secret in SECRETS + listOf(salt, blob.take(16), blob, "b".repeat(32))) {
                    assertFalse("leaked " + secret.take(12) + " in: " + out, out.contains(secret))
                }
                assertFalse(out.contains("onion"))
                assertFalse(out.contains("wsh("))
            }
        }
    }

    @Test
    fun `details dump keeps known fields and hides salt and blob`() {
        val dump = backupEnvelopeDump(currentEnvelope())
        assertTrue(dump.contains("\"format\""))
        assertTrue(dump.contains("\"version\""))
        assertTrue(dump.contains("\"mainnet\""))
        assertTrue(dump.contains("argon2id"))
        assertFalse(dump.contains("\"salt\""))
        assertTrue(dump.contains("hidden"))
    }

    @Test
    fun `minimal and unrecognized payloads fall back gracefully`() {
        assertEquals("", backupMetadataPreview(JSONObject(), dateFormat))
        assertEquals("", backupMetadataPreview(JSONObject().put("foo", "bar"), dateFormat))
        assertEquals(
            "",
            backupMetadataPreview(
                JSONObject().put("version", JSONObject()).put("time", JSONArray()).put("network", 7),
                dateFormat,
            ),
        )
        assertEquals("{}", backupEnvelopeDump(JSONObject()))
        val onlyPayload = backupMetadataPreview(JSONObject().put("payload", "AAAA"), dateFormat)
        assertEquals("Type: Older Sentinel backup\nEncrypted data: 3 B", onlyPayload)
    }

    @Test
    fun `crafted pairing envelope numbers outside the format bounds are not shown`() {
        val crafted = JSONObject()
            .put("external", true)
            .put("payload", "R".repeat(72))
            .put("format", -3)
            .put("version", -5)
            .put("time", -1L)
            .put("kdf", "argon2id")
            .put("memoryKiB", -65536)
            .put("iterations", Int.MIN_VALUE)
            .put("parallelism", Int.MAX_VALUE)
        val card = backupMetadataPreview(crafted, dateFormat)
        assertEquals("Type: Samourai or Ashigaru backup\nKey derivation: Argon2id\nEncrypted data: 54 B", card)
        val dump = backupEnvelopeDump(crafted)
        for (key in listOf("format", "version", "time", "memoryKiB", "iterations", "parallelism")) {
            assertFalse(key + " in " + dump, dump.contains("\"" + key + "\""))
        }
        assertFalse(card.contains("-"))
    }

    @Test
    fun `zero and above profile kdf parameters and implausible times are not shown`() {
        val crafted = JSONObject()
            .put("external", true)
            .put("payload", "R".repeat(72))
            .put("version", 0)
            .put("time", Long.MAX_VALUE)
            .put("kdf", "argon2id")
            .put("memoryKiB", 4 * 1024)
            .put("iterations", 4)
            .put("parallelism", 2)
        val card = backupMetadataPreview(crafted, dateFormat)
        assertFalse(card.contains("Version:"))
        assertFalse(card.contains("Created:"))
        assertFalse(card.contains("Parameters:"))
        val dump = backupEnvelopeDump(crafted)
        for (key in listOf("version", "time", "memoryKiB", "iterations", "parallelism")) {
            assertFalse(key + " in " + dump, dump.contains("\"" + key + "\""))
        }
        // In-range values still show on both views.
        val sane = JSONObject()
            .put("external", true)
            .put("payload", "R".repeat(72))
            .put("version", 55)
            .put("time", time)
            .put("kdf", "argon2id")
            .put("memoryKiB", 8 * 1024)
            .put("iterations", 1)
            .put("parallelism", 1)
        val saneCard = backupMetadataPreview(sane, dateFormat)
        assertTrue(saneCard.contains("Version: 55"))
        assertTrue(saneCard.contains("Created: May 12, 2026"))
        assertTrue(saneCard.contains("Parameters: 8 MiB memory, 1 iteration, parallelism 1"))
        val saneDump = backupEnvelopeDump(sane)
        for (key in listOf("version", "time", "memoryKiB", "iterations", "parallelism")) {
            assertTrue(key + " in " + saneDump, saneDump.contains("\"" + key + "\""))
        }
    }

    @Test
    fun `envelope shaped objects never read as an unencrypted backup`() {
        val content = JSONArray().put(JSONObject().put("pubs", JSONArray().put(JSONObject())))
        val objectPayload = JSONObject()
            .put("external", JSONObject().put("name", "placeholder"))
            .put("payload", JSONObject().put("collections", JSONArray()))
            .put("collections", content)
            .put("prefs", JSONObject())
            .put("dojo", JSONObject())
        val objectPayloadText = backupMetadataPreview(objectPayload, dateFormat)
        assertFalse(objectPayloadText, objectPayloadText.contains("Unencrypted"))
        assertFalse(objectPayloadText, objectPayloadText.contains("Collections:"))
        assertFalse(objectPayloadText, objectPayloadText.contains("Public keys:"))
        assertFalse(objectPayloadText, objectPayloadText.contains("Preferences:"))
        assertFalse(objectPayloadText, objectPayloadText.contains("Dojo pairing:"))

        val encryptedWithExtras = currentEnvelope().put("collections", content).put("prefs", JSONObject())
        val extrasText = backupMetadataPreview(encryptedWithExtras, dateFormat)
        assertTrue(extrasText.contains("Encryption: AES-GCM"))
        assertFalse(extrasText, extrasText.contains("Collections:"))
        assertFalse(extrasText, extrasText.contains("Preferences:"))

        // A plain decrypted object without envelope keys still shows its counts.
        val plain = backupMetadataPreview(JSONObject().put("collections", content), dateFormat)
        assertTrue(plain.contains("Type: Unencrypted backup"))
        assertTrue(plain.contains("Collections: 1"))
    }

    private companion object {
        const val PLACEHOLDER_XPUB = "xpubPLACEHOLDERxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
        const val PLACEHOLDER_ZPUB = "zpubPLACEHOLDERzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"
        const val PLACEHOLDER_YPUB = "ypubPLACEHOLDERyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyy"
        const val PLACEHOLDER_TPUB = "tpubPLACEHOLDERtttttttttttttttttttttttttttttttt"
        const val PLACEHOLDER_DESCRIPTOR = "wsh(sortedmulti(2,PLACEHOLDER))"
        const val PLACEHOLDER_ONION = "http://placeholderdojoaddress.onion"
        const val PLACEHOLDER_TOKEN = "placeholder-api-key-token"
        const val PLACEHOLDER_PASSPHRASE = "placeholder passphrase words"
        val SECRETS = listOf(
            PLACEHOLDER_XPUB, PLACEHOLDER_ZPUB, PLACEHOLDER_YPUB, PLACEHOLDER_TPUB,
            PLACEHOLDER_DESCRIPTOR, PLACEHOLDER_ONION, PLACEHOLDER_TOKEN, PLACEHOLDER_PASSPHRASE,
        )
    }
}
