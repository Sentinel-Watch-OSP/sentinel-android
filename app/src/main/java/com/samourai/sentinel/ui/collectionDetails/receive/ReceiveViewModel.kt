package com.samourai.sentinel.ui.collectionDetails.receive

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.collectionDetails.send.FreshWalk
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.RECEIVE_WALK_CEILING
import com.samourai.sentinel.ui.collectionDetails.send.derivedReceiveAddress
import com.samourai.sentinel.ui.collectionDetails.send.firstFresh
import com.samourai.sentinel.ui.collectionDetails.send.walkAddressMatches
import com.samourai.sentinel.ui.collectionDetails.send.OwnAddressReservations
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import com.samourai.sentinel.ui.collectionDetails.send.addressOfScript
import com.samourai.sentinel.ui.collectionDetails.send.collectionFreshWithin
import com.samourai.sentinel.ui.collectionDetails.send.currentFreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.lastGoodSyncOf
import com.samourai.sentinel.ui.collectionDetails.send.worseFreshness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

internal data class ReceiveOfferSelection(
    val collectionId: String,
    val pubKey: String,
)

internal data class ReceiveOfferUpdate(
    val selection: ReceiveOfferSelection,
    val generation: Int,
    val resolution: ReceiveOfferResolution,
    val paymentChecking: Boolean = false,
    /**
     * #868: the last verified offer of this selection, kept so a
     * routine background re-check never blanks the screen. It is
     * forgotten when a payment check starts and on NoneFresh. While
     * Dojo is offline, unsynced or syncing it stays on screen and
     * copyable, with a quiet advisory.
     */
    val retained: VerifiedReceiveOffer? = null,
    /**
     * #868: the next address this key derives from local evidence,
     * computed off the main thread. It is painted, and outside a
     * payment lock it is copyable and shareable, while Dojo has not
     * confirmed freshness, with a quiet advisory underneath.
     */
    val preview: VerifiedReceiveOffer? = null,
    /**
     * The address a payment check of this selection was watching when
     * that check ended without a proven post-payment sync. It stays
     * visible with an advisory but is not copyable or shareable until
     * a later proven sync shows it unused, or local evidence moves
     * past it. Carried on every emission for the selection.
     */
    val unconfirmedPaid: String? = null,
)

/**
 * Resolves the next-fresh address without changing a stored counter.
 * Hidden fragments retain their request and parked reservation, but only
 * the visible fragment runs a walk.
 */
class ReceiveViewModel : ViewModel() {

    var pubKeyCollection: PubKeyCollection? = null

    fun setCollection(collection: PubKeyCollection) {
        pubKeyCollection = collection
    }

    private val txDao: TxDao by inject(TxDao::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)
    private val inbound: InboundCollectionRefreshCoordinator by inject(
        InboundCollectionRefreshCoordinator::class.java,
    )

    private data class Request(
        val collection: PubKeyCollection,
        val pub: PubKeyModel,
    ) {
        val selection = ReceiveOfferSelection(collection.id, pub.pubKey)
    }

    private var request: Request? = null
    private var offerJob: Job? = null
    private var requestGeneration = 0
    private var visible = false
    /** Last coordinator sequence this screen reacted to. Phase is not enough. */
    private var lastInboundSequence: Long? = null

    /**
     * #844: whether a Dojo is paired - the Send screen's own seam, so
     * a test can say so without a pairing payload.
     */
    internal var dojoPaired: () -> Boolean = { SentinelState.isDojoEnabled() }

    /** #844: a coordinator round this screen started itself is in flight. */
    internal var selfRefresh = false

    /**
     * #875: set when this screen has just become visible through its
     * start callback, which already ran the stale check. The resume
     * that follows in the same lifecycle pass must not check again.
     * It is cleared by a main-thread post, so a later resume, such as
     * the Receive tab being selected again inside the collection
     * screen, does check.
     */
    private var startedInThisPass = false
    private val clearStartedInThisPass = Runnable { startedInThisPass = false }

    @Volatile
    private var currentOfferAddress: String? = null

    /** #868: the last verified offer, with the selection it belongs to. */
    private var lastReady: Pair<ReceiveOfferSelection, VerifiedReceiveOffer>? = null

    private fun retainedFor(selection: ReceiveOfferSelection): VerifiedReceiveOffer? =
        lastReady?.takeIf { it.first == selection }?.second

    private fun forgetRetained(selection: ReceiveOfferSelection) {
        if (lastReady?.first == selection) lastReady = null
    }

    /**
     * Per selection, the address shown when a payment check started.
     * While the check runs, and after it fails, this address is not
     * handed out again unless local evidence shows the screen moved
     * past it.
     */
    private val paymentWatched = mutableMapOf<ReceiveOfferSelection, String>()

    /** Per selection, the watched address whose payment check ended unproven. */
    private val unconfirmedPaid = mutableMapOf<ReceiveOfferSelection, String>()

    /**
     * Selections whose payment check ended without a proven sync and
     * that have not since seen a coordinator SYNCED completion.
     */
    private val awaitingPostPaymentSync = mutableSetOf<ReceiveOfferSelection>()

    /** The selection [currentOfferAddress] belongs to, if any. */
    private var currentOfferSelection: ReceiveOfferSelection? = null

    private fun watchedFor(selection: ReceiveOfferSelection): String? =
        paymentWatched[selection]

    private fun unconfirmedFor(selection: ReceiveOfferSelection): String? =
        unconfirmedPaid[selection]

    /** A coordinator SYNCED completion proves the sync after a payment. */
    private fun noteProvenSync(collectionId: String) {
        awaitingPostPaymentSync.removeAll { it.collectionId == collectionId }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val offerReservation = OwnAddressReservations.register {
        currentOfferAddress
    }

    private val _offer = MutableLiveData<ReceiveOfferUpdate?>()
    internal val offer: LiveData<ReceiveOfferUpdate?> = _offer

    init {
        viewModelScope.launch {
            inbound.states.collect { states ->
                val current = request ?: return@collect
                val state = states[current.collection.id]
                val sequence = state?.sequence
                if (sequence == lastInboundSequence) return@collect
                lastInboundSequence = sequence
                if (state?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED) {
                    noteProvenSync(current.collection.id)
                }
                // #844: our own view-triggered round ended; from here the
                // collector speaks about payments again.
                if (state != null &&
                    state.phase != InboundCollectionRefreshCoordinator.Phase.QUEUED &&
                    state.phase != InboundCollectionRefreshCoordinator.Phase.SYNCING
                ) {
                    selfRefresh = false
                }
                if (!visible || state == null) return@collect
                val phase = state.phase
                requestOffer(
                    target = current,
                    // #844: a refresh this screen asked for is not a
                    // payment; it shows as a plain re-check.
                    paymentChecking = !selfRefresh &&
                        (phase == InboundCollectionRefreshCoordinator.Phase.QUEUED ||
                            phase == InboundCollectionRefreshCoordinator.Phase.SYNCING),
                )
            }
        }
    }

    internal fun requestOffer(collection: PubKeyCollection, pub: PubKeyModel) {
        pubKeyCollection = collection
        val next = Request(collection, pub)
        // #844: a new selection is not this screen's own round; a
        // flag left from the selection before must not relabel a
        // later payment as a plain re-check. Asking again for the
        // same selection, as a recreated view does, is not a new
        // selection, so the screen's own round keeps its plain
        // re-check label.
        if (request?.selection != next.selection) {
            selfRefresh = false
        }
        request = next
        lastInboundSequence = inbound.states.value[collection.id]?.sequence
        offerJob?.cancel()
        val paymentChecking = paymentRoundInFlight(collection.id)
        if (paymentChecking) {
            // A payment may have used the shown address: forget it as
            // a verified offer until the post-sync check succeeds.
            watchPayment(next.selection)
        }
        // #868: the reservation follows the address that stays on screen.
        val retained = retainedFor(next.selection)
        currentOfferAddress = if (paymentChecking) watchedFor(next.selection) else retained?.address
        currentOfferSelection = next.selection
        _offer.value = ReceiveOfferUpdate(
            next.selection,
            ++requestGeneration,
            ReceiveOfferResolution.Waiting(
                FreshnessState.SYNCING,
                lastGoodSyncOf(listOf(pub.pubKey)),
            ),
            // #844: a payment-driven round already running keeps its
            // "Payment detected" label from the first emission.
            paymentChecking = paymentChecking,
            retained = retained,
            unconfirmedPaid = unconfirmedFor(next.selection),
        )
        // #844: opening the screen is a view trigger for this collection.
        requestRefreshIfStale(collection.id, pub.pubKey)
        if (visible) requestOffer(next, paymentChecking = paymentRoundInFlight(collection.id))
    }

    internal fun setVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        if (!visible) {
            offerJob?.cancel()
            requestGeneration++
            startedInThisPass = false
            mainHandler.removeCallbacks(clearStartedInThisPass)
            return
        }
        // #875: the resume right after this start belongs to the same
        // appearance, and this start already checks staleness below.
        startedInThisPass = true
        mainHandler.removeCallbacks(clearStartedInThisPass)
        mainHandler.post(clearStartedInThisPass)
        request?.let {
            // #844: returning to the screen re-triggers when stale.
            requestRefreshIfStale(it.collection.id, it.pub.pubKey)
            requestOffer(it, paymentChecking = paymentRoundInFlight(it.collection.id))
        }
    }

    /**
     * #875: the pager keeps the Receive page started while another tab
     * of the collection screen is showing, so switching to the Receive
     * tab resumes it without starting it again. That resume is a view
     * trigger too: when the selected key is stale, ask for the same
     * single-collection refresh, then check the offer again so an
     * in-flight refresh shows its waiting note. The resume that follows
     * a start is skipped, because that start already checked, and a
     * round already queued or syncing is not asked for again.
     */
    internal fun onReceiveResumed() {
        if (!visible) return
        if (startedInThisPass) {
            startedInThisPass = false
            mainHandler.removeCallbacks(clearStartedInThisPass)
            return
        }
        val current = request ?: return
        if (!roundInFlight(current.collection.id)) {
            requestRefreshIfStale(current.collection.id, current.pub.pubKey)
        }
        requestOffer(current, paymentChecking = paymentRoundInFlight(current.collection.id))
    }

    /**
     * #844: opening this screen (or returning to it) is a view trigger:
     * when the selected key was not proven synced within the freshness
     * window, ask the coordinator for this collection alone - never a
     * full sync round, never a block. The states collector already
     * re-walks the offer on the terminal SYNCED.
     */
    private fun requestRefreshIfStale(collectionId: String, pubKey: String) {
        if (!dojoPaired()) return
        if (collectionFreshWithin(listOf(pubKey))) return
        // #844: a round already queued or syncing for this collection
        // was started by a payment (or another screen), not by this
        // one. It must keep the "Payment detected" label, so it is
        // not marked as our own.
        // #875: asking again while it runs would mark it requested
        // again, and the coordinator would run the collection a second
        // time once the current round ends. Opening the screen asks
        // once from the offer request and again when the screen starts,
        // so a round already in flight is left alone.
        if (roundInFlight(collectionId)) return
        selfRefresh = true
        inbound.request(listOf(collectionId))
    }

    /** #844: whether the coordinator has a round queued or syncing for [collectionId]. */
    private fun roundInFlight(collectionId: String): Boolean {
        val phase = inbound.states.value[collectionId]?.phase
        return phase == InboundCollectionRefreshCoordinator.Phase.QUEUED ||
            phase == InboundCollectionRefreshCoordinator.Phase.SYNCING
    }

    /**
     * #844: whether a round in flight for [collectionId] is a payment's
     * rather than one this screen started itself.
     */
    private fun paymentRoundInFlight(collectionId: String): Boolean =
        !selfRefresh && roundInFlight(collectionId)

    /** Remember the shown address of [selection], then forget it as verified. */
    private fun watchPayment(selection: ReceiveOfferSelection) {
        val shown = retainedFor(selection)?.address
            ?: currentOfferAddress?.takeIf { currentOfferSelection == selection }
            ?: unconfirmedFor(selection)
        if (shown != null && watchedFor(selection) == null) {
            paymentWatched[selection] = shown
        }
        forgetRetained(selection)
    }

    private fun requestOffer(
        target: Request,
        attempt: Int = 0,
        paymentChecking: Boolean = false,
    ) {
        offerJob?.cancel()
        val generation = ++requestGeneration
        if (paymentChecking) {
            // Do not resolve against pre-payment history while the
            // inbound refresh is still queued or syncing. The
            // coordinator's terminal SYNCED or FAILED asks again.
            // The locally checked next address is derived once, off
            // the main thread, so the screen can move past the watched
            // address when local evidence already shows it used.
            watchPayment(target.selection)
            val watched = watchedFor(target.selection)
            currentOfferAddress = watched
            currentOfferSelection = target.selection
            _offer.value = ReceiveOfferUpdate(
                target.selection,
                generation,
                ReceiveOfferResolution.Waiting(
                    FreshnessState.SYNCING,
                    lastGoodSyncOf(listOf(target.pub.pubKey)),
                ),
                paymentChecking = true,
                retained = null,
                unconfirmedPaid = unconfirmedFor(target.selection),
            )
            offerJob = viewModelScope.launch(Dispatchers.Default) {
                val preview = localPreview(
                    target,
                    watched?.let { VerifiedReceiveOffer(target.selection.collectionId, target.selection.pubKey, it, -1) },
                )
                withContext(Dispatchers.Main) {
                    if (!visible || generation != requestGeneration ||
                        request?.selection != target.selection
                    ) {
                        return@withContext
                    }
                    _offer.value = ReceiveOfferUpdate(
                        target.selection,
                        generation,
                        ReceiveOfferResolution.Waiting(
                            FreshnessState.SYNCING,
                            lastGoodSyncOf(listOf(target.pub.pubKey)),
                        ),
                        paymentChecking = true,
                        retained = null,
                        preview = preview,
                        unconfirmedPaid = unconfirmedFor(target.selection),
                    )
                }
            }
            return
        }
        // #868: a routine re-check keeps the verified address of this
        // selection reserved and on screen while it runs.
        val retained = retainedFor(target.selection)
        currentOfferAddress = retained?.address
        currentOfferSelection = target.selection
        _offer.value = ReceiveOfferUpdate(
            target.selection,
            generation,
            ReceiveOfferResolution.Waiting(
                FreshnessState.SYNCING,
                lastGoodSyncOf(listOf(target.pub.pubKey)),
            ),
            paymentChecking = false,
            retained = retained,
            unconfirmedPaid = unconfirmedFor(target.selection),
        )
        offerJob = viewModelScope.launch(Dispatchers.Default) {
            val resolution = try {
                loadOffer(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Receive offer failed: %s", e.javaClass.simpleName)
                ReceiveOfferResolution.Unverified
            }
            // One local preview per request, off the main thread, and
            // only when the check did not verify an address.
            val preview = if (resolution is ReceiveOfferResolution.Ready) {
                null
            } else {
                localPreview(target, retainedFor(target.selection))
            }
            withContext(Dispatchers.Main) {
                if (!visible || generation != requestGeneration ||
                    request?.selection != target.selection
                ) {
                    return@withContext
                }
                val ready = resolution as? ReceiveOfferResolution.Ready
                val taken = ready != null && ready.offer.address in
                    OwnAddressReservations.heldByOthers(offerReservation)
                if (taken && attempt < 3) {
                    requestOffer(target, attempt + 1, paymentChecking)
                    return@withContext
                }
                val settled = if (taken) ReceiveOfferResolution.Unverified else resolution
                val verified = (settled as? ReceiveOfferResolution.Ready)?.offer
                val selection = target.selection
                val watched = watchedFor(selection)
                if (watched != null) {
                    // A payment check ended. Only a SYNCED completion
                    // after it proves the post-payment state; a failed
                    // round can leave pre-payment freshness CONFIRMED
                    // and return Ready for the watched address.
                    paymentWatched.remove(selection)
                    val advanced = verified != null && verified.address != watched
                    val provenUnused = verified != null && selection !in awaitingPostPaymentSync &&
                        inbound.states.value[selection.collectionId]?.phase ==
                        InboundCollectionRefreshCoordinator.Phase.SYNCED
                    if (advanced || provenUnused) {
                        unconfirmedPaid.remove(selection)
                        awaitingPostPaymentSync.remove(selection)
                    } else {
                        unconfirmedPaid[selection] = watched
                        awaitingPostPaymentSync.add(selection)
                    }
                } else {
                    val locked = unconfirmedFor(selection)
                    if (locked != null) {
                        val advanced = verified != null && verified.address != locked
                        val provenUnused = verified != null && selection !in awaitingPostPaymentSync
                        if (advanced || provenUnused) {
                            unconfirmedPaid.remove(selection)
                            awaitingPostPaymentSync.remove(selection)
                        }
                    }
                }
                val locked = unconfirmedFor(selection)
                if (verified != null) {
                    if (locked == null || verified.address != locked) {
                        lastReady = selection to verified
                    }
                } else if (settled == ReceiveOfferResolution.NoneFresh) {
                    forgetRetained(selection)
                }
                val kept = retainedFor(target.selection)
                val blocked = unconfirmedFor(target.selection)
                currentOfferAddress = verified?.address ?: kept?.address ?: preview?.address
                currentOfferSelection = target.selection
                _offer.value = ReceiveOfferUpdate(
                    target.selection,
                    generation,
                    settled,
                    paymentChecking = false,
                    retained = kept,
                    preview = if (verified != null) null else preview,
                    unconfirmedPaid = blocked,
                )
            }
        }
    }

    /**
     * #875: a single-collection refresh does not move the process-wide
     * sync state, so the shared freshness check reads a key proven
     * earlier in this process as confirmed while that refresh is still
     * queued or syncing. For Receive, such a refresh of any collection
     * that holds one of [pubKeys] counts as syncing, so the waiting
     * note stays until the refresh ends and its result is checked.
     */
    private fun receiveFreshnessState(
        pubKeys: Collection<String>,
        collectionIds: Collection<String>,
    ): FreshnessState {
        val state = currentFreshnessState(pubKeys)
        if (state == FreshnessState.SYNCING) return state
        val states = inbound.states.value
        val refreshing = collectionIds.any { id ->
            val phase = states[id]?.phase
            phase == InboundCollectionRefreshCoordinator.Phase.QUEUED ||
                phase == InboundCollectionRefreshCoordinator.Phase.SYNCING
        }
        return if (refreshing) FreshnessState.SYNCING else state
    }

    private suspend fun loadOffer(target: Request): ReceiveOfferResolution {
        val holders = collectionRepository.collectionsSnapshot()
            .flatMap { collection ->
                collection.pubs
                    .filter { it.pubKey == target.pub.pubKey }
                    .map { collection.id to it }
            }
        val historyKeys = (holders.map { it.first to it.second.pubKey } +
            (target.collection.id to target.pub.pubKey)).distinct()
        val allPubKeys = (historyKeys.map { it.second } + target.pub.pubKey).distinct()
        val holderCollectionIds = (historyKeys.map { it.first } + target.collection.id).distinct()
        val stateBeforeHistory = receiveFreshnessState(allPubKeys, holderCollectionIds)
        if (stateBeforeHistory != FreshnessState.CONFIRMED) {
            return ReceiveOfferResolution.Waiting(stateBeforeHistory, lastGoodSyncOf(allPubKeys))
        }

        val historyAddresses = HashSet<String>()
        for ((collectionId, pubKey) in historyKeys) {
            txDao.getAllForPub(collectionId, pubKey)
                .flatMap { tx -> tx.out }
                .mapNotNullTo(historyAddresses) { it.addr }
        }
        val labelled = labelRepository.labelledAddrRefs()
        val reserved = OwnAddressReservations.heldByOthers(offerReservation)
        val params = SentinelState.getNetworkParam()
            ?: return ReceiveOfferResolution.Unverified
        val network = RecentlyPaidOwnAddresses.networkName(SentinelState.isTestNet())
        RecentlyPaidOwnAddresses.pruneSeen(network) { script ->
            addressOfScript(script, params)?.let { it in historyAddresses } == true
        }
        val recentlyPaid = { address: String ->
            RecentlyPaidOwnAddresses.containsAddress(network, address, params)
        }
        val beforeWalk = worseFreshness(
            stateBeforeHistory,
            receiveFreshnessState(allPubKeys, holderCollectionIds),
        )
        if (beforeWalk != FreshnessState.CONFIRMED) {
            return ReceiveOfferResolution.Waiting(beforeWalk, lastGoodSyncOf(allPubKeys))
        }

        val addressType = target.pub.type
            ?: return ReceiveOfferResolution.Unverified
        if (addressType == AddressTypes.ADDRESS) {
            val address = target.pub.pubKey
            val used = address in historyAddresses || address in labelled ||
                address in reserved || recentlyPaid(address)
            if (used) return ReceiveOfferResolution.NoneFresh
            val standaloneState = receiveFreshnessState(allPubKeys, holderCollectionIds)
            if (standaloneState != FreshnessState.CONFIRMED) {
                return ReceiveOfferResolution.Waiting(standaloneState, lastGoodSyncOf(allPubKeys))
            }
            return ReceiveOfferResolution.Ready(
                VerifiedReceiveOffer(
                    target.collection.id,
                    target.pub.pubKey,
                    address,
                    target.pub.account_index,
                ),
            )
        }

        return resolveVerifiedReceiveOffer(
            collectionId = target.collection.id,
            pubKey = target.pub.pubKey,
            type = addressType,
            startIndex = maxOf(
                target.pub.account_index,
                holders.maxOfOrNull { it.second.account_index } ?: 0,
            ),
            historyAddresses = historyAddresses,
            labelledAddresses = labelled,
            reservedAddresses = reserved,
            isRecentlyPaid = recentlyPaid,
            freshnessBefore = beforeWalk,
            freshnessAfter = { receiveFreshnessState(allPubKeys, holderCollectionIds) },
        ).let {
            // #844: the walk's Waiting verdicts carry when the keys were
            // last proven, so the screen can say so.
            if (it is ReceiveOfferResolution.Waiting) {
                it.copy(lastGoodSync = lastGoodSyncOf(allPubKeys))
            } else {
                it
            }
        }
    }

    /**
     * #868: the next address this key derives from local evidence,
     * using the same local checks as the verified walk: history from
     * every holder of the key, handed-out labels, the highest stored
     * counter across collections sharing the key, other screens'
     * reservations and addresses this app just paid. A standalone
     * ADDRESS is never returned once it is used, labelled, reserved
     * or recently paid. It runs on the caller's background dispatcher
     * and is never painted or actionable by itself.
     */
    private suspend fun localPreview(
        target: Request,
        retained: VerifiedReceiveOffer?,
    ): VerifiedReceiveOffer? = try {
        val type = target.pub.type
        val params = SentinelState.getNetworkParam()
        if (type == null || params == null) {
            null
        } else {
            val holders = collectionRepository.collectionsSnapshot()
                .flatMap { collection ->
                    collection.pubs
                        .filter { it.pubKey == target.pub.pubKey }
                        .map { collection.id to it }
                }
            val historyKeys = (holders.map { it.first to it.second.pubKey } +
                (target.collection.id to target.pub.pubKey)).distinct()
            val historyAddresses = HashSet<String>()
            for ((collectionId, pubKey) in historyKeys) {
                txDao.getAllForPub(collectionId, pubKey)
                    .flatMap { tx -> tx.out }
                    .mapNotNullTo(historyAddresses) { it.addr }
            }
            val labelled = labelRepository.labelledAddrRefs()
            val network = RecentlyPaidOwnAddresses.networkName(SentinelState.isTestNet())
            val reserved = OwnAddressReservations.heldByOthers(offerReservation)
            val recentlyPaid = { address: String ->
                RecentlyPaidOwnAddresses.containsAddress(network, address, params)
            }
            if (type == AddressTypes.ADDRESS) {
                val address = target.pub.pubKey
                val used = address in historyAddresses || address in labelled ||
                    address in reserved || recentlyPaid(address)
                if (used) {
                    null
                } else {
                    VerifiedReceiveOffer(
                        target.collection.id,
                        target.pub.pubKey,
                        address,
                        target.pub.account_index,
                    )
                }
            } else {
                // During a payment check the watched address is treated
                // as used only when local evidence says so; otherwise
                // the preview stays on it and it is shown, not copyable.
                val retainedKnownUsed = retained != null &&
                    (retained.address in historyAddresses || retained.address in labelled ||
                        recentlyPaid(retained.address) || retained.address in reserved)
                // Advance past the verified offer only once it is known
                // used; a payment elsewhere keeps it.
                val counter = maxOf(
                    target.pub.account_index,
                    holders.maxOfOrNull { it.second.account_index } ?: 0,
                )
                val start = if (retained != null && retainedKnownUsed) {
                    maxOf(counter, retained.index + 1)
                } else {
                    maxOf(counter, retained?.index ?: 0)
                }
                val found = firstFresh(
                    start = start,
                    ceiling = RECEIVE_WALK_CEILING,
                    usedAddresses = historyAddresses + reserved,
                    isLabelled = { it in labelled },
                    isRecentlyPaid = recentlyPaid,
                    derive = { index -> derivedReceiveAddress(target.pub.pubKey, type, index) },
                ) as? FreshWalk.Found
                if (found == null || !walkAddressMatches(found.address, target.pub.pubKey, type, found.index)) {
                    null
                } else {
                    VerifiedReceiveOffer(target.collection.id, target.pub.pubKey, found.address, found.index)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w("Receive preview failed: %s", e.javaClass.simpleName)
        null
    }

    override fun onCleared() {
        mainHandler.removeCallbacks(clearStartedInThisPass)
        OwnAddressReservations.unregister(offerReservation)
        super.onCleared()
    }
}
