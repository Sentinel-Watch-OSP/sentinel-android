package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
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
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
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
 * #722: the fee counts every output by its own script type, at its serialized
 * size: P2WPKH 31, P2SH 32, P2PKH 34, P2TR and P2WSH 43 vB. These tests go
 * through [TransactionComposer.compose], the same
 * path the Send screen uses, with a funded P2WPKH coin at 1 sat/vB, so the
 * reported fee in sats is the estimated size in vB:
 * #797: one P2WPKH input at its signed size (68 + 1) + 10 overhead = 79,
 * plus the outputs. The input terms are the shared estimator's; before
 * #797 they were padded (85 + 1), which made a typical one-in two-out
 * P2WPKH spend pay about 12 percent over the chosen rate.
 *
 * A plain [Application] is used so this class does not boot Tor or the
 * production Koin graph, as in [PsbtChangeDerivationTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OutputTypeFeeTest {

    private lateinit var wallet: Wallet

    @Before
    fun setUp() {
        ensureRuntime(serverUrl())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        wallet = Wallet(SentinelState.getNetworkParam()!!)
    }

    @Test
    fun aP2wpkhPaymentIsCountedAt31vB() {
        // 79 + 31 payment + 31 change
        val done = composeTo(P2WPKH, 50_000L)
        assertEquals(141L, done.fee)
        assertShape(done, P2WPKH_SCRIPT_LEN)
    }

    @Test
    fun aTaprootPaymentIsCountedAt43vB() {
        val done = composeTo(P2TR, 50_000L)
        assertEquals("79 + 43 + 31", 153L, done.fee)
        assertShape(done, 34)
        assertEquals(0x51, done.paymentScript()[0].toInt() and 0xff)
    }

    @Test
    fun aP2wshPaymentIsCountedAt43vB() {
        val done = composeTo(P2WSH, 50_000L)
        assertEquals("79 + 43 + 31", 153L, done.fee)
        assertShape(done, 34)
        assertEquals(0x00, done.paymentScript()[0].toInt() and 0xff)
    }

    @Test
    fun aP2shPaymentIsCountedAt32vB() {
        val done = composeTo(P2SH, 50_000L)
        assertEquals("79 + 32 + 31", 142L, done.fee)
        assertShape(done, 23)
    }

    @Test
    fun aP2pkhPaymentIsCountedAt34vB() {
        val done = composeTo(P2PKH, 50_000L)
        assertEquals("79 + 34 + 31", 144L, done.fee)
        assertShape(done, 25)
    }

    @Test
    fun aSpendAllCountsOnlyThePaymentOutput() {
        // No change output: 79 + the one payment.
        val coin = wallet.funded(value = 1_000_000L, index = 0)
        val sats = coin.utxo.value!!
        assertEquals(110L, composeTo(P2WPKH, sats, listOf(coin)).fee)
        assertEquals(111L, composeTo(P2SH, sats, listOf(coin)).fee)
        assertEquals(113L, composeTo(P2PKH, sats, listOf(coin)).fee)
        assertEquals(122L, composeTo(P2TR, sats, listOf(coin)).fee)
        assertEquals(122L, composeTo(P2WSH, sats, listOf(coin)).fee)
        val taproot = composeTo(P2TR, sats, listOf(coin))
        assertEquals(1, taproot.tx.outputs.size)
        assertEquals(1_000_000L - 122L, taproot.tx.getOutput(0).value.value)
    }

    @Test
    fun theFeeIsExactlyInputsMinusOutputsForEveryType() {
        for (destination in listOf(P2WPKH, P2TR, P2WSH, P2SH, P2PKH)) {
            val done = composeTo(destination, 123_456L)
            val outputs = done.tx.outputs.sumOf { it.value.value }
            assertEquals(destination, 1_000_000L - outputs, done.fee)
        }
    }

    @Test
    fun theFeeIsExactlyTheSizeTimesTheRate() {
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(5000L)
        FeeUtil.getInstance().suggestedFee = suggested
        assertEquals(141L * 5, composeTo(P2WPKH, 50_000L).fee)
        assertEquals(153L * 5, composeTo(P2TR, 50_000L).fee)
        // a fractional rate rounds up to the sat: 1.06 sat/vB on 153 vB is 162.18
        suggested.defaultPerKB = BigInteger.valueOf(1060L)
        assertEquals(163L, composeTo(P2TR, 50_000L).fee)
    }

    @Test
    fun coinSelectionUsesTheWiderFeeToo() {
        // A coin that covers amount + dust + the 141 vB fee but not the 153 vB
        // one. For a Taproot payment it used to be picked, then failed with
        // "Change is dust 2" once the real fee came out higher.
        val amount = 50_000L
        val tight = wallet.funded(value = amount + 546L + 141L, index = 0)
        val roomy = wallet.funded(value = 1_000_000L, index = 1)
        val pool = listOf(tight, roomy)

        val standard = composeTo(P2WPKH, amount, pool)
        assertEquals(1, standard.tx.inputs.size)
        assertEquals(141L, standard.fee)
        assertEquals(
            "the tight coin pays the standard output",
            tight.utxo.value!! - amount - 141L,
            standard.tx.outputs.first { !it.scriptBytes.contentEquals(scriptOf(P2WPKH)) }.value.value
        )

        val taproot = composeTo(P2TR, amount, pool)
        assertEquals(1, taproot.tx.inputs.size)
        assertEquals(153L, taproot.fee)
        assertEquals(
            "the Taproot send takes the roomy coin",
            roomy.utxo.value!! - amount - 153L,
            taproot.tx.outputs.first { !it.scriptBytes.contentEquals(scriptOf(P2TR)) }.value.value
        )
    }

    @Test
    fun coinSelectionOfTwoCoinsUsesTheWithChangeThreshold() {
        // #722 L4: the multi-coin loop (no single coin covers) must keep
        // the change output in its threshold. Two coins whose sum covers
        // amount + dust + the no-change fee, but not the with-change fee,
        // plus a third that makes up the gap. If the threshold dropped the
        // change output, selection would stop after two coins and compose
        // would fail with "Change is dust 2".
        val amount = 50_000L
        // #797: two signed P2WPKH inputs, 2 * (68 + 1) + 10, plus outputs
        val twoInNoChange = 179L   // 2 * (68+1) + 10 + 31
        val twoInWithChange = 210L // 2 * (68+1) + 10 + 31 + 31
        val threeInWithChange = 279L
        val first = wallet.funded(value = 25_370L, index = 0)
        val second = wallet.funded(value = 25_370L, index = 1)
        val third = wallet.funded(value = 900L, index = 2)
        val sumTwo = first.utxo.value!! + second.utxo.value!!
        assertTrue("two coins miss the with-change fee", sumTwo < amount + 546L + twoInWithChange)
        assertTrue("two coins cover the no-change fee", sumTwo >= amount + 546L + twoInNoChange)
        assertTrue(
            "three coins cover the with-change fee",
            sumTwo + third.utxo.value!! >= amount + 546L + threeInWithChange
        )

        val done = composeTo(P2WPKH, amount, listOf(first, second, third))
        assertEquals(3, done.tx.inputs.size)
        assertEquals(279L, done.fee)
    }

    @Test
    fun aFeeThatOverflowsALongIsRefused() {
        assertThrows(TransactionComposer.ComposeException::class.java) {
            TransactionComposer.feeSats(
                FeeUtil.getInstance().calculateFee(100_000, BigInteger.valueOf(Long.MAX_VALUE))
            )
        }.also { e ->
            assertTrue(e.message!!.startsWith("Fee is too large"))
        }
    }

    private fun scriptOf(address: String): ByteArray = TransactionComposer.outputScriptFor(address)

    private class Done(val tx: Transaction, val fee: Long, val destination: String) {
        fun paymentScript(): ByteArray = TransactionComposer.outputScriptFor(destination)
    }

    private fun assertShape(done: Done, expectedScriptLen: Int) {
        assertEquals(2, done.tx.outputs.size)
        val payment = done.tx.outputs.first { it.scriptBytes.contentEquals(done.paymentScript()) }
        assertEquals(expectedScriptLen, payment.scriptBytes.size)
        assertEquals(50_000L, payment.value.value)
    }

    private fun composeTo(
        destination: String,
        amountSats: Long,
        pool: List<FundedUtxo> = listOf(wallet.funded(value = 1_000_000L, index = 0)),
    ): Done {
        val composer = TransactionComposer()
        composer.setPubKey(listOf(wallet.pub))
        return runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                val ok = composer.compose(
                    inputUtxos = ArrayList(pool.map { it.utxo }),
                    inputAddress = destination,
                    inputFee = 1000L,
                    inputAmountSats = amountSats
                )
                assertTrue(ok)
                fee.await()
                val tx = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT")).tx
                Done(tx, composer.getComposedFeeSats()!!, destination)
            }
        }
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
        repeat(tx.inputs.size) { cursor.readMap() }
        val outputMaps = List(tx.outputs.size) { cursor.readMap() }
        assertEquals(
            "PSBT output-map count does not match transaction outputs " +
                "(${psbt.size - cursor.i} trailing bytes)",
            psbt.size,
            cursor.i
        )
        return DecodedPsbt(tx, outputMaps)
    }

    private class Wallet(val params: NetworkParameters) {
        val zpub: String
        val changePubKey: ByteArray
        val changeScript: ByteArray
        val externalAddress: String
        val pub: PubKeyModel

        init {
            val seed = ByteArray(32) { (it + 1).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                    ChildNumber(0, true)
                ),
                ChildNumber(0, true)
            )
            zpub = XPUB.makeXPUB(
                XPUB.MAGIC_ZPUB,
                accountKey.depth.toByte(),
                accountKey.parentFingerprint,
                accountKey.childNumber.i(),
                accountKey.chainCode,
                accountKey.pubKey
            )
            val account = HD_Account(params, zpub, "", 0)
            val changeKey = account.getChain(1).getAddressAt(CHANGE_INDEX).ecKey
            changePubKey = changeKey.pubKey
            val changeAddress = SegwitAddress(changePubKey, params).bech32AsString
            changeScript = Bech32UtilGeneric.getInstance().computeScriptPubKey(changeAddress, params)
            externalAddress = SegwitAddress(
                ECKey.fromPrivate(ByteArray(32) { 0x42 }).pubKey,
                params
            ).bech32AsString
            pub = PubKeyModel(
                pubKey = zpub,
                label = "Deposit",
                type = AddressTypes.BIP84,
                change_index = CHANGE_INDEX,
                fingerPrint = FINGERPRINT
            )
        }

        fun receiveAddress(index: Int): String {
            val account = HD_Account(params, zpub, "", 0)
            val key = account.getChain(0).getAddressAt(index).ecKey
            return SegwitAddress(key.pubKey, params).bech32AsString
        }

        fun funded(value: Long, index: Int): FundedUtxo {
            val account = HD_Account(params, zpub, "", 0)
            val key = account.getChain(0).getAddressAt(index).ecKey
            val address = SegwitAddress(key.pubKey, params).bech32AsString
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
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
        val outputMaps: List<List<Kv>>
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
        private const val P2WSH = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        private const val P2TR = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        private const val P2SH = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy"
        private const val P2PKH = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
        private const val P2WPKH_SCRIPT_LEN = 22

        @Volatile
        private var startedKoin = false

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
