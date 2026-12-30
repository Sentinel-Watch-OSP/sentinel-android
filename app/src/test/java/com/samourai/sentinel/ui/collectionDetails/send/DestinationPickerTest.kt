package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.AddressTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #635: which pub of a picked collection the fresh walk walks.
 * Pure JVM - the sheet only maps the answer onto its rows.
 */
class DestinationPickerTest {

    @Test
    fun `a wallet import walks its BIP84 deposit label`() {
        val idx = resolveDestinationPubIndex(
            isImportFromWallet = true,
            labels = listOf("Deposit BIP49", "Deposit BIP44", "Deposit BIP84"),
            types = listOf(AddressTypes.BIP49, AddressTypes.BIP44, AddressTypes.BIP84),
        )
        assertEquals(2, idx)
    }

    @Test
    fun `a renamed deposit label still walks - the send screen renames BIP84 in memory`() {
        val idx = resolveDestinationPubIndex(
            isImportFromWallet = true,
            labels = listOf("Deposit", "Deposit BIP49", "Deposit BIP44"),
            types = listOf(AddressTypes.BIP84, AddressTypes.BIP49, AddressTypes.BIP44),
        )
        assertEquals(0, idx)
    }

    @Test
    fun `a wallet import without a deposit key fails closed`() {
        assertNull(
            resolveDestinationPubIndex(
                isImportFromWallet = true,
                labels = listOf("Premix", "Postmix"),
                types = listOf(AddressTypes.BIP84, AddressTypes.BIP44),
            )
        )
    }

    @Test
    fun `a plain collection walks the first non-address pub`() {
        val idx = resolveDestinationPubIndex(
            isImportFromWallet = false,
            labels = listOf("an address", "Deposit", "Bad Bank"),
            types = listOf(AddressTypes.ADDRESS, AddressTypes.BIP84, AddressTypes.BIP44),
            accounts = listOf(null, 0, 2147483644),
        )
        assertEquals(1, idx)
    }

    @Test
    fun `a collection of standalone addresses fails closed`() {
        assertNull(
            resolveDestinationPubIndex(
                isImportFromWallet = false,
                labels = listOf("addr one", "addr two"),
                types = listOf(AddressTypes.ADDRESS, AddressTypes.ADDRESS),
            )
        )
    }

    @Test
    fun `an empty collection fails closed`() {
        assertNull(
            resolveDestinationPubIndex(
                isImportFromWallet = false,
                labels = emptyList(),
                types = emptyList(),
            )
        )
    }

    @Test
    fun `a manual collection skips whirlpool accounts and walks a plain one`() {
        // #762 note I4: a Premix, Postmix or Bad Bank key imported by hand
        // was offered as a destination.
        val idx = resolveDestinationPubIndex(
            isImportFromWallet = false,
            labels = listOf("my postmix", "my premix", "savings"),
            types = listOf(AddressTypes.BIP84, AddressTypes.BIP84, AddressTypes.BIP84),
            accounts = listOf(2147483646, 2147483645, 0),
        )
        assertEquals(2, idx)
    }

    @Test
    fun `a whirlpool-only manual collection fails closed`() {
        assertNull(
            resolveDestinationPubIndex(
                isImportFromWallet = false,
                labels = listOf("my postmix", "my bad bank"),
                types = listOf(AddressTypes.BIP84, AddressTypes.BIP84),
                accounts = listOf(2147483646, 2147483644),
            )
        )
    }

    @Test
    fun `a manual key whose account number cannot be read is unknown, never a destination`() {
        // fail safe: an unparseable key is not assumed to be a plain account
        assertNull(
            resolveDestinationPubIndex(
                isImportFromWallet = false,
                labels = listOf("garbled"),
                types = listOf(AddressTypes.BIP84),
                accounts = listOf(null),
            )
        )
        assertEquals(
            "the readable plain key after it is still offered",
            1,
            resolveDestinationPubIndex(
                isImportFromWallet = false,
                labels = listOf("garbled", "savings"),
                types = listOf(AddressTypes.BIP84, AddressTypes.BIP84),
                accounts = listOf(null, 0),
            )
        )
    }
}
