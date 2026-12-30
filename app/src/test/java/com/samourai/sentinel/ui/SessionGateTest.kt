package com.samourai.sentinel.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #300. A fresh process has not been admitted, so a restored activity
 * must bounce to the lock before it reads payloads (#289, #291).
 * Once EntryActivity.navigate() has admitted the process, screens run.
 *
 * The activity itself is not JVM-constructible. The decision is, and
 * the source pin goes red if a SentinelActivity subclass goes back to
 * overriding onCreate (which would run before the gate, or fail to
 * compile against the final method and be "fixed" by deleting it).
 *
 * #694: every activity in the manifest is covered. A new AppCompatActivity
 * (the explorer used to be one) cannot skip the gate unnoticed.
 */
class SessionGateTest {

    @Test
    fun `an unadmitted process bounces`() {
        assertTrue(shouldBounceUnadmittedSession(sessionAdmitted = false))
    }

    @Test
    fun `an admitted process does not bounce`() {
        assertFalse(shouldBounceUnadmittedSession(sessionAdmitted = true))
    }

    @Test
    fun `the gate is final and admit happens only in navigate`() {
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/SentinelActivity.kt")
        assertTrue(activity.contains("final override fun onCreate(savedInstanceState: Bundle?)"))
        assertTrue(activity.contains("shouldBounceUnadmittedSession(accessFactory.isSessionAdmitted)"))
        assertTrue(activity.contains("protected open fun onCreateAdmitted(savedInstanceState: Bundle?)"))
        val navigate = source("app/src/main/java/com/samourai/sentinel/ui/EntryActivity.kt")
        val start = navigate.indexOf("private fun navigate()")
        val body = navigate.substring(start, navigate.indexOf("private fun checkMigration()"))
        assertTrue(body.contains("accessFactory.admitSession()"))
        val factory = source("app/src/main/java/com/samourai/sentinel/core/access/AccessFactory.java")
        assertTrue(factory.contains("public void admitSession()"))
        assertTrue(factory.contains("public boolean isSessionAdmitted()"))
    }

    @Test
    fun `every SentinelActivity subclass waits for onCreateAdmitted`() {
        val root = sequenceOf(
            File("app/src/main/java/com/samourai/sentinel/ui"),
            File("src/main/java/com/samourai/sentinel/ui"),
        ).firstOrNull { it.isDirectory }
            ?: error("ui sources not found from ${File(".").absolutePath}")
        val offenders = root.walkTopDown().filter { it.extension == "kt" }.mapNotNull { file ->
            val text = file.readText()
            if (!text.contains(": SentinelActivity")) return@mapNotNull null
            if (file.name == "SentinelActivity.kt") return@mapNotNull null
            val overridesOnCreate = text.contains("override fun onCreate(savedInstanceState: Bundle?)")
            val waits = text.contains("override fun onCreateAdmitted(savedInstanceState: Bundle?)")
            if (overridesOnCreate || !waits) file.path else null
        }.toList()
        assertTrue(offenders.toString(), offenders.isEmpty())
    }

    /**
     * EntryActivity is the lock / no-PIN entry that admits the session,
     * and TasksEntryActivity is the same screen with a neutral theme.
     * MigrationActivity is the one-time legacy import screen.
     * TasksActivity is the to-do list behind the Tasks icon; it never
     * reads wallet data, so it must not bounce to the PIN pad.
     * Every other manifest activity must be a SentinelActivity.
     */
    @Test
    fun `every manifest activity is session-gated except the lock and migration screens`() {
        val allowUngated = setOf(
            ".ui.EntryActivity",
            ".ui.TasksEntryActivity",
            ".ui.MigrationActivity",
            ".ui.tasks.TasksActivity",
        )
        val manifest = source("app/src/main/AndroidManifest.xml")
            .replace(Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL)), "")
        // <activity-alias> is not an activity: its target is checked instead.
        val declared = Regex("""<activity\s([^>]*)/?>""", setOf(RegexOption.DOT_MATCHES_ALL))
            .findAll(manifest)
            .map { block ->
                Regex("""android:name="([^"]+)"""").find(block.groupValues[1])
                    ?.groupValues?.get(1)
                    ?: error("activity missing android:name in: ${block.value}")
            }
            .toList()
        assertTrue("no activities in the manifest", declared.isNotEmpty())
        assertTrue(
            "EntryActivity must stay in the manifest as the admit screen",
            ".ui.EntryActivity" in declared,
        )

        val offenders = declared.mapNotNull { name ->
            if (name in allowUngated) return@mapNotNull null
            val rel = "app/src/main/java/com/samourai/sentinel/${name.removePrefix(".").replace('.', '/')}.kt"
            val src = source(rel)
            if (": SentinelActivity" in src) null else name
        }
        assertTrue(offenders.toString(), offenders.isEmpty())
    }

    @Test
    fun `an export before read is refused`() {
        val util = source("app/src/main/java/com/samourai/sentinel/util/ExportImportUtil.kt")
        val fn = util.substring(util.indexOf("fun makePayload()"))
        assertTrue(fn.contains("if (!collectionRepository.isPayloadLoaded())"))
        assertTrue(fn.contains("throw CollectionsNotLoadedException()"))
        val settings = source(
            "app/src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt",
        )
        assertTrue(settings.contains("Backup not created. Unlock the wallet and try again."))
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}
