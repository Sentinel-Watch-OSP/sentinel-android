package com.samourai.sentinel.ui.tools.sweep

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #777: the sweep broadcast failure is pinned where a behavioural
 * test cannot reach it. CrashReportingTree writes any throwable at
 * INFO or above to cacheDir/error_dump.log, so the catch arms must
 * use debug priority (which that tree ignores). The failure toasts
 * must stay a fixed sentence, with no server text.
 */
class SweepBroadcastLogPriorityTest {

    private fun root(): File =
        sequenceOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: error("missing src/main/java from ${File(".").absolutePath}")

    private fun source(relative: String): String =
        File(root(), relative).also { check(it.isFile) { "missing $relative" } }.readText()

    private fun broadcastCatchBody(): String {
        val text = source("com/samourai/sentinel/ui/tools/sweep/SweepPrivKeyFragment.kt")
        val start = text.indexOf("response = apiService.broadcast(hexTx!!)")
        assertTrue("sweep broadcast call is present", start >= 0)
        val end = text.indexOf("requireActivity().runOnUiThread", start)
        assertTrue("broadcast catch block is present", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `sweep broadcast failures use debug priority so release builds drop the raw error`() {
        val body = broadcastCatchBody()
        assertTrue(
            "#777: no-endpoint failure is logged at debug so CrashReportingTree ignores it",
            "Timber.d(e, \"Sweep broadcast aborted: no API endpoint configured\")" in body,
        )
        assertTrue(
            "#777: invalid-response failure is logged at debug so CrashReportingTree ignores it",
            "Timber.d(e, \"Sweep broadcast got an invalid response\")" in body,
        )
        assertTrue(
            "#777: generic broadcast failure is logged at debug",
            "Timber.d(e, \"Error broadcasting tx\")" in body,
        )
        assertTrue(
            "#777: must not use e, w, or i, which CrashReportingTree writes to the crash dump",
            "Timber.e(" !in body && "Timber.w(" !in body && "Timber.i(" !in body,
        )
    }

    @Test
    fun `sweep broadcast failure toasts are a fixed sentence with no server text`() {
        val text = source("com/samourai/sentinel/ui/tools/sweep/SweepPrivKeyFragment.kt")
        val start = text.indexOf("response = apiService.broadcast(hexTx!!)")
        assertTrue("sweep broadcast call is present", start >= 0)
        val end = text.indexOf("}, 4000)", start)
        assertTrue("broadcast UI result block is present", end > start)
        val region = text.substring(start, end)
        assertTrue(
            "#777: both failure toasts use the fixed sentence",
            region.split("\"Error broadcasting transaction\"").size - 1 == 2,
        )
        assertTrue(
            "#777: the success sheet is only shown on the success branch",
            "SuccessfulBottomSheet.newInstance(" in region,
        )
        assertTrue(
            "#777: the toast must not interpolate the throwable or the raw response",
            "\${e." !in region && "e.message" !in region && "\${response" !in region,
        )
    }
}
