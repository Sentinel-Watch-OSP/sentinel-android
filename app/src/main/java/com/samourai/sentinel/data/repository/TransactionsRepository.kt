package com.samourai.sentinel.data.repository

import androidx.lifecycle.LiveData
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.ApiService.ApiNotConfigured
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.WalletResponse
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.db.dao.TxEntropyDao
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.whirlpool.BadbankAccountLabeler
import com.samourai.sentinel.data.whirlpool.LabelBadbankAccountSink
import com.samourai.sentinel.data.whirlpool.WhirlpoolAutoWriter
import com.samourai.sentinel.data.db.entity.TxEntropy
import com.samourai.sentinel.data.entropy.ENTROPY_FEATURE_ENABLED
import com.samourai.sentinel.data.entropy.EsploraTxAdapter
import com.samourai.sentinel.data.entropy.TxEntropyIngest
import com.samourai.sentinel.data.whirlpool.WhirlpoolBackfill
import com.samourai.sentinel.data.whirlpool.BadbankLabeler
import com.samourai.sentinel.data.whirlpool.WhirlpoolTxAdapter
import com.samourai.sentinel.data.whirlpool.WhirlpoolTxView
import com.samourai.sentinel.data.whirlpool.WhirlpoolLabelSink
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.helpers.fromUntrustedJson
import com.samourai.sentinel.ui.utils.logThreadInfo
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import com.samourai.sentinel.util.UtxoMetaUtil
import com.samourai.sentinel.util.apiScope
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondStore
import com.samourai.sentinel.ui.dojo.gapprobe.FoundMerge
import com.samourai.sentinel.ui.dojo.gapprobe.FoundReadHealth
import com.samourai.sentinel.ui.dojo.gapprobe.GapProbeConfig
import com.samourai.sentinel.ui.dojo.gapprobe.dojoCovers
import com.samourai.sentinel.ui.dojo.gapprobe.foundMerge
import com.samourai.sentinel.ui.dojo.gapprobe.mergeTxs
import kotlin.jvm.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Response
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

/**
 * sentinel-android
 *
 */


/**
 * Repository class for handling transaction related to a specific collection
 * Each collection needs to maintain its own repo for handling tx's
 * Tx data will be saved in a separate file
 * transactions that belongs to collection will be stored in a separate file
 */

/**
 * #226. An empty reconcile deletes every row for the collection.
 * That is right for a real empty wallet and wrong for a flaky round
 * whose body parsed but carried no fee table (txs) or omitted
 * unspent_outputs (the utxo-only fetch). A non-empty list always writes.
 */
internal fun emptyReconcileAllowed(itemCount: Int, provenEmpty: Boolean): Boolean =
    itemCount > 0 || provenEmpty

/**
 * #475: what one fetchFromServer round proved about a collection's tx
 * history - the sync completion gate's input. Fetched and ProvenEmpty
 * let a round pass; Indeterminate must not ride a Success banner.
 */
sealed interface CollectionTxSyncResult {
    /** Rows were fetched this round and reconciled into the table. */
    data class Fetched(val rowCount: Int) : CollectionTxSyncResult

    /** The server proved the wallet empty this round; table wiped to match. */
    data object ProvenEmpty : CollectionTxSyncResult

    /**
     * Neither a full fetch nor a proven-empty wallet. A flaky round
     * (#226 guard), an unresolved collection, a dropped saveTx, or a
     * collection where some pubs failed and the rest were written
     * (#530). Counts as a failure in the round's accounting, so the
     * banner shows instead of Success.
     *
     * [kind] says why. Bookkeeping and a gate miss are [SyncFailureKind.LOCAL].
     * A pub the Dojo answered for is [SyncFailureKind.DOJO]. A pub whose
     * call never got a response is [SyncFailureKind.TRANSPORT].
     */
    data class Indeterminate internal constructor(
        internal val kind: SyncFailureKind = SyncFailureKind.LOCAL,
    ) : CollectionTxSyncResult
}

internal fun syncFailureKind(error: Throwable): SyncFailureKind = when {
    error is ApiService.DojoReplyTooLarge -> SyncFailureKind.OVERSIZE
    error is java.io.IOException -> SyncFailureKind.TRANSPORT
    error is ApiService.DojoApiError -> SyncFailureKind.DOJO
    error is UnusableWalletResponse -> SyncFailureKind.DOJO
    else -> SyncFailureKind.LOCAL
}

/**
 * The wallet call returned, but this pub must not apply the body.
 * The message is fixed: a server body, URL, or XPUB is not on the
 * throwable the round logs.
 */
private class UnusableWalletResponse : Exception("wallet response not usable")

class TransactionsRepository {

    private val txDao: TxDao by inject(TxDao::class.java)
    private val utxoDao: UtxoDao by inject(UtxoDao::class.java)
    private val apiService: ApiService by inject(ApiService::class.java)
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)
    private val feeRepository: FeeRepository by inject(FeeRepository::class.java)

    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val whirlpoolBackfill by lazy {
        WhirlpoolBackfill(WhirlpoolAutoWriter(WhirlpoolLabelSink(labelRepository)))
    }
    private val badbankLabeler by lazy {
        BadbankLabeler(WhirlpoolLabelSink(labelRepository))
    }
    private val badbankAccountLabeler by lazy {
        BadbankAccountLabeler(LabelBadbankAccountSink(labelRepository))
    }
    private val txEntropyDao: TxEntropyDao by inject(TxEntropyDao::class.java)
    private val txEntropyIngest by lazy {
        TxEntropyIngest(
            cache = object : TxEntropyIngest.TxEntropyCache {
                override suspend fun findByTxid(txid: String) = txEntropyDao.findByTxid(txid)
                override suspend fun insert(entry: TxEntropy) = txEntropyDao.insert(entry)
            },
            fetcher = { txid ->
                val response = apiService.getTx(txid)
                if (response.isSuccessful) {
                    response.body?.string()?.let { EsploraTxAdapter.fromJson(it) }
                } else {
                    null
                }
            },
        )
    }
    // NOTE: the old `loading: MutableLiveData<MutableList<Boolean>>` counter was
    // removed. Callers now observe HomeViewModel.syncState(), which cannot leak a
    // permanent "loading" entry. See com.samourai.sentinel.core.SyncState.

    //track currently loading collection
    var loadingCollectionId = ""

    /**
     * Replaces [ApiService.getWallet] when set. Production leaves this
     * null. A test uses it to hand back a response whose body is null,
     * which the Dojo client does not produce for a GET.
     */
    @Volatile
    internal var walletFetchOverride: (suspend (String) -> Response)? = null

    fun getTransactionsLiveData(collectionId: String): LiveData<List<Tx>> {
        return txDao.getAllTx(collectionId)
    }

    /** #475: stored-row count for one collection - the round completion gate's proof of history. */
    suspend fun countTxForCollection(collectionId: String): Int =
        txDao.countForCollection(collectionId)

    /**
     * Gap probe: the found addresses of [pub] that the Dojo's own reply
     * for it ([dojo]) doesn't cover yet, read with `/wallet?active=` and
     * shaped like the account's own data. Entries the Dojo now covers are
     * retired here. Null when there is nothing to read.
     */
    private suspend fun foundMergeFor(collectionId: String, pub: PubKeyModel, dojo: WalletResponse): FoundMerge? {
        if (pub.type == AddressTypes.ADDRESS) return null
        val store = FoundBeyondStore.shared
        val entries = try {
            store.load()
        } catch (e: Exception) {
            Timber.e("found-beyond read %s", e.javaClass.simpleName)
            return null
        }
        if (entries.none { it.collectionId == collectionId && it.pubKey == pub.pubKey }) {
            FoundReadHealth.clear(collectionId, pub.pubKey)
            return null
        }
        val own = dojo.addresses?.find { it.address == pub.pubKey }
        val receiveNext = own?.accountIndex ?: pub.account_index
        val changeNext = own?.changeIndex ?: pub.change_index
        val live = entries.filter {
            it.collectionId == collectionId && it.pubKey == pub.pubKey && !dojoCovers(it, receiveNext, changeNext)
        }
        if (live.size != entries.count { it.collectionId == collectionId && it.pubKey == pub.pubKey }) {
            try {
                store.update { list ->
                    list.filterNot {
                        it.collectionId == collectionId && it.pubKey == pub.pubKey && dojoCovers(it, receiveNext, changeNext)
                    }
                }
            } catch (e: Exception) {
                Timber.e("found-beyond retire %s", e.javaClass.simpleName)
            }
        }
        if (live.isEmpty()) {
            FoundReadHealth.clear(collectionId, pub.pubKey)
            return null
        }
        // A failed read of the found addresses must not cost the account
        // its own data: the account's reply is applied as usual and only
        // the found part is left out, marked unavailable for the UI.
        val replies = try {
            live.map { it.address }.distinct().chunked(GapProbeConfig.CHUNK_SIZE).map { chunk ->
                val res = apiService.getWalletForAddresses(chunk)
                res.use {
                    if (!it.isSuccessful) throw UnusableWalletResponse()
                    val body = it.body?.string() ?: throw UnusableWalletResponse()
                    fromUntrustedJson<WalletResponse>(
                        body,
                        maxChars = SafeJson.WALLET_MAX_BYTES,
                        maxValues = SafeJson.WALLET_MAX_VALUES,
                    ) ?: throw UnusableWalletResponse()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e("found-beyond fetch %s", e.javaClass.simpleName)
            FoundReadHealth.markUnavailable(collectionId, pub.pubKey)
            return null
        }
        FoundReadHealth.clear(collectionId, pub.pubKey)
        return foundMerge(pub.pubKey, live, dojo, replies)
    }

    /**
     *  Api call for wallet api
     *  using coroutines concurrent execution
     */
    // Wrapped in withContext(Dispatchers.IO) so Room is never touched on the main
    // thread regardless of which dispatcher the caller used.
    suspend fun fetchFromServer(collectionId: String): CollectionTxSyncResult = withContext(Dispatchers.IO) {
        // #475: the round's proof for the caller's completion gate.
        // Indeterminate until the tx reconcile below proves better;
        // every early return and the ApiNotConfigured arm keep it.
        var txOutcome: CollectionTxSyncResult = CollectionTxSyncResult.Indeterminate()
        // #729: the pubs whose wallet answer was applied in this round, and
        // whether their history walk was complete. They count as synced for
        // Send's freshness notes only once the whole round is proven (the
        // tx reconcile and the utxo save both done, outcome Fetched or
        // ProvenEmpty); on every other exit they are marked unconfirmed.
        val appliedPubs = ArrayList<Pair<String, Boolean>>()
        var roundProven = false
        // #769: account/change counters a /wallet answer carried this
        // round, held until the answer's history is on disk. Applied below
        // as a monotonic max, never a plain write; a jump past the receive
        // gap applies at once and is announced to the user.
        val pendingIndexes = ArrayList<Triple<String, Int, Int>>()
        // #769: saveTx wrote the healthy pubs' history this round, so
        // their own /wallet answers are on disk. A failed sibling pub does
        // not undo that, which is why this is separate from roundProven.
        var historyWritten = false
        // #769: the counters may move. Assigned at the end of the try,
        // after the utxo save, as `roundProven || historyWritten`: the
        // round's proof, or the history write alone when a sibling pub
        // failed (a partial round). A throw or an early return before
        // that point leaves it false and nothing moves.
        var indexesProven = false
        try {
            logThreadInfo("fetchFromServer")
            val collection = collectionRepository.findById(collectionId)
            if (collection == null) {
                // Bookkeeping: the id the round was handed is not in the
                // repository. Not a Dojo body. Off-network siblings are
                // not involved; this lookup is by id.
                Timber.e(
                    "fetchFromServer: tx history indeterminate for $collectionId: " +
                        "collection not in repository"
                )
                return@withContext CollectionTxSyncResult.Indeterminate()
            }
            var newTransactions: ArrayList<Tx> = arrayListOf();
            val utxos: ArrayList<Utxo> = arrayListOf();
            // #226: a fee table is the healthy-round signal. {} is the
            // flaky shape that wiped local history while utxos survived.
            var sawFeeTable = false
            // Older /txs pages are only for Whirlpool auto-labels. Off:
            // still only the wallet page. Stored rows are read later,
            // and only when that page is short of n_tx or this pub
            // already holds rows past the page.
            val autoLabels = prefsUtil.whirlpoolAutoLabels == true
            // #425: the ingest is keyed on its own kill switch, never
            // on the auto-labels toggle. The coupling was 87d0958a
            // convenience ("beside the whirlpool block, same flag"),
            // not a design call: toggle-off installs never rowed any
            // tx. Toggle off still captures the wallet-page window
            // here; walking older pages stays the toggle's own /txs
            // cost decision (TxHistoryPaging).
            val entropyTxids =
                if (ENTROPY_FEATURE_ENABLED) LinkedHashSet<String>() else null
            val jobs: ArrayList<Deferred<Response>> = arrayListOf()
            collection.pubs.forEach {
                val item = apiScope.async {
                    val override = walletFetchOverride
                    if (override != null) override(it.pubKey) else apiService.getWallet(it.pubKey)
                }
                jobs.add(item);
            }

            // #530: one pub's failure must not abandon the others. A
            // thrown fetch, a non-2xx response, a null body, and a body
            // that is not a wallet all land in the lists below. Balances
            // stay as they were; rows are passed to the reconcile as a
            // keep-set so the collection-wide delete cannot drop them.
            val pubFailures = ArrayList<Exception>(collection.pubs.size)
            val failedPubKeys = ArrayList<String>(collection.pubs.size)
            val failedPubKinds = ArrayList<SyncFailureKind>(collection.pubs.size)
            jobs.forEach { job ->
                val index = jobs.indexOf(job)
                loadingCollectionId = collectionId
                try {
                    val res = jobs[index].await()
                    if (!res.isSuccessful || res.body == null) {
                        // HTTP failure or a missing body. Distinct from a
                        // 200 whose txs and fee table are both empty (#226).
                        // Code and index only: the body and the wallet
                        // query stay out of the log.
                        Timber.e(
                            "fetchFromServer: wallet response not usable for $collectionId " +
                                "pub=$index code=${res.code} bodyNull=${res.body == null}"
                        )
                    }
                    if (res.body == null) {
                        throw UnusableWalletResponse()
                    }
                    res.body?.let { it ->
                        val resString = it.string()
                        val pubKeyAssociated = collection.pubs[index]
                        val jsonObject = try {
                            SafeJson.parseObject(
                                resString,
                                maxChars = SafeJson.WALLET_MAX_BYTES,
                                maxValues = SafeJson.WALLET_MAX_VALUES,
                            )
                        } catch (_: org.json.JSONException) {
                            if (res.isSuccessful) {
                                Timber.e(
                                    "fetchFromServer: wallet response not usable for $collectionId " +
                                        "pub=$index code=${res.code} bodyNull=false"
                                )
                            }
                            throw UnusableWalletResponse()
                        }
                        if (jsonObject.has("status")) {
                            if (jsonObject.getString("status") == "error") {
                                // #522: a status "error" envelope is a real fetch
                                // failure, never cancellation. The round's Exception
                                // wall counts this collection and continues. The
                                // message is a fixed local string: the server's
                                // error text is not copied into the throwable.
                                throw ApiService.DojoApiError(ApiService.DojoApiError.MESSAGE)
                            }
                        }
                        // A non-2xx body is not applied, even when it parses
                        // as a wallet. The catch adds this pub to the keep-set.
                        if (!res.isSuccessful) {
                            throw UnusableWalletResponse()
                        }
                        val response: WalletResponse = fromUntrustedJson<WalletResponse>(
                            resString,
                            maxChars = SafeJson.WALLET_MAX_BYTES,
                            maxValues = SafeJson.WALLET_MAX_VALUES,
                        )
                            ?: run {
                                Timber.e(
                                    "fetchFromServer: wallet response not usable for $collectionId " +
                                        "pub=$index code=${res.code} bodyNull=false"
                                )
                                throw UnusableWalletResponse()
                            }
                        // Gap probe: addresses found past the Dojo's window
                        // are read in their own request and merged into
                        // this account. A failed read leaves them out for
                        // this round (null) and marks them unavailable;
                        // the account's own reply is still applied.
                        val found = foundMergeFor(collectionId, pubKeyAssociated, response)
                        Timber.i("fetchFromServer: ${response.info.fees}")
                        if (!response.info.fees.isNullOrEmpty()) sawFeeTable = true
                        response.info.fees?.let { it1 -> feeRepository.parse(it1) }
                        SentinelState.blockHeight = response.info.latest_block
                        var latestBlockHeight = 1L
                        if (SentinelState.blockHeight != null)
                            latestBlockHeight = SentinelState.blockHeight?.height!!
                        // #197: /wallet is Dojo's newest page only
                        // (loadTransactions(0, null) -> multiaddr.transactions,
                        // default 50). Older /txs pages run only while
                        // auto-labels are on, and stop once a page is
                        // already stored. A failed page keeps the rows
                        // already in hand.
                        val nTx = nTxForActivePub(response.addresses, pubKeyAssociated.pubKey)
                        val history = if (!autoLabels) {
                            TxHistoryFetch(
                                txs = response.txs,
                                pagesFetched = 1,
                                pagingFailed = false,
                                hitPageCap = false,
                            )
                        } else {
                            // Load stored txids only when another page
                            // might be requested. A wallet page that
                            // already covers n_tx does not read them.
                            val mayPage = nTx != null &&
                                response.txs.size < nTx &&
                                response.txs.size < TX_HISTORY_MAX_ROWS
                            val stored = HashSet<String>()
                            if (mayPage) {
                                for (hash in txDao.getHashesForPub(
                                    collectionId,
                                    pubKeyAssociated.pubKey,
                                )) {
                                    stored.add(normalizedTxid(hash))
                                }
                            }
                            fetchRemainingTxHistory(
                                firstPage = response.txs,
                                nTx = nTx,
                                knownTxids = knownTxidsForPaging(stored, response.txs, nTx),
                            ) { page, count ->
                                val pageResponse =
                                    apiService.getTxs(pubKeyAssociated.pubKey, page, count)
                                if (!pageResponse.isSuccessful) {
                                    pageResponse.close()
                                    null
                                } else {
                                    pageResponse.body?.string()
                                }
                            }
                        }
                        Timber.i(
                            txHistoryLogLine(
                                pubIndex = index,
                                nTx = nTx,
                                fetched = history.txs.size,
                                pagesFetched = history.pagesFetched,
                                pagingFailed = history.pagingFailed,
                                hitPageCap = history.hitPageCap,
                            )
                        )
                        // #201: no per-tx confirmations write here anymore -
                        // it targeted rows the reconcile below refreshes
                        // anyway, and every write invalidated the LiveData
                        // queries mid-fetch (~105 spurious re-queries per
                        // round before the old wipe even ran). The computed
                        // confirmations travel inside each Tx row.
                        val items = mergeTxs(history.txs, found?.txs.orEmpty()).map { tx ->
                            tx.hash = tx.hash + "-" + collectionId
                            tx.associatedPubKey = pubKeyAssociated.pubKey
                            val txBlockHeight = tx.block_height ?: 0
                            tx.collectionId = collectionId
                            tx.confirmations =
                                if (latestBlockHeight > 0L && txBlockHeight > 0L)
                                        (latestBlockHeight.minus(txBlockHeight)) + 1
                                else 0
                            tx
                        }
                        response.unspent_outputs?.let {
                            val list = response.unspent_outputs.toMutableList().map {
                                it.pubKey = pubKeyAssociated.pubKey
                                it.idx = "${it.txHash}:${it.txOutputN}"
                                it.collectionId = collectionId
                                if (it.xpub != null) {
                                    it.path = it.xpub?.path!!
                                }
                                it
                            }.toList()
                            utxos.addAll(list)
                        }
                        found?.utxos?.forEach {
                            it.idx = "${it.txHash}:${it.txOutputN}"
                            it.collectionId = collectionId
                        }
                        found?.utxos?.let { utxos.addAll(it) }
                        collection.pubs[index].balance =
                            response.wallet.final_balance + (found?.extraBalanceSats ?: 0L)
                        // This pub's wallet applied. Its kept coins may be spent again.
                        PubSyncHealth.clear(pubKeyAssociated.pubKey)
                        // #729: not marked synced yet. The round is not proven
                        // until the reconcile below lands (see appliedPubs).
                        appliedPubs.add(
                            pubKeyAssociated.pubKey to (history.pagingFailed || history.hitPageCap)
                        )
                        if (collection.pubs[index].type != AddressTypes.ADDRESS) {
                            val address =
                                response.addresses?.find { address -> address.address == collection.pubs[index].pubKey }
                            if (address != null) {
                                val accIndex = address.accountIndex
                                val changeIndex = address.changeIndex
                                if (accIndex != null || changeIndex != null) {
                                    // #769: staged, not written. The round
                                    // is not proven yet (paging may fail,
                                    // a sibling pub may fail, saveTx may
                                    // find no collection), and an
                                    // unproven answer must not move the
                                    // counters Receive, Deposit and the
                                    // change walk read.
                                    pendingIndexes.add(
                                        Triple(
                                            collection.pubs[index].pubKey,
                                            accIndex ?: collection.pubs[index].account_index,
                                            changeIndex ?: collection.pubs[index].change_index,
                                        )
                                    )
                                }
                            }
                        }
                        entropyTxids?.let { ids ->
                            for (tx in items) {
                                ids.add(tx.hash.removeSuffix("-$collectionId"))
                            }
                        }
                        // An incremental stop, a failed page, or the cap
                        // did not refetch the older tail. Put the confirmed
                        // stored rows back so the reconcile keeps them. An
                        // unconfirmed row missing from the fetch is left
                        // out. A finished walk, including a genuinely empty
                        // wallet, does not. Toggle off never calls /txs;
                        // the same merge keeps a confirmed tail the wallet
                        // page did not include, and n_tx 0 still clears.
                        val forPub = if (autoLabels && shouldPreserveUnfetched(history)) {
                            refreshKeptConfirmations(
                                txsForReconcile(
                                    items,
                                    txDao.getAllForPub(collectionId, pubKeyAssociated.pubKey),
                                    history,
                                ),
                                items,
                                latestBlockHeight,
                            )
                        } else if (!autoLabels) {
                            txsForToggleOff(
                                fetched = items,
                                walletPageSize = response.txs.size,
                                nTx = nTx,
                                latestBlockHeight = latestBlockHeight,
                                readCount = {
                                    txDao.countForPub(collectionId, pubKeyAssociated.pubKey)
                                },
                                readRows = {
                                    txDao.getAllForPub(collectionId, pubKeyAssociated.pubKey)
                                },
                            )
                        } else {
                            items
                        }
                        newTransactions.addAll(forPub)
                        collection.updateBalance()
                        collection.lastRefreshed = System.currentTimeMillis()
                        // #93 phase A: one hoisted snapshot serves find and
                        // indexOf - two live reads of the mutable field can
                        // disagree mid-flight (a concurrent remove -> indexOf -1).
                        val collectionsSnapshot = collectionRepository.collectionsSnapshot()
                        val item =
                            collectionsSnapshot.find { collection -> collection.id == collectionId }
                        if (item == null) {
                            // Bookkeeping: the collection left the snapshot
                            // between pubs. The /wallet call used this
                            // collection's own pubs, not the other rows.
                            Timber.e(
                                "fetchFromServer: tx history indeterminate for $collectionId: " +
                                    "missing from snapshot during pub update"
                            )
                            return@withContext CollectionTxSyncResult.Indeterminate()
                        }
                        collectionRepository.update(
                            collection,
                            collectionsSnapshot.indexOf(item)
                        )
                    }
                } catch (e: CancellationException) {
                    // Real cancellation still aborts the collection. A
                    // caught one would be counted as a pub failure and
                    // the round would keep going.
                    throw e
                } catch (e: com.samourai.sentinel.core.access.PayloadLockedException) {
                    // #787: the idle lock, not a failed pub. The round waits.
                    throw e
                } catch (e: Exception) {
                    val kind = syncFailureKind(e)
                    pubFailures.add(e)
                    failedPubKeys.add(collection.pubs[index].pubKey)
                    failedPubKinds.add(kind)
                    // #769: a pub that failed after staging has no history
                    // on disk for this round; its counters do not move.
                    val failedKey = collection.pubs[index].pubKey
                    pendingIndexes.removeAll { it.first == failedKey }
                    // Kept UTXOs for this pub stay out of send until it syncs.
                    PubSyncHealth.markFailed(collection.pubs[index].pubKey, kind)
                    // Class name only: the throwable's message can carry
                    // the wallet query, and that query contains the key.
                    Timber.e(
                        "fetchFromServer: pub $index failed for $collectionId " +
                            "(${e.javaClass.simpleName}); keeping its rows"
                    )
                }
            }
            if (collection.pubs.isNotEmpty() && pubFailures.size == collection.pubs.size) {
                // Every pub failed. Throw the first failure, as a single
                // throw used to, so the round counts it and the reconcile
                // below never runs.
                throw pubFailures.first()
            }
            val partialPubs = failedPubKeys.isNotEmpty()
            val keepTxHashes = ArrayList<String>()
            val keepUtxoIdxs = ArrayList<String>()
            if (partialPubs) {
                val existingUtxos = utxoDao.getUTXObyCollectionAsList(collectionId)
                for (pub in failedPubKeys) {
                    keepTxHashes.addAll(txDao.getHashesForPub(collectionId, pub))
                    for (row in existingUtxos) {
                        if (row.pubKey == pub) keepUtxoIdxs.add(row.idx)
                    }
                }
            }
            // #201: the tx pre-wipe is gone - TxDao.upsertCollectionTx
            // (called from saveTx below) reconciles inside ONE transaction,
            // so the tx table never passes through an empty state
            // mid-sync. #202: the utxo pre-wipe is gone too, same shape -
            // UtxoDao.upsertCollectionUtxos (called from saveUtxos below)
            // reconciles the utxo table inside ONE transaction.

            // #198: the whirlpool/badbank label engine used to run HERE,
            // inside the delete->insert window (deletes above, saveTx
            // below), holding the tx table empty for the whole label
            // pass. It now launches after saveUtxos on the pre-mangle
            // capture below - the same move #102 made for the entropy
            // ingest.
            // Boltzmann tx entropy (issue #7, #72 fix): compute + cache
            // per bare txid on the FULL tx (ApiService.getTx -> esplora
            // adapter), never on a wallet slice - the payload cannot
            // prove completeness. #102: the ingest no longer runs here -
            // it ran inside the delete->insert window (deletes above,
            // saveTx below), holding the tx table empty for the whole
            // sync. What stays here is the CAPTURE: bare txids, as
            // strings, pre-mangle (keepTransactionWithVariousPubkeys
            // below appends -N suffixes to hashes in place - strings,
            // not Tx references, so the mangle cannot reach the
            // capture). The ingest launches after saveUtxos, outside
            // the window.
            // #105: kill switch. While ENTROPY_FEATURE_ENABLED is
            // false the capture is null, the launch below never
            // runs - and the by-lazy ingest means the engine object
            // is never built while OFF. The set was filled from the
            // fetched pages only, before stored tails were merged,
            // so an incremental sync does not fetch those again.
            // #198 CAPTURE for the label engine: Tx copies, pre-mangle.
            // keepTransactionWithVariousPubkeys below appends -N to
            // hashes IN PLACE on the shared Tx objects - a bare
            // toList() capture would leak mangled hashes into the
            // deferred job. Tx is a data class: copy() duplicates the
            // mutable hash field; inputs/out are val and never
            // mutated, so shared list references are safe. Stored
            // tails keep a "txid-collectionId-N" hash; the copy uses
            // "txid-collectionId" so the label engine strips the
            // collection id. Null when the flag is off - the launch
            // below never runs.
            val labelEngineTxs = if (autoLabels) {
                newTransactions.map { tx ->
                    tx.copy(hash = bareStoredTxid(tx.hash) + "-" + collectionId)
                }
            } else null
            newTransactions = keepTransactionWithVariousPubkeys(newTransactions)
            // #226: empty set still means empty wallet, but only after a
            // round that carried a fee table. Otherwise skip the write.
            if (emptyReconcileAllowed(newTransactions.size, sawFeeTable)) {
                if (newTransactions.isEmpty()) {
                    Timber.w("fetchFromServer: empty tx round with a fee table; wiping $collectionId")
                }
                // #475: saveTx's findById null-drop was silent - a lying
                // Success rode on it. Its Boolean now feeds the round
                // completion gate.
                historyWritten = saveTx(newTransactions, collectionId, keepTxHashes)
                txOutcome = if (!historyWritten) {
                    Timber.e(
                        "fetchFromServer: tx history indeterminate for $collectionId: " +
                            "saveTx found no collection"
                    )
                    CollectionTxSyncResult.Indeterminate()
                } else if (partialPubs) {
                    // Healthy pubs were written and the failed pubs' rows
                    // were kept. Indeterminate counts this collection
                    // failed, so the round's banner shows.
                    CollectionTxSyncResult.Indeterminate(combineSyncFailures(failedPubKinds))
                } else if (newTransactions.isEmpty()) {
                    CollectionTxSyncResult.ProvenEmpty
                } else {
                    CollectionTxSyncResult.Fetched(newTransactions.size)
                }
            } else {
                // #226: the body parsed (balances were written above) but
                // carried no txs and no fee table. That is a Dojo response
                // shape, not a count of off-network collections. The
                // /wallet query is this collection's pubs only.
                Timber.e(
                    "fetchFromServer: tx history indeterminate for $collectionId: " +
                        "empty tx round without a fee table; not wiping " +
                        "(pubs=${collection.pubs.size}, txs=0)"
                )
                // Dojo answered with a body that is not a wallet round.
                txOutcome = if (partialPubs) {
                    CollectionTxSyncResult.Indeterminate(combineSyncFailures(failedPubKinds))
                } else {
                    CollectionTxSyncResult.Indeterminate(SyncFailureKind.DOJO)
                }
            }
            if (emptyReconcileAllowed(utxos.size, sawFeeTable)) {
                if (utxos.isEmpty()) {
                    Timber.w("fetchFromServer: empty utxo round with a fee table; wiping $collectionId")
                }
                saveUtxos(
                    utxos,
                    collectionId,
                    keepUtxoIdxs,
                    failedPubKeys.toSet(),
                )
            } else {
                Timber.w("fetchFromServer: empty utxo round without a fee table; not wiping $collectionId")
            }
            // #198: the label engine runs AFTER the inserts - the tx
            // table is populated while labels compute and the tx list
            // renders as soon as the inserts land; labels follow off
            // this deferred pass and the UI refreshes when rows land.
            // Fire-and-forget on apiScope (SupervisorJob): a labelling
            // failure can never cancel the scope or break sync - the
            // runCatching containment below is verbatim from the
            // inline pass. The engine reads only the captured
            // in-memory list and writes only label rows - never the
            // tx table - so it cannot race saveTx. The histogram
            // lines log from inside the job: the sync may already
            // have returned; the log is the telemetry.
            labelEngineTxs?.let { captured -> apiScope.launch {
                runCatching {
                    val accountOfXpub = buildMap<String, Long> {
                        // Account from the key itself (UI-proven XPUB
                        // formula), registered under every serialization:
                        // Dojo's echoed `m` may differ from the stored form.
                        collection.pubs.forEach { pub ->
                            runCatching {
                                val x = XPUB(pub.pubKey)
                                x.decode()
                                val account = x.child + 2_147_483_648L
                                listOf(
                                    XPUB.MAGIC_XPUB, XPUB.MAGIC_TPUB, XPUB.MAGIC_YPUB,
                                    XPUB.MAGIC_UPUB, XPUB.MAGIC_ZPUB, XPUB.MAGIC_VPUB,
                                ).forEach { v ->
                                    put(
                                        XPUB.makeXPUB(v, x.depth, x.fingerprint, x.child, x.chain, x.pubkey),
                                        account,
                                    )
                                }
                            }
                        }
                    }
                    val backfillResult =
                        whirlpoolBackfill.run(captured, collectionId, accountOfXpub)
                    Timber.i("whirlpool backfill: ${backfillResult.processed} processed, ${backfillResult.written} written, ${backfillResult.handsOff} hands-off, ${backfillResult.unclassified} unclassified")

                    // Badbank deduction + phase-1 propagation (#46):
                    // same hook, same flag, same pre-mangle in-memory
                    // list. Fixpoint over NOT_DESCENDANT_SPEND retries:
                    // a same-sync chain (tx0 and descendant spends in
                    // one batch, any order) converges — each retry pass
                    // either strictly shrinks the retry set or breaks.
                    // Without this, a descendant processed before its
                    // parent's label exists is missed permanently (it
                    // never reappears in newTransactions). Per-tx
                    // containment (#48): one bad tx never starves the
                    // batch; failures are logged and skipped.
                    val badbankOutcomes =
                        HashMap<String, BadbankLabeler.Outcome>()
                    val badbankViews = WhirlpoolBackfill.mergePartialTxs(
                        captured, collectionId
                    ).map { tx ->
                        WhirlpoolTxAdapter.toView(tx, collectionId, accountOfXpub)
                    }
                    badbankViews.forEach { v ->
                        runCatching { badbankLabeler.process(v) }
                            .onSuccess { badbankOutcomes[v.txid] = it }
                            .onFailure {
                                Timber.e(it, "badbank labeler failed: ${v.txid}")
                            }
                    }
                    var badbankRetry = badbankViews.filter {
                        badbankOutcomes[it.txid] ==
                            BadbankLabeler.Outcome.NOT_DESCENDANT_SPEND
                    }
                    while (badbankRetry.isNotEmpty()) {
                        var progressed = false
                        val nextRetry = mutableListOf<WhirlpoolTxView>()
                        for (v in badbankRetry) {
                            val out = runCatching { badbankLabeler.process(v) }
                                .onFailure {
                                    Timber.e(it, "badbank labeler retry: ${v.txid}")
                                }
                                .getOrNull() ?: continue   // failed twice: drop
                            badbankOutcomes[v.txid] = out
                            if (out != BadbankLabeler.Outcome.NOT_DESCENDANT_SPEND) {
                                progressed = true
                            } else {
                                nextRetry += v
                            }
                        }
                        if (!progressed) break
                        badbankRetry = nextRetry
                    }
                    val bb = { o: BadbankLabeler.Outcome ->
                        badbankOutcomes.values.count { it == o }
                    }
                    Timber.i("badbank labeler: ${badbankViews.size} processed, " +
                        "tx0-labelled=${bb(BadbankLabeler.Outcome.TX0_LABELLED)}, " +
                        "propagated=${bb(BadbankLabeler.Outcome.PROPAGATED)}, " +
                        "hands-off=${bb(BadbankLabeler.Outcome.TX0_HANDS_OFF)}, " +
                        "territory=${bb(BadbankLabeler.Outcome.WHIRLPOOL_TERRITORY)}, " +
                        "not-descendant=${bb(BadbankLabeler.Outcome.NOT_DESCENDANT_SPEND)}")
                }
                    .onFailure { Timber.e(it, "whirlpool/badbank labelling failed") }
            } }
            // #102: the ingest runs AFTER the inserts - the tx table is
            // populated while entropy computes. Fire-and-forget on
            // apiScope (SupervisorJob): an ingest failure can never
            // cancel the scope or break sync; per-tx containment lives
            // inside the ingest. The ingest reads only tx_entropy and
            // esplora - never the tx table - so it cannot race saveTx.
            // The counter line logs from inside the job (the sync may
            // already have returned; the log is the telemetry).
            // #105: dead code while the kill switch is OFF - kept
            // intact as the re-enable point (see EntropyFeature.kt).
            // #425: keyed only on that kill switch, never on the
            // auto-labels toggle (see the capture above).
            entropyTxids?.let { captured ->
                apiScope.launch {
                    val entropyResult = txEntropyIngest.ingestTxids(captured)
                    Timber.i(
                        "boltzmann entropy: ${entropyResult.attempted} attempted, " +
                            "${entropyResult.analyzed} analyzed, " +
                            "${entropyResult.unresolvable} unresolvable (skipped), " +
                            "${entropyResult.fetchFailed} fetch-failed (skipped), " +
                            "${entropyResult.engineFailed} engine-failed (rowed), " +
                            "${entropyResult.failed} failed (skipped)"
                    )
                }
            }
            // #729: proven only when the history reconcile and the utxo
            // save both completed and the outcome is Fetched or
            // ProvenEmpty. Indeterminate (a partial round, a dropped
            // collection, a save that found none, a body that was not a
            // wallet round) never confirms anything.
            roundProven = txOutcome is CollectionTxSyncResult.Fetched ||
                txOutcome is CollectionTxSyncResult.ProvenEmpty
            // #769: a partial round (a failed sibling pub) is not a proven
            // round, but the healthy pubs' history was written, so their
            // counters may move. Any other doubt (saveTx found no
            // collection, a body that was not a wallet round) keeps them.
            indexesProven = roundProven || historyWritten
            // #475: the try's value - the round's proof.
            txOutcome
        } catch (e: ApiNotConfigured) {
            // #103: ApiNotConfigured extends Throwable - every catch(Exception)
            // wall above (per-job and this outer one) is blind to it, so an async
            // child's throw escaped fetchFromServer and killed the process on any
            // sync round against an unpaired install. Same ordered-catch degrade
            // as fetchUTXOS below. The throw jumps from await() straight here:
            // the delete window is never reached, no partial wipe.
            Timber.e(e)
            txOutcome
        } catch (e: Exception) {
            Timber.e(e)
            throw e
        } finally {
            // #729: runs on every exit, a return, a throw or a
            // cancellation alike. A proven round marks its pubs synced.
            // Any other exit leaves each applied pub unconfirmed, so a
            // pub that synced earlier cannot keep reading as current
            // over history this round did not refresh.
            val settledAt = System.currentTimeMillis()
            for ((pubKey, incompleteHistory) in appliedPubs) {
                if (roundProven) {
                    PubSyncHealth.markSynced(pubKey, settledAt, incompleteHistory)
                } else {
                    PubSyncHealth.markUnconfirmed(pubKey)
                }
            }
            // #769: counters move only once the answer's history is on
            // disk (indexesProven), per pub: a failed sibling does not
            // freeze the healthy pubs, whose counters Receive and the
            // change walk read. Applied as a monotonic max under a lock,
            // so a buggy or hostile answer can never walk a counter
            // backwards past the addresses already handed out. A jump
            // larger than the receive gap applies at once (a lagging
            // counter would hand out used addresses) and is announced
            // to the user, because a restore from seed only searches
            // inside the gap.
            if (indexesProven) {
                applyProvenIndexes(collectionId, pendingIndexes)
                markProvenRoundSeen(collectionId, appliedPubs.map { it.first })
            }
        }
    }

    /**
     * #769: moves [pending] onto the stored pubs once their history is on
     * disk. Monotonic: each counter keeps its highest-ever value, and the
     * read-compare-write runs under the live pub's monitor because two
     * rounds for one collection can finish at once on that object.
     *
     * A proven answer applies at once, however far it is ahead. A counter
     * that lags what the Dojo has already seen used hands out a used
     * address, and that privacy loss cannot be undone, while an advance
     * past the restore gap only needs a larger gap on restore. An advance
     * of more than [INDEX_JUMP_FLAG_LIMIT] is therefore applied and then
     * announced through [IndexJumpNotice], so the user can see it.
     *
     * "First fetch" is a persisted per-pub flag ([PubKeyModel.provenRoundSeen]),
     * not a guess from the counters: a wallet that stays at its import
     * counters and later jumps still gets the notice. The first proven round
     * of a pub sets the flag, even when the answer carries no counters.
     *
     * A counter answer outside 0..[MAX_DERIVATION_INDEX] cannot be a BIP32
     * index, so it is not applied and the refusal is announced (unless it is
     * the pub's first proven round). An applied answer above
     * [INDEX_SANITY_LIMIT] is announced whatever the jump, because a restore
     * would have to search that far. Log lines name the pub's position,
     * never its key.
     */
    internal fun applyProvenIndexes(collectionId: String, pending: List<Triple<String, Int, Int>>) {
        if (pending.isEmpty()) return
        val collection = collectionRepository.findById(collectionId) ?: return
        var changed = false
        var jumped = false
        for ((pubKey, accIndex, changeIndex) in pending) {
            // A key stored twice in one collection describes one wallet:
            // every copy advances.
            collection.pubs.forEachIndexed { pubPosition, pub ->
                if (pub.pubKey != pubKey) return@forEachIndexed
                synchronized(pub) {
                    val firstFetch = pub.provenRoundSeen != true
                    if (firstFetch) {
                        pub.provenRoundSeen = true
                        changed = true
                    }
                    val accountOk = accIndex in 0..MAX_DERIVATION_INDEX
                    val changeOk = changeIndex in 0..MAX_DERIVATION_INDEX
                    if (!accountOk || !changeOk) {
                        if (!firstFetch) jumped = true
                        Timber.w(
                            "fetchFromServer: pub $pubPosition in $collectionId answered a counter " +
                                "outside the derivation index range; not applied"
                        )
                    }
                    val account = if (accountOk) maxOf(pub.account_index, accIndex) else pub.account_index
                    val change = if (changeOk) maxOf(pub.change_index, changeIndex) else pub.change_index
                    val bigJump = account.toLong() - pub.account_index > INDEX_JUMP_FLAG_LIMIT ||
                        change.toLong() - pub.change_index > INDEX_JUMP_FLAG_LIMIT
                    val farAhead = account > INDEX_SANITY_LIMIT || change > INDEX_SANITY_LIMIT
                    if ((bigJump || farAhead) && !firstFetch) {
                        jumped = true
                        Timber.w(
                            "fetchFromServer: counters of pub $pubPosition in $collectionId " +
                                "advanced past the receive gap"
                        )
                    }
                    if (account != pub.account_index) {
                        pub.account_index = account
                        changed = true
                    }
                    if (change != pub.change_index) {
                        pub.change_index = change
                        changed = true
                    }
                }
            }
        }
        // Recorded before the update, so the observer the update wakes
        // already finds the notice.
        if (jumped) IndexJumpNotice.record(collectionId)
        if (changed) {
            collectionRepository.update(collection)
        }
    }

    /**
     * #769: records that each of [pubKeys] completed a proven round, so a
     * later jump is announced even when the pub's answers carried no
     * counters. Written only when a flag changes.
     */
    internal fun markProvenRoundSeen(collectionId: String, pubKeys: List<String>) {
        val collection = collectionRepository.findById(collectionId) ?: return
        var changed = false
        for (pubKey in pubKeys) {
            for (pub in collection.pubs) {
                if (pub.pubKey != pubKey) continue
                synchronized(pub) {
                    if (pub.provenRoundSeen != true) {
                        pub.provenRoundSeen = true
                        changed = true
                    }
                }
            }
        }
        if (changed) collectionRepository.update(collection)
    }

    /**
     * #769: how far a counter may advance in one round before the user is
     * told. The receive walk itself gives up at 100 indexes
     * (RECEIVE_WALK_CEILING); a single round leaping further than that is
     * not organic use. A jump of exactly this many indexes raises no
     * notice. Every jump applies at once.
     */
    private companion object {
        const val INDEX_JUMP_FLAG_LIMIT = 100

        /**
         * The highest non-hardened BIP32 index (2^31 - 1). A counter above
         * it, or below 0, cannot name an address and is not applied.
         */
        const val MAX_DERIVATION_INDEX = Int.MAX_VALUE - 1

        /**
         * A counter above this is announced even when the round's advance is
         * small. Far beyond any wallet in normal use, so an honest answer
         * never reaches it, while a restore from seed would have to search
         * that far to find the funds.
         */
        const val INDEX_SANITY_LIMIT = 1_000_000
    }

    /**
     * #425: on-demand entropy ingest for a single bare txid, called
     * by the tx-details sheet's PENDING row. Thin pass-through to
     * txEntropyIngest.ingestTxids: the cache guard means a rowed
     * txid is a no-op, so the sheet never recomputes a verdict;
     * fetch/engine containment and the row shapes are the ingest's
     * own. Masked logging only (#264/#96).
     */
    suspend fun ingestEntropyFor(txids: List<String>) {
        txEntropyIngest.ingestTxids(txids)
    }

    private fun keepTransactionWithVariousPubkeys(transactions: ArrayList<Tx>): ArrayList<Tx> {
        val groupedTransactions = transactions.groupBy { it.hash }
        val hashes: HashMap<String, Int> = hashMapOf()
        groupedTransactions.forEach {
            if (it.value.size > 1) {
                hashes[it.value[0].hash] = 0
            }
        }
        transactions.forEach {
            if (hashes.contains(it.hash)) {
                val counter = hashes[it.hash]?.plus(1)
                hashes[it.hash] = counter!!.toInt()
                it.hash = it.hash + "-" + hashes[it.hash]
            }
        }
        return transactions
    }

    // #201: was an apiScope.launch doing a per-row insert loop on top of
    // the pre-wipe - together they emitted an empty list plus ~106
    // partial lists per round (the flash; and the tab-switch freeze
    // via the re-query storm). Now: ONE awaited @Transaction reconcile,
    // TxDao.upsertCollectionTx - one commit, one LiveData emission,
    // never an empty intermediate state; the tx table is consistent
    // before fetchFromServer returns (previously the fire-and-forget
    // launch could still be inserting after the sync returned).
    // #87 parity with saveUtxos: a collection deleted mid-sync
    // reconciles to nothing instead of resurrecting rows.
    private suspend fun saveTx(
        transactions: ArrayList<Tx>,
        collectionId: String,
        keepHashes: Collection<String> = emptyList(),
    ): Boolean {
        val collection = collectionRepository.findById(collectionId)
            ?: return false
        txDao.upsertCollectionTx(collectionId, transactions, keepHashes)
        return true
    }


    // #202: the utxo-side twin of the #201 saveTx shape. Was an
    // apiScope.launch wrapping three steps: a read-then-delete
    // vanished-row reconcile (dead code as wired - both fetch paths
    // pre-wiped the table before it ran, so it always saw an empty
    // one), the UtxoMetaUtil blocked-list reconcile, and a per-row
    // insert loop. The pre-wipes are gone (fetchFromServer and
    // fetchUTXOS above) and the DB reconcile moved INTO
    // UtxoDao.upsertCollectionUtxos - one transaction, one commit,
    // ONE LiveData emission, never an empty intermediate state; the
    // utxo table is consistent before the sync returns (the old
    // fire-and-forget launch could still be inserting after the sync
    // returned, and two overlapping rounds could interleave one
    // round's inserts with the other's wipe).
    // #87: mid-erase (or a deleted collection) findById returns
    // null - take the same early-skip saveTx uses. Nothing to
    // reconcile, and writing rows for a gone collection would
    // resurrect data into a freshly wiped wallet.
    internal suspend fun saveUtxos(
        utxos: ArrayList<Utxo>,
        collectionId: String,
        keepIdxs: Collection<String> = emptyList(),
        preservePubKeys: Set<String> = emptySet(),
    ) {
        val collection = collectionRepository.findById(collectionId)
            ?: return
        withContext(Dispatchers.IO) {
            utxoDao.upsertCollectionUtxos(collectionId, utxos, keepIdxs)
            // Bad Bank coin labels are always applied. No preference
            // gate: the toggle covers transaction labels only. A failure
            // here must not abort the sync that just stored the coins.
            runCatching {
                val coins = utxos.mapNotNull { utxo ->
                    val txid = utxo.txHash ?: return@mapNotNull null
                    val vout = utxo.txOutputN ?: return@mapNotNull null
                    BadbankAccountLabeler.Coin(txid, vout, utxo.pubKey)
                }
                badbankAccountLabeler.apply(coins, labelRepository.currentNetwork())
            }.onFailure {
                if (it is CancellationException) throw it
                Timber.e(it, "badbank account labels failed")
            }
            // #530: preservePubKeys are the pubs whose fetch failed.
            // Their do-not-spend marks are not read, so a missing row
            // in [utxos] cannot clear them.
            val pubsToClean = collection.pubs.map { it.pubKey }.filter { it !in preservePubKeys }
            UtxoMetaUtil.getBlockedAssociatedWithPubKeyList(pubsToClean)
                .forEach {
                    val isExist =
                        utxos.find { utxo -> (utxo.txHash == it.hash && it.txOutputN == utxo.txOutputN) }
                    //if utxos is not present in the new list it will be removed from the Blocked UTXOs List
                    if(isExist == null){
                        UtxoMetaUtil.remove(it.hash, it.txOutputN)
                    }
                }
        }
    }

    suspend fun removeTxsRelatedToPubKey(pubKeyModel: PubKeyModel, collectionId: String) {
        val collection = collectionRepository.findById(collectionId)
        if (collection != null) {
            txDao.deleteByCollectionAndPubkey(collection.id, pubKeyModel.pubKey)
            utxoDao.deleteByCollection(collection.id)
        }
    }

    suspend fun fetchFromServer(collection: PubKeyCollection): CollectionTxSyncResult {
        return this.fetchFromServer(collection.id)
    }

    // Also forced onto Dispatchers.IO for Room safety.
    suspend fun fetchUTXOS(collectionId: String): Unit = withContext(Dispatchers.IO) {
        try {
            val collection = collectionRepository.findById(collectionId)
                ?: return@withContext
            val utxos: ArrayList<Utxo> = arrayListOf();
            // #226: an omitted unspent_outputs field is not an empty wallet.
            var sawUnspentField = false
            val jobs: ArrayList<Deferred<Response>> = arrayListOf()
            collection.pubs.forEach {
                val item = apiScope.async {
                    apiService.getWallet(it.pubKey)
                }
                jobs.add(item);
            }

            jobs.forEach { job ->
                val index = jobs.indexOf(job)
                loadingCollectionId = collectionId
                try {
                    val res = jobs[index].await()
                    res.body?.let { it ->
                        val resString = it.string()
                        val pubKeyAssociated = collection.pubs[index]
                        val response: WalletResponse = fromUntrustedJson<WalletResponse>(
                            resString,
                            maxChars = SafeJson.WALLET_MAX_BYTES,
                            maxValues = SafeJson.WALLET_MAX_VALUES,
                        )!!

                        response.unspent_outputs?.let {
                            sawUnspentField = true
                            val list = response.unspent_outputs.toMutableList().map {
                                it.pubKey = pubKeyAssociated.pubKey
                                it.idx = "${it.txHash}:${it.txOutputN}"
                                it.collectionId = collectionId
                                if (it.xpub != null) {
                                    it.path = it.xpub?.path!!
                                }
                                it
                            }.toList()
                            utxos.addAll(list)
                        }
                    }
                } catch (e: Exception) {
                    // #287: same wall as fetchFromServer. A swallowed
                    // failure used to fall through to saveUtxos with an
                    // empty or partial list.
                    throw e
                }
            }

            // #202: no pre-wipe - saveUtxos below reconciles inside
            // UtxoDao.upsertCollectionUtxos, one transaction.
            // #287: this line is reached only when every pubkey job
            // returned. A throw above skips it, so a failed fetch
            // cannot delete rows or do-not-spend marks.
            // #226: a returned job that omitted unspent_outputs is not
            // an empty wallet. Only a present field (even []) wipes.
            if (emptyReconcileAllowed(utxos.size, sawUnspentField)) {
                if (utxos.isEmpty()) {
                    Timber.w("fetchUTXOS: empty round with an unspent field; wiping $collectionId")
                }
                saveUtxos(utxos, collectionId)
            } else {
                Timber.w("fetchUTXOS: empty round without an unspent field; not wiping $collectionId")
            }
        } catch (e: ApiNotConfigured) {
            // #103: degrade, no rethrow. The throw left the loop
            // before saveUtxos, so nothing is reconciled.
            Timber.e(e)
        } catch (e: com.samourai.sentinel.core.access.PayloadLockedException) {
            throw e
        } catch (e: Exception) {
            // #287: rethrow so syncCollections counts the collection
            // failed. Swallowing here was the Success banner over a
            // wiped utxo table.
            Timber.e(e)
            throw e
        }
    }
    }
