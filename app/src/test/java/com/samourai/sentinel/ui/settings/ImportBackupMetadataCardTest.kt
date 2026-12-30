package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.crypto.BackupCodec
import org.json.JSONObject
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * The loaded backup card on the import screen shows the metadata block
 * (type, version, encryption, key derivation, encrypted size) beneath
 * "Backup loaded", and the details behind Show details hide the salt
 * and the payload blob. Drives the real activity through the clipboard
 * paste button, so a card wired back to the bare summary line fails.
 *
 * The inner backup is a placeholder shape with no key material.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportBackupMetadataCardTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private var savedPinHash: String? = null
    private var savedPinKey: String? = null
    private var savedPinEnabled: Boolean? = null
    private var savedAdmitted = false
    private var savedLastPin = 0L
    private var controller: ActivityController<ImportBackUpActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        savedPinHash = prefs.pinHash
        savedPinKey = prefs.pinKeyMaterial
        savedPinEnabled = prefs.pinEnabled
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        savedAdmitted = staticBoolean("sessionAdmitted")
        savedLastPin = staticLong("lastPin")
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()
        startKoin {
            androidContext(app)
            modules(module {
                single { prefs }
                single { access }
                single { SentinelCollectionStore() }
                single { CollectionRepository() }
            })
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (GlobalContext.getOrNull() != null) stopKoin()
        prefs.pinHash = savedPinHash
        prefs.pinKeyMaterial = savedPinKey
        prefs.pinEnabled = savedPinEnabled
        staticBoolean("sessionAdmitted", savedAdmitted)
        staticLong("lastPin", savedLastPin)
    }

    @Test
    fun `a pasted current backup shows the metadata block on the loaded card`() {
        val activity = launch()
        val envelope = BackupCodec.encrypt(VALID_INNER, PASSWORD, 60_000_000, 1_778_544_000_000L)
        pasteAndAwaitLoaded(activity, envelope)

        val card = activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
        val lines = card.lines()
        assertEquals(activity.getString(R.string.import_backup_loaded), lines.first())
        assertTrue(card, lines.contains("Type: Sentinel backup"))
        assertTrue(card, lines.contains("Version: 6.0.0 (60000000)"))
        assertTrue(card, lines.contains("Encryption: AES-GCM"))
        assertTrue(card, lines.contains("Key derivation: Argon2id"))
        assertTrue(card, lines.any { it.startsWith("Parameters: ") && it.contains("memory") })
        assertTrue(card, lines.any { it.startsWith("Encrypted data: ") })

        val envelopeJson = JSONObject(envelope)
        val salt = envelopeJson.optString("salt")
        val payload = envelopeJson.getString("payload")
        assertTrue(salt.isNotEmpty())
        assertFalse(card.contains(salt))
        assertFalse(card.contains(payload.take(16)))

        val details = activity.findViewById<TextView>(R.id.importPayloadDetails).text.toString()
        assertTrue(details, details.contains("hidden"))
        assertTrue(details, details.contains("argon2id"))
        assertFalse(details.contains("salt"))
        assertFalse(details.contains(salt))
        assertFalse(details.contains(payload.take(16)))
    }

    @Test
    fun `a pasted pairing backup with crafted numbers shows no out of range metadata`() {
        val activity = launch()
        val envelope = JSONObject()
            .put("external", true)
            .put("payload", "R".repeat(72))
            .put("version", -5)
            .put("kdf", "argon2id")
            .put("parallelism", Int.MAX_VALUE)
            .toString()
        pasteAndAwaitLoaded(activity, envelope)

        val card = activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
        assertTrue(card, card.lines().contains("Type: Samourai or Ashigaru backup"))
        assertFalse(card, card.contains("Version:"))
        assertFalse(card, card.contains("parallelism"))
        val details = activity.findViewById<TextView>(R.id.importPayloadDetails).text.toString()
        assertFalse(details, details.contains("version"))
        assertFalse(details, details.contains("parallelism"))
    }

    private fun pasteAndAwaitLoaded(activity: ImportBackUpActivity, text: String) {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("backup", text))
        activity.findViewById<View>(R.id.importPastePayloadBtn).performClick()
        awaitCondition {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .startsWith(activity.getString(R.string.import_backup_loaded))
        }
    }

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            if (predicate()) return
            Thread.sleep(20)
        }
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue("Timed out waiting for condition", predicate())
    }

    private fun launch(): ImportBackUpActivity {
        val created = Robolectric.buildActivity(ImportBackUpActivity::class.java).setup()
        controller = created
        return created.get()
    }

    private fun staticBoolean(name: String): Boolean {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.getBoolean(null)
    }

    private fun staticBoolean(name: String, value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setBoolean(null, value)
    }

    private fun staticLong(name: String): Long {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.getLong(null)
    }

    private fun staticLong(name: String, value: Long) {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setLong(null, value)
    }

    companion object {
        private const val PASSWORD = "correct horse"
        private const val VALID_INNER = """{"collections":[],"prefs":{"selectedCurrency":"USD"}}"""
    }
}
