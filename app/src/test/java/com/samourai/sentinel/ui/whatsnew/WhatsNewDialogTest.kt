package com.samourai.sentinel.ui.whatsnew

import android.app.Application
import android.content.ClipDescription
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.drawable.toBitmap
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * #772: the popup's own behavior. Home's offer path is covered with the
 * same presenter the activity calls, on a plain host, so the wallet
 * screens do not have to boot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WhatsNewDialogTest {

    private val activities = LiveActivities()

    private val entries = listOf(
        "Send can pay more than one destination.",
        "The review names where a payment goes.",
        "A used address offers a fresh one.",
    )

    @After
    fun closeActivities() {
        activities.closeAll()
    }

    @Test
    fun `an upgrade shows the installed notes once and back dismisses them`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        show(activity, store, seenVersion = "1.0.0")
        val dialog = shown(activity)
        val texts = readingOrder(dialog.requireDialog().findViewById(R.id.whats_new_root))
        assertEquals("What's new", texts[0])
        assertEquals(entries, texts.drop(1).take(entries.size))
        assertTrue(texts.any { it.contains("Sentinel does not open it") })
        assertTrue(texts.any { it == releaseNotesAddress("1.2.0") })
        assertEquals("Copy address", texts[texts.size - 2])
        assertEquals("Got it", texts.last())
        val logo = dialog.requireDialog().findViewById<View>(R.id.whats_new_logo)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, logo.importantForAccessibility)
        assertTrue(dialog.isCancelable)

        dialog.requireDialog().onBackPressed()
        idle(activity)
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals("1.2.0", store.seenVersion())

        show(activity, store, seenVersion = null)
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [24, 26, 34])
    fun `the logo is the current round Sentinel icon and draws as a circle`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        show(activity, store)
        val logo = shown(activity).requireDialog().findViewById<ImageView>(R.id.whats_new_logo)
        val drawable = logo.drawable
        assertNotNull(drawable)
        assertEquals(
            activity.resources.getResourceEntryName(R.drawable.ic_whats_new_logo),
            activity.resources.getResourceEntryName(
                shadowOf(drawable).createdFromResId,
            ),
        )

        val layout = source(
            "app/src/main/res/layout/dialog_whats_new.xml",
            "src/main/res/layout/dialog_whats_new.xml",
        )
        assertTrue(layout.contains("@drawable/ic_whats_new_logo"))
        assertFalse(layout.contains("ic_sentinel_splash_logo"))

        val bitmap = drawable.toBitmap(width = 96, height = 96)
        // A circle leaves the four corners clear and is opaque just inside the middle of each edge.
        listOf(1 to 1, 94 to 1, 1 to 94, 94 to 94).forEach { (x, y) ->
            assertEquals("corner ($x, $y) should be transparent", 0, Color.alpha(bitmap.getPixel(x, y)))
        }
        listOf(48 to 8, 48 to 87, 8 to 48, 87 to 48).forEach { (x, y) ->
            assertTrue("edge ($x, $y) should be opaque", Color.alpha(bitmap.getPixel(x, y)) > 200)
        }
        assertTrue(Color.alpha(bitmap.getPixel(48, 48)) > 200)
    }

    @Test
    fun `got it stores the version and copy does not`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        show(activity, store)
        val dialog = shown(activity)
        dialog.requireDialog().findViewById<View>(R.id.whats_new_copy).performClick()
        idle(activity)
        assertNull(store.seenVersion())
        assertNotNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = clipboard.primaryClip
        assertEquals(releaseNotesAddress("1.2.0"), clip?.getItemAt(0)?.text?.toString())
        assertEquals(true, clip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertNull(org.robolectric.Shadows.shadowOf(activity).nextStartedActivity)
        assertFalse(whatsNewClip("Release notes", "https://example.invalid", sdkInt = 32)
            .description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)

        dialog.requireDialog().findViewById<View>(R.id.whats_new_dismiss).performClick()
        idle(activity)
        assertEquals("1.2.0", store.seenVersion())
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `a fresh install stores the version and shows nothing even if notes exist`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        val catalog = catalog()
        present(activity, store, catalog, InstallKind.FRESH, blockingDialog = true)
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals("1.2.0", store.seenVersion())

        // A new store reads the same file, including after process death.
        present(activity, WhatsNewStore(activity), catalog, InstallKind.FRESH)
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `a bug fix upgrade stores the version and shows nothing`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        present(
            activity,
            store,
            WhatsNewCatalog.parse("""{"versions":[]}"""),
            InstallKind.UPGRADE,
        )
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals("1.2.0", store.seenVersion())
    }

    @Test
    fun `pairing or another dialog holds the notes and does not store them`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        Blocker().showNow(activity.supportFragmentManager, "pairing")
        present(
            activity,
            store,
            catalog(),
            InstallKind.UPGRADE,
            blockingDialog = hasBlockingDialog(activity.supportFragmentManager.fragments),
        )
        assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(store.seenVersion())
        assertNotNull(activity.supportFragmentManager.findFragmentByTag("pairing"))
    }

    @Test
    fun `the disguise and the lock screen never build the dialog`() {
        val activity = host()
        listOf(WhatsNewSurface.DISGUISE, WhatsNewSurface.LOCK, WhatsNewSurface.MIGRATION).forEach { surface ->
            val store = WhatsNewStore(activity)
            storeRememberReset(activity)
            WhatsNew.present(
                fragmentManager = activity.supportFragmentManager,
                installedVersion = "1.2.0",
                installKind = InstallKind.UPGRADE,
                surface = surface,
                sessionUnlocked = surface == WhatsNewSurface.DISGUISE,
                blockingDialog = false,
                catalog = catalog(),
                store = store,
                secureWindow = false,
            )
            assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
            assertNull(store.seenVersion())
        }
    }

    @Test
    fun `hide as tasks keeps the dialog window out of screenshots`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        show(activity, store, secureWindow = true)
        val flags = shown(activity).requireDialog().window!!.attributes.flags
        assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
    }

    @Test
    fun `the stored flag is only a version and outlives a wipe of the wallet prefs`() {
        val activity = host()
        val store = WhatsNewStore(activity)
        assertFalse(store.remember("xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQLYvB"))
        assertFalse(store.remember("wallet-id 123"))
        assertNull(store.seenVersion())
        assertTrue(store.remember("5.1.3-dojobay.12"))
        assertEquals("5.1.3-dojobay.12", WhatsNewStore(activity).seenVersion())

        val wallet = activity.getSharedPreferences(
            "${activity.packageName}_preferences",
            Context.MODE_PRIVATE,
        )
        wallet.edit().putString("streetMode", "true").commit()
        wallet.edit().clear().commit()
        assertEquals("5.1.3-dojobay.12", WhatsNewStore(activity).seenVersion())

        val notice = activity.getSharedPreferences(WhatsNewStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals(setOf(WhatsNewStore.KEY_SEEN_VERSION), notice.all.keys)
        assertEquals("5.1.3-dojobay.12", notice.all[WhatsNewStore.KEY_SEEN_VERSION])
    }

    private fun source(vararg relative: String): String {
        val file = relative.map { File(it) }.firstOrNull { it.isFile }
            ?: error("source not found from ${File(".").absolutePath}: ${relative.toList()}")
        return file.readText()
    }

    private fun host(): WhatsNewHostActivity {
        return activities.track(Robolectric.buildActivity(WhatsNewHostActivity::class.java))
            .setup()
            .get()
    }

    private fun catalog(): WhatsNewCatalog = WhatsNewCatalog.parse(
        """
        {"versions":[{"version":"1.2.0","entries":[
          "Send can pay more than one destination.",
          "The review names where a payment goes.",
          "A used address offers a fresh one."
        ]}]}
        """.trimIndent()
    )

    private fun show(
        activity: FragmentActivity,
        store: WhatsNewStore,
        seenVersion: String? = null,
        secureWindow: Boolean = false,
    ) {
        if (seenVersion != null) store.remember(seenVersion)
        present(activity, store, catalog(), InstallKind.UPGRADE, secureWindow = secureWindow)
        idle(activity)
    }

    private fun present(
        activity: FragmentActivity,
        store: WhatsNewStore,
        catalog: WhatsNewCatalog,
        installKind: InstallKind,
        blockingDialog: Boolean = false,
        secureWindow: Boolean = false,
    ) {
        WhatsNew.present(
            fragmentManager = activity.supportFragmentManager,
            installedVersion = "1.2.0",
            installKind = installKind,
            surface = WhatsNewSurface.HOME,
            sessionUnlocked = true,
            blockingDialog = blockingDialog,
            catalog = catalog,
            store = store,
            secureWindow = secureWindow,
        )
        idle(activity)
    }

    private fun shown(activity: FragmentActivity): WhatsNewDialog {
        val dialog = activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as WhatsNewDialog?
        assertNotNull(dialog)
        return dialog!!
    }

    private fun idle(activity: FragmentActivity) {
        shadowOf(Looper.getMainLooper()).idle()
        activity.supportFragmentManager.executePendingTransactions()
    }

    private fun storeRememberReset(activity: Context) {
        activity.getSharedPreferences(WhatsNewStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun readingOrder(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(view: View) {
            if (view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return
            if (view is TextView &&
                view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO &&
                !view.text.isNullOrBlank()
            ) {
                val shown = view.text.toString().removePrefix("\u2022 ").trim()
                out.add(shown)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
        return out
    }
}

class WhatsNewHostActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.AppThemeV3)
        super.onCreate(savedInstanceState)
    }
}

/** Stands in for the pairing sheet or any other blocking dialog. */
class Blocker : DialogFragment()
