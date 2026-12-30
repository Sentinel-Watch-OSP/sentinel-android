package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The in-memory list of addresses a broadcast just paid
 * ([RecentlyPaidOwnAddresses]) on its own, the walk's use of it
 * ([firstFresh] / [freshnessOf], pure), and the places the
 * behavioural tests cannot reach on the activity itself: that the
 * Broadcast screen fills the list only through BroadcastCompletion
 * (so a record() slipped into the failure toast branch is refused),
 * that wipe and a network switch clear the list and a lock does not,
 * and that the list persists nothing, are read from the source (the
 * same way ComposeLabelCommitPointTest pins the label hook). The
 * failed-broadcast "records nothing" behaviour is tested on
 * BroadcastCompletion.onFinished, the function the screen calls.
 */
class RecentlyPaidOwnAddressesTest {

    @Before
    fun clean() = RecentlyPaidOwnAddresses.reset()

    @After
    fun clean2() = RecentlyPaidOwnAddresses.reset()

    private fun script(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    // --- the list ---

    @Test
    fun `a recorded script is held, an unrecorded one is not`() {
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(1, 2)))
        assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(1, 2)))
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(1, 3)))
    }

    @Test
    fun `entries are keyed by network`() {
        RecentlyPaidOwnAddresses.record("testnet", listOf(script(7)))
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(7)))
        assertTrue(RecentlyPaidOwnAddresses.contains("testnet", script(7)))
    }

    @Test
    fun `every output of one broadcast is recorded at once`() {
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(1), script(2), script(3)))
        assertEquals(3, RecentlyPaidOwnAddresses.size())
        listOf(1, 2, 3).forEach { assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(it))) }
    }

    @Test
    fun `the list keeps its own copy of a script`() {
        val s = script(5, 5)
        RecentlyPaidOwnAddresses.record("mainnet", listOf(s))
        s[0] = 9
        assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(5, 5)))
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(9, 5)))
    }

    @Test
    fun `recording the same script twice holds it once`() {
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(1)))
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(1)))
        assertEquals(1, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `the list is bounded and drops the oldest first`() {
        val max = RecentlyPaidOwnAddresses.MAX_ENTRIES
        RecentlyPaidOwnAddresses.record("mainnet", (0 until max + 10).map { script(it ushr 8, it and 0xff) })
        assertEquals(max, RecentlyPaidOwnAddresses.size())
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(0, 0)))
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(0, 9)))
        assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(0, 10)))
        val last = max + 9
        assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(last ushr 8, last and 0xff)))
    }

    @Test
    fun `recording again refreshes an old entry so it outlives newer ones`() {
        val max = RecentlyPaidOwnAddresses.MAX_ENTRIES
        RecentlyPaidOwnAddresses.record("mainnet", (0 until max).map { script(it ushr 8, it and 0xff) })
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(0, 0)))
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(0xff, 0xff)))
        assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(0, 0)))
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(0, 1)))
    }

    @Test
    fun `pruneSeen drops only the entries the history shows, on that network`() {
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(1), script(2)))
        RecentlyPaidOwnAddresses.record("testnet", listOf(script(1)))
        RecentlyPaidOwnAddresses.pruneSeen("mainnet") { it[0] == 1.toByte() }
        assertFalse(RecentlyPaidOwnAddresses.contains("mainnet", script(1)))
        assertTrue(RecentlyPaidOwnAddresses.contains("mainnet", script(2)))
        assertTrue(RecentlyPaidOwnAddresses.contains("testnet", script(1)))
    }

    @Test
    fun `reset forgets everything, as a restart does`() {
        RecentlyPaidOwnAddresses.record("mainnet", listOf(script(1)))
        RecentlyPaidOwnAddresses.reset()
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    // --- the walk ---

    @Test
    fun `freshnessOf reports history first, then label, then recently paid`() {
        assertEquals(FreshnessReason.HISTORY, freshnessOf("c", setOf("c"), { true }, { true }))
        assertEquals(FreshnessReason.LABEL, freshnessOf("c", emptySet(), { true }, { true }))
        assertEquals(FreshnessReason.RECENTLY_PAID, freshnessOf("c", emptySet(), { false }, { true }))
        assertEquals(null, freshnessOf("c", emptySet(), { false }, { false }))
    }

    @Test
    fun `the walk skips a recently paid address and says why`() {
        val walk = firstFresh(
            start = 4,
            ceiling = 10,
            usedAddresses = setOf("a5"),
            isLabelled = { false },
            isRecentlyPaid = { it == "a4" || it == "a6" },
            derive = { "a$it" },
        )
        assertTrue(walk is FreshWalk.Found)
        walk as FreshWalk.Found
        assertEquals("a7", walk.address)
        assertEquals(7, walk.index)
        assertEquals(
            listOf(
                FreshSkip(4, FreshnessReason.RECENTLY_PAID),
                FreshSkip(5, FreshnessReason.HISTORY),
                FreshSkip(6, FreshnessReason.RECENTLY_PAID),
            ),
            walk.skips,
        )
    }

    @Test
    fun `a walk with every candidate recently paid is exhausted, never a fallback`() {
        val walk = firstFresh(
            start = 0, ceiling = 5, usedAddresses = emptySet(), isLabelled = { false },
            isRecentlyPaid = { true }, derive = { "a$it" },
        )
        assertTrue(walk is FreshWalk.Exhausted)
        assertEquals(5, (walk as FreshWalk.Exhausted).skips.size)
    }

    @Test
    fun `the default walk is unchanged when nothing was paid`() {
        val walk = firstFresh(start = 2, ceiling = 5, usedAddresses = emptySet(), isLabelled = { false }, derive = { "a$it" })
        assertEquals(FreshWalk.Found("a2", 2, emptyList()), walk)
    }

    // --- the source pins ---

    private fun root(): File =
        sequenceOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: error("missing src/main/java from ${File(".").absolutePath}")

    private fun source(relative: String): String =
        File(root(), relative).also { check(it.isFile) { "missing $relative" } }.readText()

    private fun functionBody(text: String, name: String): String {
        val sig = text.indexOf("fun $name")
        check(sig >= 0) { "missing fun $name" }
        val start = text.indexOf('{', sig)
        check(start >= 0) { "missing body for $name" }
        var depth = 0
        for (i in start until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        error("unclosed $name")
    }

    @Test
    fun `the Broadcast screen fills the list only through BroadcastCompletion`() {
        val text = source("com/samourai/sentinel/ui/broadcast/BroadcastTx.kt")
        val call = "BroadcastCompletion.onFinished("
        assertEquals("one hook", 1, Regex(Regex.escape(call)).findAll(text).count())
        assertEquals(
            "no direct record in the activity (including the failure branch)",
            0,
            Regex(Regex.escape("RecentlyPaidOwnAddresses.record")).findAll(text).count(),
        )
        assertEquals(
            "no direct recordBroadcast in the activity",
            0,
            Regex(Regex.escape("RecentlyPaidOwnAddresses.recordBroadcast")).findAll(text).count(),
        )
    }

    @Test
    fun `nothing else fills the list`() {
        val allowed = setOf(
            "com/samourai/sentinel/ui/collectionDetails/send/RecentlyPaidOwnAddresses.kt",
            "com/samourai/sentinel/ui/broadcast/BroadcastCompletion.kt",
        )
        val offenders = root().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                val text = file.readText()
                text.contains("RecentlyPaidOwnAddresses.record(") || text.contains("RecentlyPaidOwnAddresses.recordBroadcast(")
            }
            .map { it.relativeTo(root()).invariantSeparatorsPath }
            .filter { it !in allowed }
            .toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `the list is cleared on wipe and network switch, and not on lock`() {
        val wipe = functionBody(
            source("com/samourai/sentinel/ui/settings/MainSettingsFragment.kt"),
            "clearWallet",
        )
        val wipeResets = Regex(Regex.escape("RecentlyPaidOwnAddresses.reset()"))
            .findAll(wipe).map { it.range.first }.toList()
        assertEquals("clearWallet resets twice", 2, wipeResets.size)
        val wipeIo = wipe.indexOf("withContext(Dispatchers.IO)")
        assertTrue("early reset before the wipe IO block", wipeIo >= 0 && wipeResets[0] < wipeIo)
        val wipeIoBrace = wipe.indexOf('{', wipeIo)
        var depth = 0
        var wipeIoEnd = -1
        for (i in wipeIoBrace until wipe.length) {
            when (wipe[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        wipeIoEnd = i
                        break
                    }
                }
            }
        }
        val wipeLaunch = wipe.indexOf("startActivity")
        assertTrue(
            "reset also after the wipe IO block",
            wipeIoEnd > wipeIo && wipeLaunch > wipeIoEnd && wipeResets[1] in (wipeIoEnd + 1) until wipeLaunch,
        )

        val switch = functionBody(
            source("com/samourai/sentinel/ui/settings/NetworkActivity.kt"),
            "performNetworkSwitch",
        )
        assertTrue("performNetworkSwitch calls reset()", "RecentlyPaidOwnAddresses.reset()" in switch)

        val allowed = setOf(
            "com/samourai/sentinel/ui/collectionDetails/send/RecentlyPaidOwnAddresses.kt",
            "com/samourai/sentinel/ui/settings/MainSettingsFragment.kt",
            "com/samourai/sentinel/ui/settings/NetworkActivity.kt",
        )
        val offenders = root().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readText().contains("RecentlyPaidOwnAddresses.reset(") }
            .map { it.relativeTo(root()).invariantSeparatorsPath }
            .filter { it !in allowed }
            .toList()
        assertEquals("only wipe and network switch clear the list in production", emptyList<String>(), offenders)
    }

    @Test
    fun `the list persists nothing`() {
        val text = source("com/samourai/sentinel/ui/collectionDetails/send/RecentlyPaidOwnAddresses.kt")
        // strip comments, then look for any storage door
        val code = text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        listOf("SharedPreferences", "PrefsUtil", "Room", "File(", "Dao", "LabelRepository", "openFileOutput")
            .forEach { assertFalse("no $it in the list's code", code.contains(it)) }
        assertNotNull(code)
    }
}
