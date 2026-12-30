package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedReceiveOfferTest {

    @Test
    fun `confirmed walk skips every used or reserved source`() {
        val result = resolveVerifiedReceiveOffer(
            collectionId = "collection",
            pubKey = "pub",
            type = AddressTypes.BIP84,
            startIndex = 5,
            historyAddresses = setOf("offer-5", "offer-6"),
            labelledAddresses = setOf("offer-7"),
            reservedAddresses = setOf("offer-9"),
            isRecentlyPaid = { it == "offer-8" },
            freshnessBefore = FreshnessState.CONFIRMED,
            freshnessAfter = { FreshnessState.CONFIRMED },
            derive = { "offer-$it" },
            verify = { address, index -> address == "offer-$index" },
        )

        assertEquals(
            ReceiveOfferResolution.Ready(
                VerifiedReceiveOffer(
                    collectionId = "collection",
                    pubKey = "pub",
                    address = "offer-10",
                    index = 10,
                )
            ),
            result,
        )
    }

    @Test
    fun `unconfirmed history never launches a derivation`() {
        var derivations = 0
        val result = resolveVerifiedReceiveOffer(
            collectionId = "collection",
            pubKey = "pub",
            type = AddressTypes.BIP84,
            startIndex = 0,
            historyAddresses = emptySet(),
            labelledAddresses = emptySet(),
            reservedAddresses = emptySet(),
            isRecentlyPaid = { false },
            freshnessBefore = FreshnessState.NOT_SYNCED,
            freshnessAfter = { FreshnessState.CONFIRMED },
            derive = {
                derivations += 1
                "offer-$it"
            },
            verify = { _, _ -> true },
        )

        assertEquals(
            ReceiveOfferResolution.Waiting(FreshnessState.NOT_SYNCED),
            result,
        )
        assertEquals(0, derivations)
    }

    @Test
    fun `a sync starting during the walk cannot validate the result`() {
        val result = resolveVerifiedReceiveOffer(
            collectionId = "collection",
            pubKey = "pub",
            type = AddressTypes.BIP84,
            startIndex = 0,
            historyAddresses = emptySet(),
            labelledAddresses = emptySet(),
            reservedAddresses = emptySet(),
            isRecentlyPaid = { false },
            freshnessBefore = FreshnessState.CONFIRMED,
            freshnessAfter = { FreshnessState.SYNCING },
            derive = { "offer-$it" },
            verify = { _, _ -> true },
        )

        assertEquals(
            ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
            result,
        )
    }

    @Test
    fun `independently mismatched derivation is not offered`() {
        val result = resolveVerifiedReceiveOffer(
            collectionId = "collection",
            pubKey = "pub",
            type = AddressTypes.BIP84,
            startIndex = 0,
            historyAddresses = emptySet(),
            labelledAddresses = emptySet(),
            reservedAddresses = emptySet(),
            isRecentlyPaid = { false },
            freshnessBefore = FreshnessState.CONFIRMED,
            freshnessAfter = { FreshnessState.CONFIRMED },
            derive = { "offer-$it" },
            verify = { _, _ -> false },
        )

        assertEquals(ReceiveOfferResolution.Unverified, result)
    }

    @Test
    fun `missing derivation fails closed`() {
        val result = resolveVerifiedReceiveOffer(
            collectionId = "collection",
            pubKey = "pub",
            type = AddressTypes.BIP84,
            startIndex = 0,
            historyAddresses = emptySet(),
            labelledAddresses = emptySet(),
            reservedAddresses = emptySet(),
            isRecentlyPaid = { false },
            freshnessBefore = FreshnessState.CONFIRMED,
            freshnessAfter = { FreshnessState.CONFIRMED },
            derive = { null },
            verify = { _, _ -> true },
        )

        assertEquals(ReceiveOfferResolution.NoneFresh, result)
    }

    @Test
    fun `same evidence resolves same index without advancing a counter`() {
        fun resolve() = resolveVerifiedReceiveOffer(
            collectionId = "collection",
            pubKey = "pub",
            type = AddressTypes.BIP84,
            startIndex = 12,
            historyAddresses = emptySet(),
            labelledAddresses = emptySet(),
            reservedAddresses = emptySet(),
            isRecentlyPaid = { false },
            freshnessBefore = FreshnessState.CONFIRMED,
            freshnessAfter = { FreshnessState.CONFIRMED },
            derive = { "offer-$it" },
            verify = { _, _ -> true },
        )

        val first = resolve()
        val second = resolve()
        assertTrue(first is ReceiveOfferResolution.Ready)
        assertEquals(first, second)
        assertEquals(12, (first as ReceiveOfferResolution.Ready).offer.index)
    }
}
