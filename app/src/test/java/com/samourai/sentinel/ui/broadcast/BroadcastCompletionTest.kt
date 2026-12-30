package com.samourai.sentinel.ui.broadcast

import android.app.Application
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * The Broadcast screen's post-push door ([BroadcastCompletion]), the
 * same function the activity calls. Records against the real
 * [RecentlyPaidOwnAddresses] list (the device path).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BroadcastCompletionTest {

    @Before
    fun clean() = RecentlyPaidOwnAddresses.reset()

    @After
    fun clean2() = RecentlyPaidOwnAddresses.reset()

    private val script = byteArrayOf(1, 2, 3)
    private val scripts = listOf(script)

    private fun held(): Boolean =
        RecentlyPaidOwnAddresses.contains(RecentlyPaidOwnAddresses.activeNetwork(), script)

    // Resolved from strings.xml, not via Context.getString, so this
    // suite stays a plain JVM test of the completion helper.
    private fun fixedSentence(key: String): String {
        val file = sequenceOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml"),
        ).firstOrNull { it.isFile } ?: error("strings.xml not found from ${File(".").absolutePath}")
        val xml = file.readText()
        val at = xml.indexOf("name=\"$key\"")
        check(at >= 0) { "missing string $key" }
        val open = xml.indexOf('>', at)
        val close = xml.indexOf("</string>", open)
        check(open > at && close > open)
        val value = xml.substring(open + 1, close)
        check("%" !in value) { "$key must be a fixed sentence, no format args" }
        return value
    }

    private val alreadyOnTheNetworkToast: String by lazy { fixedSentence("broadcast_may_already_be_on_the_network") }
    private val unableToBroadcastToast: String by lazy { fixedSentence("broadcast_unable_to_send") }

    private fun toastOf(outcome: BroadcastCompletionOutcome, error: Throwable): String =
        BroadcastCompletion.failureToastMessage(
            outcome,
            alreadyOnTheNetworkToast,
            unableToBroadcastToast,
        )

    @Test
    fun `a successful broadcast records the outputs and is a visible success`() {
        val outcome = BroadcastCompletion.onFinished(null, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertTrue(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertTrue(held())
        assertEquals(1, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a failed broadcast records nothing`() {
        val outcome = BroadcastCompletion.onFinished(Exception("min relay fee not met"), scripts)
        assertFalse(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            "the generic failure toast is a fixed sentence, not the error text",
            unableToBroadcastToast,
            toastOf(outcome, Exception("min relay fee not met")),
        )
        assertFalse(held())
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a cancellation records nothing and is not a visible success`() {
        val outcome = BroadcastCompletion.onFinished(CancellationException("scope closed"), scripts)
        assertFalse(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `the already-on-the-network toast resource is a fixed sentence`() {
        assertEquals(
            "The transaction may already be on the network",
            alreadyOnTheNetworkToast,
        )
        assertEquals(
            R.string.broadcast_may_already_be_on_the_network,
            BROADCAST_MAY_ALREADY_BE_ON_THE_NETWORK,
        )
    }

    @Test
    fun `already-known and timeout toasts use the resource text, generic failures do not`() {
        // outcomeFor only: no list write, so this pin does not depend on
        // Koin or RecentlyPaidOwnAddresses.
        val known = ApiService.TransactionAlreadyKnown("Transaction already in block chain")
        val knownOutcome = BroadcastCompletion.outcomeFor(known)
        assertTrue(knownOutcome.mayAlreadyBeOnTheNetwork)
        assertFalse(knownOutcome.commitLabelAndShowSuccess)
        assertEquals(alreadyOnTheNetworkToast, toastOf(knownOutcome, known))

        val timed = SocketTimeoutException("timeout")
        val timedOutcome = BroadcastCompletion.outcomeFor(timed)
        assertTrue(timedOutcome.mayAlreadyBeOnTheNetwork)
        assertFalse(timedOutcome.commitLabelAndShowSuccess)
        assertEquals(alreadyOnTheNetworkToast, toastOf(timedOutcome, timed))

        val fail = Exception("min relay fee not met")
        val failOutcome = BroadcastCompletion.outcomeFor(fail)
        assertFalse(failOutcome.mayAlreadyBeOnTheNetwork)
        assertFalse(failOutcome.commitLabelAndShowSuccess)
        assertEquals(
            "the generic failure toast is a fixed sentence, not the error text",
            unableToBroadcastToast,
            toastOf(failOutcome, fail),
        )
    }

    @Test
    fun `an already-known reply records the outputs but is not a visible success`() {
        val error = ApiService.TransactionAlreadyKnown("Transaction already in block chain")
        val outcome = BroadcastCompletion.onFinished(error, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            alreadyOnTheNetworkToast,
            toastOf(outcome, error),
        )
        assertTrue(held())
    }

    @Test
    fun `an already-known message on a plain Exception still records and does not commit a label`() {
        val error = Exception("txn-already-in-mempool")
        val outcome = BroadcastCompletion.onFinished(error, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            alreadyOnTheNetworkToast,
            toastOf(outcome, error),
        )
        assertTrue(held())
    }

    @Test
    fun `an already-known error nested as a cause is still recorded`() {
        val wrapped = IOException(
            "call failed",
            ApiService.TransactionAlreadyKnown("Transaction already in block chain"),
        )
        val outcome = BroadcastCompletion.onFinished(wrapped, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertTrue(held())
    }

    @Test
    fun `a cancellation that carries a timeout cause records nothing`() {
        val cancelled = CancellationException("scope closed")
        cancelled.initCause(SocketTimeoutException("timeout"))
        val outcome = BroadcastCompletion.onFinished(cancelled, scripts)
        assertFalse(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a timed-out broadcast records the outputs but is not a visible success`() {
        val timedOut = SocketTimeoutException("timeout")
        val outcome = BroadcastCompletion.onFinished(timedOut, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            alreadyOnTheNetworkToast,
            toastOf(outcome, timedOut),
        )
        assertTrue(held())
    }

    @Test
    fun `a timeout wrapped as the cause of another exception still records`() {
        val wrapped = IOException("call failed", SocketTimeoutException("read timed out"))
        val outcome = BroadcastCompletion.onFinished(wrapped, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertTrue(held())
    }

    @Test
    fun `an InterruptedIOException whose message is a timeout records, a bare interrupt does not`() {
        val timed = BroadcastCompletion.onFinished(InterruptedIOException("timeout"), scripts)
        assertTrue(timed.recordRecentlyPaid)
        assertFalse(timed.commitLabelAndShowSuccess)
        assertTrue(timed.mayAlreadyBeOnTheNetwork)
        assertTrue(held())

        RecentlyPaidOwnAddresses.reset()
        val bare = BroadcastCompletion.onFinished(InterruptedIOException("sleep interrupted"), scripts)
        assertFalse(bare.recordRecentlyPaid)
        assertFalse(bare.commitLabelAndShowSuccess)
        assertFalse(bare.mayAlreadyBeOnTheNetwork)
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a connection refused or invalid response records nothing`() {
        for (error in listOf(
            ConnectException("Connection refused"),
            IOException("unexpected end of stream"),
            ApiService.InvalidResponse(),
            ApiService.ApiNotConfigured(),
            Exception("Missing inputs"),
        )) {
            RecentlyPaidOwnAddresses.reset()
            val outcome = BroadcastCompletion.onFinished(error, scripts)
            assertFalse(error.toString(), outcome.recordRecentlyPaid)
            assertFalse(error.toString(), outcome.commitLabelAndShowSuccess)
            assertFalse(error.toString(), outcome.mayAlreadyBeOnTheNetwork)
            assertEquals(error.toString(), 0, RecentlyPaidOwnAddresses.size())
            assertTrue(
                error.toString(),
                toastOf(outcome, error) == unableToBroadcastToast,
            )
        }
    }
}
