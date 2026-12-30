package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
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
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import androidx.core.content.FileProvider
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.CancellationException
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutPoint
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
import timber.log.Timber
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * Share failure runs through the send screen.
 * A launch failure reports that sharing failed. Cancellation propagates.
 * Error propagates as well. When the cache file cannot be deleted, we log
 * a warning with no path and no PSBT payload.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PsbtShareFailureTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var zpub: String
    private var controller: ActivityController<SendHostActivity>? = null
    private val logs = ArrayList<String>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            logs.add(message)
            if (t != null) {
                logs.add(t.javaClass.name)
                t.message?.let { logs.add(it) }
            }
        }
    }

    @Before
    fun setUp() {
        logs.clear()
        if (!Timber.forest().contains(tree)) Timber.plant(tree)
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        wipeShareCache(app.cacheDir)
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
        ensureFileProvider(app)
    }

    @After
    fun tearDown() {
        controller?.get()?.apply {
            startActivityFailure = null
            beforeStartActivityFailure = null
        }
        controller?.pause()?.stop()?.destroy()
        controller = null
        val app = ApplicationProvider.getApplicationContext<Application>()
        wipeShareCache(app.cacheDir)
        if (Timber.forest().contains(tree)) Timber.uproot(tree)
        clearFileProviderCache()
        GlobalContext.getOrNull()?.let { stopKoin() }
    }

    @Test
    fun textShareLaunchFailureShowsShareFailed() {
        val fragment = launchFragment()
        plantText(fragment, "reviewed-psbt-text")
        host(fragment).startActivityFailure = IllegalStateException("no share target")
        logs.clear()
        ShadowToast.reset()

        call(fragment, "sharePsbtAsText")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            fragment.getString(R.string.send_share_failed),
            ShadowToast.getTextOfLatestToast(),
        )
        assertEquals(1, ShadowToast.shownToastCount())
        assertTrue(logs.joinToString(" | "), logs.any { it.contains("PSBT text share failed") })
    }

    @Test
    fun textShareDoesNotSwallowError() {
        val fragment = launchFragment()
        plantText(fragment, "reviewed-psbt-text")
        host(fragment).startActivityFailure = ShareProbeError()
        ShadowToast.reset()

        try {
            call(fragment, "sharePsbtAsText")
            fail("Error must propagate from text share")
        } catch (e: ShareProbeError) {
            assertTrue(e.message == "probe")
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun textShareRethrowsCancellation() {
        val fragment = launchFragment()
        plantText(fragment, "reviewed-psbt-text")
        host(fragment).startActivityFailure = CancellationException("stopped")
        ShadowToast.reset()

        try {
            call(fragment, "sharePsbtAsText")
            fail("Cancellation must propagate from text share")
        } catch (e: CancellationException) {
            assertEquals("stopped", e.message)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun binaryShareLaunchFailureDeletesTheCacheFile() {
        val fragment = launchFragment()
        val bytes = reviewedBytes()
        plantSnapshot(fragment.viewModel, bytes)
        host(fragment).startActivityFailure = IllegalStateException("no share target")
        logs.clear()
        ShadowToast.reset()

        call(fragment, "shareReviewedPsbt")
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(shareFiles(fragment).isEmpty())
        assertEquals(
            fragment.getString(R.string.send_share_failed),
            ShadowToast.getTextOfLatestToast(),
        )
        assertArrayEquals(bytes, fragment.viewModel.getPsbtBytes())
        assertTrue(logged("PSBT share failed"))
        assertFalse(logged("PSBT share cache file was not deleted"))
    }

    @Test
    fun binaryShareKeepsTheCacheFileWhenTheChooserStarts() {
        val fragment = launchFragment()
        val bytes = reviewedBytes()
        plantSnapshot(fragment.viewModel, bytes)
        val activity = host(fragment)
        activity.captureStarts = true
        logs.clear()
        ShadowToast.reset()

        call(fragment, "shareReviewedPsbt")
        shadowOf(Looper.getMainLooper()).idle()

        val files = shareFiles(fragment)
        assertEquals(1, files.size)
        assertArrayEquals(bytes, files.single().readBytes())
        val started = activity.capturedStarts.single()
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        assertTrue(started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(started.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0)
        assertEquals(0, ShadowToast.shownToastCount())
        assertFalse(logged("PSBT share failed"))
    }

    @Test
    fun binaryShareLogsANeutralWarningWhenCacheDeletionFails() {
        val fragment = launchFragment()
        val bytes = reviewedBytes()
        val payload = Hex.toHexString(bytes)
        plantSnapshot(fragment.viewModel, bytes)
        val activity = host(fragment)
        activity.startActivityFailure = IllegalStateException("no share target")
        activity.beforeStartActivityFailure = {
            val created = shareFiles(fragment).single()
            val blocker = File(created.parentFile, created.name)
            assertTrue(created.delete())
            assertTrue(blocker.mkdir())
            assertTrue(File(blocker, "keep").createNewFile())
        }
        logs.clear()
        ShadowToast.reset()

        call(fragment, "shareReviewedPsbt")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            fragment.getString(R.string.send_share_failed),
            ShadowToast.getTextOfLatestToast(),
        )
        assertTrue(logged("PSBT share cache file was not deleted"))
        val blob = logs.joinToString("\n")
        assertFalse(blob.contains(shareDir(fragment).absolutePath))
        assertFalse(blob.contains("psbt-share"))
        assertFalse(blob.contains(payload))
        assertFalse(blob.contains(".psbt"))
        val blocked = shareDir(fragment).listFiles()?.singleOrNull { it.isDirectory }
        assertNotNull(blocked)
        assertTrue(File(blocked, "keep").isFile)
    }

    @Test
    fun binaryShareDoesNotSwallowError() {
        val fragment = launchFragment()
        val bytes = reviewedBytes()
        plantSnapshot(fragment.viewModel, bytes)
        host(fragment).startActivityFailure = ShareProbeError()
        ShadowToast.reset()

        try {
            call(fragment, "shareReviewedPsbt")
            fail("Error must propagate from binary share")
        } catch (e: ShareProbeError) {
            assertTrue(e.message == "probe")
        }
        shadowOf(Looper.getMainLooper()).idle()

        val files = shareFiles(fragment)
        assertEquals(1, files.size)
        assertArrayEquals(bytes, files.single().readBytes())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun binaryShareRethrowsCancellationAndDeletesTheCacheFile() {
        val fragment = launchFragment()
        val bytes = reviewedBytes()
        plantSnapshot(fragment.viewModel, bytes)
        host(fragment).startActivityFailure = CancellationException("stopped")
        ShadowToast.reset()

        try {
            call(fragment, "shareReviewedPsbt")
            fail("Cancellation must propagate from binary share")
        } catch (e: CancellationException) {
            assertEquals("stopped", e.message)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(shareFiles(fragment).isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
        assertArrayEquals(bytes, fragment.viewModel.getPsbtBytes())
    }

    @Test
    fun binaryShareWithNoSnapshotLeavesNoCacheFile() {
        val fragment = launchFragment()
        ShadowToast.reset()

        call(fragment, "shareReviewedPsbt")
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(shareFiles(fragment).isEmpty())
        assertEquals(
            fragment.getString(R.string.send_export_again),
            ShadowToast.getTextOfLatestToast(),
        )
        assertNull(fragment.viewModel.getPsbtBytes())
    }

    private class ShareProbeError : Error("probe")

    private fun host(fragment: SendFragment): SendHostActivity =
        fragment.requireActivity() as SendHostActivity

    private fun call(fragment: SendFragment, name: String) {
        val method = SendFragment::class.java.getDeclaredMethod(name)
        method.isAccessible = true
        try {
            method.invoke(fragment)
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    private fun logged(message: String): Boolean = logs.any { message in it }

    private fun shareDir(fragment: SendFragment): File =
        File(fragment.requireContext().cacheDir, "psbt-share")

    private fun shareFiles(fragment: SendFragment): List<File> =
        shareDir(fragment).listFiles()?.filter { it.isFile }.orEmpty()

    private fun wipeShareCache(cacheDir: File) {
        val dir = File(cacheDir, "psbt-share")
        if (!dir.exists()) return
        dir.walkBottomUp().forEach { it.delete() }
    }

    private fun plantText(fragment: SendFragment, text: String) {
        @Suppress("UNCHECKED_CAST")
        (fieldOf(fragment.viewModel, "_psbt").get(fragment.viewModel) as MutableLiveData<String>)
            .value = text
    }

    private fun reviewedBytes(): ByteArray {
        val params = SentinelState.getNetworkParam()
        assertNotNull(params)
        val script = byteArrayOf(0x00, 0x14) + ByteArray(20) { (it + 3).toByte() }
        val prev = Transaction(params)
        prev.addInput(TransactionInput(params, prev, byteArrayOf(0x51)))
        prev.addOutput(TransactionOutput(params, prev, Coin.valueOf(100_000L), script))
        val spend = Transaction(params)
        spend.addInput(
            TransactionInput(
                params,
                spend,
                ByteArray(0),
                TransactionOutPoint(params, 0L, prev),
            )
        )
        spend.addOutput(TransactionOutput(params, spend, Coin.valueOf(90_000L), script))
        val psbt = PSBT(spend)
        psbt.addInput(PSBT.PSBT_IN_WITNESS_UTXO, null, prev.getOutput(0).bitcoinSerialize())
        psbt.addInputSeparator()
        psbt.addOutputSeparator()
        val bytes = psbt.toBytes()
        assertNotNull(bytes)
        assertNull(
            "reviewed fixture must be exportable",
            PsbtFileExport.refusal(bytes, params),
        )
        return bytes!!
    }

    private fun ensureFileProvider(context: Context) {
        // The manifest cache-path does not cover the unit-test cache
        // directory, so FileProvider refuses the share file. Install a
        // strategy for this authority that contains that directory.
        val authority = "${context.packageName}.provider"
        val strategyClass = Class.forName(
            "androidx.core.content.FileProvider\$SimplePathStrategy",
        )
        val strategy = strategyClass.getDeclaredConstructor(String::class.java)
            .apply { isAccessible = true }
            .newInstance(authority)
        strategyClass.getDeclaredMethod("addRoot", String::class.java, File::class.java)
            .apply { isAccessible = true }
            .invoke(strategy, "root", File("/"))
        fileProviderCache()[authority] = strategy
    }

    private fun clearFileProviderCache() {
        fileProviderCache().clear()
    }

    @Suppress("UNCHECKED_CAST")
    private fun fileProviderCache(): MutableMap<Any, Any> =
        FileProvider::class.java.declaredFields.first { field ->
            Modifier.isStatic(field.modifiers) && Map::class.java.isAssignableFrom(field.type)
        }.apply { isAccessible = true }.get(null) as MutableMap<Any, Any>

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
        ensureFileProvider(activity)
        return fragment
    }

    private fun fieldOf(target: Any, name: String) =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }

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
}
