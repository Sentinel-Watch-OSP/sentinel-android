package com.samourai.sentinel.data.repository

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PayloadLockedException
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.db.PayloadReadException
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondStore
import com.samourai.sentinel.util.CollectionImportDecision
import com.samourai.sentinel.util.applyCollectionImportPlan
import com.samourai.sentinel.util.dataBaseScope
import com.samourai.sentinel.util.planCollectionImport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.util.*
import kotlin.collections.ArrayList

class CollectionRepository {

    // #93-C: field sealed - census (post-#97, re-verified post-#151,
    // main+test) has zero external references; access goes through
    // collectionsSnapshot(), findById(), and the locked mutators below.
    // Sealing makes the #89 lock-jumping shape structurally impossible
    // in future code.
    private val pubKeyCollections: ArrayList<PubKeyCollection> = arrayListOf()
    val collectionsLiveData: MutableLiveData<ArrayList<PubKeyCollection>> = MutableLiveData()

    /**
     * Set when the on-disk payload exists but could not be decoded.
     *
     * While this is true the repository will REFUSE to persist, because the
     * in-memory list does not reflect reality and writing it would destroy the
     * user's collections.
     */
    private val readFailure: MutableLiveData<String?> = MutableLiveData(null)

    fun readFailure(): LiveData<String?> = readFailure

    @Volatile
    private var isPayloadUsable = false

    /**
     * #289: false until this process has successfully read the payload
     * (or the user has explicitly reset). An export of the in-memory
     * list before that is an empty backup that reports success.
     */
    fun isPayloadLoaded(): Boolean = isPayloadUsable

    /**
     * Serializes every write to the single payload file.
     *
     * The previous `@Synchronized fun sync()` only guarded the *launching* of the
     * coroutine - the lock was released as soon as `launch` returned, so the
     * actual file writes still raced and could truncate each other.
     */
    private val writeMutex = Mutex()

    /**
     * Keys and derivation purposes last stored for each collection id.
     * A later [update] compares against this, not against the live
     * object: callers mutate that object in place before they call
     * update, so the list no longer holds the previous paths.
     */
    private val registrationPaths = HashMap<String, List<Pair<String, Int>>>()

    /**
     * #787: a payload write was refused because the idle lock had paused
     * the session. The in-memory list is still the one to persist, after
     * a fresh unlock. Never written as an empty stand-in.
     */
    @Volatile
    private var persistAfterUnlock = false

    internal fun flushDeferredPersist() {
        if (!persistAfterUnlock) return
        if (AccessFactory.getInstance(null).payloadSession.isPaused) return
        persistAfterUnlock = false
        sync()
    }

    private val sentinelCollectionStore: SentinelCollectionStore by inject(SentinelCollectionStore::class.java)

    /**
     * #89: deep structural snapshot for callers that must iterate collections
     * without racing import/edit mutations. The outer list and every
     * collection's `pubs` list are fresh copies; the `PubKeyModel` elements
     * are shared, so field updates remain visible - this guarantees
     * structural stability, not field immutability.
     */
    fun collectionsSnapshot(): ArrayList<PubKeyCollection> =
        synchronized(pubKeyCollections) {
            pubKeyCollections.mapTo(ArrayList()) { it.copy(pubs = ArrayList(it.pubs)) }
        }

    /**
     * Adds [pubKeyCollection] and schedules the payload write. The
     * result completes true once that write has landed on disk, and
     * false if it was skipped or failed (see [sync]).
     */
    fun addNew(pubKeyCollection: PubKeyCollection): Deferred<Boolean> {
        // #89: mutators now hold the same monitor the readers lock on. The
        // previous bare add/delete/update raced xpubVotes' synchronized read
        // and every bare external reader (CME on the backup-import path).
        synchronized(pubKeyCollections) {
            pubKeyCollection.id = UUID.randomUUID().toString()
            pubKeyCollections.add(pubKeyCollection)
            rememberRegistrationPaths(pubKeyCollection)
        }
        dropFailedPathRegistrations()
        return this.sync()
    }

    /**
     * Applies a non-clearing import as one write.
     *
     * The plan is taken from the collections held right now, under the
     * same lock as the write. Exact key sets and a unique subset or
     * superset merge on their own. Any other shared-key case stays
     * unresolved unless [decisions] chooses it, and an unresolved
     * collection fails the import before anything is written. The
     * result is checked against the list it was planned from: an
     * existing collection has to still be there, and its keys stay,
     * with new keys only appended. The payload write is awaited. If
     * the check or the write fails, the in-memory list is left as it
     * was, so a later sync cannot persist a partial import.
     */
    internal suspend fun applyCollectionImport(
        incoming: List<PubKeyCollection>,
        decisions: Map<Int, CollectionImportDecision> = emptyMap(),
    ) {
        withContext(Dispatchers.IO) {
            if (AccessFactory.getInstance(null).payloadSession.isPaused) {
                throw PayloadLockedException()
            }
            writeMutex.withLock {
                synchronized(pubKeyCollections) {
                    if (!isPayloadUsable) {
                        throw IllegalStateException(
                            "Collections payload is not in a known-good state"
                        )
                    }
                    val before = pubKeyCollections.map { collection ->
                        collection.copy(pubs = ArrayList(collection.pubs.map { it.copy() }))
                    }
                    val plan = planCollectionImport(before, incoming, decisions)
                    val next = applyCollectionImportPlan(before, plan)
                    sentinelCollectionStore.getCollectionStore().write(next)
                    pubKeyCollections.clear()
                    pubKeyCollections.addAll(next)
                    rebuildRegistrationPaths()
                    pruneFoundAddresses(next)
                }
            }
        }
        dropFailedPathRegistrations()
        this.emit()
    }

    fun delete(index: Int) {
        synchronized(pubKeyCollections) {
            if (index < 0 || index >= pubKeyCollections.size) return
            val removed = pubKeyCollections.removeAt(index)
            registrationPaths.remove(removed.id)
        }
        dropFailedPathRegistrations()
        this.sync()
    }

    /**
     * #444: reorders the collection at [fromIndex] to [toIndex] (drag).
     * Same monitor + sync discipline as delete(): the ArrayList order IS
     * the persisted order - the whole list serializes into the one
     * payload - so a reorder persists by construction and backup/restore
     * carries it. No payload schema, no migration. Bounds-checked like
     * delete(); a no-op move never writes.
     */
    fun move(fromIndex: Int, toIndex: Int) {
        synchronized(pubKeyCollections) {
            if (fromIndex == toIndex) return
            if (fromIndex < 0 || fromIndex >= pubKeyCollections.size) return
            if (toIndex < 0 || toIndex >= pubKeyCollections.size) return
            pubKeyCollections.add(toIndex, pubKeyCollections.removeAt(fromIndex))
        }
        this.sync()
    }

    /**
     * Replaces the collection at [index]. Returns null when the index is
     * out of range and nothing changed; otherwise the outcome of the
     * payload write, as for [addNew].
     */
    fun update(pubKeyCollection: PubKeyCollection, index: Int): Deferred<Boolean>? {
        val pathsChanged = synchronized(pubKeyCollections) {
            if (index < 0 || index >= pubKeyCollections.size) return null
            val existingId = pubKeyCollections[index].id
            val changed = registrationPathsChanged(existingId, pubKeyCollection)
            pubKeyCollections[index] = pubKeyCollection
            pubKeyCollections[index].updateBalance()
            if (existingId.isNotEmpty() && existingId != pubKeyCollections[index].id) {
                registrationPaths.remove(existingId)
            }
            rememberRegistrationPaths(pubKeyCollections[index])
            changed
        }
        // Balance and lastRefreshed writes must not drop an in-flight
        // registration. A real key or purpose change still does.
        if (pathsChanged) dropFailedPathRegistrations()
        return this.sync()
    }


    fun findById(id: String): PubKeyCollection? {
        // #89: bare find could CME against a concurrent mutator. Returns the
        // LIVE object on purpose - callers (CollectionEdit) mutate it and
        // then persist via update(), which resolves by data-class equality.
        return synchronized(pubKeyCollections) {
            pubKeyCollections.find { it.id == id }
        }
    }

    /**
     * AWAITED persistence (#48): sync() launches its disk write on
     * dataBaseScope fire-and-forget, so N addNew() calls queue N writes
     * (list snapshots of 1, 2, ... N collections). A restart-triggered
     * read() can take writeMutex before those coroutines start and see a
     * partial list - the "imported 1 of 3, second attempt got all 3" bug.
     * This variant waits for the queued writes, then writes the complete
     * list inline, and rethrows write failures so callers report honestly.
     */
    suspend fun syncNow() {
        if (!isPayloadUsable) {
            Timber.w("syncNow() suppressed: payload is not in a known-good state")
            emit()
            return
        }
        val snapshot: ArrayList<PubKeyCollection>
        synchronized(pubKeyCollections) {
            val dupRemoved = pubKeyCollections.distinctBy { it.id }
            pubKeyCollections.clear()
            pubKeyCollections.addAll(dupRemoved)
            // #89: deep copy. Data-class copy() is shallow - the previous
            // snapshot only owned the outer list, so the IO writer could
            // still CME serializing a collection's pubs while import/edit
            // mutated it.
            snapshot = ArrayList(pubKeyCollections.map { it.copy(pubs = ArrayList(it.pubs)) })
        }
        withContext(Dispatchers.IO) {
            if (AccessFactory.getInstance(null).payloadSession.isPaused) {
                persistAfterUnlock = true
                return@withContext
            }
            try {
                writeMutex.withLock {
                    sentinelCollectionStore.getCollectionStore().write(snapshot)
                }
            } catch (e: PayloadLockedException) {
                persistAfterUnlock = true
                return@withContext
            }
            pruneFoundAddresses(snapshot)
        }
        this.emit()
    }

    /**
     * Gap probe: after a collections write, the stored found addresses
     * follow the list just written. A deleted collection's entries go,
     * and so do the entries of a key removed from a collection. Only
     * called after a write that landed, so never against a list that
     * was not read. A found payload that can't be read is left alone.
     */
    private fun pruneFoundAddresses(written: List<PubKeyCollection>) {
        try {
            FoundBeyondStore.shared.pruneTo(written)
        } catch (e: Exception) {
            Timber.e("found-beyond prune %s", e.javaClass.simpleName)
        }
    }

    /**
     * write changes to the db
     * sync needs to be called after changing collection (edit,delete,add)
     *
     * The write is not awaited here. The result completes true once the
     * snapshot is on disk, and false when the write was suppressed
     * because the payload is not usable, when it threw, or when the
     * coroutine never ran. Callers that only need the write queued can
     * ignore it.
     */
    fun sync(): Deferred<Boolean> {
        val written = CompletableDeferred<Boolean>()
        if (AccessFactory.getInstance(null).payloadSession.isPaused) {
            persistAfterUnlock = true
            written.complete(false)
            return written
        }
        val job = dataBaseScope.launch(Dispatchers.IO) {
            // Check at write time: usability can flip between the call
            // and this coroutine's dispatch.
            if (AccessFactory.getInstance(null).payloadSession.isPaused) {
                persistAfterUnlock = true
                written.complete(false)
                return@launch
            }
            if (!isPayloadUsable) {
                Timber.w("sync() suppressed: payload is not in a known-good state")
                written.complete(false)
                emit()
                return@launch
            }

            // Snapshot needs to be taken inside the write-mutex block
            // to prevent outdated snapshots being written
            writeMutex.withLock {
                val snapshot: ArrayList<PubKeyCollection>
                synchronized(pubKeyCollections) {
                    val dupRemoved = pubKeyCollections.distinctBy { it.id }
                    pubKeyCollections.clear()
                    pubKeyCollections.addAll(dupRemoved)
                    // Own copy so concurrent mutation cannot race serialization.
                    snapshot = ArrayList(pubKeyCollections.map { it.copy(pubs = ArrayList(it.pubs)) })
                }
                try {
                    sentinelCollectionStore.getCollectionStore().write(snapshot)
                    pruneFoundAddresses(snapshot)
                    written.complete(true)
                } catch (e: PayloadLockedException) {
                    // The idle lock won the race. Keep the in-memory list
                    // and write it after unlock. Not a damaged payload.
                    persistAfterUnlock = true
                    written.complete(false)
                } catch (e: Exception) {
                    Timber.e(e, "Failed to persist collections")
                    written.complete(false)
                }
            }
            this@CollectionRepository.emit()
        }
        // A cancelled or failed launch never reaches the branches above.
        job.invokeOnCompletion { written.complete(false) }
        return written
    }

    /**
     * Loads collections from disk.
     *
     * Critically, this is NON-DESTRUCTIVE: the in-memory list is only replaced
     * once the payload has been successfully decoded. Previously the list was
     * cleared *before* the read was attempted, so any failure left an empty list
     * that the next sync() would happily write to disk.
     */
    suspend fun read() = withContext(Dispatchers.IO) {
        try {
            val readValue: ArrayList<PubKeyCollection>? = writeMutex.withLock {
                sentinelCollectionStore.getCollectionStore().readOrThrow<ArrayList<PubKeyCollection>>()
            }

            // Only mutate shared state after a successful decode.
            synchronized(pubKeyCollections) {
                pubKeyCollections.clear()
                if (readValue != null) {
                    pubKeyCollections.addAll(readValue.distinctBy { it.id })
                }
                rebuildRegistrationPaths()
            }
            isPayloadUsable = true
            readFailure.postValue(null)
        } catch (e: PayloadLockedException) {
            // Locked, not damaged. Leave the list and the usable flag
            // alone so a later sync cannot persist an empty wallet.
            throw e
        } catch (e: PayloadReadException) {
            // Leave pubKeyCollections untouched and block writes so we do not
            // overwrite recoverable data.
            Timber.e(e, "Collections payload unreadable; writes are now blocked")
            isPayloadUsable = false
            readFailure.postValue(e.message)
            throw e
        }
        emit()
    }


    private fun emit() {
        // #89: deep copy. Observers receive structurally stable snapshots, so
        // inner pubs mutation during import can no longer CME a consumer
        // iterating what it was handed.
        val array = synchronized(pubKeyCollections) {
            pubKeyCollections.distinctBy { it.id }
                .mapTo(ArrayList()) { it.copy(pubs = ArrayList(it.pubs)) }
        }
        collectionsLiveData.postValue(array)
    }

    /**
     * Replaces [pubKeyCollection] where it is held. Returns null when it
     * is no longer in the repository, so nothing changed and nothing is
     * written; otherwise the outcome of the payload write, as for [addNew].
     */
    fun update(pubKeyCollection: PubKeyCollection): Deferred<Boolean>? {
        // #89: contains/indexOf raced mutators between the two scans; resolve
        // the index under one lock acquisition instead.
        val index = synchronized(pubKeyCollections) {
            val idx = this.pubKeyCollections.indexOf(pubKeyCollection)
            if (idx == -1) null else idx
        }
        return if (index != null) this.update(pubKeyCollection, index) else null
    }

    suspend fun remove(id: String): Unit = withContext(Dispatchers.IO) {
        // #89: find/remove raced readers; mutation now under the monitor.
        synchronized(pubKeyCollections) {
            val item = pubKeyCollections.find { it.id == id }
            pubKeyCollections.remove(item)
            if (item != null) registrationPaths.remove(item.id)
        }
        dropFailedPathRegistrations()
        sync()
    }

    /**
     * Deliberately clears all collections. Only for the explicit
     * "clear wallet" / "replace on import" flows.
     */
    fun reset() {
        synchronized(pubKeyCollections) {
            this.pubKeyCollections.clear()
            registrationPaths.clear()
        }
        dropFailedPathRegistrations()
        // An intentional reset must be allowed to persist even if a prior read failed.
        isPayloadUsable = true
        this.sync()
    }

    /** A key or purpose change means the failed-path set may name keys that are gone. */
    private fun dropFailedPathRegistrations() {
        com.samourai.sentinel.ui.settings.KeyRegistrationBurst.discardFailedPaths()
    }

    /** Pub key plus BIP purpose. Balance, labels, and indexes are not part of it. */
    private fun pathSignature(collection: PubKeyCollection): List<Pair<String, Int>> =
        collection.pubs
            .map { it.pubKey to it.getPurpose() }
            .sortedWith(compareBy({ it.first }, { it.second }))

    private fun rememberRegistrationPaths(collection: PubKeyCollection) {
        if (collection.id.isEmpty()) return
        registrationPaths[collection.id] = pathSignature(collection)
    }

    private fun rebuildRegistrationPaths() {
        registrationPaths.clear()
        pubKeyCollections.forEach { rememberRegistrationPaths(it) }
    }

    /**
     * True when [incoming] does not have the keys and purposes we last
     * stored for [existingId]. No stored baseline counts as a change, so
     * a key edit cannot hide behind a missing snapshot.
     */
    private fun registrationPathsChanged(existingId: String, incoming: PubKeyCollection): Boolean {
        val before = if (existingId.isEmpty()) null else registrationPaths[existingId]
        return before != pathSignature(incoming)
    }

}
