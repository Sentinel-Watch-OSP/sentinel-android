package com.samourai.sentinel.ui.dojo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.lockIdleSecrets
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * #787. A Dojo payload read that meets a cleared key must not crash the
 * background coroutine, and must not keep the in-memory pairing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DojoIdleLockReadTest {

    private val access = AccessFactory.getInstance(null)
    private lateinit var previousScope: CoroutineScope
    private val crashed = AtomicReference<Throwable>(null)

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        AccessFactory.resetProcessStateForTest()
        DojoUnlockedSecrets.conceal()
        previousScope = DojoUtility.dojoReadScope
        DojoUtility.skipAsyncPayloadRead = true
        startKoin {
            androidContext(app)
            modules(module {
                single { prefs }
                single { SentinelCollectionStore() }
            })
        }
        File(app.filesDir, "app_wallet").mkdirs()
        File(app.filesDir, "app_wallet/dojo.payload").writeText("locked-bytes")
    }

    @After
    fun tearDown() {
        DojoUtility.skipAsyncPayloadRead = false
        DojoUtility.dojoReadScope = previousScope
        DojoUnlockedSecrets.conceal()
        AccessFactory.resetProcessStateForTest()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `a dojo read after idle lock does not crash and drops the pairing`() {
        val dojo = DojoUtility()
        dojo.setDojoPayload(PAIRING)
        assertEquals("synthetic-node-key", dojo.getApiKey())
        assertEquals("synthetic-node-key", DojoUnlockedSecrets.apiKey)

        val key = byteArrayOf(3, 3, 3, 3)
        access.dataKey = key
        access.admitSession()
        access.pin = "1234"
        lockIdleSecrets(access)
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.payloadSession.isPaused)
        // The lock dropped the process-wide copy. This instance still
        // holds the pairing until its own read fails closed.
        dojo.setDojoPayload(PAIRING)
        assertEquals("synthetic-node-key", dojo.getApiKey())

        DojoUtility.dojoReadScope = CoroutineScope(
            Dispatchers.Unconfined + SupervisorJob() + CoroutineExceptionHandler { _, t ->
                crashed.set(t)
            },
        )
        DojoUtility.skipAsyncPayloadRead = false
        dojo.read()

        assertNull(crashed.get())
        assertNull(dojo.getApiKey())
        assertNull(dojo.getPairing())
        assertNull(DojoUnlockedSecrets.apiKey)
        assertNull(DojoUnlockedSecrets.onion)
    }

    @Test
    fun `a dojo store after idle lock does not crash and drops the pairing`() {
        val dojo = DojoUtility()
        assertTrue(access.payloadSession.lockBlocking(200) { })
        dojo.setDojoPayload(PAIRING)
        assertEquals("synthetic-node-key", dojo.getApiKey())
        DojoUtility.dojoReadScope = CoroutineScope(
            Dispatchers.Unconfined + SupervisorJob() + CoroutineExceptionHandler { _, t ->
                crashed.set(t)
            },
        )
        runBlocking {
            dojo.store()
            DojoUtility.dojoReadScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }
        }
        assertNull(crashed.get())
        assertNull(dojo.getApiKey())
        assertNull(dojo.getPairing())
        assertNull(DojoUnlockedSecrets.apiKey)
        assertNull(DojoUnlockedSecrets.onion)
    }

    private companion object {
        const val PAIRING =
            """{"pairing":{"type":"dojo.api","version":"1.0.0","apikey":"synthetic-node-key","url":"http://synthetic.onion/v2"}}"""
    }
}
