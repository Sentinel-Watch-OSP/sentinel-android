package com.samourai.sentinel.ui.whatsnew

import android.app.Application
import android.content.ClipDescription
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import org.robolectric.RuntimeEnvironment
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [24, 26, 34])
    fun `both buttons stay fully visible across screen sizes and font scales`() {
        data class Screen(val name: String, val width: Int, val height: Int, val dpi: Int)
        val screens = listOf(
            Screen("1080x2340", 1080, 2340, 440),
            Screen("1080x2340 landscape", 2340, 1080, 440),
            Screen("small phone", 640, 960, 320),
            Screen("small phone landscape", 960, 640, 320),
        )
        val failures = ArrayList<String>()
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            for (screen in screens) {
                for (scale in floatArrayOf(1.0f, 1.3f, 2.0f)) {
                    val density = screen.dpi / 160f
                    val widthDp = (screen.width / density).toInt()
                    val heightDp = (screen.height / density).toInt()
                    val orientation = if (screen.width > screen.height) "land" else "port"
                    RuntimeEnvironment.setQualifiers(
                        "w${widthDp}dp-h${heightDp}dp-${orientation}-${screen.dpi}dpi",
                    )
                    RuntimeEnvironment.setFontScale(scale)
                    val app = ApplicationProvider.getApplicationContext<Application>()
                    app.resources.displayMetrics.widthPixels = screen.width
                    app.resources.displayMetrics.heightPixels = screen.height
                    storeRememberReset(app)
                    val controller = Robolectric.buildActivity(WhatsNewHostActivity::class.java).setup()
                    val activity = controller.get()
                    try {
                        activity.resources.displayMetrics.widthPixels = screen.width
                        activity.resources.displayMetrics.heightPixels = screen.height
                        val dialog = WhatsNewDialog.newInstance(
                            version = "6.1.0-dojobay.3",
                            entries = WhatsNew.catalog(activity)
                                .entriesFor("6.1.0-dojobay.3").orEmpty(),
                            address = releaseNotesAddress("6.1.0-dojobay.3"),
                            secureWindow = false,
                        )
                        dialog.showNow(activity.supportFragmentManager, WhatsNewDialog.TAG)
                        idle(activity)
                        idle(activity)
                        val d = dialog.requireDialog()
                        val label = "${screen.name}, font ${scale}"
                        val root = d.findViewById<ViewGroup>(R.id.whats_new_root)
                        if (activity.resources.configuration.fontScale != scale) {
                            failures += "${label}: activity font scale was ${activity.resources.configuration.fontScale}"
                        }
                        val rects = ArrayList<Rect>()
                        for (id in listOf(R.id.whats_new_copy, R.id.whats_new_dismiss)) {
                            val button = d.findViewById<TextView>(id)
                            val name = activity.resources.getResourceEntryName(id)
                            val loc = IntArray(2)
                            button.getLocationOnScreen(loc)
                            val rect = Rect(loc[0], loc[1], loc[0] + button.width, loc[1] + button.height)
                            rects += rect
                            val visible = Rect()
                            val shownPart = button.getGlobalVisibleRect(visible)
                            val text = button.layout
                            val textFits = text != null &&
                                text.height <= button.height - button.compoundPaddingTop - button.compoundPaddingBottom + 1 &&
                                (0 until text.lineCount).all { line ->
                                    text.getEllipsisCount(line) == 0 &&
                                        text.getLineWidth(line) <= button.width - button.compoundPaddingLeft -
                                        button.compoundPaddingRight + 1
                                }
                            val insideRoot = isInsideAncestors(button)
                            if (button.visibility != View.VISIBLE || !button.isShown ||
                                button.width <= 0 || button.height < (32 * density).toInt() ||
                                !shownPart || visible.width() < button.width || visible.height() < button.height ||
                                rect.left < 0 || rect.top < 0 ||
                                rect.right > screen.width || rect.bottom > screen.height ||
                                !insideRoot || !textFits
                            ) {
                                failures += "${label}: ${name} rect=${rect} visible=${visible} " +
                                    "inside=${insideRoot} textFits=${textFits} " +
                                    "textHeight=${text?.height} root=${describe(root)}"
                            }
                        }
                        if (Rect.intersects(rects[0], rects[1])) {
                            failures += "${label}: buttons overlap: ${rects}"
                        }
                        val scroll = d.findViewById<View>(R.id.whats_new_entries_scroll)
                        val entriesList = d.findViewById<ViewGroup>(R.id.whats_new_entry_list)
                        if (entriesList.childCount != 6) {
                            failures += "${label}: expected six entries, got ${entriesList.childCount}"
                        }
                        if (scroll.height <= 0 || scroll.width <= 0) {
                            failures += label + ": entries scroll area has no size: " + describe(root)
                        }
                        if (scroll.parent !== root) {
                            failures += "${label}: entries are not in the dialog root"
                        }
                    } finally {
                        controller.close()
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(1.0f)
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun isInsideAncestors(view: View): Boolean {
        var child = view
        var top = 0
        var left = 0
        while (true) {
            val parent = child.parent as? View ?: return true
            top += child.top - (if (parent is android.widget.ScrollView) parent.scrollY else 0)
            left += child.left
            if (top < 0 || left < 0 || top + view.height > parent.height || left + view.width > parent.width) {
                return false
            }
            if (parent.id == R.id.whats_new_root) return true
            child = parent
        }
    }

    private fun describe(root: ViewGroup): String {
        val parts = ArrayList<String>()
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            parts += "${c.javaClass.simpleName}[${c.top}..${c.bottom}]"
        }
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        return "y=${loc[1]} h=${root.height} w=${root.width} " + parts.joinToString(" ")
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
