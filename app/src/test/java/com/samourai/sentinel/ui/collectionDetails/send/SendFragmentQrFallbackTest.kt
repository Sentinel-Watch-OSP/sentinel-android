package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** #785: an oversized QR retains the reviewed PSBT and its export doors. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendFragmentQrFallbackTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var zpub: String
    private var controller: ActivityController<SendHostActivity>? = null

    @Before
    fun setUp() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.fiatDisabled = false
        prefs.selectedCurrency = "USD"
        prefs.exchangeRate = 99_900L

        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()

        val seed = ByteArray(32) { (it + 11).toByte() }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        val accountKey = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(0, true),
        )
        zpub = XPUB.makeXPUB(
            XPUB.MAGIC_ZPUB,
            accountKey.depth.toByte(),
            accountKey.parentFingerprint,
            accountKey.childNumber.i(),
            accountKey.chainCode,
            accountKey.pubKey,
        )
        val utxoDao = object : UtxoDao {
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> =
                emptyList()
            override fun getUTXObyCollectionAndPubKey(
                collectionId: String,
                pubKey: String,
            ): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAndPubKeys(
                collectionId: String,
                pubKeys: List<String>,
            ): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUtxoWithPubKey(pubKey: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyPubKeys(pubKeys: List<String>): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override suspend fun insert(utxo: Utxo) {}
            override suspend fun insertAll(utxos: List<Utxo>) {}
            override suspend fun delete() {}
            override suspend fun delete(txHash: String, outputN: Int) {}
            override suspend fun deleteByPubKey(pubKey: String) {}
            override suspend fun deleteByCollection(collectionId: String) {}
            override suspend fun deleteByCollectionNotIn(
                collectionId: String,
                idxs: List<String>,
            ) {}
        }

        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                }
            )
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        GlobalContext.getOrNull()?.let { stopKoin() }
    }

    private fun launchFragment(): SendFragment {
        val pub = PubKeyModel(
            pubKey = zpub,
            label = "Deposit",
            type = AddressTypes.BIP84,
            change_index = 0,
            fingerPrint = "0badf00d",
            balance = 50_000_000L,
        )
        val collection = PubKeyCollection(
            collectionLabel = "Test",
            pubs = arrayListOf(pub),
            balance = 50_000_000L,
        )
        val c = Robolectric.buildActivity(SendHostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SendFragment().apply { mCollection = collection }
        activity.supportFragmentManager.beginTransaction()
            .replace(SendHostActivity.CONTAINER_ID, fragment, "send")
            .commitNow()
        shadowOf(Looper.getMainLooper()).idle()
        return fragment
    }

    private fun fieldOf(target: Any, name: String) =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }

    private fun flag(fragment: SendFragment, name: String): Boolean =
        fieldOf(fragment, name).getBoolean(fragment)

    private fun setFlag(fragment: SendFragment, name: String, value: Boolean) =
        fieldOf(fragment, name).setBoolean(fragment, value)

    private fun plantSnapshot(vm: SendViewModel, bytes: ByteArray) {
        val snapshotClass = Class.forName(
            SendViewModel::class.java.name + "\$ReviewedPsbt"
        )
        val ctor = snapshotClass.declaredConstructors.first().apply {
            isAccessible = true
        }
        fieldOf(vm, "reviewedPsbt").set(
            vm,
            ctor.newInstance(bytes, emptySet<String>(), "", null, null),
        )
        @Suppress("UNCHECKED_CAST")
        (fieldOf(vm, "_psbt").get(vm) as MutableLiveData<String>).value =
            Hex.toHexString(bytes)
    }

    private fun settleFor(ms: Long, done: () -> Boolean = { false }) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until && !done()) {
            shadowOf(Looper.getMainLooper()).idleFor(
                java.time.Duration.ofMillis(20)
            )
            Thread.sleep(10)
        }
    }

    @Test
    fun `frame limit opens review with the same snapshot and export available`() {
        val fragment = launchFragment()
        val vm = fragment.viewModel
        val bytes = ByteArray(40_000) { it.toByte() }
        ShadowToast.reset()
        vm.beginComposeTap()
        setFlag(fragment, "reviewPending", true)
        setFlag(fragment, "diagramLanded", true)

        plantSnapshot(vm, bytes)
        settleFor(20_000) { !flag(fragment, "reviewPending") }

        val sheet = FragmentSpendBinding.bind(fragment.requireView())
            .fragmentBroadcastTx
        assertArrayEquals(bytes, vm.getPsbtBytes())
        assertEquals(false, flag(fragment, "reviewPending"))
        assertEquals(false, vm.composing.value)
        assertEquals(View.VISIBLE, sheet.unsignedTxView.visibility)
        assertEquals(View.VISIBLE, sheet.qrError.visibility)
        assertEquals(
            fragment.getString(R.string.send_qr_too_large_file_export),
            sheet.qrError.text.toString(),
        )
        assertEquals(View.GONE, sheet.psbtQRCode.visibility)
        assertEquals(View.VISIBLE, sheet.psbtFingerprintLine.visibility)
        assertEquals(View.VISIBLE, sheet.psbtShareBtn.visibility)
        assertTrue(sheet.psbtShareBtn.isEnabled)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `encoding failure still clears the snapshot and fails closed`() {
        val fragment = launchFragment()
        val vm = fragment.viewModel
        val bytes = ByteArray(300) { it.toByte() }
        ShadowToast.reset()
        vm.beginComposeTap()
        setFlag(fragment, "reviewPending", true)
        setFlag(fragment, "diagramLanded", true)
        plantSnapshot(vm, bytes)

        SendFragment::class.java.getDeclaredMethod(
            "onQrFrameFailure",
            ByteArray::class.java,
            com.invertedx.hummingbird.URQRView.FrameFailure::class.java,
        ).apply { isAccessible = true }.invoke(
            fragment,
            bytes,
            com.invertedx.hummingbird.URQRView.FrameFailure.ENCODING_FAILED,
        )
        settleFor(500)

        val sheet = FragmentSpendBinding.bind(fragment.requireView())
            .fragmentBroadcastTx
        assertNull(vm.getPsbtBytes())
        assertEquals("", vm.psbtLive.value)
        assertEquals(false, flag(fragment, "reviewPending"))
        assertEquals(false, vm.composing.value)
        assertTrue(sheet.unsignedTxView.visibility != View.VISIBLE)
        assertEquals(View.GONE, sheet.qrError.visibility)
        assertEquals(View.VISIBLE, sheet.psbtQRCode.visibility)
        assertEquals(
            fragment.getString(R.string.send_qr_failed),
            ShadowToast.getTextOfLatestToast(),
        )
    }
}
