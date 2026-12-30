package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.SentinelCollectionStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.koin.java.KoinJavaComponent
import com.samourai.sentinel.data.PubKeyCollection
import timber.log.Timber

/**
 * Stored found-beyond addresses, in their own app payload
 * (`found.beyond.payload`), encrypted like the others when a PIN is set
 * and erased with them.
 *
 * Nothing is written until the stored copy has been read: a payload that
 * cannot be read (locked, corrupt) makes [update] fail instead of
 * replacing it with a shorter list.
 */
class FoundBeyondStore(private val recordProvider: () -> PayloadRecord) {

    private val record by lazy { recordProvider() }
    private val state = MutableStateFlow<List<FoundBeyondAddress>>(emptyList())
    private var loaded = false

    val entries: StateFlow<List<FoundBeyondAddress>> get() = state.asStateFlow()

    @Synchronized
    fun load(): List<FoundBeyondAddress> {
        if (!loaded) {
            state.value = record.readOrThrow<ArrayList<FoundBeyondAddress>>()?.filterNotNull().orEmpty()
            loaded = true
        }
        return state.value
    }

    fun hasEntriesFor(collectionId: String): Boolean = load().any { it.collectionId == collectionId }

    @Synchronized
    fun update(transform: (List<FoundBeyondAddress>) -> List<FoundBeyondAddress>) {
        val current = load()
        val next = transform(current)
        if (next == current) return
        record.write(ArrayList(next))
        state.value = next
    }

    fun removeCollection(collectionId: String) = update { list -> list.filterNot { it.collectionId == collectionId } }

    /** Forgets the entries of [pubKeys] in [collectionId] (all of the collection when null). */
    fun forget(collectionId: String, pubKeys: Set<String>?) = update { forgetFound(it, collectionId, pubKeys) }

    /** Prunes against the full list of collections just written. See [pruneFoundTo]. */
    fun pruneTo(collections: List<PubKeyCollection>) = update { pruneFoundTo(it, collections) }

    /**
     * Erase: drops every entry, in memory and on disk, whether or not the
     * stored copy could be read. The wipe deletes the payload files
     * afterwards; this keeps the in-memory copy from being written back.
     */
    @Synchronized
    fun forgetAll() {
        state.value = emptyList()
        loaded = true
        try {
            record.write(ArrayList<FoundBeyondAddress>())
        } catch (e: Exception) {
            Timber.e("found-beyond erase %s", e.javaClass.simpleName)
        }
    }

    companion object {
        val shared: FoundBeyondStore by lazy {
            FoundBeyondStore { KoinJavaComponent.get<SentinelCollectionStore>(SentinelCollectionStore::class.java).getFoundBeyond() }
        }
    }
}

/**
 * Accounts whose found addresses could not be read on their last
 * refresh (in memory only). The account's own Dojo data is applied as
 * usual; only the found part is missing until a later read succeeds.
 */
object FoundReadHealth {
    private val state = MutableStateFlow<Set<String>>(emptySet())

    val unavailable: StateFlow<Set<String>> get() = state.asStateFlow()

    private fun slot(collectionId: String, pubKey: String) = collectionId + "\u0000" + pubKey

    fun markUnavailable(collectionId: String, pubKey: String) = state.update { it + slot(collectionId, pubKey) }

    fun clear(collectionId: String, pubKey: String) = state.update { it - slot(collectionId, pubKey) }

    fun isUnavailable(collectionId: String, pubKey: String): Boolean = slot(collectionId, pubKey) in state.value

    fun clearAll() {
        state.value = emptySet()
    }
}
