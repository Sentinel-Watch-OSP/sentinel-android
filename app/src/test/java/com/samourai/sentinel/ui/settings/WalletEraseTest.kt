package com.samourai.sentinel.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.MemorySealMarker
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.data.db.legacySentinelBesideFiles
import com.samourai.sentinel.data.db.openLegacySentinelDat
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondAddress
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondStore
import com.samourai.sentinel.ui.dojo.gapprobe.FoundReadHealth
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #790: the wipe behind Settings > Erase and the lock screen's erase
 * action. It must clear the keystore seal marker: a marker left behind
 * makes the first unsealed PIN after an erase read as a written-back wrap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WalletEraseTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
    }

    @After
    fun tearDown() {
        File(app.filesDir, "app_wallet").deleteRecursively()
        prefs.pinKeyMaterial = ""
        prefs.pinHash = ""
        prefs.pinEnabled = false
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
    }

    @Test
    fun eraseClearsTheSealMarkerTheEncryptedFilesAndThePinData() {
        val records = appWalletPayloads(app.filesDir)
        records.forEach { record ->
            record.file.parentFile!!.mkdirs()
            record.file.writeText(PayloadCipher.PREFIX + "c3ludGhldGlj")
            File(record.file.path + ".bak").writeText(PayloadCipher.PREFIX + "c3ludGhldGlj")
        }
        prefs.pinKeyMaterial = "{\"synthetic\":true}"
        prefs.pinEnabled = true
        access.setPinProtected(true)
        val marker = MemorySealMarker().also { it.set() }
        val events = ArrayList<String>()

        eraseWalletData(
            payloadFilesDir = app.filesDir,
            noBackupDir = app.noBackupFilesDir,
            prefsUtil = prefs,
            eraseStoredRows = { events += "rows" },
            erasePayloadFiles = { eraseWalletPayloadFiles(app.filesDir) },
            clearDojo = { events += "dojo" },
            resetCollections = {
                // reset() persists, so by now nothing encrypted may be left
                // and the PIN state must already be cleared.
                events += "reset"
                assertFalse(marker.isSet())
                assertFalse(access.isPinProtected)
                assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
                assertFalse(prefs.hasEncryptedPayloads())
            },
            marker = marker,
        )

        assertEquals(listOf("rows", "dojo", "reset"), events)
        assertFalse("the seal marker must be cleared", marker.isSet())
        records.forEach {
            assertFalse(it.file.exists())
            assertFalse(File(it.file.path + ".bak").exists())
        }
        assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
        assertFalse(prefs.isPinConfigured())
        assertFalse(access.isPinProtected)
    }

    @Test
    fun eraseRemovesTheOldWalletFile() {
        val dat = app.openLegacySentinelDat()
        dat.file.writeText("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        assertEquals(
            "getDir(\"wallet\") is app_wallet beside files/",
            dat.file.absolutePath,
            legacySentinelBesideFiles(app.filesDir).absolutePath,
        )

        eraseWalletData(
            payloadFilesDir = app.filesDir,
            noBackupDir = app.noBackupFilesDir,
            prefsUtil = prefs,
            eraseStoredRows = {},
            erasePayloadFiles = {},
            clearDojo = {},
            resetCollections = {},
            legacySentinel = dat,
        )

        assertFalse(dat.file.exists())
        assertFalse(dat.isWaiting())
    }

    /**
     * Gap probe: the shared erase path (Settings and the lock screen)
     * forgets the found addresses in memory and on disk, and the
     * read-health flags. A copy left in memory would be written back
     * after the files are deleted.
     */
    @Test
    fun eraseForgetsTheFoundAddressesAndTheReadHealthFlags() {
        val record = PayloadRecord(File(app.filesDir, "app_wallet").absolutePath, "found.beyond.payload")
        val store = FoundBeyondStore { record }
        store.update { it + FoundBeyondAddress("col1", "pubA", 0, 1204, "addrA", 1L) }
        FoundReadHealth.markUnavailable("col1", "pubA")
        assertEquals(1, store.load().size)
        assertTrue(FoundReadHealth.isUnavailable("col1", "pubA"))

        try {
            eraseWalletData(
                payloadFilesDir = app.filesDir,
                noBackupDir = app.noBackupFilesDir,
                prefsUtil = prefs,
                eraseStoredRows = {},
                erasePayloadFiles = { eraseWalletPayloadFiles(app.filesDir) },
                clearDojo = {},
                resetCollections = {},
                foundBeyond = { store },
                marker = MemorySealMarker(),
            )

            assertTrue("the in-memory list must be empty", store.entries.value.isEmpty())
            assertTrue(store.load().isEmpty())
            assertFalse("the stored copy must be gone", record.file.exists())
            assertFalse(FoundReadHealth.isUnavailable("col1", "pubA"))
        } finally {
            FoundReadHealth.clearAll()
        }
    }

    /** A found-address store that cannot be opened does not stop the rest of the erase. */
    @Test
    fun aFoundAddressStoreThatCannotBeOpenedDoesNotStopTheErase() {
        FoundReadHealth.markUnavailable("col1", "pubA")
        val events = ArrayList<String>()
        try {
            eraseWalletData(
                payloadFilesDir = app.filesDir,
                noBackupDir = app.noBackupFilesDir,
                prefsUtil = prefs,
                eraseStoredRows = {},
                erasePayloadFiles = { events += "files" },
                clearDojo = {},
                resetCollections = {},
                foundBeyond = { error("no store") },
                marker = MemorySealMarker(),
            )

            assertEquals(listOf("files", "files"), events)
            assertFalse(FoundReadHealth.isUnavailable("col1", "pubA"))
        } finally {
            FoundReadHealth.clearAll()
        }
    }

    /**
     * #786 with #790: the lock screen erase clears the protection marker
     * before it deletes the payload files, as the Settings erase does. Left
     * behind, the marker would refuse the plaintext writes of the next wallet.
     */
    @Test
    fun lockScreenEraseClearsTheProtectionMarkerBeforeDeletingThePayloadFiles() {
        val records = appWalletPayloads(app.filesDir)
        records.forEach { record ->
            record.file.parentFile!!.mkdirs()
            record.file.writeText(PayloadCipher.PREFIX + "c3ludGhldGlj")
        }
        val protection = File(File(app.filesDir, "app_wallet"), ".protected")
        protection.writeBytes(byteArrayOf('2'.code.toByte()))
        assertTrue(protection.isFile)

        // Watch the folder so the order of the deletes is observed, not
        // only the end state.
        val watcher = protection.parentFile!!.toPath().fileSystem.newWatchService()
        protection.parentFile!!.toPath().register(
            watcher,
            java.nio.file.StandardWatchEventKinds.ENTRY_DELETE,
        )
        eraseWalletData(
            payloadFilesDir = app.filesDir,
            noBackupDir = app.noBackupFilesDir,
            prefsUtil = prefs,
            eraseStoredRows = {},
            erasePayloadFiles = { eraseWalletPayloadFiles(app.filesDir) },
            clearDojo = {},
            resetCollections = {},
            marker = MemorySealMarker(),
        )
        val deleted = ArrayList<String>()
        while (true) {
            val key = watcher.poll(2, java.util.concurrent.TimeUnit.SECONDS) ?: break
            key.pollEvents().forEach { deleted += it.context().toString() }
            key.reset()
        }
        watcher.close()
        val markerAt = deleted.indexOf(".protected")
        val firstPayloadAt = deleted.indexOfFirst { it.endsWith(".payload") }
        assertTrue("the marker delete was not seen: $deleted", markerAt >= 0)
        assertTrue("no payload delete was seen: $deleted", firstPayloadAt >= 0)
        assertTrue("the marker must go before the payloads: $deleted", markerAt < firstPayloadAt)

        assertFalse("the protection marker must be gone", protection.exists())
        records.forEach { assertFalse(it.file.exists()) }
    }

    /** A marker that cannot be removed is reported, and the payloads are still deleted. */
    @Test
    fun aProtectionMarkerThatCannotBeRemovedDoesNotStopTheErase() {
        val records = appWalletPayloads(app.filesDir)
        records.forEach { record ->
            record.file.parentFile!!.mkdirs()
            record.file.writeText(PayloadCipher.PREFIX + "c3ludGhldGlj")
        }
        // A non-empty directory in place of the marker file cannot be deleted.
        val protection = File(File(app.filesDir, "app_wallet"), ".protected")
        protection.mkdirs()
        File(protection, "child").writeText("x")

        eraseWalletPayloadFiles(app.filesDir)

        assertTrue(protection.exists())
        records.forEach { assertFalse(it.file.exists()) }
    }
}
