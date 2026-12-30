package com.samourai.sentinel.ui.tools.sweep

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.ui.adapters.PubkeysAdapter
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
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
 * The sweep flow masks collection balances, then opens a pubkey
 * chooser. That second list has to mask the same way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SweepPubkeyChooserStreetModeTest {

    private lateinit var prefs: PrefsUtil

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.streetMode = true
        prefs.balanceDisplayMode = "BTC"
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                },
            )
        }
    }

    @After
    fun tearDown() {
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun streetModeMasksThePubkeyBalanceAndKeepsTheLabel() {
        val holder = bind()
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, holder.balance.text.toString())
        assertFalse(holder.balance.text.toString().any { it.isDigit() })
        assertEquals("Savings", holder.title.text.toString())
    }

    @Test
    fun streetModeOffShowsThePubkeyBalance() {
        prefs.streetMode = false
        val holder = bind()
        val balance = holder.balance.text.toString()
        assertNotEquals(BalanceDisplayFormatter.MASKED_TEXT, balance)
        assertTrue(balance, balance.any { it.isDigit() })
        assertTrue(balance, balance.contains("BTC"))
        assertEquals("Savings", holder.title.text.toString())
    }

    private fun bind(): PubkeysAdapter.CollectionHolder {
        val adapter = PubkeysAdapter()
        adapter.setLayoutType(PubkeysAdapter.Companion.LayoutType.STACKED)
        adapter.update(
            arrayListOf(
                PubKeyModel(
                    pubKey = "zpub",
                    label = "Savings",
                    type = AddressTypes.BIP84,
                    balance = 50_000_000L,
                ),
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, adapter.itemCount)
        val themed = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext(),
            R.style.AppThemeV3,
        )
        val parent = FrameLayout(themed)
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, 0)
        return holder
    }
}
