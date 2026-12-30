package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputEditText
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.BackupCodec
import com.samourai.wallet.util.CharSequenceX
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
import timber.log.Timber
import java.io.File

/**
 * #825: a backup envelope pasted or typed into the password field is
 * moved to the backup box; an ordinary password with braces or quotes
 * stays put; an empty clipboard paste says so; the guard logs nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportPasswordGuardTest {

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
    fun `only backup shaped text counts as an envelope`() {
        assertTrue(looksLikeBackupEnvelope("""{"format":3,"version":55,"time":1,"payload":"abc"}"""))
        assertTrue(looksLikeBackupEnvelope("""{"version":2,"time":1,"payload":"abc"}"""))
        assertTrue(looksLikeBackupEnvelope("""{"external":true,"payload":"abc"}"""))
        assertTrue(looksLikeBackupEnvelope("  {\"time\":1,\"payload\":\"x\"}  "))
        assertFalse(looksLikeBackupEnvelope("""{"payload":"x"}"""))
        assertFalse(looksLikeBackupEnvelope("""p@ss{"word"}"""))
        assertFalse(looksLikeBackupEnvelope("""{"quoted":"password"}"""))
        assertFalse(looksLikeBackupEnvelope(""))
        assertFalse(looksLikeBackupEnvelope("correct horse battery staple"))
    }

    @Test
    fun `a leading byte order mark or zero width space still counts as an envelope`() {
        val envelope = """{"format":3,"version":55,"time":1,"payload":"abc"}"""
        assertTrue(looksLikeBackupEnvelope("\uFEFF" + envelope))
        assertTrue(looksLikeBackupEnvelope("  \uFEFF" + envelope))
        assertTrue(looksLikeBackupEnvelope("\uFEFF  " + envelope))
        assertTrue(looksLikeBackupEnvelope("\u200B" + envelope))
        assertTrue(looksLikeBackupEnvelope("\u200B\uFEFF " + envelope))
        assertTrue(looksLikeBackupEnvelope(envelope + "\uFEFF"))
        assertTrue(looksLikeBackupEnvelope("\u00A0" + envelope))
        // Invisible prefixes do not turn an ordinary password into an envelope.
        assertFalse(looksLikeBackupEnvelope("\uFEFF" + """{"payload":"x"}"""))
        assertFalse(looksLikeBackupEnvelope("\u200B" + """p@ss{"word"}"""))
        assertFalse(looksLikeBackupEnvelope("\uFEFF correct horse battery staple"))
    }

    @Test
    fun `a tail truncated envelope still counts as an envelope`() {
        val envelope = """{"format":3,"version":55,"time":1,"payload":"abc"}"""
        assertTrue(looksLikeBackupEnvelope(envelope.dropLast(1)))
        assertTrue(looksLikeBackupEnvelope(envelope.dropLast(6)))
        assertTrue(looksLikeBackupEnvelope("\uFEFF" + envelope.dropLast(5)))
        // Without the envelope keys, or with a closing brace followed by
        // other text, the field keeps its text.
        assertFalse(looksLikeBackupEnvelope("""{"payload":"x"""))
        assertFalse(looksLikeBackupEnvelope("""{"quoted":"password"""))
        assertFalse(looksLikeBackupEnvelope("""p@ss{"word"""))
        assertFalse(looksLikeBackupEnvelope(envelope + " and more"))
        assertFalse(looksLikeBackupEnvelope("correct horse battery staple"))
    }

    @Test
    fun `an envelope typed into the password field moves to the backup box`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(valid)
        awaitCondition {
            activity.findViewById<View>(R.id.importStartBtn).visibility == View.VISIBLE &&
                activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                    .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", password.text.toString())
        val card = activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
        assertTrue(card.startsWith(activity.getString(R.string.import_backup_loaded)))
        assertTrue(snackbarTexts(activity).contains(activity.getString(R.string.import_backup_moved_note)))
    }

    @Test
    fun `a byte order mark prefixed envelope in the password field moves to the backup box`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText("\uFEFF" + valid)
        awaitLoaded(activity)
        assertEquals("", password.text.toString())
        assertTrue(snackbarTexts(activity).contains(activity.getString(R.string.import_backup_moved_note)))
    }

    @Test
    fun `a zero width space prefixed envelope in the password field moves to the backup box`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText("\u200B" + valid)
        awaitLoaded(activity)
        assertEquals("", password.text.toString())
    }

    @Test
    fun `a tail truncated envelope in the password field moves and is reported damaged`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val truncated = valid.dropLast(20)
        assertFalse(truncated.trimEnd().endsWith("}"))
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(truncated)
        awaitCondition {
            snackbarTexts(activity).contains(activity.getString(R.string.backup_damaged_or_incomplete))
        }
        assertEquals("", password.text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.importStartBtn).visibility)
    }

    @Test
    fun `an invalid envelope shaped password does not clear a loaded backup`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val card = activity.findViewById<TextView>(R.id.importPayloadTextView)
        password.setText(valid)
        awaitLoaded(activity)
        val loadedCard = card.text.toString()
        val details = activity.findViewById<TextView>(R.id.importPayloadDetails).text.toString()
        assertTrue(loadedCard.startsWith(activity.getString(R.string.import_backup_loaded)))

        password.setText("""{"payload":"x","time":1}""")
        awaitCondition {
            password.text.toString().isEmpty() &&
                snackbarTexts(activity).any {
                    it == activity.getString(R.string.backup_damaged_or_incomplete) ||
                        it == activity.getString(R.string.invalid_payload)
                }
        }
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("", password.text.toString())
        assertEquals(loadedCard, card.text.toString())
        assertEquals(details, activity.findViewById<TextView>(R.id.importPayloadDetails).text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.importPayloadDetailsToggle).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.importStartBtn).visibility)
        assertTrue(activity.findViewById<View>(R.id.importStartBtn).isEnabled)
    }

    @Test
    fun `a truncated pairing envelope with a nested object still counts as an envelope`() {
        val pairing = """{"external":{"name":"Ashigaru","version":"2.0.0"},"payload":"QUJD"}"""
        assertTrue(looksLikeBackupEnvelope(pairing.dropLast(1)))
        assertTrue(looksLikeBackupEnvelope(pairing.dropLast(6)))
        assertTrue(looksLikeBackupEnvelope("\uFEFF" + pairing.dropLast(1)))
        // A closed object followed by other text is not a truncated envelope.
        assertFalse(looksLikeBackupEnvelope(pairing + " and more"))
        assertFalse(looksLikeBackupEnvelope("""{"external":{"name":"Ashigaru"}} tail"""))
        // Braces inside strings do not close the object.
        assertTrue(looksLikeBackupEnvelope("""{"time":1,"payload":"a}b"""))
        assertFalse(looksLikeBackupEnvelope("""{"time":1,"payload":"a{b"} and more"""))
        // Password text with braces stays a password.
        assertFalse(looksLikeBackupEnvelope("""p@ss{"word"}!"""))
        assertFalse(looksLikeBackupEnvelope("""{"quoted":"password"} x"""))
    }

    @Test
    fun `a truncated pairing envelope in the password field moves and is reported damaged`() {
        val activity = launch()
        val truncated = pairingEnvelope().dropLast(1)
        assertFalse(truncated.endsWith("}"))
        assertTrue(truncated.contains("}"))
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(truncated)
        awaitCondition {
            snackbarTexts(activity).contains(activity.getString(R.string.backup_damaged_or_incomplete))
        }
        assertEquals("", password.text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.importStartBtn).visibility)
    }

    @Test
    fun `password text with a closing brace and trailing text stays in the password field`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val typed = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L) + " and more"
        password.setText(typed)
        ShadowLooper.idleMainLooper()
        assertEquals(typed, password.text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
    }

    @Test
    fun `a malformed pairing envelope from the password field does not replace a loaded backup`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val card = activity.findViewById<TextView>(R.id.importPayloadTextView)
        password.setText(valid)
        awaitLoaded(activity)
        val loadedCard = card.text.toString()
        val details = activity.findViewById<TextView>(R.id.importPayloadDetails).text.toString()

        password.setText("""{"external":true,"payload":"x"}""")
        awaitCondition {
            password.text.toString().isEmpty() &&
                snackbarTexts(activity).contains(activity.getString(R.string.backup_damaged_or_incomplete))
        }
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals(loadedCard, card.text.toString())
        assertEquals(details, activity.findViewById<TextView>(R.id.importPayloadDetails).text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.importStartBtn).visibility)
        assertTrue(activity.findViewById<View>(R.id.importStartBtn).isEnabled)
    }

    @Test
    fun `a real pairing envelope in the password field still loads`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(pairingEnvelope())
        awaitLoaded(activity)
        assertEquals("", password.text.toString())
        assertTrue(looksLikePairingCiphertext(JSONObject(pairingEnvelope())))
        assertFalse(looksLikePairingCiphertext(JSONObject("""{"external":true,"payload":"x"}""")))
    }

    @Test
    fun `a full size current backup pasted with the password paste icon moves to the backup box`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        assertTrue(backup.length > 5000)
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Sentinel BackUp", backup))
        val layout = activity.findViewById<com.google.android.material.textfield.TextInputLayout>(
            R.id.importPasswordInputLayout
        )
        layout.findViewById<View>(com.google.android.material.R.id.text_input_start_icon).performClick()
        val seen = awaitSeen(activity) {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", activity.findViewById<TextInputEditText>(R.id.importPasswordInput).text.toString())
        assertTrue(seen.contains(activity.getString(R.string.import_backup_moved_note)))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.importStartBtn).visibility)
    }

    @Test
    fun `a full size current backup placed in the password field moves to the backup box`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        assertTrue(backup.length > 5000)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(backup)
        val seen = awaitSeen(activity) {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", password.text.toString())
        assertTrue(seen.contains(activity.getString(R.string.import_backup_moved_note)))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a full size current backup still moves after the password is revealed`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        activity.findViewById<View>(com.google.android.material.R.id.text_input_end_icon).performClick()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(backup)
        val seen = awaitSeen(activity) {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a full size tail truncated backup in the password field moves and is reported damaged`() {
        val activity = launch()
        val truncated = largeCurrentBackup().dropLast(40)
        assertTrue(truncated.length > 5000)
        assertFalse(truncated.endsWith("}"))
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(truncated)
        val seen = awaitSeen(activity) {
            snackbarTexts(activity).contains(activity.getString(R.string.backup_damaged_or_incomplete))
        }
        assertTrue(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertFalse(seen.contains(activity.getString(R.string.import_backup_moved_note)))
        assertEquals("", password.text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.importStartBtn).visibility)
    }

    @Test
    fun `the same full size current backup loads with the Paste button`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Sentinel BackUp", backup))
        activity.findViewById<View>(R.id.importPastePayloadBtn).performClick()
        awaitLoaded(activity)
        assertTrue(
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .startsWith(activity.getString(R.string.import_backup_loaded))
        )
    }

    @Test
    fun `a full size current backup pasted with the system paste moves to the backup box`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        assertTrue(backup.length > 5000)
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText("typed password")
        assertTrue(password.onTextContextMenuItem(android.R.id.paste))
        val seen = awaitSeen(activity) {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", password.text.toString())
        assertTrue(seen.contains(activity.getString(R.string.import_backup_moved_note)))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a full size current backup pasted as plain text moves to the backup box`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.onTextContextMenuItem(android.R.id.pasteAsPlainText)
        val seen = awaitSeen(activity) {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `an oversized backup pasted with the password paste icon is reported too large`() {
        val activity = launch()
        val backup = oversizedBackup()
        assertTrue(backup.length > com.samourai.sentinel.util.ImportLimits.BACKUP_MAX_BYTES)
        setClipboard(backup)
        clickPasswordPasteIcon(activity)
        val tooLarge = importTooLargeMessage()
        val seen = awaitSeen(activity) { snackbarTexts(activity).contains(tooLarge) }
        assertTrue(seen.contains(tooLarge))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals("", activity.findViewById<TextInputEditText>(R.id.importPasswordInput).text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
    }

    @Test
    fun `an oversized backup pasted with the system paste is reported too large`() {
        val activity = launch()
        setClipboard(oversizedBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.onTextContextMenuItem(android.R.id.paste)
        val tooLarge = importTooLargeMessage()
        val seen = awaitSeen(activity) { snackbarTexts(activity).contains(tooLarge) }
        assertTrue(seen.contains(tooLarge))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals("", password.text.toString())
    }

    @Test
    fun `an oversized backup placed in the password field is reported too large`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(oversizedBackup())
        val tooLarge = importTooLargeMessage()
        val seen = awaitSeen(activity) { snackbarTexts(activity).contains(tooLarge) }
        assertTrue(seen.contains(tooLarge))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals("", password.text.toString())
    }

    @Test
    fun `a backup over the sensitive paste cap pasted with the password paste icon still moves`() {
        val activity = launch()
        val backup = backupOfAtLeast(1_200_000)
        assertTrue(backup.length > com.samourai.sentinel.util.ImportLimits.SENSITIVE_PASTE_MAX_CHARS)
        assertTrue(backup.length < com.samourai.sentinel.util.ImportLimits.BACKUP_MAX_BYTES)
        setClipboard(backup)
        clickPasswordPasteIcon(activity)
        val seen = awaitSeen(activity) {
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", activity.findViewById<TextInputEditText>(R.id.importPasswordInput).text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `large non backup text never sits in the password field or its saved state`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        assertFalse(password.isSaveEnabled)
        val large = "x".repeat(2_000_000)
        password.setText(large)
        ShadowLooper.idleMainLooper()
        assertTrue(password.text!!.length <= 5000)
        setClipboard(large)
        password.onTextContextMenuItem(android.R.id.paste)
        ShadowLooper.idleMainLooper()
        assertTrue(password.text!!.length <= 5000)
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())

        val state = android.os.Bundle()
        controller!!.saveInstanceState(state)
        val parcel = android.os.Parcel.obtain()
        state.writeToParcel(parcel, 0)
        val size = parcel.dataSize()
        parcel.recycle()
        assertTrue("saved state was $size bytes", size < 200_000)

        controller!!.recreate()
        val restored = controller!!.get()
        val restoredPassword = restored.findViewById<TextInputEditText>(R.id.importPasswordInput)
        assertTrue(restoredPassword.text!!.length <= 5000)
        assertFalse(restoredPassword.text.toString().contains("xxxxxxxxxx"))
    }

    @Test
    fun `large non backup text pasted with the password paste icon is still refused`() {
        val activity = launch()
        setClipboard("x".repeat(1_200_000))
        clickPasswordPasteIcon(activity)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("", activity.findViewById<TextInputEditText>(R.id.importPasswordInput).text.toString())
    }

    @Test
    fun `the password length cap survives revealing and hiding the password`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val eye = activity.findViewById<View>(com.google.android.material.R.id.text_input_end_icon)
        eye.performClick()
        password.setText("y".repeat(20_000))
        assertTrue(password.text!!.length <= 5000)
        eye.performClick()
        password.setText("y".repeat(20_000))
        assertTrue(password.text!!.length <= 5000)
        setClipboard(largeCurrentBackup())
        password.onTextContextMenuItem(android.R.id.paste)
        awaitLoaded(activity)
        assertEquals("", password.text.toString())
    }

    @Test
    fun `a password with braces or quotes is not rerouted`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val typed = "p@ss{\"word\"}"
        password.setText(typed)
        ShadowLooper.idleMainLooper()
        assertEquals(typed, password.text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.importStartBtn).visibility)
        assertTrue(snackbarTexts(activity).isEmpty())
    }

    @Test
    fun `an empty clipboard paste says so`() {
        val activity = launch()
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("empty", ""))
        activity.findViewById<View>(R.id.importPastePayloadBtn).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(
            listOf(activity.getString(R.string.import_clipboard_empty)),
            snackbarTexts(activity),
        )
    }

    @Test
    fun `a clip with no text counts as empty`() {
        val activity = launch()
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("empty", null))
        activity.findViewById<View>(R.id.importPastePayloadBtn).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(
            listOf(activity.getString(R.string.import_clipboard_empty)),
            snackbarTexts(activity),
        )
    }

    @Test
    fun `the guard logs nothing at runtime while rerouting`() {
        val lines = ArrayList<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                lines.add(message)
            }
        }
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        Timber.plant(tree)
        try {
            password.setText("\uFEFF" + valid)
            awaitLoaded(activity)
            assertEquals("", password.text.toString())
            password.setText(valid.dropLast(20))
            awaitCondition { password.text.toString().isEmpty() }
            password.setText("""{"payload":"x","time":1}""")
            awaitCondition { password.text.toString().isEmpty() }
            password.setText("p@ss{\"word\"}")
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            // Let the background validation of the refused candidates finish.
            Thread.sleep(500)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        } finally {
            Timber.uproot(tree)
        }
        assertEquals(emptyList<String>(), lines)
    }

    @Test
    fun `the guard helper logs nothing`() {
        val shape = source("app/src/main/java/com/samourai/sentinel/ui/settings/BackupEnvelopeShape.kt")
        assertFalse(shape.contains("Timber"))
        assertFalse(shape.contains("Log."))
        assertFalse(shape.contains("println"))
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/settings/ImportBackUpActivity.kt")
        val guard = activity.substringAfter("addTextChangedListener(afterTextChanged = {")
            .substringBefore("binding.importPastePayloadBtn.setOnClickListener")
        assertTrue(guard.contains("looksLikeBackupEnvelope(typed)"))
        assertFalse(guard.contains("Timber"))
        assertFalse(guard.contains("Log."))
        assertFalse(guard.contains("println"))
    }

    @Test
    fun `the password field filter judges only the inserted slice of the source`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val preFilter = password.filters.first()
        val backup = largeCurrentBackup()
        assertTrue(backup.length > 5000)
        val loaded = activity.getString(R.string.import_backup_loaded)

        // A backup slice inside a larger source buffer: only start until
        // end is inserted, so the slice is moved to the backup box.
        val prefix = "xx "
        val wrapper = prefix + backup + " yy"
        val kept = preFilter.filter(
            wrapper,
            prefix.length,
            prefix.length + backup.length,
            password.text,
            0,
            0,
        )
        assertEquals("", kept?.toString())
        awaitLoaded(activity)
        assertTrue(
            activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString().contains(loaded)
        )
        assertEquals("", password.text.toString())

        // A plain slice inside a source buffer that holds a backup: the
        // slice is not a backup, so the filter leaves it alone.
        val plain = "correct horse"
        val untouched = preFilter.filter(plain + backup, 0, plain.length, password.text, 0, 0)
        assertEquals(null, untouched)
        val middle = preFilter.filter(backup, 20, 23, password.text, 0, 0)
        assertEquals(null, middle)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("", password.text.toString())
    }

    @Test
    fun `a very large envelope shaped paste is reported too large without a full scan`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val huge = "  " + oversizedEnvelopeOf(10_000_000) + "\n"
        assertTrue(huge.length > 10_000_000)
        val tooLarge = importTooLargeMessage()

        // Shape check alone, on the inserted slice.
        var t = System.nanoTime()
        val shaped = looksLikeBackupEnvelope(huge.subSequence(0, huge.length))
        val shapeMs = (System.nanoTime() - t) / 1_000_000
        assertTrue(shaped)
        assertTrue("shape check took $shapeMs ms", shapeMs < 500)

        // System paste path through the field's filters.
        setClipboard(huge)
        t = System.nanoTime()
        password.onTextContextMenuItem(android.R.id.paste)
        val pasteMs = (System.nanoTime() - t) / 1_000_000
        var seen = awaitSeen(activity) { snackbarTexts(activity).contains(tooLarge) }
        assertTrue(seen.contains(tooLarge))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals("", password.text.toString())
        assertTrue("system paste took $pasteMs ms", pasteMs < 500)

        // Paste icon path.
        setClipboard(huge)
        t = System.nanoTime()
        clickPasswordPasteIcon(activity)
        val iconMs = (System.nanoTime() - t) / 1_000_000
        seen = awaitSeen(activity) { snackbarTexts(activity).contains(tooLarge) }
        assertTrue(seen.contains(tooLarge))
        assertEquals("", password.text.toString())
        assertTrue("paste icon took $iconMs ms", iconMs < 500)
    }

    @Test
    fun `oversized envelopes keep their shape in either key order and padded backups under the cap still load`() {
        val cap = com.samourai.sentinel.util.ImportLimits.BACKUP_MAX_BYTES
        // Markers first, payload last (current backup), tail truncated.
        assertTrue(looksLikeBackupEnvelope(oversizedEnvelopeOf(cap + 1000)))
        // Payload first, markers after it (pairing envelope).
        val payloadFirst = "{\"payload\":\"" + "QUJD".repeat(cap / 4 + 1000) +
            "\",\"version\":2,\"external\":true}"
        assertTrue(payloadFirst.length > cap)
        assertTrue(looksLikeBackupEnvelope(payloadFirst))
        // Large text that is not an envelope stays out.
        assertFalse(looksLikeBackupEnvelope("{" + "a".repeat(cap + 1000) + "}"))
        assertFalse(looksLikeBackupEnvelope("x" + oversizedEnvelopeOf(cap + 1000)))

        // Over the cap only because of surrounding whitespace: still loads.
        val activity = launch()
        val backup = largeCurrentBackup()
        val pad = " ".repeat(cap - backup.length + 10)
        val padded = pad + backup + pad
        assertTrue(padded.length > cap)
        assertTrue(backup.length < cap)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(padded)
        awaitLoaded(activity)
        assertEquals("", password.text.toString())
    }

    /** An envelope shaped string of about [chars] characters with no closing brace. */
    private fun oversizedEnvelopeOf(chars: Int): String {
        val sb = StringBuilder("{\"format\":3,\"version\":55,\"time\":1,\"payload\":\"")
        while (sb.length < chars) sb.append("QUJDRA")
        return sb.toString()
    }

    private fun setClipboard(text: String) {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Sentinel BackUp", text))
    }

    private fun clickPasswordPasteIcon(activity: ImportBackUpActivity) {
        val layout = activity.findViewById<com.google.android.material.textfield.TextInputLayout>(
            R.id.importPasswordInputLayout
        )
        layout.findViewById<View>(com.google.android.material.R.id.text_input_start_icon).performClick()
    }

    /** An envelope shaped backup longer than the backup intake cap. */
    private fun oversizedBackup(): String =
        backupOfAtLeast(com.samourai.sentinel.util.ImportLimits.BACKUP_MAX_BYTES + 12_974)

    /** A current format backup whose envelope is at least [minChars] characters. */
    private fun backupOfAtLeast(minChars: Int): String {
        var count = 200
        while (true) {
            val backup = currentBackupWithLabels(count)
            if (backup.length >= minChars) return backup
            count *= 2
        }
    }

    private fun currentBackupWithLabels(count: Int): String {
        val labels = org.json.JSONArray()
        for (i in 0 until count) {
            labels.put(JSONObject().put("addr", "bc1qexample" + i).put("label", "payment " + i))
        }
        val inner = JSONObject()
            .put("collections", org.json.JSONArray())
            .put("prefs", JSONObject().put("selectedCurrency", "USD"))
            .put("labels", labels)
            .toString()
        return BackupCodec.encrypt(inner, PASSWORD, 55, 1_700_000_000_000L)
    }

    /** A current format backup well over the 5000 character single line cap. */
    private fun largeCurrentBackup(): String {
        val labels = org.json.JSONArray()
        for (i in 0 until 200) {
            labels.put(JSONObject().put("addr", "bc1qexample" + i).put("label", "payment " + i))
        }
        val inner = JSONObject()
            .put("collections", org.json.JSONArray())
            .put("prefs", JSONObject().put("selectedCurrency", "USD"))
            .put("labels", labels)
            .toString()
        return BackupCodec.encrypt(inner, PASSWORD, 55, 1_700_000_000_000L)
    }

    /** Waits for [predicate] and returns every snackbar text seen meanwhile. */
    private fun awaitSeen(
        activity: ImportBackUpActivity,
        timeoutMs: Long = 10_000L,
        predicate: () -> Boolean,
    ): Set<String> {
        val seen = LinkedHashSet<String>()
        var met = false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            seen.addAll(snackbarTexts(activity))
            if (predicate()) {
                met = true
                break
            }
            Thread.sleep(20)
        }
        // A snackbar can dismiss itself while delayed tasks run, so a
        // condition that was met during the wait stays met.
        assertTrue("Timed out waiting for condition", met)
        return seen
    }

    private fun awaitLoaded(activity: ImportBackUpActivity) {
        awaitCondition {
            activity.findViewById<View>(R.id.importStartBtn).visibility == View.VISIBLE &&
                activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                    .contains(activity.getString(R.string.import_backup_loaded))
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

    private fun snackbarTexts(activity: ImportBackUpActivity): List<String> {
        val found = ArrayList<String>()
        fun walk(view: View) {
            if (view.id == R.id.mainText && view is TextView && view.isShown) {
                val text = view.text?.toString().orEmpty()
                if (text.isNotEmpty()) found.add(text)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
        return found
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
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

    private fun pairingEnvelope(): String {
        val encrypted = AESUtil.encrypt(
            """{"watch-only":[]}""",
            CharSequenceX("apple banana cherry"),
            AESUtil.DefaultPBKDF2Iterations,
        )
        return JSONObject()
            .put("external", JSONObject().put("name", "Ashigaru").put("version", "2.0.0"))
            .put("payload", encrypted)
            .toString()
    }

    companion object {
        private const val PASSWORD = "correct horse"
        private const val VALID_INNER = """{"collections":[],"prefs":{"selectedCurrency":"USD"}}"""
    }
}
