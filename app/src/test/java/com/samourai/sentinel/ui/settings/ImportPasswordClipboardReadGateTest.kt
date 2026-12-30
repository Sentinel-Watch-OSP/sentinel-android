package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.view.inputmethod.EditorInfo
import androidx.core.view.ContentInfoCompat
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowClipboardManager
import org.robolectric.shadows.ShadowLooper

/** Counts clipboard reads so a test can tell whether typing touched the clipboard. */
@Implements(ClipboardManager::class)
class CountingClipboardManager : ShadowClipboardManager() {
    @Implementation
    override fun getPrimaryClip(): ClipData? {
        reads++
        return super.getPrimaryClip()
    }

    @Implementation
    override fun hasPrimaryClip(): Boolean {
        reads++
        return super.hasPrimaryClip()
    }

    companion object {
        var reads = 0
    }
}

/**
 * L1: ordinary typing in the password field never reads the clipboard,
 * even while a complete backup is on it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [CountingClipboardManager::class])
class ImportPasswordClipboardReadGateTest {

    private lateinit var app: Application
    private var controller: ActivityController<ImportBackUpActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        val prefs = PrefsUtil(app)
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
    fun `typing an ordinary password never reads the clipboard`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        CountingClipboardManager.reads = 0
        for (c in "{correct horse battery \"staple\"") {
            connection.commitText(c.toString(), 1)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        }
        assertEquals("{correct horse battery \"staple\"", password.text.toString())
        assertEquals(0, CountingClipboardManager.reads)
    }

    @Test
    fun `short text dropped or inserted into the password field never reads the clipboard`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        CountingClipboardManager.reads = 0
        ViewCompat.performReceiveContent(
            password,
            ContentInfoCompat.Builder(ClipData.newPlainText("d", "{"), ContentInfoCompat.SOURCE_DRAG_AND_DROP).build(),
        )
        password.setText("")
        ViewCompat.performReceiveContent(
            password,
            ContentInfoCompat.Builder(ClipData.newPlainText("d", "\""), ContentInfoCompat.SOURCE_INPUT_METHOD).build(),
        )
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals(0, CountingClipboardManager.reads)
    }

    @Test
    fun `typing a 24 character alphanumeric password one by one never reads the clipboard`() {
        val activity = launch()
        setClipboard(largeCurrentBackup())
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        CountingClipboardManager.reads = 0
        val typed = "aB3dE5fG7hJ9kL1mN3pQ5rS7"
        for (c in typed) {
            connection.commitText(c.toString(), 1)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        }
        assertEquals(typed, password.text.toString())
        assertEquals(0, CountingClipboardManager.reads)
    }

    @Test
    fun `typing the start of the clipboard backup one by one never reads the clipboard`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        CountingClipboardManager.reads = 0
        for (c in backup.take(24)) {
            connection.commitText(c.toString(), 1)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        }
        assertEquals(backup.take(24), password.text.toString())
        assertEquals(0, CountingClipboardManager.reads)
    }

    @Test
    fun `a cut paste piece still reads the clipboard and recovers the backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        CountingClipboardManager.reads = 0
        connection.commitText(backup.take(5000), 1)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue(CountingClipboardManager.reads > 0)
        assertEquals("", password.text.toString())
    }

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

    private fun launch(): ImportBackUpActivity {
        val created = Robolectric.buildActivity(ImportBackUpActivity::class.java).setup()
        controller = created
        return created.get()
    }
}
