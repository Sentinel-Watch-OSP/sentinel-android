package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.repository.SyncFailureKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #729: the one decision behind every "couldn't confirm this address
 * is unused" note, against the real sources: the process-wide sync
 * state and the per-pub marks the sync writes.
 */
class SyncFreshnessTest {

    @Before
    fun setUp() {
        // a plain JVM test: no app preferences to read the network from
        PubSyncHealth.isTestnet = { false }
        PubSyncHealth.clearAll()
        SyncStateBus.syncState.postValueNow(SyncState.Idle)
    }

    @After
    fun tearDown() {
        PubSyncHealth.clearAll()
        SyncStateBus.syncState.postValueNow(SyncState.Idle)
    }

    private fun androidx.lifecycle.MutableLiveData<SyncState>.postValueNow(state: SyncState) {
        // no main looper in a JVM test: set the backing value directly
        val field = androidx.lifecycle.LiveData::class.java.getDeclaredField("mData")
        field.isAccessible = true
        field.set(this, state)
    }

    private fun decide(
        keys: List<String>,
        inFlight: Boolean = false,
        failed: Set<String> = emptySet(),
        incomplete: Set<String> = emptySet(),
        synced: Set<String> = keys.toSet(),
    ) = freshnessStateOf(keys, inFlight, { it in failed }, { it in incomplete }, { it in synced })

    @Test
    fun `every key synced in this process, complete, nothing running is confirmed`() {
        assertEquals(FreshnessState.CONFIRMED, decide(listOf("a", "b")))
    }

    @Test
    fun `a key that has not synced since launch is not confirmed`() {
        assertEquals(FreshnessState.NOT_SYNCED, decide(listOf("a", "b"), synced = setOf("a")))
    }

    @Test
    fun `one key failing, or one key incomplete, is enough`() {
        assertEquals(FreshnessState.FAILED, decide(listOf("a", "b"), failed = setOf("b")))
        assertEquals(FreshnessState.INCOMPLETE, decide(listOf("a", "b"), incomplete = setOf("a")))
    }

    @Test
    fun `priority is syncing, failed, incomplete, not synced`() {
        val all = listOf("a")
        assertEquals(
            FreshnessState.SYNCING,
            decide(all, inFlight = true, failed = setOf("a"), incomplete = setOf("a"), synced = emptySet()),
        )
        assertEquals(
            FreshnessState.FAILED,
            decide(all, failed = setOf("a"), incomplete = setOf("a"), synced = emptySet()),
        )
        assertEquals(FreshnessState.INCOMPLETE, decide(all, incomplete = setOf("a"), synced = emptySet()))
        assertEquals(FreshnessState.NOT_SYNCED, decide(all, synced = emptySet()))
    }

    @Test
    fun `an empty key list has nothing to doubt`() {
        assertEquals(FreshnessState.CONFIRMED, decide(emptyList()))
    }

    @Test
    fun `the live decision reads the pub marks the sync writes`() {
        assertEquals(FreshnessState.NOT_SYNCED, currentFreshnessState(listOf("k")))
        PubSyncHealth.markSynced("k", 1_000L, incompleteHistory = false)
        assertEquals(FreshnessState.CONFIRMED, currentFreshnessState(listOf("k")))
        PubSyncHealth.markSynced("k", 2_000L, incompleteHistory = true)
        assertEquals(FreshnessState.INCOMPLETE, currentFreshnessState(listOf("k")))
        PubSyncHealth.markSynced("k", 3_000L, incompleteHistory = false)
        PubSyncHealth.markFailed("k", SyncFailureKind.TRANSPORT)
        assertEquals(FreshnessState.FAILED, currentFreshnessState(listOf("k")))
        PubSyncHealth.clear("k")
        assertEquals(FreshnessState.CONFIRMED, currentFreshnessState(listOf("k")))
    }

    @Test
    fun `a pairing change forgets what this process synced`() {
        PubSyncHealth.markSynced("k", 1_000L, incompleteHistory = false)
        PubSyncHealth.clearAll()
        assertNull(PubSyncHealth.syncedAtMillis("k"))
        assertEquals(FreshnessState.NOT_SYNCED, currentFreshnessState(listOf("k")))
    }

    @Test
    fun `the live decision reads the process-wide sync state`() {
        PubSyncHealth.markSynced("k", 1_000L, incompleteHistory = false)
        assertFalse(syncRoundInFlight())
        SyncStateBus.syncState.postValueNow(SyncState.Syncing(done = 0, total = 2))
        assertTrue(syncRoundInFlight())
        assertEquals(FreshnessState.SYNCING, currentFreshnessState(listOf("k")))
        SyncStateBus.syncState.postValueNow(SyncState.WaitingForTor())
        assertEquals(FreshnessState.SYNCING, currentFreshnessState(listOf("k")))
        // the terminal states do not hold the note, whatever the round's own flag still says
        SyncStateBus.syncState.postValueNow(SyncState.Success(5_000L))
        assertEquals(FreshnessState.CONFIRMED, currentFreshnessState(listOf("k")))
        SyncStateBus.syncState.postValueNow(SyncState.Failed("nope"))
        assertEquals(FreshnessState.CONFIRMED, currentFreshnessState(listOf("k")))
    }

    @Test
    fun `a confirmed state has no note, the worst of two states wins`() {
        assertNull(freshnessNoteFor(FreshnessState.CONFIRMED, "Desktop", 1L))
        assertEquals(FreshnessState.SYNCING, freshnessNoteFor(FreshnessState.SYNCING, "Desktop", 1L)!!.state)
        assertEquals(FreshnessState.FAILED, worseFreshness(FreshnessState.CONFIRMED, FreshnessState.FAILED))
        assertEquals(FreshnessState.NOT_SYNCED, worseFreshness(FreshnessState.NOT_SYNCED, FreshnessState.CONFIRMED))
    }

    @Test
    fun `the last good sync is the oldest proven time when every key has one, else never`() {
        PubSyncHealth.markSynced("a", 300L, incompleteHistory = false)
        PubSyncHealth.markSynced("b", 200L, incompleteHistory = true)
        assertEquals(200L, lastGoodSyncOf(listOf("a", "b")))
        assertEquals("a key with no proven sync is never, not a stored time", 0L, lastGoodSyncOf(listOf("a", "c")))
        assertEquals(0L, lastGoodSyncOf(emptyList()))
    }

    @Test
    fun `an unproven round leaves the last good sync where it was`() {
        PubSyncHealth.markSynced("a", 300L, incompleteHistory = false)
        PubSyncHealth.markUnconfirmed("a")
        assertEquals(300L, lastGoodSyncOf(listOf("a")))
        assertTrue(PubSyncHealth.hasIncompleteHistory("a"))
    }

    @Test
    fun `the first of two states wins unless it is confirmed`() {
        assertEquals(FreshnessState.SYNCING, worseFreshness(FreshnessState.SYNCING, FreshnessState.CONFIRMED))
        assertEquals(FreshnessState.FAILED, worseFreshness(FreshnessState.FAILED, FreshnessState.CHANGED))
        assertEquals(FreshnessState.CHANGED, worseFreshness(FreshnessState.CONFIRMED, FreshnessState.CHANGED))
        assertEquals(FreshnessState.CONFIRMED, worseFreshness(FreshnessState.CONFIRMED, FreshnessState.CONFIRMED))
    }

    @Test
    fun `a mark made on one network never speaks for the same key on the other`() {
        var testnet = false
        PubSyncHealth.isTestnet = { testnet }
        PubSyncHealth.markSynced("key", 100L, incompleteHistory = false)
        PubSyncHealth.markFailed("key2", SyncFailureKind.DOJO)
        PubSyncHealth.markUnconfirmed("key3")
        assertEquals(100L, PubSyncHealth.syncedAtMillis("key"))
        testnet = true
        assertNull(PubSyncHealth.syncedAtMillis("key"))
        assertFalse(PubSyncHealth.isHidden("key2"))
        assertNull(PubSyncHealth.kindOf("key2"))
        assertFalse(PubSyncHealth.hasIncompleteHistory("key3"))
        assertEquals(FreshnessState.NOT_SYNCED, freshnessStateOf(listOf("key"), false, { PubSyncHealth.isHidden(it) }, { PubSyncHealth.hasIncompleteHistory(it) }, { PubSyncHealth.syncedAtMillis(it) != null }))
        testnet = false
        assertTrue(PubSyncHealth.isHidden("key2"))
        assertTrue(PubSyncHealth.hasIncompleteHistory("key3"))
    }

    @Test
    fun `a view trigger trusts a proven sync inside the window and not past it`() {
        PubSyncHealth.markSynced("k", 1_000L, incompleteHistory = false)
        assertTrue(collectionFreshWithin(listOf("k"), nowMs = 1_000L))
        assertTrue(collectionFreshWithin(listOf("k"), nowMs = 61_000L))
        assertFalse("one past the boundary is not fresh", collectionFreshWithin(listOf("k"), nowMs = 61_001L))
    }

    @Test
    fun `a view trigger does not trust a sync stamped later than now`() {
        // The wall clock moved backward after the proven sync, so the
        // stamp sits in the future and its age is unknown.
        PubSyncHealth.markSynced("k", 601_000L, incompleteHistory = false)
        assertFalse("a stamp 10 minutes ahead is not fresh", collectionFreshWithin(listOf("k"), nowMs = 1_000L))
        assertFalse("a stamp 1 ms ahead is not fresh", collectionFreshWithin(listOf("k"), nowMs = 600_999L))
        assertTrue("once the clock reaches the stamp it is fresh again", collectionFreshWithin(listOf("k"), nowMs = 601_000L))
        assertTrue(collectionFreshWithin(listOf("k"), nowMs = 661_000L))
    }

    @Test
    fun `a view trigger never trusts a key without a proven sync`() {
        PubSyncHealth.markSynced("a", 1_000L, incompleteHistory = false)
        assertFalse(collectionFreshWithin(listOf("a", "b"), nowMs = 1_000L))
        assertFalse(collectionFreshWithin(listOf("c"), nowMs = 1_000L))
        assertFalse(collectionFreshWithin(emptyList(), nowMs = 1_000L))
    }
}
