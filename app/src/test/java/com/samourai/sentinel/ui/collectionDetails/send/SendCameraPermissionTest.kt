package com.samourai.sentinel.ui.collectionDetails.send

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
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
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.fragments.AddNewPubKeyBottomSheet
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.codeScanner.CameraFragmentBottomSheet
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.ECKey
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/**
 * #446 F3: the send-screen camera rationale's NO opened the add-pubkey
 * sheet, and a grant opened the address-only scanner instead of the
 * payment scanner the toolbar uses. A grant now opens the payment
 * scanner; a refusal stays on Send.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendCameraPermissionTest {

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
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> = emptyList()
            override fun getUTXObyCollectionAndPubKey(collectionId: String, pubKey: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAndPubKeys(collectionId: String, pubKeys: List<String>): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUtxoWithPubKey(pubKey: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyPubKeys(pubKeys: List<String>): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override suspend fun insert(utxo: Utxo) {}
            override suspend fun insertAll(utxos: List<Utxo>) {}
            override suspend fun delete() {}
            override suspend fun delete(txHash: String, outputN: Int) {}
            override suspend fun deleteByPubKey(pubKey: String) {}
            override suspend fun deleteByCollection(collectionId: String) {}
            override suspend fun deleteByCollectionNotIn(collectionId: String, idxs: List<String>) {}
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
        // Keep a derived address so the fragment's amount wiring has a
        // network to stand on, matching SendFragmentAmountTest.
        SegwitAddress(
            ECKey.fromPrivate(ByteArray(32) { 0x33 }).pubKey,
            SentinelState.getNetworkParam(),
        ).bech32AsString
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        GlobalContext.getOrNull()?.let { stopKoin() }
    }

    @Test
    fun `a granted camera ask opens the payment scanner`() {
        val fragment = launch()
        fragment.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        val scanner = fragment.parentFragmentManager.fragments.filterIsInstance<CameraFragmentBottomSheet>()
        assertEquals(1, scanner.size)
        assertEquals(
            "send_scan_payment",
            scanner.single().arguments?.getString(CameraFragmentBottomSheet.ARG_REQUEST_KEY),
        )
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `a denied camera result stays on the send screen`() {
        val fragment = launch()
        fragment.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        assertTrue(fragment.parentFragmentManager.fragments.none { it is CameraFragmentBottomSheet })
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(
            fragment.getString(R.string.camera_permission_denied),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `a cancelled camera result does not open a sheet`() {
        val fragment = launch()
        fragment.onRequestPermissionsResult(
            SentinelActivity.CAMERA_PERMISSION,
            emptyArray(),
            intArrayOf(),
        )
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        assertTrue(fragment.parentFragmentManager.fragments.none { it is CameraFragmentBottomSheet })
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `declining the camera rationale stays on the send screen`() {
        val fragment = launch()
        fragment.askCameraPermission()
        ShadowLooper.idleMainLooper()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        fragment.parentFragmentManager.executePendingTransactions()
        assertTrue(fragment.parentFragmentManager.fragments.none { it is CameraFragmentBottomSheet })
        assertEquals(0, pubkeySheetCount(fragment))
        assertEquals(
            fragment.getString(R.string.camera_permission_denied),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    private fun launch(): SendFragment {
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

    private fun pubkeySheetCount(fragment: SendFragment): Int =
        fragment.parentFragmentManager.fragments.count { it is AddNewPubKeyBottomSheet } +
            fragment.childFragmentManager.fragments.count { it is AddNewPubKeyBottomSheet }
}
