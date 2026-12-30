package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.ui.settings.DerivationPathRef
import com.samourai.sentinel.ui.settings.KeyRegistrationBurst
import com.samourai.sentinel.ui.settings.RegistrationOutcome
import com.samourai.sentinel.ui.settings.registerListedPaths
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * A balance or lastRefreshed write during path registration must not
 * throw away the rest of the round. A real key or purpose change still does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionRepositoryPathRegistrationTest {

    private lateinit var repository: CollectionRepository

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        KeyRegistrationBurst.markFinished()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                }
            )
        }
        repository = org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)
    }

    @After
    fun tearDown() {
        KeyRegistrationBurst.markFinished()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `a balance and lastRefreshed update lets every path register`() = runBlocking {
        val collection = collection("a", "b", "c")
        repository.addNew(collection)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "a") {
                    collection.balance = 50L
                    collection.lastRefreshed = 99L
                    collection.pubs.forEach { it.balance = 10L }
                    collection.pubs.forEach { it.account_index = 3 }
                    collection.collectionLabel = "Renamed"
                    repository.update(collection)
                }
                accepted()
            },
        )
        assertEquals(listOf("a", "b", "c"), sent)
        assertFalse(KeyRegistrationBurst.isInvalidated())
        assertFalse(KeyRegistrationBurst.inFlight)
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
    }

    @Test
    fun `adding or removing a pub key still stops the rest of the round`() = runBlocking {
        val collection = collection("a", "b", "c")
        repository.addNew(collection)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "a") {
                    collection.pubs = arrayListOf(pub("a"), pub("z"))
                    repository.update(collection)
                }
                accepted()
            },
        )
        assertEquals(listOf("a"), sent)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertFalse(KeyRegistrationBurst.isInvalidated())
    }

    @Test
    fun `changing a derivation purpose still invalidates the round`() = runBlocking {
        val collection = collection("a", "b")
        repository.addNew(collection)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "a") {
                    collection.pubs[0].type = AddressTypes.BIP44
                    repository.update(collection, 0)
                }
                accepted()
            },
        )
        assertEquals(listOf("a"), sent)
        assertFalse(KeyRegistrationBurst.inFlight)
    }

    @Test
    fun `adding a collection during the round still invalidates it`() = runBlocking {
        val collection = collection("a", "b")
        repository.addNew(collection)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "a") repository.addNew(collection("c"))
                accepted()
            },
        )
        assertEquals(listOf("a"), sent)
    }

    private fun collection(vararg keys: String) = PubKeyCollection(
        collectionLabel = "Savings",
        pubs = keys.mapTo(ArrayList()) { pub(it) },
    )

    private fun pub(key: String) = PubKeyModel(
        pubKey = key,
        label = key,
        type = AddressTypes.BIP84,
    )

    private fun path(id: String) = DerivationPathRef(id, "bip84")

    private fun accepted() = RegistrationOutcome(accepted = true)
}
