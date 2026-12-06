package com.samourai.sentinel.electrum

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.ui.utils.PREFS_OMITTED_FROM_BACKUP
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Where Deep Scan sends addresses is decided on the device: a backup neither
 * carries the Electrum servers nor, restored, changes them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ElectrumPrefsBackupTest {

    private lateinit var prefs: PrefsUtil

    @Before
    fun setUp() {
        prefs = PrefsUtil(ApplicationProvider.getApplicationContext<Context>())
        prefs.clearAll()
    }

    @After
    fun tearDown() {
        prefs.clearAll()
    }

    @Test
    fun `electrum servers stay out of backups`() {
        assertTrue("dojoElectrumUrl" in PREFS_OMITTED_FROM_BACKUP)
        assertTrue("customElectrumUrl" in PREFS_OMITTED_FROM_BACKUP)
        prefs.dojoElectrumUrl = "tcp://dojo.example:50001"
        prefs.customElectrumUrl = "ssl://mine.example:50002"
        val exported = prefs.export()
        assertFalse(exported.has("dojoElectrumUrl"))
        assertFalse(exported.has("customElectrumUrl"))
    }

    @Test
    fun `a restored backup does not change them`() {
        prefs.import(
            JSONObject()
                .put("dojoElectrumUrl", "tcp://planted.example:50001")
                .put("customElectrumUrl", "tcp://planted.example:50001")
        )
        assertNull(prefs.dojoElectrumUrl)
        assertNull(prefs.customElectrumUrl)

        prefs.customElectrumUrl = "ssl://mine.example:50002"
        prefs.import(JSONObject().put("customElectrumUrl", "tcp://planted.example:50001"))
        assertEquals("ssl://mine.example:50002", prefs.customElectrumUrl)
    }
}
