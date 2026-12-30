package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #729 (#644 follow-up): the finalize hook for a compose label, pinned
 * where the behavioural tests cannot reach: the Broadcast screen is an
 * activity, so the guard that its hook fires only on a successful
 * broadcast, and that nothing else writes address labels on the compose
 * path, is read from the source (the same way DisplaySecurePolicyTest
 * pins that screen's window policy).
 */
class ComposeLabelCommitPointTest {

    private fun root(): File =
        sequenceOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: error("missing src/main/java from ${File(".").absolutePath}")

    private fun source(relative: String): String =
        File(root(), relative).also { check(it.isFile) { "missing $relative" } }.readText()

    @Test
    fun `the Broadcast screen commits the label once, only on the visible-success branch`() {
        val text = source("com/samourai/sentinel/ui/broadcast/BroadcastTx.kt")
        val call = "PendingDestinationLabel.commitOnBroadcast("
        assertEquals("one hook", 1, Regex(Regex.escape(call)).findAll(text).count())
        val success = text.indexOf("if (outcome.commitLabelAndShowSuccess) {")
        val failure = text.indexOf("} else if (it is CancellationException)")
        val hook = text.indexOf(call)
        val finished = text.indexOf("BroadcastCompletion.onFinished(")
        assertTrue("visible-success branch present", success >= 0 && failure > success)
        assertTrue("completion is classified before the label commit", finished >= 0 && finished < success)
        assertTrue("hook sits inside the visible-success branch", hook in (success + 1) until failure)
    }

    @Test
    fun `the already-on-the-network toast is only used on the failure branch`() {
        val text = source("com/samourai/sentinel/ui/broadcast/BroadcastTx.kt")
        val call = "BroadcastCompletion.failureToastMessage("
        assertEquals("one toast helper", 1, Regex(Regex.escape(call)).findAll(text).count())
        val success = text.indexOf("if (outcome.commitLabelAndShowSuccess) {")
        val failure = text.indexOf("} else if (it != null) {")
        val hook = text.indexOf(call)
        assertTrue("failure branch present", success >= 0 && failure > success)
        assertTrue("toast helper sits in the failure branch", hook in (failure + 1) until text.length)
        assertTrue(
            "the old generic toast is not hardcoded on the failure path",
            "Unable to broadcast \${it.message}" !in text,
        )
        assertTrue(
            "the toast text is resolved from the string resource",
            "getString(R.string.broadcast_may_already_be_on_the_network)" in text.substring(hook),
        )
        assertTrue(
            "the English toast is not hardcoded on the screen",
            "The transaction may already be on the network" !in text,
        )
        assertTrue(
            "#768: the raw server error is logged, not toasted - the log call sits inside the failure branch",
            "logBroadcastFailure(it)" in text.substring(failure),
        )
        assertTrue(
            "#768: the generic failure toast is resolved from the string resource",
            "getString(R.string.broadcast_unable_to_send)" in text.substring(hook),
        )
        assertTrue(
            "#768: no hardcoded English failure sentence on the screen",
            "Unable to broadcast \${it.message}" !in text &&
                "Unable to broadcast the transaction" !in text,
        )
    }

    @Test
    fun `the already-on-the-network toast lives in strings xml as a fixed sentence`() {
        val xml = sequenceOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("strings.xml not found from ${File(".").absolutePath}")
        val key = "broadcast_may_already_be_on_the_network"
        val at = xml.indexOf("name=\"$key\"")
        assertTrue("missing string $key", at >= 0)
        val open = xml.indexOf('>', at)
        val close = xml.indexOf("</string>", open)
        assertTrue(open > at && close > open)
        val value = xml.substring(open + 1, close)
        assertEquals("The transaction may already be on the network", value)
        assertTrue("fixed sentence, no format args", "%" !in value)
        val helper = source("com/samourai/sentinel/ui/broadcast/BroadcastCompletion.kt")
        assertTrue(
            "helper points at the resource, not a hardcoded sentence",
            "R.string.broadcast_may_already_be_on_the_network" in helper,
        )
        assertTrue(
            "English toast is not hardcoded in the helper",
            "The transaction may already be on the network" !in helper,
        )
    }

    @Test
    fun `logBroadcastFailure uses debug priority so release builds drop the raw error`() {
        val helper = source("com/samourai/sentinel/ui/broadcast/BroadcastCompletion.kt")
        val start = helper.indexOf("internal fun logBroadcastFailure")
        assertTrue("logBroadcastFailure is present", start >= 0)
        val bodyStart = helper.indexOf('{', start)
        val bodyEnd = helper.indexOf('}', bodyStart)
        assertTrue("logBroadcastFailure body is present", bodyStart > start && bodyEnd > bodyStart)
        val body = helper.substring(bodyStart, bodyEnd + 1)
        assertTrue(
            "#768: debug priority is ignored by CrashReportingTree, so the raw error does not land in error_dump.log",
            "Timber.d(error," in body,
        )
        assertTrue(
            "#768: must not use e, w, or i, which CrashReportingTree writes to the crash dump",
            "Timber.e(" !in body && "Timber.w(" !in body && "Timber.i(" !in body,
        )
    }

    @Test
    fun `no address label is written by the compose path`() {
        val doors = listOf("setAddrLabel(", "setOwnComposeAddrLabel(")
        val allowed = setOf(
            "com/samourai/sentinel/data/repository/LabelRepository.kt",
            "com/samourai/sentinel/ui/collectionDetails/send/PendingDestinationLabel.kt",
        )
        val offenders = root().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> doors.any { file.readText().contains(it) } }
            .map { it.relativeTo(root()).invariantSeparatorsPath }
            .filter { it !in allowed }
            .toList()
        assertEquals("only the finalize door writes a compose label", emptyList<String>(), offenders)
    }
}
