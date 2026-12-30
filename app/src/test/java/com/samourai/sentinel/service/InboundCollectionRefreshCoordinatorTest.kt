package com.samourai.sentinel.service

import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PayloadLockedException
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.SyncFailureKind
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class InboundCollectionRefreshCoordinatorTest {

    @Test
    fun `request publishes queue state before work and deduplicates ids`() = runTest {
        val calls = mutableListOf<String>()
        val coordinator = coordinator(
            refresh = { id ->
                calls.add(id)
                CollectionTxSyncResult.Fetched(1)
            },
        )

        coordinator.request(listOf("collection-b", "", "collection-a", "collection-a"))

        assertEquals(
            InboundCollectionRefreshCoordinator.Phase.QUEUED,
            coordinator.states.value.getValue("collection-a").phase,
        )
        assertEquals(
            InboundCollectionRefreshCoordinator.Phase.QUEUED,
            coordinator.states.value.getValue("collection-b").phase,
        )
        assertEquals(2, coordinator.states.value.size)

        testScheduler.runCurrent()

        assertEquals(listOf("collection-a", "collection-b"), calls)
        assertTrue(
            coordinator.states.value.values.all {
                it.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED
            },
        )
    }

    @Test
    fun `signals during an active fetch coalesce into one following round`() = runTest {
        var calls = 0
        val firstMayFinish = CompletableDeferred<Unit>()
        val coordinator = coordinator(
            refresh = {
                calls += 1
                if (calls == 1) firstMayFinish.await()
                CollectionTxSyncResult.Fetched(1)
            },
        )

        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()
        assertEquals(1, calls)
        assertEquals(
            InboundCollectionRefreshCoordinator.Phase.SYNCING,
            coordinator.states.value.getValue("collection").phase,
        )

        repeat(5) {
            coordinator.request(listOf("collection"))
        }
        testScheduler.runCurrent()
        assertEquals(1, calls)

        firstMayFinish.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(2, calls)
        assertEquals(
            InboundCollectionRefreshCoordinator.Phase.SYNCED,
            coordinator.states.value.getValue("collection").phase,
        )
    }

    @Test
    fun `a retry delay in one collection does not block another`() = runTest {
        val completed = mutableListOf<String>()
        val coordinator = coordinator(
            retryDelaysMs = listOf(60_000L),
            refresh = { id ->
                if (id == "collection-a") {
                    CollectionTxSyncResult.Indeterminate(SyncFailureKind.DOJO)
                } else {
                    completed.add(id)
                    CollectionTxSyncResult.Fetched(1)
                }
            },
        )

        coordinator.request(listOf("collection-a"))
        testScheduler.runCurrent()
        coordinator.request(listOf("collection-b"))
        testScheduler.runCurrent()

        assertEquals(listOf("collection-b"), completed)
        assertEquals(
            InboundCollectionRefreshCoordinator.Phase.SYNCED,
            coordinator.states.value.getValue("collection-b").phase,
        )
    }

    @Test
    fun `indeterminate results use bounded retries and retain failure kind`() = runTest {
        var calls = 0
        val coordinator = coordinator(
            retryDelaysMs = listOf(10L, 20L),
            refresh = {
                calls += 1
                CollectionTxSyncResult.Indeterminate(SyncFailureKind.DOJO)
            },
        )

        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()
        assertEquals(1, calls)
        assertEquals(
            InboundCollectionRefreshCoordinator.State(
                phase = InboundCollectionRefreshCoordinator.Phase.FAILED,
                failure = SyncFailureKind.DOJO,
                retryScheduled = true,
                sequence = 3,
            ),
            coordinator.states.value.getValue("collection"),
        )

        // Move past each timeout, rather than stopping exactly on its
        // scheduled boundary.
        testScheduler.advanceTimeBy(11L)
        testScheduler.runCurrent()
        assertEquals(2, calls)

        testScheduler.advanceTimeBy(21L)
        testScheduler.runCurrent()
        assertEquals(3, calls)
        assertEquals(
            InboundCollectionRefreshCoordinator.State(
                phase = InboundCollectionRefreshCoordinator.Phase.FAILED,
                failure = SyncFailureKind.DOJO,
                sequence = 7,
            ),
            coordinator.states.value.getValue("collection"),
        )
    }

    @Test
    fun `a transport exception is contained and classified`() = runTest {
        var calls = 0
        val coordinator = coordinator(
            refresh = {
                calls += 1
                throw IOException("synthetic transport failure")
            },
        )

        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()

        assertEquals(1, calls)
        assertEquals(
            InboundCollectionRefreshCoordinator.State(
                phase = InboundCollectionRefreshCoordinator.Phase.FAILED,
                failure = SyncFailureKind.TRANSPORT,
                sequence = 3,
            ),
            coordinator.states.value.getValue("collection"),
        )
    }

    @Test
    fun `readiness refusal does not call the worker and a later hint retries`() = runTest {
        var ready = false
        var calls = 0
        val coordinator = coordinator(
            awaitReady = { ready },
            refresh = {
                calls += 1
                CollectionTxSyncResult.ProvenEmpty
            },
        )

        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()
        assertEquals(0, calls)
        assertEquals(
            SyncFailureKind.TRANSPORT,
            coordinator.states.value.getValue("collection").failure,
        )

        ready = true
        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()

        assertEquals(1, calls)
        val state = coordinator.states.value.getValue("collection")
        assertEquals(InboundCollectionRefreshCoordinator.Phase.SYNCED, state.phase)
        assertNull(state.failure)
        assertFalse(state.retryScheduled)
    }

    @Test
    fun `a lock during refresh is marked pending and is not retried`() = runTest {
        var calls = 0
        val coordinator = coordinator(
            retryDelaysMs = listOf(10L, 20L),
            refresh = {
                calls += 1
                throw PayloadLockedException()
            },
        )
        val session = AccessFactory.getInstance(null).payloadSession
        session.resetState()
        try {
            coordinator.request(listOf("collection"))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(100L)
            testScheduler.runCurrent()
            assertEquals(1, calls)
            assertTrue(session.consumeRefreshPending())
            assertFalse(coordinator.states.value.getValue("collection").retryScheduled)
            assertEquals(
                InboundCollectionRefreshCoordinator.Phase.FAILED,
                coordinator.states.value.getValue("collection").phase,
            )
        } finally {
            session.resetState()
        }
    }

    @Test
    fun `consecutive synced completions advance the sequence`() = runTest {
        val coordinator = coordinator(
            refresh = { CollectionTxSyncResult.Fetched(1) },
        )

        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()
        val first = coordinator.states.value.getValue("collection")
        assertEquals(InboundCollectionRefreshCoordinator.Phase.SYNCED, first.phase)

        coordinator.request(listOf("collection"))
        testScheduler.runCurrent()
        val second = coordinator.states.value.getValue("collection")
        assertEquals(InboundCollectionRefreshCoordinator.Phase.SYNCED, second.phase)
        assertTrue(second.sequence > first.sequence)
    }

    private fun kotlinx.coroutines.test.TestScope.coordinator(
        retryDelaysMs: List<Long> = emptyList(),
        awaitReady: suspend () -> Boolean = { true },
        refresh: suspend (String) -> CollectionTxSyncResult,
    ) = InboundCollectionRefreshCoordinator(
        scope = backgroundScope,
        awaitReady = awaitReady,
        refresh = refresh,
        retryDelaysMs = retryDelaysMs,
    )
}
