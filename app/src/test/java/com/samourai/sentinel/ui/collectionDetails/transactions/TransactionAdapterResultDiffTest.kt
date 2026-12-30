package com.samourai.sentinel.ui.collectionDetails.transactions

import com.samourai.sentinel.data.Tx
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tx list's DiffUtil used Tx.equals, which does not include
 * [Tx.result]. A gap-probe merge keeps the same txid and changes only
 * the net amount; the row must be treated as new contents so the
 * merged amount shows as soon as the refresh lands.
 */
class TransactionAdapterResultDiffTest {

    private fun tx(result: Long) = Tx(
        hash = "shared-collection",
        time = 1_700_000_000L,
        associatedPubKey = "vpub-overlap",
        collectionId = "collection",
        version = 2,
        locktime = 0,
        result = result,
        inputs = emptyList(),
        out = emptyList(),
        block_height = 90L,
        confirmations = 11,
    )

    @Test
    fun `a changed net result is not the same contents`() {
        val dojoOnly = tx(-100_148L)
        val merged = tx(-148L)
        assertTrue(dojoOnly == merged)
        assertTrue(TransactionAdapter.DIFF.areItemsTheSame(dojoOnly, merged))
        assertFalse(TransactionAdapter.DIFF.areContentsTheSame(dojoOnly, merged))
    }

    @Test
    fun `the same net result is the same contents`() {
        val a = tx(-148L)
        val b = tx(-148L)
        assertTrue(TransactionAdapter.DIFF.areItemsTheSame(a, b))
        assertTrue(TransactionAdapter.DIFF.areContentsTheSame(a, b))
    }
}
