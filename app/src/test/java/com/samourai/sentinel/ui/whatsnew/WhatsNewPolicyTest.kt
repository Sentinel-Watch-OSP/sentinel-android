package com.samourai.sentinel.ui.whatsnew

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WhatsNewPolicyTest {

    @Test
    fun `a fresh install is remembered and never shown`() {
        listOf(true, false).forEach { hasNotes ->
            listOf(true, false).forEach { blocked ->
                val action = decide(request(installKind = InstallKind.FRESH, hasNotes = hasNotes, blockingDialog = blocked))
                assertEquals(WhatsNewAction.REMEMBER, action)
            }
        }
    }

    @Test
    fun `an upgrade with notes shows only on an unlocked home with nothing else in front`() {
        assertEquals(WhatsNewAction.SHOW, decide(request()))
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(sessionUnlocked = false)),
        )
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(surface = WhatsNewSurface.DISGUISE)),
        )
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(surface = WhatsNewSurface.LOCK)),
        )
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(surface = WhatsNewSurface.MIGRATION)),
        )
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(surface = WhatsNewSurface.OTHER)),
        )
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(blockingDialog = true)),
        )
    }

    @Test
    fun `a bug fix release is remembered and not shown`() {
        assertEquals(
            WhatsNewAction.REMEMBER,
            decide(request(hasNotes = false)),
        )
        assertEquals(
            WhatsNewAction.REMEMBER,
            decide(request(hasNotes = false, blockingDialog = true, surface = WhatsNewSurface.LOCK)),
        )
    }

    @Test
    fun `unknown install times wait and write nothing`() {
        assertEquals(
            WhatsNewAction.HOLD,
            decide(request(installKind = InstallKind.UNKNOWN)),
        )
    }

    @Test
    fun `a stored version is done even if the times are read again`() {
        assertEquals(
            WhatsNewAction.DONE,
            decide(request(seenVersion = "1.2.0")),
        )
        assertEquals(
            WhatsNewAction.DONE,
            decide(request(seenVersion = "v1.2.0", installKind = InstallKind.FRESH)),
        )
    }

    @Test
    fun `skipping versions still asks about the installed version`() {
        assertEquals(
            WhatsNewAction.SHOW,
            decide(request(seenVersion = "1.0.0")),
        )
    }

    @Test
    fun `install times distinguish a fresh install from an update`() {
        assertEquals(InstallKind.FRESH, installKind(1_000L, 1_000L))
        assertEquals(InstallKind.UPGRADE, installKind(1_000L, 5_000L))
        assertEquals(InstallKind.UNKNOWN, installKind(0L, 0L))
        assertEquals(InstallKind.UNKNOWN, installKind(5_000L, 1_000L))
        assertEquals(InstallKind.UNKNOWN, installKind(-1L, 5_000L))
    }

    @Test
    fun `the release address is text for the installed version`() {
        val address = releaseNotesAddress("5.1.3-dojobay.12")
        assertEquals(
            "https://github.com/tetragrammalol/sentinel-android-dojobay/releases/tag/v5.1.3-dojobay.12",
            address,
        )
        assertEquals(address, releaseNotesAddress("v5.1.3-dojobay.12"))
        assertEquals(
            "https://github.com/tetragrammalol/sentinel-android-dojobay/releases/tag/v6.1.0-dojobay.3",
            releaseNotesAddress("6.1.0-dojobay.3"),
        )
    }

    @Test
    fun `the release address of a stable version points at the organization repository`() {
        assertEquals(
            "https://github.com/Sentinel-Watch-OSP/sentinel-android/releases/tag/v6.1.0",
            releaseNotesAddress("6.1.0"),
        )
        assertEquals(releaseNotesAddress("6.1.0"), releaseNotesAddress("v6.1.0"))
        assertEquals(
            "https://github.com/Sentinel-Watch-OSP/sentinel-android/releases/tag/v6.0.0",
            releaseNotesAddress("6.0.0"),
        )
    }

    @Test
    fun `a version token cannot hold a key or an account id`() {
        assertTrue(versionTokenOk("5.1.3-dojobay.12"))
        assertTrue(versionTokenOk("5.1.3-dojobay.4-e511154"))
        assertFalse(versionTokenOk(""))
        assertFalse(versionTokenOk("5.1.3 dojobay"))
        assertFalse(versionTokenOk("xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQLYvB"))
        assertFalse(versionTokenOk("{\"pin\":1}"))
    }

    @Test
    fun `notes are keyed by the installed version and drop unsafe copy`() {
        val catalog = WhatsNewCatalog.parse(
            """
            {
              "versions": [
                {"version": "1.0.0", "entries": ["Older one", "Older two", "Older three"]},
                {"version": "v1.2.0", "entries": ["Current one", "Current two", "Current three"]},
                {"version": "1.2.0", "entries": ["Duplicate should lose"]},
                {"version": "1.3.0", "entries": ["Sent 0.5 BTC"]},
                {"version": "1.4.0", "entries": ["Your balance stays on screen"]},
                {"version": "1.5.0", "entries": ["", "   "]},
                {"version": "not a version", "entries": ["Nope", "Nope", "Nope"]}
              ]
            }
            """.trimIndent()
        )
        assertEquals(listOf("Older one", "Older two", "Older three"), catalog.entriesFor("1.0.0"))
        assertEquals(listOf("Current one", "Current two", "Current three"), catalog.entriesFor("1.2.0"))
        assertNull(catalog.entriesFor("1.3.0"))
        assertNull(catalog.entriesFor("1.4.0"))
        assertNull(catalog.entriesFor("1.5.0"))
        assertNull(catalog.entriesFor("9.9.9"))
    }

    @Test
    fun `amounts and the word balance are unsafe and ordinary sentences are not`() {
        assertTrue(unsafeCopy("Sent 0.5 BTC"))
        assertTrue(unsafeCopy("10000 sats"))
        assertTrue(unsafeCopy("\$20"))
        assertTrue(unsafeCopy("Your balance is hidden"))
        assertTrue(unsafeCopy("Balances stay masked"))
        assertFalse(unsafeCopy("Send can pay more than one destination."))
        assertFalse(unsafeCopy("Five taps open the app."))
        assertFalse(unsafeCopy("Street mode keeps amounts off send and sweep."))
    }

    @Test
    fun `broken json has no notes`() {
        assertNull(WhatsNewCatalog.parse("").entriesFor("1.2.0"))
        assertNull(WhatsNewCatalog.parse("{").entriesFor("1.2.0"))
        assertNull(WhatsNewCatalog.parse("{}").entriesFor("1.2.0"))
    }

    @Test
    fun `bundled notes and the popup chrome name no amount or balance`() {
        val asset = source(
            "app/src/main/assets/whats_new.json",
            "src/main/assets/whats_new.json",
        )
        val bundled = org.json.JSONObject(asset)
        assertEquals(setOf("versions"), bundled.keys().asSequence().toSet())
        val versions = bundled.getJSONArray("versions")
        assertEquals(1, versions.length())
        assertEquals("6.1.0", versions.getJSONObject(0).getString("version"))
        val catalog = WhatsNewCatalog.parse(asset)
        assertNull(catalog.entriesFor("5.1.3-dojobay.16"))
        assertNull(catalog.entriesFor("6.1.0-dojobay.1"))
        assertNull(catalog.entriesFor("6.1.0-dojobay.2"))
        assertNull(catalog.entriesFor("6.1.0-dojobay.3"))
        assertEquals(
            listOf(
                "Disguise Sentinel as a simple Tasks app; five taps on the Tasks title open it.",
                "Overhauled PSBT review screen with a redrawn transaction diagram, clearer destination labels, and exact PSBT export fallback.",
                "Import watch-only output descriptors with full network and checksum validation.",
                "Automatic address freshness: when a receive or internal transfer address is used, Sentinel automatically swaps to a fresh one.",
                "Stronger vault security: automatic idle lock, keystore-sealed PIN protection, and brute-force throttling.",
                "Dojo gap look-ahead to recover missed coins, one-tap path registration retries, and smoother Tor recovery.",
            ),
            catalog.entriesFor("6.1.0"),
        )
        assertFalse(asset.contains("balance", ignoreCase = true))
        assertFalse(asset.contains("btc", ignoreCase = true))
        assertFalse(asset.contains("sat", ignoreCase = true))
        assertFalse(asset.contains("$"))

        val chrome = source(
            "app/src/main/res/values/strings_whats_new.xml",
            "src/main/res/values/strings_whats_new.xml",
        )
        assertFalse(chrome.contains("balance", ignoreCase = true))
        assertFalse(chrome.contains("btc", ignoreCase = true))
        assertFalse(chrome.contains("sat", ignoreCase = true))
        assertFalse(chrome.contains("$"))
        assertTrue(chrome.contains("Sentinel does not open it"))
    }

    @Test
    fun `a first run records the version even when package times describe an update`() {
        InstallKind.values().forEach { kind ->
            assertTrue(
                kind.name,
                recordAtFirstRun("1.2.0", seenVersion = null, installKind = kind, hasAppData = false),
            )
        }
        assertTrue(recordAtFirstRun("1.2.0", null, InstallKind.FRESH, hasAppData = true))
    }

    @Test
    fun `startup leaves an upgrade with existing data pending`() {
        assertFalse(recordAtFirstRun("1.2.0", null, InstallKind.UPGRADE, hasAppData = true))
        assertFalse(recordAtFirstRun("1.2.0", null, InstallKind.UNKNOWN, hasAppData = true))
        assertFalse(recordAtFirstRun("1.2.0", "1.0.0", InstallKind.UPGRADE, hasAppData = true))
        assertFalse(recordAtFirstRun("1.2.0", "1.0.0", InstallKind.FRESH, hasAppData = false))
        assertFalse(recordAtFirstRun("1.2.0", "1.2.0", InstallKind.UPGRADE, hasAppData = true))
        assertFalse(recordAtFirstRun("invalid", null, InstallKind.FRESH, hasAppData = false))
    }

    @Test
    fun `clear data stays quiet through onboarding and returning from network to home`() {
        val kind = installKind(firstInstallTimeMillis = 1_000L, lastUpdateTimeMillis = 5_000L)
        assertEquals(InstallKind.UPGRADE, kind)
        assertTrue(recordAtFirstRun("1.2.0", null, kind, hasAppData = false))
        val recorded = "1.2.0"
        listOf(
            request(installKind = kind, seenVersion = recorded, blockingDialog = true),
            request(installKind = kind, seenVersion = recorded),
            request(installKind = kind, seenVersion = recorded, surface = WhatsNewSurface.OTHER),
            request(installKind = kind, seenVersion = recorded),
            request(installKind = kind, seenVersion = recorded, surface = WhatsNewSurface.LOCK, sessionUnlocked = false),
        ).forEach { assertEquals(WhatsNewAction.DONE, decide(it)) }

        // The next upgrade still waits for the first unlock, then shows.
        assertFalse(recordAtFirstRun("1.3.0", recorded, kind, hasAppData = true))
        val next = WhatsNewRequest(
            installedVersion = "1.3.0",
            seenVersion = recorded,
            installKind = kind,
            hasNotes = true,
            surface = WhatsNewSurface.HOME,
            sessionUnlocked = false,
            blockingDialog = false,
        )
        assertEquals(WhatsNewAction.HOLD, decide(next))
        assertEquals(WhatsNewAction.SHOW, decide(next.copy(sessionUnlocked = true)))
        assertEquals(WhatsNewAction.DONE, decide(next.copy(sessionUnlocked = true, seenVersion = "1.3.0")))
    }

    private fun request(
        installKind: InstallKind = InstallKind.UPGRADE,
        hasNotes: Boolean = true,
        seenVersion: String? = null,
        surface: WhatsNewSurface = WhatsNewSurface.HOME,
        sessionUnlocked: Boolean = true,
        blockingDialog: Boolean = false,
    ) = WhatsNewRequest(
        installedVersion = "1.2.0",
        seenVersion = seenVersion,
        installKind = installKind,
        hasNotes = hasNotes,
        surface = surface,
        sessionUnlocked = sessionUnlocked,
        blockingDialog = blockingDialog,
    )

    private fun source(vararg relative: String): String {
        val file = relative.map { File(it) }.firstOrNull { it.isFile }
            ?: error("source not found from ${File(".").absolutePath}: ${relative.toList()}")
        return file.readText()
    }
}
