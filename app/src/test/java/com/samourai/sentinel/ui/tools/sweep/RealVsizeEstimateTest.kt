package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.send.FeeUtil
import com.samourai.wallet.api.backend.beans.UnspentOutput
import com.samourai.wallet.bipFormat.BIP_FORMAT
import com.samourai.wallet.bipFormat.BipFormat
import com.samourai.wallet.send.SendFactoryGeneric
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.MainNetParams
import org.bouncycastle.util.encoders.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigInteger

/**
 * #722: the fee estimate against real signed transactions. Every
 * transaction here is built and signed by the code the sweep uses
 * ([SendFactoryGeneric.makeTransaction], [TransactionForSweepHelper], the
 * [BIP_FORMAT] signers), for each input format, one and several inputs, and
 * each output type, with fresh keys and outpoints per trial so signature
 * lengths vary. The estimate is compared with the real virtual size
 * (BIP141: weight / 4, rounded up), and at 1 sat/vB the fee paid must be
 * at least the real vsize, so the transaction pays at least 1 sat/vB.
 */
class RealVsizeEstimateTest {

    private val params = MainNetParams.get()
    private val fees = FeeUtil.getInstance()

    // BIP173 / BIP350 test vectors, one per output type (mainnet).
    private val destinations = linkedMapOf(
        "P2WPKH" to "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
        "P2SH" to "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy",
        "P2PKH" to "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2",
        "P2WSH" to "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3",
        "P2TR" to "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0",
    )
    private val formats = linkedMapOf<String, BipFormat>(
        "LEGACY" to BIP_FORMAT.LEGACY,
        "SEGWIT_COMPAT" to BIP_FORMAT.SEGWIT_COMPAT,
        "SEGWIT_NATIVE" to BIP_FORMAT.SEGWIT_NATIVE,
        "TAPROOT" to BIP_FORMAT.TAPROOT,
    )
    private val inputCounts = listOf(1, 2, 3, 5)
    private val trials = 12
    private val coinSats = 1_000_000L

    @Before
    fun setUp() {
        val suggested = com.samourai.sentinel.send.SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        fees.suggestedFee = suggested
    }

    private fun script(address: String): ByteArray = SweepFee.destinationScript(address, params)
        ?: error("no script for $address")

    private class Built(val tx: Transaction, val feePaid: Long)

    /** A signed transaction of [count] coins of [format] paying [receivers] (address to sats), via the sweep path. */
    private fun buildAndSign(
        format: BipFormat,
        count: Int,
        seed: Int,
        receivers: (feeSats: Long) -> Map<String, Long>,
        feeSats: Long,
        compressed: Boolean = true,
    ): Built {
        val key = ECKey.fromPrivate(Sha256Hash.hash("rv-key-$seed".toByteArray()), compressed)
        val fromAddress = format.getToAddress(key, params)
        val fromScript = script(fromAddress)
        val utxos = (0 until count).map { i ->
            UnspentOutput().apply {
                tx_hash = Hex.toHexString(Sha256Hash.hash("rv-tx-$seed-$i".toByteArray()))
                tx_output_n = i
                tx_version = -1
                tx_locktime = -1
                value = coinSats
                this.script = Hex.toHexString(fromScript)
                addr = fromAddress
                confirmations = 1
            }
        }
        val outpoints = utxos.map { it.computeOutpoint(params) }.toMutableList()
        val unsigned = SendFactoryGeneric.getInstance()
            .makeTransaction(receivers(feeSats), outpoints, BIP_FORMAT.PROVIDER, false, params, -1L)
        val signed = TransactionForSweepHelper.signTransactionForSweep(unsigned, key, params, BIP_FORMAT.PROVIDER)
        val paid = coinSats * count - signed.outputs.sumOf { it.value.value }
        return Built(signed, paid)
    }

    @Test
    fun `a sweep pays at least 1 sat per vB on its real signed size, every format and output type`() {
        var worst = Int.MAX_VALUE
        val worstByFormat = linkedMapOf<String, Int>()
        for ((formatName, format) in formats) {
            for (count in inputCounts) {
                for ((typeName, address) in destinations) {
                    val destination = script(address)
                    val estimate = SweepFee.sizeVb(format, count, destination)
                    val fee = SweepFee.fee(format, count, destination, 1L)
                    for (trial in 0 until trials) {
                        val seed = trial * 1000 + count
                        val built = buildAndSign(
                            format, count, seed,
                            receivers = { f -> mapOf(address to coinSats * count - f) },
                            feeSats = fee,
                        )
                        val real = built.tx.virtualTransactionSize
                        val where = "$formatName x$count to $typeName trial $trial: estimate $estimate vs real $real"
                        assertEquals(where, fee, built.feePaid)
                        assertTrue(where, estimate >= real)
                        assertTrue("$where, fee $fee", built.feePaid >= real)
                        worst = minOf(worst, estimate - real)
                        worstByFormat[formatName] = minOf(worstByFormat[formatName] ?: Int.MAX_VALUE, estimate - real)
                    }
                }
            }
        }
        println("RealVsizeEstimateTest sweep: smallest margin ${worst} vB, by input format $worstByFormat")
        assertTrue(worst >= 0)
    }

    @Test
    fun `a legacy sweep of an uncompressed key pays at least 1 sat per vB too`() {
        // A WIF entered uncompressed sweeps P2PKH coins with a 65 byte public key,
        // 32 vB more per input than the compressed figure.
        var worst = Int.MAX_VALUE
        for (count in inputCounts) {
            for ((typeName, address) in destinations) {
                val destination = script(address)
                val estimate = SweepFee.sizeVb(BIP_FORMAT.LEGACY, count, destination, uncompressedKey = true)
                val fee = SweepFee.fee(BIP_FORMAT.LEGACY, count, destination, 1L, uncompressedKey = true)
                assertEquals(
                    SweepFee.sizeVb(BIP_FORMAT.LEGACY, count, destination) + 32 * count, estimate
                )
                for (trial in 0 until trials) {
                    val built = buildAndSign(
                        BIP_FORMAT.LEGACY, count, 900_000 + trial * 1000 + count,
                        receivers = { f -> mapOf(address to coinSats * count - f) },
                        feeSats = fee,
                        compressed = false,
                    )
                    val real = built.tx.virtualTransactionSize
                    val where = "uncompressed x$count to $typeName trial $trial: estimate $estimate vs real $real"
                    assertTrue(where, estimate >= real)
                    assertTrue("$where, fee $fee", built.feePaid >= real)
                    worst = minOf(worst, estimate - real)
                }
            }
        }
        println("RealVsizeEstimateTest uncompressed sweep: smallest margin ${worst} vB")
        // and the compressed figure alone would have undershot
        val count = 1
        val destination = script(destinations.getValue("P2WPKH"))
        val built = buildAndSign(
            BIP_FORMAT.LEGACY, count, 990_001,
            receivers = { f -> mapOf(destinations.getValue("P2WPKH") to coinSats - f) },
            feeSats = 0L, compressed = false,
        )
        assertTrue(SweepFee.sizeVb(BIP_FORMAT.LEGACY, count, destination) < built.tx.virtualTransactionSize)
    }

    @Test
    fun `a sweep to each output type is sized by that output, never by the old flat figure`() {
        val p2wpkh = script(destinations.getValue("P2WPKH"))
        val p2tr = script(destinations.getValue("P2TR"))
        val p2wsh = script(destinations.getValue("P2WSH"))
        val base = SweepFee.sizeVb(BIP_FORMAT.SEGWIT_NATIVE, 1, p2wpkh)
        assertEquals(base + 12, SweepFee.sizeVb(BIP_FORMAT.SEGWIT_NATIVE, 1, p2tr))
        assertEquals(base + 12, SweepFee.sizeVb(BIP_FORMAT.SEGWIT_NATIVE, 1, p2wsh))
        assertEquals(base + 1, SweepFee.sizeVb(BIP_FORMAT.SEGWIT_NATIVE, 1, script(destinations.getValue("P2SH"))))
        assertEquals(base + 3, SweepFee.sizeVb(BIP_FORMAT.SEGWIT_NATIVE, 1, script(destinations.getValue("P2PKH"))))
        // 1 input of 68 + 1, 10 overhead, then the output
        assertEquals(68 + 1 + 10 + 31, base)
        // a destination that cannot be read is counted at 43, like everywhere else
        assertEquals(68 + 1 + 10 + 43, SweepFee.sizeVb(BIP_FORMAT.SEGWIT_NATIVE, 1, null))
        assertEquals(null, SweepFee.destinationScript("not an address", params))
        assertEquals(null, SweepFee.destinationScript(null, params))
        assertEquals(null, SweepFee.destinationScript("", params))
    }

    @Test
    fun `a sat per kvB rate is rounded up to sat per vB`() {
        assertEquals(0L, SweepFee.feePerVb(0L))
        assertEquals(0L, SweepFee.feePerVb(-1L))
        assertEquals(1L, SweepFee.feePerVb(1L))
        assertEquals(1L, SweepFee.feePerVb(1000L))
        assertEquals(2L, SweepFee.feePerVb(1001L))
        assertEquals(2L, SweepFee.feePerVb(1700L))
        assertEquals(2L, SweepFee.feePerVb(1999L))
        assertEquals(2L, SweepFee.feePerVb(2000L))
    }

    @Test
    fun `a send estimate covers its real signed size, payment and change of every type`() {
        var worst = Int.MAX_VALUE
        val worstByFormat = linkedMapOf<String, Int>()
        val changeTypes = listOf("P2WPKH", "P2SH", "P2PKH")
        for ((formatName, format) in formats) {
            val counts = when (format) {
                BIP_FORMAT.LEGACY -> Triple(1, 0, 0)
                BIP_FORMAT.SEGWIT_COMPAT -> Triple(0, 1, 0)
                else -> Triple(0, 0, 1) // native and Taproot coins are counted as P2WPKH
            }
            for (count in inputCounts) {
                for ((typeName, address) in destinations) {
                    for (changeType in changeTypes) {
                        val change = destinations.getValue(changeType)
                        val estimate = fees.estimatedSizeForOutputs(
                            counts.first * count, counts.second * count, counts.third * count,
                            listOf(script(address), script(change))
                        )
                        val fee = fees.calculateFee(estimate, BigInteger.valueOf(1000L)).toLong()
                        for (trial in 0 until trials / 2) {
                            val seed = 500_000 + trial * 1000 + count
                            val built = buildAndSign(
                                format, count, seed,
                                receivers = { f ->
                                    mapOf(address to 100_000L, change to coinSats * count - 100_000L - f)
                                },
                                feeSats = fee,
                            )
                            val real = built.tx.virtualTransactionSize
                            val where = "$formatName x$count to $typeName + $changeType change trial $trial: estimate $estimate vs real $real"
                            assertTrue(where, estimate >= real)
                            assertTrue("$where, fee ${built.feePaid}", built.feePaid >= real)
                            worst = minOf(worst, estimate - real)
                            worstByFormat[formatName] = minOf(worstByFormat[formatName] ?: Int.MAX_VALUE, estimate - real)
                        }
                    }
                }
            }
        }
        println("RealVsizeEstimateTest send: smallest margin ${worst} vB, by input format $worstByFormat")
        assertTrue(worst >= 0)
    }
}
