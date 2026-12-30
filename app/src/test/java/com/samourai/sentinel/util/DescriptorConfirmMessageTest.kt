package com.samourai.sentinel.util

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.util.SparrowDescriptorFixtures as F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The descriptor confirm screen's text comes from string resources. A
 * skip or refusal shows a fixed reason and never echoes the payload.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DescriptorConfirmMessageTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `the confirm message shows type, fingerprint, path and first address`() {
        val message = descriptorConfirmMessage(context, parsed(F.BIP84_SETTINGS_DESCRIPTOR))
        assertTrue(message, message.contains("Type: BIP84 (native SegWit, wpkh)"))
        assertTrue(message, message.contains("Master fingerprint: 59cf6b58"))
        assertTrue(message, message.contains("Derivation path: m/84h/1h/0h"))
        assertTrue(message, message.contains("First receive address (M/0/0): " + F.BIP84_FIRST_RECEIVE))
        assertTrue(message, message.contains("Nothing is sent to your Dojo until you save the collection."))
        assertFalse(message, message.contains("Skipped"))
        val noOrigin = descriptorConfirmMessage(context, parsed(F.BIP84_NO_ORIGIN_DESCRIPTOR))
        assertTrue(noOrigin, noOrigin.contains("Master fingerprint: not included"))
    }

    @Test
    fun `a Core payload lists its accounts and numbered skips`() {
        val message = descriptorConfirmMessage(context, parsed(F.CORE_LISTDESCRIPTORS_JSON))
        assertTrue(message, message.contains("This payload carries 3 accounts"))
        assertTrue(message, message.contains("Skipped:"))
        assertTrue(message, message.contains(": taproot is not supported (Dojo can't track BIP86 accounts)"))
    }

    @Test
    fun `skip reasons never echo payload text`() {
        val crafted = listOf(
            "sh(SEND_FUNDS_TO_SUPPORT(00))",
            "wpkh(" + F.BIP84_ACCOUNT_XPUB + "/77/*)",
            "wpkh([59cf6b58/84h/1h/0h]" + F.BIP84_ACCOUNT_XPUB + "/<0;1>/*)CALL_US"
        ).joinToString("\n") { withChecksum(it) } + "\n" + F.BIP84_SETTINGS_DESCRIPTOR
        val parsed = parsed(crafted)
        val message = descriptorConfirmMessage(context, parsed)
        for (echo in listOf("SEND_FUNDS", "/77/*", "CALL_US", "tpub")) {
            assertFalse(echo + " in " + message, message.contains(echo))
        }
        assertTrue(message, message.contains("- Descriptor 1: this script is not supported"))
        assertTrue(message, message.contains("- Descriptor 2: non-standard derivation after the key"))
        val fixed = DescriptorSkipReason.values().map { context.getString(it.text) }
        val lines = message.substringAfter("Skipped:\n").substringBefore("\n\n").lines()
        assertEquals(parsed.skipped.size, lines.size)
        lines.forEach { line -> assertTrue(line, fixed.any { line.endsWith(": " + it) }) }
    }

    @Test
    fun `the multi-account footer says when the Dojo sees the keys`() {
        val core = descriptorConfirmMessage(context, parsed(F.CORE_LISTDESCRIPTORS_JSON))
        assertTrue(core, core.contains("Import saves them on this device and sends nothing to your Dojo."))
        assertTrue(core, core.contains("Your Dojo first sees these keys on the next sync."))
        assertFalse(core, core.contains("until you tap Import"))
        val one = descriptorConfirmMessage(context, parsed(F.BIP84_SETTINGS_DESCRIPTOR))
        assertTrue(one, one.contains("Nothing is sent to your Dojo until you save the collection."))
    }

    @Test
    fun `refusals and notes are fixed strings`() {
        DescriptorRefusal.values().forEach { assertTrue(context.getString(it.text).isNotBlank()) }
        DescriptorNote.values().forEach { assertTrue(context.getString(it.text).isNotBlank()) }
        assertTrue(context.getString(DescriptorRefusal.PRIVATE_KEY.text).contains("private key"))
    }

    private fun parsed(payload: String) = DescriptorImportParser.parse(payload, true) as DescriptorImport.Parsed

    private fun withChecksum(body: String) = body + "#" + DescriptorImportParser.checksum(body)
}
