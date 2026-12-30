package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.bipFormat.BIP_FORMAT
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Address
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.script.ScriptBuilder
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.net.InetAddress

/**
 * #722 step 2: the composer takes a list of payments. The single-payment
 * Send screen path ([TransactionComposer.compose]) now builds one
 * [TransactionComposer.Payment] and goes through the same list model.
 *
 * The golden fingerprints below were captured from master before the list
 * model existed (fc313e75): for each scenario, the inputs in order, every
 * output as script and value, the fee, the composed amount and the PSBT
 * output maps keyed by output script. Outputs are shuffled at compose, so
 * the fingerprint sorts them by script; nothing else is normalized.
 *
 * Same fixture as [OutputTypeFeeTest]: a P2WPKH coin at 1 sat/vB, so the fee
 * in sats is the estimated size in vB (#797: one P2WPKH input is 68 + 1,
 * plus 10 of overhead; the input terms are the shared estimator's).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MultiOutputComposeTest {

    private lateinit var wallet: Wallet
    private lateinit var postmix: Wallet

    @Before
    fun setUp() {
        ensureRuntime(serverUrl())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        wallet = Wallet(SentinelState.getNetworkParam()!!)
        postmix = Wallet(SentinelState.getNetworkParam()!!, account = 2147483646)
    }

    // ---- single payment: unchanged from master ----

    private fun interface Entry {
        fun run(
            destination: String,
            amountSats: Long,
            pool: List<FundedUtxo>,
            explicit: Boolean,
            spendAll: Boolean,
            from: Wallet,
        ): String
    }

    private val legacyEntry = Entry { d, a, p, e, s, from -> legacy(d, a, p, e, s, from) }

    private val listEntry = Entry { d, a, p, e, s, from ->
        batch(listOf(TransactionComposer.Payment(d, a, s)), p, e, from = from)
    }

    private fun singleScenarios(entry: Entry): List<Pair<String, () -> String>> {
        fun go(
            d: String,
            a: Long,
            p: List<FundedUtxo>,
            e: Boolean = false,
            s: Boolean = false,
            from: Wallet = wallet,
        ) = entry.run(d, a, p, e, s, from)
        return listOf(
            "p2wpkh with change" to { go(P2WPKH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2tr with change" to { go(P2TR, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2wsh with change" to { go(P2WSH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2sh with change" to { go(P2SH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2pkh with change" to { go(P2PKH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "single coin picked from three" to {
                go(
                    P2TR, 50_000L,
                    listOf(wallet.funded(50_704L, 0), wallet.funded(1_000_000L, 1), wallet.funded(70_000L, 2))
                )
            },
            "three coins by the multi-coin loop" to {
                go(
                    P2WPKH, 50_000L,
                    listOf(wallet.funded(25_390L, 0), wallet.funded(25_390L, 1), wallet.funded(200L, 2))
                )
            },
            "typed amount equals the coin" to { go(P2SH, 1_000_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "spend all of two coins" to {
                go(P2TR, 0L, listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1)), s = true)
            },
            "spend all of pinned coins" to {
                go(P2PKH, 0L, listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1)), e = true, s = true)
            },
            "pinned pair with change" to {
                go(P2WSH, 30_000L, listOf(wallet.funded(20_000L, 0), wallet.funded(40_000L, 1)), e = true)
            },
            "fractional rate" to {
                FeeUtil.getInstance().suggestedFee = SuggestedFee().apply { defaultPerKB = BigInteger.valueOf(1060L) }
                go(P2TR, 50_000L, listOf(wallet.funded(1_000_000L, 0)))
            },
            // #797: 79 + 31 + 31 = 141 vB fee on one P2WPKH coin
            "change would be dust" to { go(P2WPKH, 1_000_000L - 141L - 100L, listOf(wallet.funded(1_000_000L, 0))) },
            "change is the destination" to { go(wallet.changeAddress, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "pinned coins short of the fee" to {
                go(P2WPKH, 40_000L, listOf(wallet.funded(40_100L, 0)), e = true)
            },
            "a dust payment" to { go(P2WPKH, 300L, listOf(wallet.funded(1_000_000L, 0))) },
            "more than the coins hold" to { go(P2WPKH, 2_000_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "amount after fee is dust" to { go(P2WPKH, 0L, listOf(wallet.funded(600L, 0)), s = true) },
            "postmix p2pkh payment with p2pkh change" to {
                go(P2PKH, 50_000L, listOf(postmix.funded(1_000_000L, 0)), from = postmix)
            },
            "postmix p2wpkh payment with bech32 change" to {
                go(P2WPKH, 50_000L, listOf(postmix.funded(1_000_000L, 0)), from = postmix)
            },
        )
    }

    /** name -> outcome, as captured from master (fc313e75) before the list model. */
    private fun golden(): Map<String, String> {
        val text = javaClass.classLoader!!
            .getResourceAsStream("dojobay/compose-single-payment-golden.txt")!!
            .bufferedReader().readText()
        return text.lines().filter { it.isNotBlank() }.associate {
            val (name, value) = it.split('\t', limit = 2)
            name to value
        }
    }

    private fun assertMatchesGolden(entry: Entry) {
        val golden = golden()
        val scenarios = singleScenarios(entry)
        assertEquals(golden.keys, scenarios.map { it.first }.toSet())
        for ((name, run) in scenarios) {
            setUp()
            val actual = run()
            if (name == "a dust payment") {
                // A payment under the dust limit is refused before
                // selection instead of inside SendFactory. Same exception
                // type, so the Send screen shows the same cannot-compose
                // blocker (and it refuses an empty amount before composing).
                assertEquals(name, "refused ComposeException: Unable to create tx", golden[name])
                assertEquals(name, "refused ComposeException: Payment 1 is dust", actual)
                continue
            }
            if (name == "more than the coins hold") {
                // The reason text only: a total the coins cannot cover used
                // to say "Change is dust 2". It now says "Not enough funds".
                // Same ComposeException, so the screen still shows the
                // cannot-compose blocker.
                assertEquals(name, "refused ComposeException: Change is dust 2", golden[name])
                assertEquals(name, "refused ComposeException: Not enough funds", actual)
                continue
            }
            assertEquals(name, golden[name], actual)
        }
    }

    @Test
    fun theSendScreenEntryPointBuildsWhatMasterBuilt() = assertMatchesGolden(legacyEntry)

    @Test
    fun aBatchOfOneBuildsWhatMasterBuilt() = assertMatchesGolden(listEntry)

    @Test
    fun theGoldenCoversTheShapesThatMatter() {
        // A guard on the fixture itself: the golden holds change and
        // no-change PSBTs, each output type, a multi-input tx, and the
        // change derivation, so the comparison above is not vacuous.
        val golden = golden()
        assertTrue(golden.getValue("p2wpkh with change").contains("a1b2c3d4540000800000008000000080010000000400000"))
        assertTrue(golden.getValue("three coins by the multi-coin loop").startsWith("in=d6762d04"))
        assertTrue(golden.getValue("spend all of two coins").contains("fee=191"))
        assertEquals(14, golden.values.count { it.startsWith("in=") })
        // A Postmix P2PKH payment must produce P2PKH change (76a914...),
        // not the bech32 change a deposit BIP84 account would use.
        val postmix = golden.getValue("postmix p2pkh payment with p2pkh change")
        assertTrue(postmix.contains("76a914"))
        assertTrue(postmix.startsWith("in="))
        assertTrue(golden.getValue("postmix p2wpkh payment with bech32 change").startsWith("in="))
    }

    // ---- batches ----

    private fun pay(address: String, sats: Long) = TransactionComposer.Payment(address, sats)

    private fun payRest(address: String) = TransactionComposer.Payment(address, 0L, spendAll = true)

    @Test
    fun aBatchCountsEveryPaymentByItsOwnType() {
        val composer = composer()
        val done = composeBatch(
            composer,
            listOf(pay(P2WPKH, 50_000L), pay(P2TR, 60_000L), pay(P2SH, 70_000L)),
            listOf(wallet.funded(1_000_000L, 0))
        )
        // #797: 79 + 31 + 43 + 32 + 31 change
        assertEquals(216L, done.fee)
        assertEquals(4, done.tx.outputs.size)
        assertEquals(50_000L, valueTo(done, P2WPKH))
        assertEquals(60_000L, valueTo(done, P2TR))
        assertEquals(70_000L, valueTo(done, P2SH))
        val change = done.tx.outputs.single { it.scriptBytes.contentEquals(wallet.changeScript) }
        assertEquals(1_000_000L - 180_000L - 216L, change.value.value)
        assertEquals("inputs minus outputs is the fee", 1_000_000L - done.tx.outputs.sumOf { it.value.value }, done.fee)
        assertEquals(180_000L, composer.getComposedAmountSats())
        assertEquals(
            listOf(pay(P2WPKH, 50_000L), pay(P2TR, 60_000L), pay(P2SH, 70_000L)),
            composer.getComposedPayments()
        )
    }

    @Test
    fun onlyTheChangeOutputOfABatchCarriesTheDerivation() {
        val done = composeBatch(
            composer(),
            listOf(pay(P2PKH, 50_000L), pay(P2WSH, 60_000L), pay(wallet.receiveAddress(7), 70_000L)),
            listOf(wallet.funded(1_000_000L, 0))
        )
        // #797: 79 + 34 + 43 + 31 + 31 change
        assertEquals(218L, done.fee)
        for ((i, out) in done.tx.outputs.withIndex()) {
            val derivations = done.outputMaps[i].filter { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() }
            if (out.scriptBytes.contentEquals(wallet.changeScript)) {
                assertEquals(1, derivations.size)
                assertArrayEquals(wallet.changePubKey, derivations[0].keyData)
            } else {
                assertTrue("a payment carries no derivation", derivations.isEmpty())
            }
        }
    }

    @Test
    fun aFourOutputBatchIsShuffledAndDerivationStaysOnChange() {
        // Three payments plus change is four outputs and four positions.
        // 90 independent shuffles through composePayments. For any one
        // output and position, the chance it never lands there is
        // (3/4)^90. The union bound over the 16 pairs is 16 times that,
        // which is under 1.1e-10, so a fair shuffle fails this test with
        // probability below 1e-9. A stuck order fails every time.
        val payments = listOf(pay(P2WPKH, 50_000L), pay(P2TR, 60_000L), pay(P2SH, 70_000L))
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val scripts = listOf(scriptOf(P2WPKH), scriptOf(P2TR), scriptOf(P2SH), wallet.changeScript)
        val seen = Array(4) { BooleanArray(4) }
        repeat(90) {
            val done = composeBatch(composer(), payments, pool)
            assertEquals(4, done.tx.outputs.size)
            for ((pos, out) in done.tx.outputs.withIndex()) {
                val which = scripts.indexOfFirst { it.contentEquals(out.scriptBytes) }
                assertTrue("an unexpected output script at $pos", which >= 0)
                seen[which][pos] = true
                val derivations = done.outputMaps[pos].filter {
                    it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt()
                }
                if (out.scriptBytes.contentEquals(wallet.changeScript)) {
                    assertEquals("derivation must stay on change at $pos", 1, derivations.size)
                    assertArrayEquals(wallet.changePubKey, derivations[0].keyData)
                } else {
                    assertTrue("a payment carries no derivation at $pos", derivations.isEmpty())
                }
            }
        }
        for (output in 0 until 4) {
            for (pos in 0 until 4) {
                assertTrue("output $output never appeared at position $pos", seen[output][pos])
            }
        }
    }

    @Test
    fun aHardwareSignerCanVerifyChangeOnEveryAccountType() {
        // BIP86 is not an AddressTypes value, and change is never a
        // Taproot output, so there is no taproot derivation field to set.
        val params = SentinelState.getNetworkParam()!!
        val bip44 = Wallet(params, purpose = 44).also { it.pub.fingerPrint = it.masterFingerprint }
        val bip49 = Wallet(params, purpose = 49).also { it.pub.fingerPrint = it.masterFingerprint }
        val bip84 = Wallet(params, purpose = 84).also { it.pub.fingerPrint = it.masterFingerprint }
        val postmix = Wallet(params, account = 2147483646, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }
        // Premix, Bad Bank, and Ricochet are BIP84 accounts the
        // composer can spend from; their change path uses the same
        // accountIdx1 value as Postmix (the xpub child, not 0).
        val premix = Wallet(params, account = 2147483645, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }
        val badBank = Wallet(params, account = 2147483644, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }
        val ricochet = Wallet(params, account = 2147483647, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }

        // Single payments, including one to the wallet's own receive path.
        assertChangeVerification(bip44, listOf(pay(bip44.receiveAddress(3), 50_000L)), expectChangeType = "P2PKH")
        assertChangeVerification(bip49, listOf(pay(P2WPKH, 50_000L)), expectChangeType = "P2SH")
        assertChangeVerification(bip84, listOf(pay(P2TR, 50_000L)), expectChangeType = "P2WPKH")
        // Postmix change follows the payment: P2PKH payment, P2PKH change.
        assertChangeVerification(postmix, listOf(pay(P2PKH, 50_000L)), expectChangeType = "P2PKH")
        assertChangeVerification(postmix, listOf(pay(P2WPKH, 50_000L)), expectChangeType = "P2WPKH")
        assertChangeVerification(premix, listOf(pay(P2TR, 50_000L)), expectChangeType = "P2WPKH")
        assertChangeVerification(badBank, listOf(pay(P2WPKH, 50_000L)), expectChangeType = "P2WPKH")
        assertChangeVerification(ricochet, listOf(pay(P2SH, 50_000L)), expectChangeType = "P2WPKH")

        // A 3-payment batch plus change, one payment to a receive address
        // of the same account. After the shuffle, only change is labelled.
        assertChangeVerification(
            bip84,
            listOf(pay(bip84.receiveAddress(5), 40_000L), pay(P2TR, 50_000L), pay(P2SH, 60_000L)),
            expectChangeType = "P2WPKH"
        )
        assertChangeVerification(
            bip44,
            listOf(pay(bip44.receiveAddress(5), 40_000L), pay(P2SH, 50_000L), pay(P2WPKH, 60_000L)),
            expectChangeType = "P2PKH"
        )
        assertChangeVerification(
            postmix,
            listOf(pay(postmix.receiveAddress(5), 40_000L), pay(P2TR, 50_000L), pay(P2WPKH, 60_000L)),
            expectChangeType = "P2WPKH"
        )

        // (d) no change: spend-all, and an exact fill, on BIP84, BIP44,
        // and Postmix.
        assertNoOutputCarriesDerivation(bip84, listOf(payRest(P2TR)), spendAll = true)
        assertNoOutputCarriesDerivation(bip44, listOf(payRest(P2PKH)), spendAll = true)
        assertNoOutputCarriesDerivation(postmix, listOf(payRest(P2WPKH)), spendAll = true)
        val exactP2wpkh = 50_000L
        // #797: 79 + 31 = 110 vB, no change output
        val exactFee = 110L
        assertNoOutputCarriesDerivation(
            bip84,
            listOf(pay(P2WPKH, exactP2wpkh)),
            coin = exactP2wpkh + exactFee
        )
        assertNoOutputCarriesDerivation(
            postmix,
            listOf(pay(P2WPKH, exactP2wpkh)),
            coin = exactP2wpkh + exactFee
        )

        // Testnet (coin type 1'): a BIP84 spend must write 1' in the
        // change path, not 0'. The network pref is restored after.
        withTestnet {
            val testnetParams = SentinelState.getNetworkParam()!!
            val testnet = Wallet(testnetParams, purpose = 84, coin = 1)
                .also { it.pub.fingerPrint = it.masterFingerprint }
            assertChangeVerification(
                testnet,
                listOf(pay(TESTNET_P2WPKH, 50_000L)),
                expectChangeType = "P2WPKH"
            )
        }
    }

    @Test
    fun anEmptyFingerprintIsWrittenAsUnknownRatherThanAShiftedPath() {
        // A blank or empty fingerprint must become 00000000, the same
        // as null. An empty array would shift the BIP32 path so a
        // hardware signer could not verify change.
        val params = SentinelState.getNetworkParam()!!
        for (fp in listOf(null, "", "   ")) {
            assertUnknownFingerprint(Wallet(params).also { it.pub.fingerPrint = fp }, fp)
        }
    }

    @Test
    fun aMalformedFingerprintIsWrittenAsUnknownAndUppercaseIsAccepted() {
        // Non-hex, or hex of the wrong length, must become 00000000
        // so the path is not shifted and compose does not fail with
        // a generic decode error. Exactly eight hex digits, any case,
        // are written as those four bytes.
        val params = SentinelState.getNetworkParam()!!
        for (fp in listOf("zzzzzzzz", "a1b2c3", "a1b2c3d4ff")) {
            assertUnknownFingerprint(Wallet(params).also { it.pub.fingerPrint = fp }, fp)
        }
        val from = Wallet(params).also { it.pub.fingerPrint = "A1B2C3D4" }
        val path = changePath(from)
        assertArrayEquals(
            "uppercase 8-digit hex is accepted",
            Hex.decode("a1b2c3d4"),
            path.fingerprint
        )
        assertEquals(84, path.purpose)
        assertEquals(0, path.coin)
        assertEquals(0, path.account)
        assertEquals(1, path.chain)
        assertEquals(CHANGE_INDEX, path.index)
    }

    private fun assertUnknownFingerprint(from: Wallet, fp: String?) {
        val path = changePath(from)
        assertArrayEquals(
            "fingerprint=$fp should be written as 00000000",
            ByteArray(4),
            path.fingerprint
        )
        assertEquals("purpose stays at offset 4, fingerprint=$fp", 84, path.purpose)
        assertEquals(0, path.coin)
        assertEquals(0, path.account)
        assertEquals(1, path.chain)
        assertEquals(CHANGE_INDEX, path.index)
    }

    private fun changePath(from: Wallet): Bip32Path {
        val done = composeBatch(
            composer(from),
            listOf(pay(P2WPKH, 50_000L)),
            listOf(from.funded(1_000_000L, 0))
        )
        val changeAt = done.tx.outputs.indexOfFirst {
            it.scriptBytes.contentEquals(from.changeScript)
        }
        assertTrue("fingerprint=${from.pub.fingerPrint} should still produce change", changeAt >= 0)
        return parseBip32Derivation(derivationEntries(done.outputMaps[changeAt])[0].value)
    }

    @Test
    fun aLeftoverJustBelowTheNoChangeFeeIsNotEnoughFunds() {
        // #797: 1 sat/vB, one P2WPKH payment, no-change fee 110 (79 + 31).
        // A leftover of 108 or 109 cannot cover the fee, so the refusal is
        // "Not enough funds", not "Change is dust 1".
        val poolFor = { leftover: Long -> listOf(wallet.funded(50_000L + leftover, 0)) }
        for (leftover in listOf(108L, 109L)) {
            assertEquals(
                "leftover $leftover",
                "refused ComposeException: Not enough funds",
                batch(listOf(pay(P2WPKH, 50_000L)), poolFor(leftover))
            )
        }
    }

    private fun withTestnet(block: () -> Unit) {
        try {
            setNetworkParamsForTest(true)
            check(SentinelState.isTestNet()) { "expected testnet network params" }
            block()
        } finally {
            setNetworkParamsForTest(false)
            check(!SentinelState.isTestNet()) { "network params were not restored" }
        }
    }

    private fun assertChangeVerification(
        from: Wallet,
        payments: List<TransactionComposer.Payment>,
        expectChangeType: String,
    ) {
        val done = composeBatch(composer(from), payments, listOf(from.funded(1_000_000L, 0)))
        assertTrue("expected a change output", done.tx.outputs.size == payments.size + 1)
        val expectedScript = scriptFromXpub(from, chain = 1, index = CHANGE_INDEX, changeType = expectChangeType)
        val expectedPub = pubFromXpub(from, chain = 1, index = CHANGE_INDEX)
        var changeAt = -1
        for ((pos, out) in done.tx.outputs.withIndex()) {
            val derivations = derivationEntries(done.outputMaps[pos])
            val taprootDerivations = done.outputMaps[pos].filter { it.keyType == 0x07 || it.keyType == 0x05 }
            assertTrue("no taproot derivation on a non-taproot change path", taprootDerivations.isEmpty())
            if (out.scriptBytes.contentEquals(expectedScript)) {
                changeAt = pos
                assertEquals("change must carry exactly one BIP32 derivation", 1, derivations.size)
                assertArrayEquals("derivation key is the change pubkey", expectedPub, derivations[0].keyData)
                val path = parseBip32Derivation(derivations[0].value)
                assertArrayEquals(
                    "master fingerprint",
                    Hex.decode(from.masterFingerprint),
                    path.fingerprint
                )
                assertEquals("purpose", from.purpose, path.purpose)
                assertEquals("coin type", from.coin, path.coin)
                assertEquals("account", from.account, path.account)
                assertEquals("change chain", 1, path.chain)
                assertEquals("change index", CHANGE_INDEX, path.index)
            } else {
                assertTrue(
                    "a payment must not carry derivation (position $pos)",
                    derivations.isEmpty()
                )
            }
        }
        assertTrue("change output was not in the transaction", changeAt >= 0)
        assertArrayEquals(
            "re-derived script matches the change output",
            expectedScript,
            done.tx.outputs[changeAt].scriptBytes
        )
    }

    private fun assertNoOutputCarriesDerivation(
        from: Wallet,
        payments: List<TransactionComposer.Payment>,
        spendAll: Boolean = false,
        coin: Long = 1_000_000L,
    ) {
        val done = composeBatch(composer(from), payments, listOf(from.funded(coin, 0)))
        assertTrue("no change output", done.tx.outputs.size == payments.size)
        for ((pos, _) in done.tx.outputs.withIndex()) {
            assertTrue(
                "no derivation when there is no change, output $pos",
                derivationEntries(done.outputMaps[pos]).isEmpty()
            )
        }
    }

    private fun derivationEntries(map: List<Kv>) =
        map.filter { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() and 0xff }

    private fun pubFromXpub(from: Wallet, chain: Int, index: Int): ByteArray {
        val hd = HD_Account(from.params, from.zpub, "", 0)
        return hd.getChain(chain).getAddressAt(index).ecKey.pubKey
    }

    private fun scriptFromXpub(from: Wallet, chain: Int, index: Int, changeType: String): ByteArray {
        val hd = HD_Account(from.params, from.zpub, "", 0)
        val key = hd.getChain(chain).getAddressAt(index).ecKey
        return when (changeType) {
            "P2PKH" -> {
                val addr = key.toAddress(from.params).toString()
                ScriptBuilder.createOutputScript(Address.fromBase58(from.params, addr)).program
            }
            "P2SH" -> {
                val addr = P2SH_P2WPKH(key.pubKey, from.params).addressAsString
                ScriptBuilder.createOutputScript(Address.fromBase58(from.params, addr)).program
            }
            else -> {
                val addr = SegwitAddress(key.pubKey, from.params).bech32AsString
                Bech32UtilGeneric.getInstance().computeScriptPubKey(addr, from.params)
            }
        }
    }

    private class Bip32Path(
        val fingerprint: ByteArray,
        val purpose: Int,
        val coin: Int,
        val account: Int,
        val chain: Int,
        val index: Int,
    )

    private fun parseBip32Derivation(value: ByteArray): Bip32Path {
        assertEquals("BIP32 derivation is fingerprint plus 5 uint32s", 24, value.size)
        fun u32le(off: Int): Long {
            var v = 0L
            for (k in 0..3) v = v or ((value[off + k].toLong() and 0xffL) shl (8 * k))
            return v
        }
        val hardened = 0x80000000L
        fun unharden(off: Int, label: String): Int {
            val raw = u32le(off)
            assertTrue("$label should be hardened", raw and hardened != 0L)
            return (raw - hardened).toInt()
        }
        return Bip32Path(
            fingerprint = value.copyOfRange(0, 4),
            purpose = unharden(4, "purpose"),
            coin = unharden(8, "coin"),
            account = unharden(12, "account"),
            chain = u32le(16).toInt(),
            index = u32le(20).toInt(),
        )
    }


    @Test
    fun aSpendAllPaymentTakesTheRestOfABatch() {
        val composer = composer()
        val done = composeBatch(
            composer,
            listOf(pay(P2TR, 100_000L), payRest(P2WPKH)),
            listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1))
        )
        // #797: two inputs 2 * (68 + 1) + 10, then 43 + 31, no change
        assertEquals(222L, done.fee)
        assertEquals(2, done.tx.inputs.size)
        assertEquals(2, done.tx.outputs.size)
        assertEquals(100_000L, valueTo(done, P2TR))
        assertEquals(500_000L - 100_000L - 222L, valueTo(done, P2WPKH))
        assertTrue(done.tx.outputs.none { it.scriptBytes.contentEquals(wallet.changeScript) })
        assertTrue(done.outputMaps.all { m -> m.none { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() } })
        assertEquals(500_000L - 222L, composer.getComposedAmountSats())
        assertEquals(
            listOf(pay(P2TR, 100_000L), payRest(P2WPKH).copy(amountSats = 399_778L)),
            composer.getComposedPayments()
        )
    }

    @Test
    fun aSpendAllWhoseRestIsDustIsRefused() {
        val pool = listOf(wallet.funded(100_000L, 0))
        // #797: 79 + 43 + 31 = 153; the rest is 100_000 - 99_500 - 153 = 347
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(listOf(pay(P2TR, 99_500L), payRest(P2WPKH)), pool)
        )
        // a fixed total above the coins is not dust
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2TR, 200_000L), payRest(P2WPKH)), pool)
        )
    }

    @Test
    fun theSameDestinationTwiceIsRefused() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val refused = "refused DuplicateDestinationException: Two payments go to the same destination"
        assertEquals(refused, batch(listOf(pay(P2WPKH, 50_000L), pay(P2WPKH, 60_000L)), pool))
        // the same script in another casing is the same destination
        assertEquals(refused, batch(listOf(pay(P2TR, 50_000L), pay(P2TR.uppercase(), 60_000L)), pool))
        // a spend-all to a destination already paid
        assertEquals(refused, batch(listOf(pay(P2SH, 50_000L), payRest(P2SH)), pool))
    }

    @Test
    fun changeEqualToAnyDestinationIsRefused() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val refused = "refused ChangeIsDestinationException: Change address is the destination"
        assertEquals(refused, batch(listOf(pay(P2WPKH, 50_000L), pay(wallet.changeAddress, 60_000L)), pool))
        assertEquals(refused, batch(listOf(pay(wallet.changeAddress.uppercase(), 50_000L), pay(P2TR, 60_000L)), pool))
        assertEquals(refused, batch(listOf(pay(P2TR, 60_000L), payRest(wallet.changeAddress)), pool))
    }

    @Test
    fun everyFixedPaymentIsCheckedForDust() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        assertEquals(
            "refused ComposeException: Payment 2 is dust",
            batch(listOf(pay(P2WPKH, 50_000L), pay(P2TR, 545L), pay(P2SH, 50_000L)), pool)
        )
        assertEquals(
            "refused ComposeException: Payment 1 is dust",
            batch(listOf(pay(P2TR, -1L), payRest(P2WPKH)), pool)
        )
        // the dust limit itself is a valid payment
        assertTrue(batch(listOf(pay(P2WPKH, 50_000L), pay(P2TR, 546L)), pool).startsWith("in="))
    }

    @Test
    fun theShapeOfTheListIsChecked() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        assertEquals("refused ComposeException: No payments", batch(emptyList(), pool))
        assertEquals(
            "refused ComposeException: Only one payment can spend the rest",
            batch(listOf(payRest(P2WPKH), payRest(P2TR)), pool)
        )
    }

    @Test
    fun aTotalBeyondTheMoneySupplyIsRefused() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val refused = "refused ComposeException: Total payment is too large"
        assertEquals(refused, batch(listOf(pay(P2WPKH, Long.MAX_VALUE), pay(P2TR, 1_000L)), pool))
        assertEquals(
            refused,
            batch(listOf(pay(P2WPKH, 2_100_000_000_000_000L), pay(P2TR, 546L)), pool)
        )
    }

    @Test
    fun aBatchAboveTheCoinsIsRefused() {
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2WPKH, 600_000L), pay(P2TR, 600_000L)), listOf(wallet.funded(1_000_000L, 0)))
        )
        // a pinned set says the selection is short, with the fee in the figure:
        // #797: 79 + 31 + 43 + 31 = 184
        assertEquals(
            "refused InsufficientSelectionException: Selected coins (100000 sats) do not cover amount + fee (100184 sats)",
            batch(listOf(pay(P2WPKH, 40_000L), pay(P2TR, 60_000L)), listOf(wallet.funded(100_000L, 0)), explicit = true)
        )
    }

    @Test
    fun leftoverChangeThatIsDustStillSaysSo() {
        // Pre-fee change is above dust, so this is not "Change is dust 1".
        // #797: after the 141 vB fee the leftover is 545, under the 546
        // dust limit: that is still "Change is dust 2".
        val amount = 1_000_000L - 686L
        assertEquals(
            "refused ComposeException: Change is dust 2",
            legacy(P2WPKH, amount, listOf(wallet.funded(1_000_000L, 0)))
        )
        // a batch whose leftover after a larger fee is also dust
        // #797: 79 + 31 + 43 + 31 = 184, leftover 516
        assertEquals(
            "refused ComposeException: Change is dust 2",
            batch(
                listOf(pay(P2WPKH, 500_000L), pay(P2TR, 499_300L)),
                listOf(wallet.funded(1_000_000L, 0))
            )
        )
    }

    @Test
    fun theChangeTypeFollowsTheMostCommonPaymentScriptType() {
        fun type(vararg addresses: String) =
            TransactionComposer.changeTypeForPayments(addresses.toList())

        // A single payment of every type is the type it always was.
        for (address in listOf(P2WPKH, P2TR, P2WSH, P2SH, P2PKH)) {
            assertEquals(address, TransactionComposer.changeTypeFor(address), type(address))
        }
        assertEquals("P2WPKH", type(P2WPKH))
        assertEquals("P2WPKH", type(P2TR))
        assertEquals("P2WPKH", type(P2WSH))
        assertEquals("P2SH", type(P2SH))
        assertEquals("P2PKH", type(P2PKH))

        // The majority wins, including when it is not the first payment.
        assertEquals("P2SH", type(P2WPKH, P2SH, P2SH))
        assertEquals("P2PKH", type(P2TR, P2PKH, P2PKH))
        // Two P2TR payments beat one P2SH; P2TR change is bech32 P2WPKH.
        assertEquals("P2WPKH", type(P2SH, P2TR, P2TR))

        // A tie goes to the earliest payment among the tied types.
        assertEquals("P2SH", type(P2SH, P2PKH))
        assertEquals("P2PKH", type(P2PKH, P2SH))
        // P2TR counts as P2WPKH change, so it ties two P2SH; P2WPKH is first.
        assertEquals("P2WPKH", type(P2WPKH, P2SH, P2TR, P2SH))
        // Two P2WPKH and two P2SH: the first of those types is P2WPKH.
        assertEquals("P2WPKH", type(P2WPKH, P2SH, P2WPKH, P2SH))
        // Same counts, but P2SH appears first.
        assertEquals("P2SH", type(P2SH, P2WPKH, P2SH, P2WPKH))

        // Three bech32 types and two P2PKH: after mapping, P2WPKH wins 3-2.
        assertEquals("P2WPKH", type(P2TR, P2WSH, P2WPKH, P2PKH, P2PKH))
    }

    @Test
    fun theSpendAllRestIsAcceptedAtTheDustLimitAndRefusedBelowIt() {
        // L1: the absorbed leftover is compared with < 546, so 546 is a
        // valid rest and 545 is refused, on both the batch and the
        // single-payment absorb path.
        val noChangeP2wpkh = 110L // #797: 79 + 31
        val acceptedCoin = 546L + noChangeP2wpkh
        val refusedCoin = 545L + noChangeP2wpkh
        assertTrue(
            legacy(P2WPKH, 0L, listOf(wallet.funded(acceptedCoin, 0)), spendAll = true).startsWith("in=")
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            legacy(P2WPKH, 0L, listOf(wallet.funded(refusedCoin, 0)), spendAll = true)
        )
        // the same numbers when the typed amount equals the coin
        assertTrue(
            legacy(P2WPKH, acceptedCoin, listOf(wallet.funded(acceptedCoin, 1))).startsWith("in=")
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            legacy(P2WPKH, refusedCoin, listOf(wallet.funded(refusedCoin, 1)))
        )

        // batch: no-change fee for P2TR + P2WPKH is 79 + 43 + 31 = 153
        val noChangeBatch = 153L
        val coin = 100_000L
        assertTrue(
            batch(
                listOf(pay(P2TR, coin - 546L - noChangeBatch), payRest(P2WPKH)),
                listOf(wallet.funded(coin, 2))
            ).startsWith("in=")
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(
                listOf(pay(P2TR, coin - 545L - noChangeBatch), payRest(P2WPKH)),
                listOf(wallet.funded(coin, 3))
            )
        )
    }

    @Test
    fun aSpendAllBatchShortOfItsFixedTotalSaysNotEnoughFunds() {
        val pool = listOf(wallet.funded(100_000L, 0))
        // fixed payments already exceed the coins
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2TR, 200_000L), payRest(P2WPKH)), pool)
        )
        // the coins cover the fixed payments but not the fee
        // 96 + 43 + 31 = 170, so 99_900 + 170 > 100_000
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2TR, 99_900L), payRest(P2WPKH)), pool)
        )
    }

    @Test
    fun paymentAddressesAreNormalisedOrRefusedClearly() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val plain = batch(listOf(pay(P2TR, 50_000L), pay(P2WPKH, 60_000L)), pool)
        assertTrue(plain.startsWith("in="))
        assertEquals(plain, batch(listOf(pay(" $P2TR", 50_000L), pay(P2WPKH, 60_000L)), pool))
        assertEquals(plain, batch(listOf(pay(P2TR, 50_000L), pay("\t$P2WPKH  ", 60_000L)), pool))
        assertEquals(plain, batch(listOf(pay(P2TR.uppercase(), 50_000L), pay(P2WPKH, 60_000L)), pool))
        val base58 = batch(listOf(pay(P2PKH, 50_000L), pay(P2WPKH, 60_000L)), pool)
        assertEquals(base58, batch(listOf(pay("$P2PKH ", 50_000L), pay(P2WPKH, 60_000L)), pool))

        val invalid = "refused ComposeException: Payment 1 is not a valid address"
        assertEquals(
            invalid,
            batch(
                listOf(
                    pay("bc1P0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0", 50_000L),
                    pay(P2WPKH, 60_000L)
                ),
                pool
            )
        )
        assertEquals(invalid, batch(listOf(pay("not-an-address", 50_000L), pay(P2WPKH, 60_000L)), pool))
        assertEquals(invalid, batch(listOf(pay("   ", 50_000L), pay(P2WPKH, 60_000L)), pool))
        // The Kelvin sign (U+212A) lowercases to ASCII k. It must be
        // refused before case folding, not silently accepted as the
        // checksum-valid ASCII address.
        val kelvin = P2TR.uppercase().replace("K", "\u212A")
        assertEquals(invalid, batch(listOf(pay(kelvin, 50_000L), pay(P2WPKH, 60_000L)), pool))
        assertEquals(
            "refused ComposeException: Payment 2 is not a valid address",
            batch(
                listOf(pay(P2WPKH, 50_000L), pay("bc1Qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", 60_000L)),
                pool
            )
        )
        assertEquals(
            "refused ComposeException: Payment 1 is on the wrong network",
            batch(
                listOf(pay("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", 50_000L), pay(P2WPKH, 60_000L)),
                pool
            )
        )
        val testnetP2pkh = ECKey.fromPrivate(ByteArray(32) { 1 })
            .toAddress(TestNet3Params.get()).toString()
        assertEquals(
            "refused ComposeException: Payment 1 is on the wrong network",
            batch(
                listOf(pay(testnetP2pkh, 50_000L), pay(P2WPKH, 60_000L)),
                pool
            )
        )
    }

    @Test
    fun aBatchThatFitsExactlyHasNoChangeAndTheFeeCoversTheSignedSize() {
        // I3: coins == payments + the no-change fee. Payments stay at
        // the amounts given; there is no change output.
        // #797: 79 + 31 + 43 = 153
        val feeNoChange = 153L
        val payments = listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L))
        val coin = 90_000L + feeNoChange
        val funded = wallet.funded(coin, 0)
        val composer = composer()
        val done = composeBatch(composer, payments, listOf(funded))
        assertEquals(2, done.tx.outputs.size)
        assertEquals(50_000L, valueTo(done, P2WPKH))
        assertEquals(40_000L, valueTo(done, P2TR))
        assertEquals(feeNoChange, done.fee)
        assertEquals(coin - 90_000L, done.fee)
        assertTrue(done.tx.outputs.none { it.scriptBytes.contentEquals(wallet.changeScript) })
        assertEquals(90_000L, composer.getComposedAmountSats())

        val signed = signNative(done.tx, funded.hex, wallet.privateKey(0))
        val real = signed.virtualTransactionSize
        assertTrue(
            "estimate $feeNoChange vB must cover the signed size $real vB",
            feeNoChange >= real
        )
        assertEquals(coin - signed.outputs.sumOf { it.value.value }, done.fee)

        // the same exact fill on the single-payment path
        val singleFee = 110L // #797: 79 + 31
        val singleCoin = 50_000L + singleFee
        val singleFunded = wallet.funded(singleCoin, 1)
        val single = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L)), listOf(singleFunded))
        assertEquals(1, single.tx.outputs.size)
        assertEquals(50_000L, valueTo(single, P2WPKH))
        assertEquals(singleFee, single.fee)
        val signedSingle = signNative(single.tx, singleFunded.hex, wallet.privateKey(1))
        val realSingle = signedSingle.virtualTransactionSize
        assertTrue(
            "single estimate $singleFee vB must cover the signed size $realSingle vB",
            singleFee >= realSingle
        )
    }


    @Test
    fun aBatchDoesNotTakeTheFeeOutOfAFixedPayment() {
        // A single payment equal to the coin pays the fee out of itself;
        // a batch whose total equals the coin does not touch either payment.
        assertTrue(batch(listOf(pay(P2WPKH, 1_000_000L)), listOf(wallet.funded(1_000_000L, 0))).startsWith("in="))
        assertEquals(
            "refused InsufficientSelectionException: Selected coins (1000000 sats) do not cover amount + fee (1000184 sats)",
            batch(
                listOf(pay(P2WPKH, 400_000L), pay(P2TR, 600_000L)),
                listOf(wallet.funded(1_000_000L, 0)),
                explicit = true
            )
        )
    }

    @Test
    fun selectionCountsEveryOutputOfTheBatch() {
        // A coin that covers the total + dust + a two-output fee (79 + 31 +
        // 31 = 141) but not the three-output one (79 + 31 + 43 + 31 = 184)
        // must be passed over for one that does.
        val total = 50_000L + 20_000L
        val tight = wallet.funded(total + 546L + 141L, 0)
        val roomy = wallet.funded(1_000_000L, 1)
        val done = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L), pay(P2TR, 20_000L)), listOf(tight, roomy))
        assertEquals(1, done.tx.inputs.size)
        assertEquals(roomy.utxo.txHash, done.tx.inputs[0].outpoint.hash.toString())
        assertEquals(184L, done.fee)
    }

    @Test
    fun outputScriptsForFeeListsEveryPaymentThenChange() {
        val a = byteArrayOf(1)
        val b = byteArrayOf(2)
        val c = byteArrayOf(3)
        assertEquals(listOf(a, b, c), TransactionComposer.outputScriptsForFee(listOf(a, b), c, withChange = true))
        assertEquals(listOf(a, b), TransactionComposer.outputScriptsForFee(listOf(a, b), c, withChange = false))
        // a change script that could not be built counts as the largest output
        val unknown = TransactionComposer.outputScriptsForFee(listOf(a), null, withChange = true)
        assertEquals(2, unknown.size)
        assertEquals(0, unknown[1].size)
    }

    // ---- helpers ----

    private fun scriptOf(address: String): ByteArray = TransactionComposer.outputScriptFor(address)

    private fun hex(b: ByteArray): String = Hex.toHexString(b)

    private fun composer(from: Wallet = wallet): TransactionComposer =
        TransactionComposer().also { it.setPubKey(listOf(from.pub)) }

    private fun signNative(unsigned: Transaction, fundingHex: String, key: ECKey): Transaction {
        val params = unsigned.params
        val signed = Transaction(params, unsigned.bitcoinSerialize())
        val funding = Transaction(params, Hex.decode(fundingHex))
        signed.getInput(0).connect(funding.getOutput(0))
        BIP_FORMAT.SEGWIT_NATIVE.sign(signed, 0, key)
        return signed
    }

    private fun valueTo(done: Composed, address: String): Long =
        done.tx.outputs.single { it.scriptBytes.contentEquals(scriptOf(address)) }.value.value

    private class Composed(val tx: Transaction, val fee: Long, val outputMaps: List<List<Kv>>)

    private fun composeBatch(
        composer: TransactionComposer,
        payments: List<TransactionComposer.Payment>,
        pool: List<FundedUtxo>,
        explicit: Boolean = false,
    ): Composed = runBlocking {
        withTimeout(20_000) {
            val fee = async { composer.getMinerFee().receive() }
            assertTrue(
                composer.composePayments(
                    inputUtxos = ArrayList(pool.map { it.utxo }),
                    payments = payments,
                    inputFee = 1000L,
                    explicitSelection = explicit
                )
            )
            assertEquals(composer.getComposedFeeSats(), fee.await())
            val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
            Composed(decoded.tx, composer.getComposedFeeSats()!!, decoded.outputMaps)
        }
    }

    /** The list model, reduced like [legacy]. */
    private fun batch(
        payments: List<TransactionComposer.Payment>,
        pool: List<FundedUtxo>,
        explicit: Boolean = false,
        from: Wallet = wallet,
    ): String = outcome(from) { composer ->
        composer.composePayments(
            inputUtxos = ArrayList(pool.map { it.utxo }),
            payments = payments,
            inputFee = 1000L,
            explicitSelection = explicit
        )
    }

    /** The legacy single-payment entry point, as the Send screen calls it. */
    private fun legacy(
        destination: String,
        amountSats: Long,
        pool: List<FundedUtxo>,
        explicit: Boolean = false,
        spendAll: Boolean = false,
        from: Wallet = wallet,
    ): String = outcome(from) { composer ->
        composer.compose(
            inputUtxos = ArrayList(pool.map { it.utxo }),
            inputAddress = destination,
            inputFee = 1000L,
            inputAmountSats = amountSats,
            explicitSelection = explicit,
            spendAll = spendAll
        )
    }

    /** Runs one compose and reduces it to a comparable string, or the refusal. */
    private fun outcome(from: Wallet = wallet, block: suspend (TransactionComposer) -> Boolean): String {
        val composer = TransactionComposer()
        composer.setPubKey(listOf(from.pub))
        return runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                val ok = try {
                    block(composer)
                } catch (e: TransactionComposer.ComposeException) {
                    fee.cancel()
                    return@withTimeout "refused ${e.javaClass.simpleName}: ${e.message}"
                } catch (e: TransactionComposer.InsufficientSelectionException) {
                    fee.cancel()
                    return@withTimeout "refused ${e.javaClass.simpleName}: ${e.message}"
                }
                if (!ok) {
                    fee.cancel()
                    return@withTimeout "false"
                }
                val announced = fee.await()
                fingerprint(composer, announced)
            }
        }
    }

    private fun fingerprint(composer: TransactionComposer, announcedFee: Long): String {
        val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
        val tx = decoded.tx
        val inputs = tx.inputs.joinToString(",") { "${it.outpoint.hash}:${it.outpoint.index}" }
        val outputs = tx.outputs.mapIndexed { i, out ->
            val maps = decoded.outputMaps[i].joinToString("+") {
                "${it.keyType}/${hex(it.keyData)}/${hex(it.value)}"
            }
            "${hex(out.scriptBytes)}=${out.value.value}[$maps]"
        }.sorted().joinToString(",")
        fun kvs(m: List<Kv>) = m.joinToString("+") { "${it.keyType}/${hex(it.keyData)}/${hex(it.value)}" }
        val global = kvs(decoded.global.filter { it.keyType != PSBT.PSBT_GLOBAL_UNSIGNED_TX.toInt() and 0xff })
        val inputMaps = "v${tx.version} lt${tx.lockTime} seq" +
            tx.inputs.joinToString("/") { it.sequenceNumber.toString() } +
            " global=[$global] inmaps=" + decoded.inputMaps.joinToString(",") { "[${kvs(it)}]" }
        return "in=$inputs out=$outputs fee=${composer.getComposedFeeSats()} " +
            "announced=$announcedFee amount=${composer.getComposedAmountSats()} $inputMaps"
    }

    private fun decode(psbt: ByteArray): DecodedPsbt {
        assertTrue("psbt shorter than a header", psbt.size > 5)
        assertArrayEquals(
            "psbt magic",
            byteArrayOf(0x70, 0x73, 0x62, 0x74),
            psbt.copyOfRange(0, 4)
        )
        val cursor = Cursor(psbt)
        cursor.i = 4
        assertEquals(0xff, cursor.u8())
        val global = cursor.readMap()
        val rawTx = global.first { it.keyType == PSBT.PSBT_GLOBAL_UNSIGNED_TX.toInt() and 0xff }.value
        val tx = Transaction(SentinelState.getNetworkParam(), rawTx)
        val inputMaps = List(tx.inputs.size) { cursor.readMap() }
        val outputMaps = List(tx.outputs.size) { cursor.readMap() }
        assertEquals(
            "PSBT output-map count does not match transaction outputs " +
                "(${psbt.size - cursor.i} trailing bytes)",
            psbt.size,
            cursor.i
        )
        return DecodedPsbt(tx, outputMaps, global, inputMaps)
    }

    private class Wallet(
        val params: NetworkParameters,
        val account: Int = 0,
        val purpose: Int = 84,
        val coin: Int = 0,
    ) {
        val zpub: String
        val changePubKey: ByteArray
        val changeScript: ByteArray
        val externalAddress: String
        val changeAddress: String
        val pub: PubKeyModel
        val masterFingerprint: String
        val addressType: AddressTypes = when (purpose) {
            44 -> AddressTypes.BIP44
            49 -> AddressTypes.BIP49
            else -> AddressTypes.BIP84
        }

        init {
            val seed = ByteArray(32) { (it + 1).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            masterFingerprint = Hex.toHexString(master.identifier.copyOfRange(0, 4))
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                    ChildNumber(coin, true)
                ),
                ChildNumber(account, true)
            )
            val magic = when {
                coin == 1 && purpose == 44 -> XPUB.MAGIC_TPUB
                coin == 1 && purpose == 49 -> XPUB.MAGIC_UPUB
                coin == 1 -> XPUB.MAGIC_VPUB
                purpose == 44 -> XPUB.MAGIC_XPUB
                purpose == 49 -> XPUB.MAGIC_YPUB
                else -> XPUB.MAGIC_ZPUB
            }
            zpub = XPUB.makeXPUB(
                magic,
                accountKey.depth.toByte(),
                accountKey.parentFingerprint,
                accountKey.childNumber.i(),
                accountKey.chainCode,
                accountKey.pubKey
            )
            val hd = HD_Account(params, zpub, "", 0)
            val changeKey = hd.getChain(1).getAddressAt(CHANGE_INDEX).ecKey
            changePubKey = changeKey.pubKey
            val encoded = encodeKey(changeKey)
            this.changeAddress = encoded.first
            changeScript = encoded.second
            externalAddress = SegwitAddress(
                ECKey.fromPrivate(ByteArray(32) { 0x42 }).pubKey,
                params
            ).bech32AsString
            pub = PubKeyModel(
                pubKey = zpub,
                label = if (this.account == 2147483646) "Postmix" else "Deposit",
                type = addressType,
                change_index = CHANGE_INDEX,
                fingerPrint = FINGERPRINT
            )
        }

        fun encodeKey(key: ECKey): Pair<String, ByteArray> = when (addressType) {
            AddressTypes.BIP44 -> {
                val addr = key.toAddress(params).toString()
                addr to ScriptBuilder.createOutputScript(Address.fromBase58(params, addr)).program
            }
            AddressTypes.BIP49 -> {
                val addr = P2SH_P2WPKH(key.pubKey, params).addressAsString
                addr to ScriptBuilder.createOutputScript(Address.fromBase58(params, addr)).program
            }
            else -> {
                val addr = SegwitAddress(key.pubKey, params).bech32AsString
                addr to Bech32UtilGeneric.getInstance().computeScriptPubKey(addr, params)
            }
        }

        fun privateKey(index: Int): ECKey {
            val seed = ByteArray(32) { (it + 1).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                    ChildNumber(coin, true)
                ),
                ChildNumber(account, true)
            )
            return HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(accountKey, ChildNumber(0, false)),
                ChildNumber(index, false)
            )
        }

        fun receiveAddress(index: Int): String {
            val hd = HD_Account(params, zpub, "", 0)
            val key = hd.getChain(0).getAddressAt(index).ecKey
            return encodeKey(key).first
        }

        fun funded(value: Long, index: Int): FundedUtxo {
            val hd = HD_Account(params, zpub, "", 0)
            val key = hd.getChain(0).getAddressAt(index).ecKey
            val (address, script) = encodeKey(key)
            // #469: compose() verifies every input against the prev tx it fetches,
            // so the fixture txid is the real id of a real funding tx paying this
            // exact output; the fake Dojo below serves that hex by txid.
            val funding = Transaction(params)
            // No inputs + one output serializes 0x00 0x01 at bytes 4-5, which a
            // segwit parser reads as BIP144 marker+flag and mis-parses (CI run
            // 42434828377). One dummy OP_TRUE input pins unambiguous legacy shape.
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51)))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val hex = Hex.toHexString(funding.bitcoinSerialize())
            val txid = funding.hash.toString()
            served[txid] = hex
            return FundedUtxo(
                Utxo(
                    idx = txid,
                    addr = address,
                    confirmations = 1,
                    script = Hex.toHexString(script),
                    txHash = txid,
                    txOutputN = 0,
                    value = value,
                    path = "m/0/$index",
                    pubKey = zpub
                ),
                hex
            )
        }
    }

    /** #469: the Utxo plus the funding-tx hex the fake Dojo serves. */
    private class FundedUtxo(val utxo: Utxo, val hex: String)

    private class DecodedPsbt(
        val tx: Transaction,
        val outputMaps: List<List<Kv>>,
        val global: List<Kv>,
        val inputMaps: List<List<Kv>>,
    )

    private class Kv(val keyType: Int, val keyData: ByteArray, val value: ByteArray)

    private class Cursor(val bytes: ByteArray) {
        var i: Int = 0

        fun u8(): Int {
            if (i >= bytes.size) error("truncated PSBT at $i")
            return bytes[i++].toInt() and 0xff
        }

        fun readCompact(): Int {
            val first = u8()
            return when (first) {
                0xfd -> u8() or (u8() shl 8)
                0xfe -> u8() or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)
                0xff -> error("compact size too large")
                else -> first
            }
        }

        fun readBytes(n: Int): ByteArray {
            if (n < 0 || i + n > bytes.size) error("truncated PSBT reading $n at $i")
            val out = bytes.copyOfRange(i, i + n)
            i += n
            return out
        }

        fun readMap(): List<Kv> {
            val entries = mutableListOf<Kv>()
            while (true) {
                val keyLen = readCompact()
                if (keyLen == 0) break
                val key = readBytes(keyLen)
                val value = readBytes(readCompact())
                entries.add(
                    Kv(
                        keyType = key[0].toInt() and 0xff,
                        keyData = if (key.size > 1) key.copyOfRange(1, key.size) else ByteArray(0),
                        value = value
                    )
                )
            }
            return entries
        }
    }

    companion object {
        private const val CHANGE_INDEX = 4
        private const val FINGERPRINT = "a1b2c3d4"
        private const val CHANGE_PATH = "m/84'/0'/0'/1/4"

        // BIP173 / BIP350 test vectors, one per output type (mainnet).
        private const val P2WPKH = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        private const val TESTNET_P2WPKH = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        private const val P2WSH = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        private const val P2TR = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        private const val P2SH = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy"
        private const val P2PKH = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
        private const val P2WPKH_SCRIPT_LEN = 22

        @Volatile
        private var startedKoin = false

        // Companion networkParams is a static field on SentinelState.
        // Writing PrefsUtil.testnet is not reliable here: setUp starts a
        // new Koin graph each test, and SentinelState caches the first
        // PrefsUtil inject, so a pref write may not change getNetworkParam().
        private fun setNetworkParamsForTest(testnet: Boolean) {
            val field = SentinelState::class.java.getDeclaredField("networkParams")
            field.isAccessible = true
            field.set(null, if (testnet) TestNet3Params.get() else MainNetParams.get())
        }

        private lateinit var server: MockWebServer

        private val served = HashMap<String, String>()

        private var oneShot: MockResponse? = null

        private fun serverUrl(): String = server.url("/").toString()

        private fun installDispatcher() {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    oneShot?.let {
                        oneShot = null
                        return it
                    }
                    val txid = request.path!!.substringAfter("/tx/").removeSuffix("/hex")
                    val hex = served[txid]
                        ?: return MockResponse().setResponseCode(404)
                            .setBody("""{"status":"error"}""")
                    return MockResponse()
                        .setBody("""{"status":"ok","data":"$hex"}""")
                }
            }
        }


        private fun ensureRuntime(baseUrl: String) {
            // #469 CI (run 42426252881): another Robolectric class can leave a
            // Koin graph running in this fork without an ApiService bean; the old
            // start-only-when-null guard silently skipped registration and every
            // compose test failed closed on NoBeanDefFound. Stop whatever graph is
            // running, then always start ours.
            GlobalContext.getOrNull()?.let { stopKoin() }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val prefs = PrefsUtil(app)
            prefs.testnet = false
            prefs.apiEndPoint = baseUrl
            startKoin {
                androidContext(app)
                modules(
                    module {
                        single { prefs }
                        single { CollectionRepository() }
                        // #469: compose() fetches the prev tx for every input;
                        // this single serves it from the class-level fake Dojo.
                        single { ApiService() }
                        // #469 CI (run 42429551157): getAPIUrl() opens with
                        // SentinelState.isTorRequired(), whose DojoUtility
                        // lazy resolves on first use; the fixture module
                        // never had one, so every prev-tx fetch died as
                        // NoBeanDefFound. An empty Dojo store keeps
                        // isDojoEnabled() false, so requests stay on the
                        // plain apiEndPoint (the fake Dojo) with Tor off.
                        single { SentinelCollectionStore() }
                        single { DojoUtility() }
                    }
                )
            }
            startedKoin = true
            setNetworkParamsForTest(false)
            check(!SentinelState.isTestNet()) { "PSBT fixture is a mainnet zpub" }
            // Drain the main-thread work SentinelState posts on first use.
            shadowOf(Looper.getMainLooper()).idle()
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            installDispatcher()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            if (startedKoin) {
                stopKoin()
                startedKoin = false
            }
            server.shutdown()
            served.clear()
            oneShot = null
        }
    }
}
