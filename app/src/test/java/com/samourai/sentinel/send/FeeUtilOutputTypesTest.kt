package com.samourai.sentinel.send

import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.script.ScriptBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigInteger

/**
 * #722: output-type-aware size and fee counting in the app's [FeeUtil], pure
 * JVM. The script vectors are the BIP173 and BIP350 test addresses, one per
 * output type, turned into scripts by the same decoders the composer uses.
 *
 * Serialized output size is 8 (value) + compact-size script length + script:
 * P2WPKH 8+1+22 = 31, P2SH 8+1+23 = 32, P2PKH 8+1+25 = 34, and the two
 * 32-byte witness programs P2WSH and P2TR 8+1+34 = 43. The estimator counts
 * exactly those sizes. Whether the whole estimate still covers a real signed
 * transaction is checked in RealVsizeEstimateTest.
 */
class FeeUtilOutputTypesTest {

    private val params = MainNetParams()
    private val fees = FeeUtil.getInstance()

    private val p2wpkh = bech32Script("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
    private val p2wsh = bech32Script("bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3")
    private val p2tr = bech32Script("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0")
    private val p2sh = base58Script("3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy")
    private val p2pkh = base58Script("1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2")

    @Before
    fun setUp() {
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        fees.suggestedFee = suggested
    }

    private fun bech32Script(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    private fun base58Script(address: String): ByteArray =
        ScriptBuilder.createOutputScript(Address.fromBase58(params, address)).program

    private fun wireSize(script: ByteArray): Int =
        TransactionOutput(params, null, Coin.valueOf(1000L), script).unsafeBitcoinSerialize().size

    @Test
    fun `every output is counted at its serialized size`() {
        assertEquals(31, FeeUtil.estimatedOutputLen(p2wpkh))
        assertEquals(32, FeeUtil.estimatedOutputLen(p2sh))
        assertEquals(34, FeeUtil.estimatedOutputLen(p2pkh))
        assertEquals(43, FeeUtil.estimatedOutputLen(p2wsh))
        assertEquals(43, FeeUtil.estimatedOutputLen(p2tr))
        // and each figure is what bitcoinj puts on the wire
        for (script in listOf(p2wpkh, p2sh, p2pkh, p2wsh, p2tr)) {
            assertEquals(wireSize(script), FeeUtil.estimatedOutputLen(script))
        }
    }

    @Test
    fun `any script is counted by its length, including a long one and a missing one`() {
        // OP_RETURN with an 80 byte push: 8 + 1 + 83
        val opReturn = byteArrayOf(0x6a, 0x4c, 80) + ByteArray(80)
        assertEquals(wireSize(opReturn), FeeUtil.estimatedOutputLen(opReturn))
        // a script long enough to need a 3 byte length prefix
        val long = ByteArray(300) { 0x51 }
        assertEquals(wireSize(long), FeeUtil.estimatedOutputLen(long))
        // nothing to read: the largest standard output, so it cannot undershoot
        assertEquals(43, FeeUtil.estimatedOutputLen(ByteArray(0)))
        assertEquals(43, FeeUtil.estimatedOutputLen(null))
    }

    @Test
    fun `the input terms are the signed sizes the shared estimator uses`() {
        // #797: 68 + 1, 147 + 1, 91 + 1 per input, 10 overhead, no outputs.
        // The padded terms (85/158/108) made a typical one-in two-out
        // P2WPKH spend pay about 12 percent over the chosen rate.
        assertEquals(79, fees.estimatedSizeForOutputs(0, 0, 1, emptyList()))
        assertEquals((147 + 1) + 10, fees.estimatedSizeForOutputs(1, 0, 0, emptyList()))
        assertEquals((91 + 1) + 10, fees.estimatedSizeForOutputs(0, 1, 0, emptyList()))
    }

    @Test
    fun `a mix of every type is counted by type, inputs untouched`() {
        // 79 for one P2WPKH input plus overhead (#797: 68 + 1 + 10).
        val inputs = 79
        assertEquals(inputs + 31 + 31, size(listOf(p2wpkh, p2wpkh)))
        assertEquals(inputs + 43 + 31, size(listOf(p2tr, p2wpkh)))
        assertEquals(inputs + 43 + 43, size(listOf(p2tr, p2wsh)))
        assertEquals(inputs + 32 + 34, size(listOf(p2sh, p2pkh)))
        // a batch: five payments of every type plus a Taproot change
        assertEquals(
            inputs + 31 + 43 + 43 + 32 + 34 + 43,
            size(listOf(p2wpkh, p2tr, p2wsh, p2sh, p2pkh, p2tr))
        )
        // order does not matter
        assertEquals(
            size(listOf(p2wpkh, p2tr, p2wsh, p2sh, p2pkh, p2tr)),
            size(listOf(p2tr, p2pkh, p2tr, p2sh, p2wsh, p2wpkh))
        )
    }

    @Test
    fun `the change output type counts like any other`() {
        // Taproot change is not produced yet (change follows the sending
        // account), but the count must follow the script when it is.
        assertEquals(79 + 31 + 43, size(listOf(p2wpkh, p2tr)))
        assertEquals(79 + 43 + 43, size(listOf(p2tr, p2tr)))
    }

    @Test
    fun `input types weigh their signed sizes`() {
        // #797: P2PKH 147 + 1, P2SH-P2WPKH 91 + 1, P2WPKH 68 + 1,
        // overhead 10 - the shared estimator's terms.
        assertEquals(
            (147 + 1) + (91 + 1) + (68 + 1) + 10 + 43 + 31,
            fees.estimatedSizeForOutputs(1, 1, 1, listOf(p2tr, p2wpkh))
        )
    }

    @Test
    fun `an output with no known script counts as the largest standard output`() {
        assertEquals(79 + 31 + 43, size(listOf(p2wpkh, ByteArray(0))))
    }

    @Test
    fun `no outputs is just inputs and overhead`() {
        assertEquals(79, size(emptyList()))
    }

    @Test
    fun `the fee is the size times the rate, rounded up, never below it`() {
        // exact whole-sat figures need no rounding
        assertEquals(172L, fee(172, 1000))
        assertEquals(860L, fee(172, 5000))
        assertEquals(1_720L, fee(172, 10_000))
        // the doubles used to land figures like these one sat low
        assertEquals(129L * 7, fee(129, 7000))
        // a fractional rate rounds up to the next sat
        assertEquals(150L, fee(141, 1060)) // 149.46
        assertEquals(2L, fee(1, 1060)) // 1.06
        assertEquals(1_001L, fee(1_000, 1001)) // 1000.999999 would have truncated to 1000 sat
    }

    @Test
    fun `the fee is never below size times rate over a sweep of sizes and rates`() {
        for (rate in listOf(1000L, 1001L, 1060L, 1500L, 2999L, 5000L, 12_345L, 100_000L)) {
            for (size in 1..2000) {
                val fee = fee(size, rate)
                val exact = BigInteger.valueOf(size.toLong() * rate)
                assertTrue("size $size rate $rate fee $fee", BigInteger.valueOf(fee * 1000L) >= exact)
                // and by less than one sat
                assertTrue("size $size rate $rate fee $fee", BigInteger.valueOf(fee * 1000L) < exact + BigInteger.valueOf(1000L))
            }
        }
    }

    @Test
    fun `a rate under 1 sat per vB is still raised to the size plus 5 percent`() {
        assertEquals(105L, fee(100, 500))
        assertEquals(168L, fee(160, 990)) // 158.4 rounds to 159, under the size
        // at exactly the size no raise is needed
        assertEquals(160L, fee(160, 999)) // 159.84 rounds to 160
    }

    @Test
    fun `the fee follows the script-based size at the suggested rate`() {
        // #797: 79 + 43 + 31 = 153 vB for one P2WPKH input, a P2TR
        // payment and a P2WPKH change at 1 sat/vB (was 170 padded).
        assertEquals(153L, fees.estimatedFeeForOutputs(0, 0, 1, listOf(p2tr, p2wpkh)).toLong())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(10_000L)
        fees.suggestedFee = suggested
        // 79 + 31 + 32 = 142 vB at 10 sat/vB
        assertEquals(1_420L, fees.estimatedFeeForOutputs(0, 0, 1, listOf(p2wpkh, p2sh)).toLong())
        // 79 + 43 + 31 = 153 vB at 10 sat/vB
        assertEquals(1_530L, fees.estimatedFeeForOutputs(0, 0, 1, listOf(p2wsh, p2wpkh)).toLong())
    }

    @Test
    fun `feeSats accepts every signed long and refuses values just outside the range`() {
        // These assertions run on the JVM, so they cannot prove the API
        // level; the NewApi lint guard in CI is that proof. longValueExact
        // used to enforce the range, but that method is API 31 and crashes
        // on Android 11 and below (#770).
        assertEquals(0L, FeeUtil.feeSats(BigInteger.ZERO))
        assertEquals(1L, FeeUtil.feeSats(BigInteger.ONE))
        assertEquals(-1L, FeeUtil.feeSats(BigInteger.ONE.negate()))
        assertEquals(172L, FeeUtil.feeSats(BigInteger.valueOf(172L)))
        assertEquals(Long.MAX_VALUE, FeeUtil.feeSats(BigInteger.valueOf(Long.MAX_VALUE)))
        assertEquals(Long.MIN_VALUE, FeeUtil.feeSats(BigInteger.valueOf(Long.MIN_VALUE)))

        // 2^63 and -(2^63)-1 are the first values that do not fit a signed long.
        val twoTo63 = BigInteger.ONE.shiftLeft(63)
        assertThrows(ArithmeticException::class.java) { FeeUtil.feeSats(twoTo63) }
        assertThrows(ArithmeticException::class.java) {
            FeeUtil.feeSats(twoTo63.negate().subtract(BigInteger.ONE))
        }

        // 100_000 vB at Long.MAX_VALUE sat/kvB is a 70-bit value.
        // longValue() would wrap to a negative; feeSats throws instead.
        val huge = fees.calculateFee(100_000, BigInteger.valueOf(Long.MAX_VALUE))
        assertTrue(huge.bitLength() > 63)
        assertThrows(ArithmeticException::class.java) { FeeUtil.feeSats(huge) }
    }

    private fun fee(size: Int, perKb: Long): Long =
        fees.calculateFee(size, BigInteger.valueOf(perKb)).toLong()

    private fun size(outputs: List<ByteArray>): Int =
        fees.estimatedSizeForOutputs(0, 0, 1, outputs)
}
