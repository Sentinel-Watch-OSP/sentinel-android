package com.samourai.sentinel.disguise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The launcher entries in the manifest: the old component name survives
 * as an alias, the real entry and the Tasks screens are not exported,
 * and only the two aliases carry MAIN/LAUNCHER.
 */
class DisguiseManifestTest {

    private val android = "http://schemas.android.com/apk/res/android"

    private fun file(relative: String): File =
        sequenceOf(File(relative), File(relative.removePrefix("app/"))).first { it.isFile }

    private val components: Map<String, Element> by lazy {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(file("app/src/main/AndroidManifest.xml"))
        val app = doc.getElementsByTagName("application").item(0) as Element
        val out = LinkedHashMap<String, Element>()
        val children = app.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            if (node.tagName == "activity" || node.tagName == "activity-alias") {
                out[node.getAttributeNS(android, "name")] = node
            }
        }
        out
    }

    private fun attr(name: String, attribute: String): String =
        components.getValue(name).getAttributeNS(android, attribute)

    private fun isLauncher(element: Element): Boolean {
        val categories = element.getElementsByTagName("category")
        return (0 until categories.length).any {
            (categories.item(it) as Element).getAttributeNS(android, "name") == "android.intent.category.LAUNCHER"
        }
    }

    @Test
    fun `the old launcher name is an enabled exported alias of the real entry`() {
        val alias = components.getValue(".ui.MainActivity")
        assertEquals("activity-alias", alias.tagName)
        assertEquals(".ui.EntryActivity", attr(".ui.MainActivity", "targetActivity"))
        assertEquals("true", attr(".ui.MainActivity", "enabled"))
        assertEquals("true", attr(".ui.MainActivity", "exported"))
        assertTrue(isLauncher(alias))
        // No overriding icon or label: it looks exactly as before.
        assertEquals("", attr(".ui.MainActivity", "icon"))
        assertEquals("", attr(".ui.MainActivity", "label"))
    }

    @Test
    fun `the real entry keeps the splash theme and is not exported`() {
        val entry = components.getValue(".ui.EntryActivity")
        assertEquals("activity", entry.tagName)
        assertEquals("false", attr(".ui.EntryActivity", "exported"))
        assertEquals("@style/AppTheme.Splash", attr(".ui.EntryActivity", "theme"))
        assertFalse(isLauncher(entry))
        // An alias must come after its target in the manifest.
        val names = components.keys.toList()
        assertTrue(names.indexOf(".ui.EntryActivity") < names.indexOf(".ui.MainActivity"))
        assertTrue(names.indexOf(".ui.tasks.TasksActivity") < names.indexOf(".StealthLauncher"))
    }

    @Test
    fun `the stealth alias is disabled by default and opens the Tasks screen`() {
        val alias = components.getValue(".StealthLauncher")
        assertEquals("activity-alias", alias.tagName)
        assertEquals(".ui.tasks.TasksActivity", attr(".StealthLauncher", "targetActivity"))
        assertEquals("false", attr(".StealthLauncher", "enabled"))
        assertEquals("true", attr(".StealthLauncher", "exported"))
        assertEquals("@string/tasks_app_name", attr(".StealthLauncher", "label"))
        assertEquals("@drawable/ic_tasks_icon", attr(".StealthLauncher", "icon"))
        assertTrue(isLauncher(alias))
    }

    @Test
    fun `the Tasks screen has its own task, a neutral theme and is not exported`() {
        val name = ".ui.tasks.TasksActivity"
        assertEquals("false", attr(name, "exported"))
        assertEquals("\${applicationId}.tasks", attr(name, "taskAffinity"))
        assertEquals("@style/Theme.Tasks", attr(name, "theme"))
        assertEquals("@string/tasks_app_name", attr(name, "label"))
        assertEquals("@drawable/ic_tasks_icon", attr(name, "icon"))
    }

    @Test
    fun `the neutral entry is labeled Tasks and is not exported`() {
        val name = ".ui.TasksEntryActivity"
        assertEquals("false", attr(name, "exported"))
        assertEquals("@style/Theme.TasksEntry", attr(name, "theme"))
        assertEquals("@string/tasks_app_name", attr(name, "label"))
        assertEquals("@drawable/ic_tasks_icon", attr(name, "icon"))
        // Default affinity: the hand-off lands in Sentinel's task, never the Tasks one.
        assertEquals("", attr(name, "taskAffinity"))
    }

    @Test
    fun `only the two aliases are launcher entries`() {
        val launchers = components.filterValues { isLauncher(it) }.keys
        assertEquals(setOf(".ui.MainActivity", ".StealthLauncher"), launchers)
    }

    @Test
    fun `the controller names the same components as the manifest`() {
        assertEquals("com.samourai.sentinel.ui.MainActivity", DisguiseController.MAIN_ENTRY)
        assertEquals("com.samourai.sentinel.StealthLauncher", DisguiseController.STEALTH_ENTRY)
        assertNotNull(components[".ui.MainActivity"])
        assertNotNull(components[".StealthLauncher"])
    }

    @Test
    fun `Tasks strings and themes name nothing of the wallet`() {
        val files = listOf(
            "app/src/main/res/values/strings_tasks.xml",
            "app/src/main/res/values/colors_tasks.xml",
            "app/src/main/res/values-night/colors_tasks.xml",
        )
        for (path in files) {
            val text = file(path).readText()
                .replace(Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL)), "")
                .lowercase()
            for (word in listOf("sentinel", "samourai", "wallet", "bitcoin")) {
                assertFalse("$word in $path", word in text)
            }
        }
        val styles = file("app/src/main/res/values/styles_tasks.xml").readText()
        assertTrue(styles.contains("""<style name="Base.Theme.Tasks" parent="Theme.MaterialComponents.DayNight.NoActionBar">"""))
    }

    @Test
    fun `Android 12 and later use the generic tasks splash icon`() {
        val v31 = file("app/src/main/res/values-v31/styles_tasks.xml").readText()
        assertEquals(2, Regex("""android:windowSplashScreenAnimatedIcon">@drawable/ic_tasks_icon_foreground""").findAll(v31).count())
    }
}
