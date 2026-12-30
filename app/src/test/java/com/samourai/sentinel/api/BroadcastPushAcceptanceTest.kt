package com.samourai.sentinel.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phrases and reject-reason tokens the pushtx path treats as "the
 * node already has this transaction". Pure: the HTTP door is covered
 * by [BroadcastPushTest]. Limited to the documented Core 25-28
 * sendrawtransaction replies.
 */
class BroadcastPushAcceptanceTest {

    @Test
    fun `bitcoin core already-in-chain and mempool replies are recognised`() {
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction already in block chain"))
        assertTrue(isAlreadyKnownBroadcastMessage("already in the block chain"))
        assertTrue(isAlreadyKnownBroadcastMessage("already in blockchain"))
        assertTrue(isAlreadyKnownBroadcastMessage("txn-already-in-mempool"))
        assertTrue(isAlreadyKnownBroadcastMessage("txn-already-known"))
        // Core 28+ sendrawtransaction RPC -27 (was "already in block chain").
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction outputs already in utxo set"))
        assertTrue(isAlreadyKnownBroadcastMessage("TXN-ALREADY-IN-MEMPOOL"))
        assertTrue(isAlreadyKnownBroadcastMessage("error: txn-already-known"))
        assertTrue(isAlreadyKnownBroadcastMessage("already in utxo set."))
    }

    @Test
    fun `token and phrase boundaries reject superstrings`() {
        // A loosened token matcher (raw substring) would accept these.
        assertFalse(isAlreadyKnownBroadcastMessage("txn-already-knownish"))
        assertFalse(isAlreadyKnownBroadcastMessage("txn-already-known-extra"))
        assertFalse(isAlreadyKnownBroadcastMessage("prefix-txn-already-known"))
        assertFalse(isAlreadyKnownBroadcastMessage("xtxn-already-known"))
        assertFalse(isAlreadyKnownBroadcastMessage("pre-txn-already-known"))
        assertFalse(isAlreadyKnownBroadcastMessage("not-txn-already-in-mempool-x"))
        // A phrase matcher without word boundaries would accept these.
        assertFalse(isAlreadyKnownBroadcastMessage("xalready in block chain"))
        assertFalse(isAlreadyKnownBroadcastMessage("already in block chainx"))
        assertFalse(isAlreadyKnownBroadcastMessage("xalready in utxo set"))
        assertFalse(isAlreadyKnownBroadcastMessage("already in utxo setx"))
        assertFalse(isAlreadyKnownBroadcastMessage("already in the blockchainx"))
    }

    @Test
    fun `ordinary pushtx failures are not treated as already known`() {
        assertFalse(isAlreadyKnownBroadcastMessage(null))
        assertFalse(isAlreadyKnownBroadcastMessage(""))
        assertFalse(isAlreadyKnownBroadcastMessage("min relay fee not met"))
        assertFalse(isAlreadyKnownBroadcastMessage("Missing inputs"))
        assertFalse(isAlreadyKnownBroadcastMessage("txn-mempool-conflict"))
        assertFalse(isAlreadyKnownBroadcastMessage("bad-txns-inputs-missingorspent"))
        assertFalse(isAlreadyKnownBroadcastMessage("non-final"))
        assertFalse(isAlreadyKnownBroadcastMessage("insufficient fee"))
        // "already" or "already known" alone is not enough.
        assertFalse(isAlreadyKnownBroadcastMessage("inputs already spent"))
        assertFalse(isAlreadyKnownBroadcastMessage("transaction already finalized"))
        assertFalse(isAlreadyKnownBroadcastMessage("the input was already known to be spent"))
        assertFalse(
            isAlreadyKnownBroadcastMessage(
                "insufficient fee, rejecting replacement of unconfirmed transaction; new feerate is already known"
            )
        )
        // Undocumented sentences that contain "already in mempool" or
        // "transaction already known" as whole words must not match.
        assertFalse(isAlreadyKnownBroadcastMessage("too many descendants already in mempool"))
        assertFalse(isAlreadyKnownBroadcastMessage("Maximum 25 transactions already in the mempool chain"))
        assertFalse(isAlreadyKnownBroadcastMessage("too many unconfirmed ancestors already in the mempool"))
        assertFalse(isAlreadyKnownBroadcastMessage("Transaction rejected: already in mempool conflicts"))
        assertFalse(isAlreadyKnownBroadcastMessage("transaction already known to be invalid"))
        assertFalse(isAlreadyKnownBroadcastMessage("Transaction already known"))
        assertFalse(isAlreadyKnownBroadcastMessage("already in the mempool"))
        assertFalse(isAlreadyKnownBroadcastMessage("already in mempool"))
    }
}
