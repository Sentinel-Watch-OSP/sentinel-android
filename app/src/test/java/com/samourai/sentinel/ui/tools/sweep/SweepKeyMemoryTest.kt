package com.samourai.sentinel.ui.tools.sweep

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.widget.EditText
import androidx.fragment.app.Fragment
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.api.backend.beans.UnspentOutput
import com.samourai.wallet.bipFormat.BIP_FORMAT
import com.samourai.wallet.util.PrivKeyReader
import org.bitcoinj.params.MainNetParams
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Config

/**
 * #810. The sweep private key used to ride in fragment arguments, which
 * FragmentManager writes into the activity's saved instance state. It now
 * lives in an in-process holder keyed by a non-secret session id: the
 * arguments carry only the session, config changes restore the key from
 * the holder, and a process death (empty holder) restores without the key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h800dp-mdpi")
class SweepKeyMemoryTest {

    private val activities = LiveActivities()

    @Before
    fun setUp() {
        SweepKeyHolder.clearAll()
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.testnet = false
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                    single { DojoUtility() }
                }
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            SweepKeyHolder.clearAll()
            idleMain()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `the key stays in the holder and out of fragment arguments`() {
        val (_, sheet) = showSweep(SweepPrivKeyFragment(TEST_KEY))
        val session = sheet.arguments?.getString(ARG_SESSION)
        assertNotNull(session)
        assertEquals(TEST_KEY, SweepKeyHolder.get(session))

        val page = sheet.childFragmentManager.findFragmentByTag("f0") as SweepKeyEntryFragment
        val edit = keyEntryEdit(page)
        assertEquals(TEST_KEY, edit.text.toString())
        assertFalse("the key-entry field must not save its text into view state", edit.isSaveEnabled)

        assertNoSecretIn(sheet)
        assertNoSecretIn(page)
    }

    @Test
    fun `a configuration change restores the key from the holder`() {
        val controller = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup()
        val activity = controller.get()
        val sheet = SweepPrivKeyFragment(TEST_KEY)
        sheet.showNow(activity.supportFragmentManager, "sweep")
        idleMain()
        val session = sheet.arguments!!.getString(ARG_SESSION)!!

        val recreated = controller.recreate()
        idleMain()
        val again = recreated.get()
        val restored = again.supportFragmentManager.findFragmentByTag("sweep") as SweepPrivKeyFragment

        assertEquals(session, restored.arguments?.getString(ARG_SESSION))
        assertEquals(TEST_KEY, SweepKeyHolder.get(session))
        val page = restored.childFragmentManager.findFragmentByTag("f0") as SweepKeyEntryFragment
        assertEquals(TEST_KEY, keyEntryEdit(page).text.toString())
        assertNoSecretIn(restored)
        assertNoSecretIn(page)
    }

    @Test
    fun `after process death the sweep sheet restores without the key`() {
        val (_, sheet) = showSweep(SweepPrivKeyFragment(TEST_KEY))
        val savedArgs = Bundle(sheet.arguments!!)

        // Process death: the in-process holder is gone, only arguments survive.
        SweepKeyHolder.clearAll()

        val restored = SweepPrivKeyFragment().apply { arguments = savedArgs }
        val activity = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup().get()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, restored, "sweep-restored")
            .commitNow()
        idleMain()

        val page = restored.childFragmentManager.findFragmentByTag("f0") as SweepKeyEntryFragment
        assertEquals("", keyEntryEdit(page).text.toString())
        assertNoSecretIn(restored)
        assertNoSecretIn(page)
    }

    @Test
    fun `dismissing the sweep sheet clears the in-memory key`() {
        val (_, sheet) = showSweep(SweepPrivKeyFragment(TEST_KEY))
        val session = sheet.arguments!!.getString(ARG_SESSION)!!
        assertEquals(TEST_KEY, SweepKeyHolder.get(session))

        sheet.dismiss()
        idleMain()

        assertNull(SweepKeyHolder.get(session))
        assertEquals(0, SweepKeyHolder.size())
    }

    @Test
    fun `the preview reads the key from the holder and clears it on dismiss`() {
        val activity = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup().get()
        val session = "preview-session"
        val reader = PrivKeyReader(TEST_KEY, MainNetParams.get())
        SweepKeyHolder.put(session, reader.key!!.getPrivateKeyAsWiF(reader.params))

        val preview = previewFor(session, reader)
        preview.show(activity.supportFragmentManager, "preview")
        idleMain()

        assertTrue(preview.isAdded)
        assertTrue(preview.dialog?.isShowing == true)
        assertNoSecretIn(preview)

        preview.dismiss()
        idleMain()

        assertNull(SweepKeyHolder.get(session))
        assertEquals(0, SweepKeyHolder.size())
    }

    @Test
    fun `the preview survives a configuration change without the key in arguments`() {
        val controller = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup()
        val activity = controller.get()
        val session = "preview-config"
        val reader = PrivKeyReader(TEST_KEY, MainNetParams.get())
        val wif = reader.key!!.getPrivateKeyAsWiF(reader.params)
        SweepKeyHolder.put(session, wif)

        val preview = previewFor(session, reader)
        preview.show(activity.supportFragmentManager, "preview")
        idleMain()
        assertTrue(preview.isAdded)

        val recreated = controller.recreate()
        idleMain()
        val again = recreated.get()
        val restored = again.supportFragmentManager.findFragmentByTag("preview") as PreviewBottomSheet

        assertEquals(session, restored.arguments?.getString(ARG_SESSION))
        assertTrue(restored.isAdded)
        assertTrue(restored.dialog?.isShowing == true)
        assertNoSecretIn(restored)
        assertEquals(wif, SweepKeyHolder.get(session))

        restored.dismiss()
        idleMain()
        assertNull(SweepKeyHolder.get(session))
    }

    @Test
    fun `an in-flight broadcast still has the key after the preview is dismissed`() {
        val activity = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup().get()
        val session = "broadcast-race"
        val reader = PrivKeyReader(TEST_KEY, MainNetParams.get())
        SweepKeyHolder.put(session, reader.key!!.getPrivateKeyAsWiF(reader.params))

        val preview = previewFor(session, reader)
        preview.show(activity.supportFragmentManager, "preview")
        idleMain()
        assertTrue(preview.isAdded)
        assertNotNull("fixture must build a tx while the holder has the key", preview.broadcastTx())

        preview.dismiss()
        idleMain()
        assertNull(SweepKeyHolder.get(session))

        // The fragment keeps the reader it already resolved, so a broadcast
        // that was already running does not lose the key mid-signing.
        assertNotNull(preview.broadcastTx())
    }

    @Test
    fun `handing back to a live sweep sheet keeps the key, and cancelling it clears the key`() {
        val (_, sheet) = showSweep(SweepPrivKeyFragment(TEST_KEY))
        val session = sheet.arguments!!.getString(ARG_SESSION)!!
        val reader = PrivKeyReader(TEST_KEY, MainNetParams.get())
        val wif = reader.key!!.getPrivateKeyAsWiF(reader.params)
        val preview = previewFor(session, reader)
        preview.show(sheet.requireActivity().supportFragmentManager, "preview")
        idleMain()
        assertTrue(preview.isAdded)

        preview.handBackToSweep()
        preview.dismiss()
        idleMain()
        assertEquals(wif, SweepKeyHolder.get(session))

        sheet.dismiss()
        idleMain()
        assertNull(SweepKeyHolder.get(session))
    }

    @Test
    fun `after process death the preview closes cleanly with non-secret arguments`() {
        val activity = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup().get()
        val session = "preview-session"
        val reader = PrivKeyReader(TEST_KEY, MainNetParams.get())
        SweepKeyHolder.put(session, reader.key!!.getPrivateKeyAsWiF(reader.params))

        val preview = previewFor(session, reader)
        preview.show(activity.supportFragmentManager, "preview")
        idleMain()
        assertTrue(preview.isAdded)
        val savedArgs = Bundle(preview.arguments!!)
        assertNoSecretIn(preview)

        // Process death: the holder is empty, the non-secret args survive.
        SweepKeyHolder.clearAll()
        val restored = PreviewBottomSheet().apply { arguments = savedArgs }
        restored.show(activity.supportFragmentManager, "preview-restored")
        idleMain()

        assertFalse("the preview must close cleanly without a key", restored.isAdded)
    }

    private fun showSweep(sheet: SweepPrivKeyFragment): Pair<SweepLoadingHostActivity, SweepPrivKeyFragment> {
        val activity = activities.track(
            Robolectric.buildActivity(SweepLoadingHostActivity::class.java)
        ).setup().get()
        sheet.showNow(activity.supportFragmentManager, "sweep")
        idleMain()
        return activity to sheet
    }

    private fun previewFor(session: String, reader: PrivKeyReader): PreviewBottomSheet =
        PreviewBottomSheet().apply {
            val params = MainNetParams.get()
            val sweptAddress = BIP_FORMAT.SEGWIT_NATIVE.getToAddress(reader.key, params)
            val sweptScript = Hex.toHexString(
                SweepFee.destinationScript(sweptAddress, params)
                    ?: error("no script for $sweptAddress")
            )
            setSelectedCollection(
                PubKeyCollection(
                    collectionLabel = "My Wallet",
                    pubs = arrayListOf(
                        PubKeyModel(RECEIVE_ADDRESS, "Deposit", AddressTypes.ADDRESS)
                    ),
                    isImportFromWallet = false
                )
            )
            setSelectedPubkey(PubKeyModel(RECEIVE_ADDRESS, "Deposit", AddressTypes.ADDRESS))
            setUTXOList(
                mutableListOf(
                    UnspentOutput().apply {
                        tx_hash = "ab".repeat(32)
                        tx_output_n = 0
                        tx_version = -1
                        tx_locktime = -1
                        value = 50_000L
                        script = sweptScript
                        addr = sweptAddress
                        confirmations = 3
                    }
                )
            )
            setBipFormat(BIP_FORMAT.SEGWIT_NATIVE)
            setPrivKeyReader(reader, session)
        }

    private fun keyEntryEdit(page: SweepKeyEntryFragment): EditText =
        page.requireView().findViewById<TextInputLayout>(R.id.textPrivateKey).editText!!

    private fun assertNoSecretIn(fragment: Fragment) {
        val args = fragment.arguments ?: return
        for (key in args.keySet()) {
            val value = args.get(key)?.toString() ?: continue
            assertFalse(
                "${fragment.javaClass.simpleName} argument '$key' carries the sweep key",
                value.contains(TEST_KEY) || value.contains(TEST_WIF)
            )
        }
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    companion object {
        private const val TEST_KEY = "1111111111111111111111111111111111111111111111111111111111111111"
        private const val RECEIVE_ADDRESS = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
        private val TEST_WIF: String by lazy {
            val reader = PrivKeyReader(TEST_KEY, MainNetParams.get())
            reader.key!!.getPrivateKeyAsWiF(reader.params)
        }
    }
}
