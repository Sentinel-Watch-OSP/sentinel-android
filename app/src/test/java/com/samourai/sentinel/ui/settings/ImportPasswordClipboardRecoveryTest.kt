package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.core.view.ContentInfoCompat
import androidx.core.view.OnReceiveContentListener
import androidx.core.view.ViewCompat
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputEditText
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import android.content.Context
import org.robolectric.Shadows.shadowOf

/**
 * A backup cut by the password field, or split by a keyboard paste, is
 * replaced by the whole backup still on the clipboard. A backup that is
 * truncated on the clipboard itself is still reported damaged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportPasswordClipboardRecoveryTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private var controller: ActivityController<ImportBackUpActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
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
    }

    @Test
    fun `a cut prefix of the clipboard backup is replaced by the whole clipboard backup`() {
        val backup = largeCurrentBackup()
        assertTrue(backup.length > 5000)
        val cut = backup.take(5000)
        assertFalse(isCompleteBackupEnvelope(cut))
        assertEquals(backup, clipboardBackupForPasswordCandidate(cut, backup))
        assertNull(clipboardBackupForPasswordCandidate(backup, backup))
        assertNull(clipboardBackupForPasswordCandidate(cut, cut))
        assertNull(clipboardBackupForPasswordCandidate("correct horse battery staple", backup))
    }

    @Test
    fun `a keyboard chunk from inside the clipboard backup is replaced by the whole backup`() {
        val backup = largeCurrentBackup()
        val chunk = backup.substring(200, 900)
        assertEquals(backup, clipboardBackupForPasswordCandidate(chunk, backup))
    }

    @Test
    fun `the password paste icon loads the clipboard backup when the icon read is a cut prefix`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        // The icon path reroutes what it read. A cut read is recovered
        // from the clipboard inside the reroute.
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(backup.take(5000))
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertTrue(seen.contains(activity.getString(R.string.import_backup_moved_note)))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a keyboard paste cut to 5000 characters loads the whole clipboard backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(5000), 1)
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a keyboard paste split into chunks loads the whole clipboard backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        var offset = 0
        val chunk = 800
        while (offset < backup.length) {
            val end = minOf(backup.length, offset + chunk)
            connection.commitText(backup.substring(offset, end), 1)
            offset = end
        }
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `the password paste icon still loads a full clipboard backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val layout = activity.findViewById<com.google.android.material.textfield.TextInputLayout>(
            R.id.importPasswordInputLayout
        )
        layout.findViewById<View>(com.google.android.material.R.id.text_input_start_icon).performClick()
        val seen = awaitSeen(activity) { loaded(activity) }
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals("", activity.findViewById<TextInputEditText>(R.id.importPasswordInput).text.toString())
    }

    @Test
    fun `a backup that is truncated on the clipboard itself is still reported damaged`() {
        val activity = launch()
        val truncated = largeCurrentBackup().dropLast(40)
        assertFalse(truncated.trimEnd().endsWith("}"))
        setClipboard(truncated)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(truncated.take(5000))
        val damaged = activity.getString(R.string.backup_damaged_or_incomplete)
        val seen = awaitSeen(activity) { snackbarTexts(activity).contains(damaged) }
        assertTrue(seen.contains(damaged))
        assertFalse(loaded(activity))
    }

    @Test
    fun `rerouting from the password field hides the soft keyboard`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.requestFocus()
        val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(password, 0)
        assertTrue(shadowOf(imm).isSoftInputVisible)
        password.setText(backup.take(5000))
        awaitSeen(activity) { loaded(activity) }
        assertFalse(shadowOf(imm).isSoftInputVisible)
    }


    // M1: typing is never treated as a cut paste.

    @Test
    fun `typing a password that starts with an opening brace keeps the typed text`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText("{", 1)
        idle()
        assertEquals("{", password.text.toString())
        for (c in "abc123") {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals("{abc123", password.text.toString())
        assertFalse(loaded(activity))
        assertFalse(snackbarTexts(activity).contains(activity.getString(R.string.import_backup_moved_note)))
    }

    @Test
    fun `typing a short brace prefix of the clipboard backup keeps the typed text`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        val typed = backup.take(6)
        for (c in typed) {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals(typed, password.text.toString())
        assertFalse(loaded(activity))
    }

    @Test
    fun `a prefix shorter than a paste piece is not recovered from the clipboard`() {
        val backup = largeCurrentBackup()
        assertNull(clipboardBackupForPasswordCandidate("{", backup))
        assertNull(clipboardBackupForPasswordCandidate(backup.take(BACKUP_PASTE_PIECE_MIN_CHARS - 1), backup))
        assertEquals(backup, clipboardBackupForPasswordCandidate(backup.take(BACKUP_PASTE_PIECE_MIN_CHARS), backup))
        assertFalse(mayBeCutBackupPastePiece("{"))
        assertFalse(mayBeCutBackupPastePiece("\""))
        assertFalse(mayBeCutBackupPastePiece("{abc123"))
        assertFalse(mayBeCutBackupPastePiece("correct horse battery staple"))
        assertTrue(mayBeCutBackupPastePiece(backup.take(5000)))
        assertTrue(mayBeCutBackupPastePiece(backup.substring(200, 900)))
    }

    // M2: only paste sources with a substantial piece are recovered.

    @Test
    fun `drag and drop of a brace into the password field is not swapped for the clipboard backup`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        receive(password, "{", ContentInfoCompat.SOURCE_DRAG_AND_DROP)
        idle()
        assertEquals("{", password.text.toString())
        assertFalse(loaded(activity))
    }

    @Test
    fun `keyboard content insertion of a single quote is not swapped for the clipboard backup`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        // The listener hands a single quote back unchanged. Whether the
        // field then inserts it is up to the platform, so the check is
        // that the quote was not consumed and the backup was not loaded.
        val quote = content("\"", ContentInfoCompat.SOURCE_INPUT_METHOD)
        val rest = receiveContentListener(password)!!.onReceiveContent(password, quote)
        assertTrue(rest === quote)
        ViewCompat.performReceiveContent(password, quote)
        idle()
        assertFalse(loaded(activity))
        assertFalse(snackbarTexts(activity).contains(activity.getString(R.string.import_backup_moved_note)))
        val connection = password.onCreateInputConnection(EditorInfo())!!
        password.setText("")
        connection.commitText("\"", 1)
        idle()
        assertEquals("\"", password.text.toString())
    }

    @Test
    fun `a clipboard paste of a short brace through receive content is not swapped for the clipboard backup`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        receive(password, "{", ContentInfoCompat.SOURCE_CLIPBOARD)
        idle()
        assertEquals("{", password.text.toString())
        assertFalse(loaded(activity))
    }

    @Test
    fun `drag and drop of a cut backup piece is left to the field and not swapped by the listener`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val listener = receiveContentListener(password)
        assertTrue(listener != null)
        val payload = content(backup.substring(200, 900), ContentInfoCompat.SOURCE_DRAG_AND_DROP)
        val rest = listener!!.onReceiveContent(password, payload)
        assertTrue(rest === payload)
    }

    // I1: the receive content listener itself recovers a cut clipboard paste.

    @Test
    fun `the receive content listener recovers a cut clipboard paste before the field inserts it`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val listener = receiveContentListener(password)
        assertTrue("No receive content listener is set on the password field", listener != null)
        val rest = listener!!.onReceiveContent(
            password,
            content(backup.take(5000), ContentInfoCompat.SOURCE_CLIPBOARD),
        )
        // Null means the listener handled the paste itself. If it handed
        // the payload back, the field would insert the cut text.
        assertNull(rest)
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `long press paste of a cut clipboard backup through receive content loads the whole backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        receive(password, backup.take(5000), ContentInfoCompat.SOURCE_CLIPBOARD)
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    // L2: trailing chunks of a split paste do not stay in the field.

    @Test
    fun `a late short tail of a split paste does not stay in the password field`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        var offset = 0
        val chunk = 800
        val tailStart = backup.length - 3
        while (offset < tailStart) {
            val end = minOf(tailStart, offset + chunk)
            connection.commitText(backup.substring(offset, end), 1)
            offset = end
        }
        // The posted move runs before the tail arrives.
        awaitSeen(activity) { loaded(activity) }
        connection.commitText(backup.substring(tailStart), 1)
        idle()
        assertEquals("", password.text.toString())
        assertTrue(loaded(activity))
    }

    @Test
    fun `a tail that arrives before the posted move does not stay in the password field`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.dropLast(3), 1)
        connection.commitText(backup.takeLast(3), 1)
        awaitSeen(activity) { loaded(activity) }
        idle()
        assertEquals("", password.text.toString())
    }

    @Test
    fun `an inner chunk pasted as one chunk and followed by a short tail leaves no trailing characters`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        // Take 20 letters or digits in a row from inside the payload, so
        // the chunk never holds a random Base64 symbol or escape.
        val payloadStart = backup.indexOf("\"payload\":\"") + "\"payload\":\"".length
        val run = Regex("[A-Za-z0-9]{25,}").find(backup, payloadStart)!!
        val chunk = run.value.substring(5, 25)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        // A split keyboard paste delivers multi-character chunks.
        connection.commitText(chunk, 1)
        idle()
        val chunkEnd = run.range.first + 25
        connection.commitText(backup.substring(chunkEnd, chunkEnd + 3), 1)
        awaitSeen(activity) { loaded(activity) }
        idle()
        assertEquals("", password.text.toString())
    }

    @Test
    fun `the password typed after a recovered paste stays in the password field`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(5000), 1)
        awaitSeen(activity) { loaded(activity) }
        for (c in "correct horse") {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals("correct horse", password.text.toString())
    }

    @Test
    fun `a later chunk continues the piece that moved the backup`() {
        val backup = largeCurrentBackup()
        assertTrue(continuesBackupPiece(backup, backup.substring(0, 800), backup.substring(800, 803)))
        assertFalse(continuesBackupPiece(backup, backup.substring(0, 800), "zz"))
        assertFalse(continuesBackupPiece(backup, "", "a"))
    }

    // I2: a truncated envelope that ends at a closed nested object is not complete.

    @Test
    fun `a truncated envelope ending at a closed nested object is not complete`() {
        val complete = """{"external":{"name":"Ashigaru","version":"2.0.0"},"payload":"QUJD"}"""
        assertTrue(isCompleteBackupEnvelope(complete))
        val truncatedAtNested = """{"payload":"QUJD","external":{"name":"Ashigaru","version":"2.0.0"}"""
        assertTrue(truncatedAtNested.endsWith("}"))
        assertTrue(looksLikeBackupEnvelope(truncatedAtNested))
        assertFalse(isCompleteBackupEnvelope(truncatedAtNested))
        assertNull(clipboardBackupForPasswordCandidate(truncatedAtNested.take(30), truncatedAtNested))
        val current = largeCurrentBackup()
        assertTrue(isCompleteBackupEnvelope(current))
        assertFalse(isCompleteBackupEnvelope(current.dropLast(1)))
    }

    // I3: URI backed received content is not coerced.

    @Test
    fun `a clipboard paste backed only by a content URI is left to the field`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val listener = receiveContentListener(password)!!
        val clip = ClipData.newUri(activity.contentResolver, "uri", android.net.Uri.parse("content://example.invalid/backup"))
        val payload = ContentInfoCompat.Builder(clip, ContentInfoCompat.SOURCE_CLIPBOARD).build()
        val rest = listener.onReceiveContent(password, payload)
        assertTrue(rest === payload)
        idle()
        assertFalse(loaded(activity))
    }


    // R1: typing right after a recovered paste never loses characters.

    @Test
    fun `typing the next backup characters one by one right after a cut prefix reroute keeps them`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(5000), 1)
        awaitSeen(activity) { loaded(activity) }
        val typed = backup.substring(5000, 5004) + "Secret9"
        for (c in typed) {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals(typed, password.text.toString())
    }

    @Test
    fun `typing the next backup character right after a cut prefix reroute keeps it`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(5000), 1)
        awaitSeen(activity) { loaded(activity) }
        connection.commitText(backup.substring(5000, 5001), 1)
        idle()
        assertEquals(backup.substring(5000, 5001), password.text.toString())
    }

    @Test
    fun `typing the next backup characters one by one after an inner chunk reroute keeps them`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.substring(200, 900), 1)
        awaitSeen(activity) { loaded(activity) }
        val typed = backup.substring(900, 904) + "Qw7"
        for (c in typed) {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals(typed, password.text.toString())
    }

    @Test
    fun `a multi character tail inside the burst is dropped and after the burst is kept`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.dropLast(3), 1)
        idle()
        clockMs += BACKUP_PASTE_BURST_MS - 1
        connection.commitText(backup.takeLast(3), 1)
        awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())

        val second = launchSecond()
        val password2 = second.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection2 = password2.onCreateInputConnection(EditorInfo())!!
        connection2.commitText(backup.dropLast(3), 1)
        idle()
        clockMs += BACKUP_PASTE_BURST_MS + 1
        connection2.commitText(backup.takeLast(3), 1)
        idle()
        assertEquals(backup.takeLast(3), password2.text.toString())
    }

    // R2: accumulated single keystrokes never trigger recovery.

    @Test
    fun `typing the first 20 characters of the clipboard backup one by one keeps them`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        val typed = backup.take(20)
        for (c in typed) {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals(typed, password.text.toString())
        assertFalse(loaded(activity))
    }

    @Test
    fun `typing a 16 character run from inside the clipboard backup one by one keeps it`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val payloadStart = backup.indexOf("\"payload\":\"") + "\"payload\":\"".length
        val run = Regex("[A-Za-z0-9]{25,}").find(backup, payloadStart)!!
        val typed = run.value.substring(5, 21)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        for (c in typed) {
            connection.commitText(c.toString(), 1)
            idle()
        }
        assertEquals(typed, password.text.toString())
        assertFalse(loaded(activity))
    }

    // R4: drag and drop is not swapped even after the field inserts it.

    @Test
    fun `drag and drop of a substantial backup piece stays in the field`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val dragged = backup.substring(200, 240)
        receive(password, dragged, ContentInfoCompat.SOURCE_DRAG_AND_DROP)
        idle()
        assertEquals(dragged, password.text.toString())
        assertFalse(loaded(activity))
    }

    @Test
    fun `a clipboard paste after a drag and drop is still recovered`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        receive(password, backup.substring(200, 240), ContentInfoCompat.SOURCE_DRAG_AND_DROP)
        idle()
        password.setText("")
        idle()
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(5000), 1)
        awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
    }

    // R5: the remembered backup is released when the screen stops.

    private fun rememberedBackup(activity: ImportBackUpActivity): String? {
        val f = ImportBackUpActivity::class.java.getDeclaredField("recoveredBackupPaste").apply { isAccessible = true }
        return f.get(activity) as String?
    }

    @Test
    fun `stopping and destroying the screen clears the remembered backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(backup.take(5000))
        awaitSeen(activity) { loaded(activity) }
        assertTrue(rememberedBackup(activity) != null)
        controller!!.pause().stop()
        assertNull(rememberedBackup(activity))
        controller!!.destroy()
        controller = null
        assertNull(rememberedBackup(activity))
    }

    // R6: the 16 character boundary.

    @Test
    fun `a pasted prefix of 15 characters is not recovered and 16 characters is recovered`() {
        val backup = largeCurrentBackup()
        assertEquals(16, BACKUP_PASTE_PIECE_MIN_CHARS)
        assertFalse(mayBeCutBackupPastePiece(backup.take(15)))
        assertTrue(mayBeCutBackupPastePiece(backup.take(16)))
        assertNull(clipboardBackupForPasswordCandidate(backup.take(15), backup))
        assertEquals(backup, clipboardBackupForPasswordCandidate(backup.take(16), backup))

        val activity = launch()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(15), 1)
        idle()
        assertEquals(backup.take(15), password.text.toString())
        assertFalse(loaded(activity))
        password.setText("")
        idle()
        connection.commitText(backup.take(16), 1)
        awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
    }

    private fun launchSecond(): ImportBackUpActivity {
        controller?.pause()?.stop()?.destroy()
        return launch()
    }

    private fun idle() {
        repeat(3) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            Thread.sleep(20)
        }
    }

    private fun content(text: String, source: Int): ContentInfoCompat =
        ContentInfoCompat.Builder(ClipData.newPlainText("paste", text), source).build()

    private fun receive(view: View, text: String, source: Int) {
        ViewCompat.performReceiveContent(view, content(text, source))
    }

    /** The listener registered on the password field, found through the view's listener info. */
    private fun receiveContentListener(view: View): OnReceiveContentListener? {
        val infoField = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }
        val info = infoField.get(view) ?: return null
        val listenerField = info.javaClass.getDeclaredField("mOnReceiveContentListener").apply { isAccessible = true }
        val adapter = listenerField.get(info) ?: return null
        val jetpack = adapter.javaClass.getDeclaredField("mJetpackListener").apply { isAccessible = true }
        return jetpack.get(adapter) as? OnReceiveContentListener
    }

    private fun loaded(activity: ImportBackUpActivity): Boolean =
        activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
            .contains(activity.getString(R.string.import_backup_loaded))

    private fun setClipboard(text: String) {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Sentinel BackUp", text))
    }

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
        return BackupCodec.encrypt(inner, "correct horse", 55, 1_700_000_000_000L)
    }

    /** Manual monotonic clock, so the split paste burst window is deterministic. */
    private var clockMs = 10_000L

    private fun launch(): ImportBackUpActivity {
        val created = Robolectric.buildActivity(ImportBackUpActivity::class.java).setup()
        controller = created
        clockMs = 10_000L
        created.get().monotonicClockMs = { clockMs }
        return created.get()
    }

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
        assertTrue("Timed out waiting for condition, saw " + seen, met)
        return seen
    }

    private fun snackbarTexts(activity: ImportBackUpActivity): List<String> {
        val found = ArrayList<String>()
        fun walk(view: View) {
            if (view.id == R.id.mainText && view is TextView && view.isShown) {
                val text = view.text?.toString().orEmpty()
                if (text.isNotEmpty()) found.add(text)
            }
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
        return found
    }
}
