package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.Address
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Info
import com.samourai.sentinel.data.LatestBlock
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.WalletResponse
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondAddress
import com.samourai.sentinel.ui.dojo.gapprobe.foundMerge
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.util.XPUB
import java.math.BigInteger
import java.net.InetAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Gap probe: a UTXO found past the Dojo's window is spent exactly like
 * one the Dojo reports. It goes through [foundMerge] (the production
 * shaping), then [TransactionComposer.compose], and the PSBT input map
 * is read the way a signer reads it: BIP32 derivation (fingerprint and
 * full path) and the witness UTXO.
 *
 * Testnet only, with a throwaway seed. Fixture bootstrap follows
 * [PsbtChangeDerivationTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FoundUtxoPsbtTest {

    private lateinit var wallet: Wallet

    @Before
    fun setUp() {
        ensureRuntime(serverUrl())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        wallet = Wallet(SentinelState.getNetworkParam()!!)
    }

    /** The found UTXO as the refresh produces it: a loose /wallet reply shaped by foundMerge. */
    private fun foundUtxo(value: Long, index: Int): Pair<Utxo, Wallet.Funded> {
        val funded = wallet.funded(value, 0, index)
        val loose = funded.utxo.copy(path = "", pubKey = "")
        val reply = WalletResponse(
            info = Info(LatestBlock("h", 100, 0), null),
            addresses = listOf(Address(address = funded.address, finalBalance = value)),
            txs = emptyList(),
            wallet = com.samourai.sentinel.data.Wallet(value),
            unspent_outputs = listOf(loose),
        )
        val dojo = WalletResponse(
            info = Info(LatestBlock("h", 100, 0), null),
            addresses = emptyList(),
            txs = emptyList(),
            wallet = com.samourai.sentinel.data.Wallet(0),
            unspent_outputs = emptyList(),
        )
        val live = listOf(FoundBeyondAddress("c", wallet.vpub, 0, index, funded.address, 1))
        val merged = foundMerge(wallet.vpub, live, dojo, listOf(reply))
        assertEquals(value, merged.extraBalanceSats)
        return merged.utxos.single() to funded
    }

    @Test
    fun foundUtxoBuildsAValidPsbtInput() {
        val (utxo, funded) = foundUtxo(200_000L, FOUND_INDEX)
        assertEquals("M/0/$FOUND_INDEX", utxo.path)
        val decoded = decode(compose(listOf(utxo), 50_000L, explicit = true))
        assertEquals(1, decoded.tx.inputs.size)
        assertInput(decoded, funded, "m/84'/1'/0'/0/$FOUND_INDEX")
        // Change and fee behave as usual: payment plus change.
        assertEquals(2, decoded.tx.outputs.size)
    }

    @Test
    fun mixedDojoAndFoundUtxosBothSign() {
        val dojoCoin = wallet.funded(100_000L, 0, 3)
        val dojoUtxo = dojoCoin.utxo.copy(path = "M/0/3")
        val (foundUtxo, found) = foundUtxo(150_000L, FOUND_INDEX)
        val decoded = decode(compose(listOf(dojoUtxo, foundUtxo), 200_000L, explicit = true))
        assertEquals(2, decoded.tx.inputs.size)
        assertInput(decoded, dojoCoin, "m/84'/1'/0'/0/3")
        assertInput(decoded, found, "m/84'/1'/0'/0/$FOUND_INDEX")
    }

    @Test
    fun pastedAccountWithoutFingerprintWritesUnknownOnDojoAndFoundInputs() {
        // Same path TransactionComposer uses for every input on this
        // account: no fingerprint was pasted, so don't invent one.
        assertArrayEquals(Hex.decode("00000000"), TransactionComposer.fingerprintBytes(null))
        assertArrayEquals(Hex.decode("00000000"), TransactionComposer.fingerprintBytes(""))
        val dojoCoin = wallet.funded(100_000L, 0, 3)
        val dojoUtxo = dojoCoin.utxo.copy(path = "M/0/3")
        val (foundUtxo, found) = foundUtxo(150_000L, FOUND_INDEX)
        val decoded = decode(compose(listOf(dojoUtxo, foundUtxo), 200_000L, explicit = true, fingerPrint = null))
        val unknown = Hex.decode("00000000")
        for (funded in listOf(dojoCoin, found)) {
            val at = decoded.tx.inputs.indexOfFirst { it.outpoint.hash.toString() == funded.utxo.txHash }
            assertTrue("input for ${funded.utxo.txHash} missing", at >= 0)
            val derivation = decoded.inputMaps[at].single { it.keyType == (PSBT.PSBT_IN_BIP32_DERIVATION.toInt() and 0xff) }
            assertArrayEquals(unknown, derivation.value.copyOfRange(0, 4))
        }
    }

    @Test
    fun foundUtxoIsPickedByAutomaticSelection() {
        val (utxo, funded) = foundUtxo(300_000L, FOUND_INDEX)
        val decoded = decode(compose(listOf(wallet.funded(10_000L, 0, 5).utxo.copy(path = "M/0/5"), utxo), 100_000L, explicit = false))
        assertTrue(decoded.tx.inputs.any { it.outpoint.hash.toString() == funded.utxo.txHash })
    }

    private fun assertInput(decoded: DecodedPsbt, funded: Wallet.Funded, path: String) {
        val at = decoded.tx.inputs.indexOfFirst { it.outpoint.hash.toString() == funded.utxo.txHash }
        assertTrue("input for ${funded.utxo.txHash} missing", at >= 0)
        val map = decoded.inputMaps[at]
        val derivation = map.single { it.keyType == (PSBT.PSBT_IN_BIP32_DERIVATION.toInt() and 0xff) }
        assertArrayEquals(funded.pubKey, derivation.keyData)
        assertArrayEquals(Hex.decode(FINGERPRINT), derivation.value.copyOfRange(0, 4))
        assertEquals(path, PSBT.readBIP32Derivation(derivation.value))
        val witness = map.single { it.keyType == (PSBT.PSBT_IN_WITNESS_UTXO.toInt() and 0xff) }
        val out = TransactionOutput(SentinelState.getNetworkParam(), null, witness.value, 0)
        assertEquals(funded.utxo.value, out.value.value)
        assertArrayEquals(funded.script, out.scriptBytes)
    }

    private fun compose(utxos: List<Utxo>, amountSats: Long, explicit: Boolean, fingerPrint: String? = FINGERPRINT): ByteArray {
        val composer = TransactionComposer()
        composer.setPubKey(listOf(wallet.pub.copy(fingerPrint = fingerPrint)))
        return runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                val ok = composer.compose(
                    inputUtxos = ArrayList(utxos),
                    inputAddress = wallet.externalAddress,
                    inputFee = 1000L,
                    inputAmountSats = amountSats,
                    explicitSelection = explicit
                )
                assertTrue(ok)
                fee.await()
                composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT bytes")
            }
        }
    }

    private fun decode(psbt: ByteArray): DecodedPsbt {
        val cursor = Cursor(psbt)
        cursor.i = 4
        assertEquals(0xff, cursor.u8())
        val global = cursor.readMap()
        val rawTx = global.first { it.keyType == PSBT.PSBT_GLOBAL_UNSIGNED_TX.toInt() and 0xff }.value
        val tx = Transaction(SentinelState.getNetworkParam(), rawTx)
        val inputMaps = List(tx.inputs.size) { cursor.readMap() }
        repeat(tx.outputs.size) { cursor.readMap() }
        return DecodedPsbt(tx, inputMaps)
    }

    private class Wallet(val params: NetworkParameters) {
        val vpub: String
        val externalAddress: String
        val pub: PubKeyModel

        class Funded(val utxo: Utxo, val address: String, val pubKey: ByteArray, val script: ByteArray)

        init {
            // Throwaway testnet seed. Account m/84'/1'/0'.
            val seed = ByteArray(32) { (it + 7).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                    ChildNumber(1, true)
                ),
                ChildNumber(0, true)
            )
            vpub = XPUB.makeXPUB(
                XPUB.MAGIC_VPUB,
                accountKey.depth.toByte(),
                accountKey.parentFingerprint,
                accountKey.childNumber.i(),
                accountKey.chainCode,
                accountKey.pubKey
            )
            externalAddress = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x42 }).pubKey, params).bech32AsString
            pub = PubKeyModel(pubKey = vpub, label = "Deposit", type = AddressTypes.BIP84, change_index = 0, account_index = 10, fingerPrint = FINGERPRINT)
        }

        fun funded(value: Long, chain: Int, index: Int): Funded {
            val account = HD_Account(params, vpub, "", 0)
            val key = account.getChain(chain).getAddressAt(index).ecKey
            val address = SegwitAddress(key.pubKey, params).bech32AsString
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            val funding = Transaction(params)
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51, index.toByte())))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val hex = Hex.toHexString(funding.bitcoinSerialize())
            val txid = funding.hash.toString()
            served[txid] = hex
            return Funded(
                Utxo(
                    idx = txid, addr = address, confirmations = 1, script = Hex.toHexString(script),
                    txHash = txid, txOutputN = 0, value = value, path = "M/$chain/$index", pubKey = vpub
                ),
                address, key.pubKey, script
            )
        }
    }

    private class DecodedPsbt(val tx: Transaction, val inputMaps: List<List<Kv>>)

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
        private const val FINGERPRINT = "a1b2c3d4"
        private const val FOUND_INDEX = 1204

        @Volatile
        private var startedKoin = false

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
            prefs.testnet = true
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
            // SentinelState caches the first PrefsUtil it sees, so writing
            // prefs.testnet here does not switch the network when an
            // earlier compose test has already started on mainnet.
            // MultiOutputComposeTest uses the same field write.
            setNetworkParamsForTest(true)
            check(SentinelState.isTestNet()) { "found-UTXO fixture is testnet only" }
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
            setNetworkParamsForTest(false)
            server.shutdown()
            served.clear()
            oneShot = null
        }
    }
}
