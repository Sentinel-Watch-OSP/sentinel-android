package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoReachability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * #780: a retry sends only the paths that failed, through the same
 * single-flight burst, and the registered count moves as those paths
 * succeed. A full pass clears the residue.
 */
class XpubRegistrationRoundTest {

    private fun path(id: String) = DerivationPathRef(id, "bip84")

    private fun accepted() = RegistrationOutcome(accepted = true)

    private fun rejected(code: Int) = RegistrationOutcome(
        accepted = false,
        layer = RegistrationLayer.DOJO,
        httpCode = code,
    )

    @Before
    fun reset() {
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
    }

    @After
    fun clear() {
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
    }

    @Test
    fun `retry sends only the failed paths and updates the count`() = runBlocking {
        val sent = mutableListOf<String>()
        val outcomes = mutableMapOf(
            "ok" to accepted(),
            "dojo" to rejected(400),
            "missed" to classifyXpubFailure(IOException("reset")),
        )
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("ok"), path("dojo"), path("missed")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                outcomes.getValue(item.pubKey)
            },
        )
        assertEquals(listOf("ok", "dojo", "missed"), sent)
        assertEquals("1 of 3 registered", KeyRegistrationBurst.statusText("Enabled"))
        assertTrue(KeyRegistrationBurst.hasFailedPaths())
        assertFalse(KeyRegistrationBurst.inFlight)

        sent.clear()
        var sawUpdatedCount = false
        val retry = KeyRegistrationBurst.claimRetry()
        assertEquals(listOf("dojo", "missed"), retry?.map { it.pubKey })
        assertNull(KeyRegistrationBurst.claimRetry())
        assertFalse(KeyRegistrationBurst.markStarted())
        assertTrue(
            KeyRegistrationBurst.statusText("Enabled").endsWith("1 of 3 registered"),
        )

        outcomes["dojo"] = accepted()
        val notes = mutableListOf<String>()
        val listener: (BurstEvent) -> Unit = { event ->
            if (event is BurstEvent.Finished) notes += event.retryFailureNote
        }
        KeyRegistrationBurst.subscribe(listener)
        registerListedPaths(
            paths = retry!!,
            retry = true,
            endpointEnabled = { true },
            send = { item ->
                if (item.pubKey == "missed") {
                    sawUpdatedCount = KeyRegistrationBurst.statusText("Enabled")
                        .endsWith("2 of 3 registered")
                }
                sent += item.pubKey
                outcomes.getValue(item.pubKey)
            },
        )
        KeyRegistrationBurst.unsubscribe(listener)

        assertEquals(listOf("dojo", "missed"), sent)
        assertFalse(sent.contains("ok"))
        assertTrue(sawUpdatedCount)
        assertEquals("2 of 3 registered", KeyRegistrationBurst.statusText("Enabled"))
        assertEquals(listOf("1 did not reach Dojo"), notes)
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.markFinished()
    }

    @Test
    fun `a retry that registers every remaining path clears the residue`() = runBlocking {
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                if (item.pubKey == "a") accepted() else rejected(400)
            },
        )
        val retry = KeyRegistrationBurst.claimRetry()
        assertEquals(listOf("b"), retry?.map { it.pubKey })
        registerListedPaths(
            paths = retry!!,
            retry = true,
            endpointEnabled = { true },
            send = { accepted() },
        )
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertNull(KeyRegistrationBurst.claimRetry())
        assertTrue(KeyRegistrationBurst.markStarted())
    }

    @Test
    fun `a second retry still omits paths that succeeded`() = runBlocking {
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                if (item.pubKey == "a") accepted() else rejected(400)
            },
        )
        val first = KeyRegistrationBurst.claimRetry()!!
        registerListedPaths(
            paths = first,
            retry = true,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "b") accepted() else rejected(400)
            },
        )
        assertEquals(listOf("b", "c"), sent)
        assertEquals("2 of 3 registered", KeyRegistrationBurst.statusText("Enabled"))
        sent.clear()
        val second = KeyRegistrationBurst.claimRetry()
        assertEquals(listOf("c"), second?.map { it.pubKey })
        registerListedPaths(
            paths = second!!,
            retry = true,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                rejected(400)
            },
        )
        assertEquals(listOf("c"), sent)
        assertEquals("2 of 3 registered", KeyRegistrationBurst.statusText("Enabled"))
        assertTrue(KeyRegistrationBurst.hasFailedPaths())
    }

    @Test
    fun `paths are not sent once the endpoint is gone`() = runBlocking {
        val sent = mutableListOf<String>()
        var enabled = true
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { enabled },
            send = { item ->
                sent += item.pubKey
                enabled = false
                classifyXpubFailure(ApiServiceNotConfigured())
            },
        )
        assertEquals(listOf("a"), sent)
        assertEquals("0 of 3 registered", KeyRegistrationBurst.statusText("Enabled"))
        val retry = KeyRegistrationBurst.claimRetry()
        assertEquals(listOf("a", "b", "c"), retry?.map { it.pubKey })
        // Leave the gate clear for the next test.
        KeyRegistrationBurst.markFinished()
    }

    @Test
    fun `a success that was not failed does not move the count`() = runBlocking {
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            send = { item -> if (item.pubKey == "a") accepted() else rejected(400) },
        )
        KeyRegistrationBurst.noteRetrySuccess(path("a"))
        assertEquals("1 of 2 registered", KeyRegistrationBurst.statusText("Enabled"))
        assertTrue(KeyRegistrationBurst.hasFailedPaths())
    }

    @Test
    fun `the first pass toast points at Retry failed paths and a failed retry names the layer`() {
        val first = KeyRegistrationBurst.resultText(10, 10, 20)
        assertTrue(first.contains(KeyRegistrationBurst.RETRY_FAILED_PATHS))
        assertFalse(first.contains("retry pairing"))
        assertFalse(first.contains("unpair"))
        assertFalse(first.contains("HTTP"))

        val again = KeyRegistrationBurst.resultText(
            10,
            10,
            20,
            "Dojo rejected 4 (HTTP 400), 6 did not reach Dojo",
        )
        assertEquals(
            "Dojo connected (10 of 20 derivation paths registered, 10 failed - " +
                "Retry failed paths. Dojo rejected 4 (HTTP 400), 6 did not reach Dojo)",
            again,
        )
        assertFalse(again.contains("unpair"))
    }

    @Test(expected = CancellationException::class)
    fun `cancellation still leaves the burst and propagates`() {
        runBlocking {
            assertTrue(KeyRegistrationBurst.markStarted())
            registerListedPaths(
                paths = listOf(path("a"), path("b")),
                retry = false,
                endpointEnabled = { true },
                send = { throw CancellationException("stop") },
            )
        }
    }

    @Test
    fun `cancellation marks untried paths and re-arms the gate`() {
        runBlocking {
            try {
                assertTrue(KeyRegistrationBurst.markStarted())
                registerListedPaths(
                    paths = listOf(path("a"), path("b"), path("c")),
                    retry = false,
                    endpointEnabled = { true },
                    send = { item ->
                        if (item.pubKey != "a") throw CancellationException("stop")
                        accepted()
                    },
                )
            } catch (_: CancellationException) {
            }
        }
        assertFalse(KeyRegistrationBurst.inFlight)
        assertEquals(listOf("b", "c"), KeyRegistrationBurst.claimRetry()?.map { it.pubKey })
        KeyRegistrationBurst.markFinished()
    }

    @Test
    fun `the same xpub and purpose is one path`() = runBlocking {
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("a")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                rejected(400)
            },
        )
        assertEquals(listOf("a"), sent)
        assertEquals("0 of 1 registered", KeyRegistrationBurst.statusText("Enabled"))
        val retry = KeyRegistrationBurst.claimRetry()
        registerListedPaths(
            paths = retry!!,
            retry = true,
            endpointEnabled = { true },
            send = { accepted() },
        )
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
    }

    @Test
    fun `a retry that registers nothing does not confirm reachability`() = runBlocking {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                if (item.pubKey == "a") accepted() else rejected(400)
            },
        )
        assertTrue(DojoReachability.current is com.samourai.sentinel.core.DojoContact.Reachable)
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 20L)
        val generation = DojoReachability.generation
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        val retry = KeyRegistrationBurst.claimRetry()
        registerListedPaths(
            paths = retry!!,
            retry = true,
            endpointEnabled = { true },
            send = { rejected(400) },
        )
        KeyRegistrationBurst.unsubscribe(listener)
        assertTrue(DojoReachability.current is com.samourai.sentinel.core.DojoContact.DojoError)
        assertEquals(generation, DojoReachability.generation)
        val finished = seen.filterIsInstance<BurstEvent.Finished>().last()
        assertTrue(finished.registered > 0)
        assertFalse(finished.confirmedReachable)
    }

    @Test
    fun `invalidating after the first send stops the rest of a retry`() = runBlocking {
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { true },
            send = { item -> if (item.pubKey == "a") accepted() else rejected(400) },
        )
        val sent = mutableListOf<String>()
        val retry = KeyRegistrationBurst.claimRetry()
        registerListedPaths(
            paths = retry!!,
            retry = true,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                KeyRegistrationBurst.discardFailedPaths()
                rejected(400)
            },
        )
        assertEquals(listOf("b"), sent)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertFalse(KeyRegistrationBurst.isInvalidated())
    }

    @Test
    fun `a pairing change mid-flight stops the remaining sends`() = runBlocking {
        var generation = 4L
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { true },
            pairingGeneration = 4L,
            readGeneration = { generation },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "a") generation = 9L
                accepted()
            },
        )
        assertEquals(listOf("a"), sent)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertTrue(DojoReachability.current is com.samourai.sentinel.core.DojoContact.DojoError)
    }

    @Test
    fun `a discard between markStarted and begin sends nothing`() = runBlocking {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.discardFailedPaths()
        assertFalse(KeyRegistrationBurst.begin(2))
        registerListedPaths(
            paths = listOf(path("deleted"), path("also")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                accepted()
            },
        )
        assertTrue(sent.isEmpty())
        assertFalse(KeyRegistrationBurst.inFlight)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertFalse(KeyRegistrationBurst.isInvalidated())
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
        assertTrue(DojoReachability.current is com.samourai.sentinel.core.DojoContact.DojoError)
    }

    @Test
    fun `a first pass stops sending once the run is invalidated`() = runBlocking {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        val sent = mutableListOf<String>()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b"), path("c")),
            retry = false,
            endpointEnabled = { true },
            send = { item ->
                sent += item.pubKey
                if (item.pubKey == "a") KeyRegistrationBurst.discardFailedPaths()
                accepted()
            },
        )
        assertEquals(listOf("a"), sent)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertFalse(KeyRegistrationBurst.isInvalidated())
        assertTrue(DojoReachability.current is com.samourai.sentinel.core.DojoContact.DojoError)
    }

    @Test
    fun `a changed pairing or a missing xpub is not sent`() = runBlocking {
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            pairingGeneration = 1L,
            send = { item -> if (item.pubKey == "a") accepted() else rejected(400) },
        )
        assertNull(KeyRegistrationBurst.claimRetry(pairingGeneration = 2L))
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        KeyRegistrationBurst.markFinished()
        assertTrue(KeyRegistrationBurst.markStarted())
        registerListedPaths(
            paths = listOf(path("a"), path("b")),
            retry = false,
            endpointEnabled = { true },
            pairingGeneration = 3L,
            send = { item -> if (item.pubKey == "a") accepted() else rejected(400) },
        )
        val kept = KeyRegistrationBurst.claimRetry(pairingGeneration = 3L) { it.pubKey == "a" }
        assertNull(kept)
    }

    /** Stand-in that is not an IOException, so the path counts as not sent. */
    private class ApiServiceNotConfigured : Exception("not configured")
}
