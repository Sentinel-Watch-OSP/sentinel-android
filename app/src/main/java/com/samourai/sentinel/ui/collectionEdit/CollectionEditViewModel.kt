package com.samourai.sentinel.ui.collectionEdit

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.util.apiScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent
import org.koin.java.KoinJavaComponent.inject

class CollectionEditViewModel : ViewModel() {
    private val repository: CollectionRepository by inject(CollectionRepository::class.java)
    private val transactionsRepository: TransactionsRepository by inject(TransactionsRepository::class.java)
    val message: MutableLiveData<String> = MutableLiveData("")
    private val pubKeyCollectionLiveData: MutableLiveData<PubKeyCollection> = MutableLiveData()
    private val pubKeys: MutableLiveData<ArrayList<PubKeyModel>> = MutableLiveData()

    /**
     * Set synchronously on the first admission, before the handoff token
     * is taken. An in-process recreation keeps this ViewModel, so the
     * activity must not take the token or import again. A process death
     * constructs a new ViewModel and admits from scratch.
     */
    private var editorAdmitted = false

    /**
     * The name field, captured when the activity is saved. It is not the
     * repository label: Save is what publishes that. Null until the first
     * save-instance, so a fresh screen still shows the stored label.
     */
    private var nameDraft: String? = null

    /** Handoff imports released to the Dojo by this editor. Recreation must not add more. */
    internal var importsRequested: Int = 0
        private set

    /**
     * Keys added on this screen that the Dojo has not been told about,
     * by public key. A key waits here until an explicit Save writes it
     * to the collection, because only then has the user confirmed it.
     * Removing a key or editing a label writes the keys that are already
     * stored and leaves these in the draft. Leaving without saving drops
     * the list, and nothing goes to the Dojo.
     */
    private val pendingImports = LinkedHashMap<String, PubKeyModel>()

    /**
     * Where a confirmed key is registered. The screen sets it while it
     * is showing. With no sink a confirmed key stays queued. The second
     * argument is the outcome of the payload write that stored the key;
     * the sink must not reach the Dojo unless it completes true.
     */
    internal var importSink: ((PubKeyModel, Deferred<Boolean>) -> Unit)? = null

    private val registrations = java.util.concurrent.CopyOnWriteArrayList<Job>()

    /**
     * The explicit Save. True only after an add or an update that the
     * repository applied. A collection or key list that has not been
     * delivered yet, or a collection that is no longer in the repository,
     * returns false and releases nothing, so the activity can stay open.
     * Queued keys that this write stores are handed to the sink with the
     * write's outcome.
     */
    fun save(): Boolean = persist(label = null)

    /**
     * Same as [save], and publishes [label] onto the collection only once
     * the write is actually going to happen.
     */
    fun save(label: String): Boolean = persist(label)

    private fun persist(label: String?): Boolean {
        val collection = pubKeyCollectionLiveData.value ?: return false
        val keys = pubKeys.value ?: return false
        if (label != null) {
            collection.collectionLabel = label
        }
        val written: Deferred<Boolean>
        if (collection.id == "") {
            // #93: publication point - publishes the fully-formed
            // scratch list (birth-phase object; nothing can
            // observe it between here and addNew).
            collection.pubs = ArrayList(keys)
            written = repository.addNew(collection)
            message.postValue("Saved...")
        } else {
            // #93: publication point - the swap publishes the
            // fully-formed scratch list; update()'s monitor owns
            // structural safety from here (deep copy under the
            // outer lock).
            collection.pubs = ArrayList(keys)
            // Null: the collection is no longer in the repository, so
            // nothing was stored and nothing may reach the Dojo.
            written = repository.update(collection) ?: return false
            // Save used to post this same instance back through
            // getCollection(). The screen's observer binds the name
            // field and rebuilds the key list on every emission, so
            // that post was an intermediate reset in the middle of
            // leaving the screen (another setText, another watcher,
            // another recycler setup). Persistence is the update()
            // above; the field draft is committed by the activity
            // before this runs.
            message.postValue("Collection Updated")
        }
        releaseConfirmedImports(keys, written)
        return true
    }

    /**
     * The write behind removing a key or editing a label. It stores the
     * keys that are already in the collection and leaves keys added on
     * this screen in the draft, so they are neither stored nor sent to
     * the Dojo until the explicit Save. A collection that has never been
     * saved is not written at all: it has no confirmed name or keys yet.
     */
    private fun persistStoredKeys() {
        val collection = pubKeyCollectionLiveData.value ?: return
        val keys = pubKeys.value ?: return
        if (collection.id == "") return
        collection.pubs = keys.filterTo(ArrayList()) { it.pubKey !in pendingImports }
        repository.update(collection)
    }

    /**
     * Hands every queued key that the write just stored to the sink, once,
     * together with that write's outcome. A key that is not in the stored
     * list stays queued.
     */
    private fun releaseConfirmedImports(stored: List<PubKeyModel>, written: Deferred<Boolean>) {
        val sink = importSink ?: return
        if (pendingImports.isEmpty()) return
        val storedKeys = stored.mapTo(HashSet()) { it.pubKey }
        val confirmed = pendingImports.values.filter { it.pubKey in storedKeys }
        confirmed.forEach { key ->
            pendingImports.remove(key.pubKey)
            importsRequested += 1
            sink(key, written)
        }
    }

    internal fun isEditorAdmitted(): Boolean = editorAdmitted

    internal fun admitEditor() {
        editorAdmitted = true
    }

    internal fun rememberNameDraft(text: String) {
        nameDraft = text
    }

    internal fun nameDraft(): String? = nameDraft

    /** Queues a key for the Dojo. Nothing is sent until the key is stored. */
    internal fun queueImport(key: PubKeyModel) {
        pendingImports[key.pubKey] = key
    }

    internal fun pendingImportCount(): Int = pendingImports.size

    internal fun trackRegistration(job: Job) {
        registrations.removeAll { it.isCompleted }
        registrations.add(job)
    }

    internal fun registrationsInFlight(): List<Job> = registrations.toList()

    /**
     * Runs [refresh] for [collectionId] after every registration that is
     * in flight now has finished, so the refreshed collection is fetched
     * from a Dojo that already knows its new keys. Runs on the app scope
     * because the screen is closing when this is called.
     */
    internal fun refreshAfterRegistrations(
        collectionId: String,
        refresh: suspend (String) -> Unit,
    ): Job {
        val inFlight = registrationsInFlight()
        return apiScope.launch {
            inFlight.joinAll()
            refresh(collectionId)
        }
    }

    /** True if [pubKey] is in the draft, stored or not. */
    internal fun draftHasKey(pubKey: String): Boolean =
        pubKeys.value?.any { it.pubKey == pubKey } == true


    fun setCollection(pubKeyCollection: PubKeyCollection) {
        pubKeyCollectionLiveData.postValue(pubKeyCollection)
    }

    fun setPubKeys(items: ArrayList<PubKeyModel>) {
        // #93: the VM owns a scratch copy from handoff on - callers may
        // pass the findById-LIVE pubs list (CollectionEditActivity's
        // checkIntent paths do), and every edit below would otherwise
        // race a concurrent snapshot deep-copy. Scratch keeps the live
        // list untouched until save() publishes the fully-formed state
        // by reference swap.
        pubKeys.postValue(ArrayList(items))
    }

    fun getCollection(): LiveData<PubKeyCollection> {
        return pubKeyCollectionLiveData;
    }

    fun getPubKeys(): LiveData<ArrayList<PubKeyModel>> {
        return pubKeys
    }

    fun removePubKey(it: Int) {
        val keys = pubKeys.value
        keys?.removeAt(it)?.let { removed -> pendingImports.remove(removed.pubKey) }
        pubKeys.postValue(keys)
        persistStoredKeys()
    }

    fun updateKey(index: Int, model: PubKeyModel) {
        val keys = pubKeys.value
        if (keys != null) {
            keys[index] = model
            this.pubKeys.postValue(keys)
        }
        persistStoredKeys()
    }

    suspend fun removeCollection(id: String) {
        val collection = repository.findById(id)
        collection?.pubs?.forEach {
            transactionsRepository.removeTxsRelatedToPubKey(it, collection.id)
        }
        repository.remove(id)
    }


}