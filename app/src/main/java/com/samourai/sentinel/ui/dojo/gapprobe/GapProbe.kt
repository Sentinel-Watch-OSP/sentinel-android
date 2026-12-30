package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.ui.collectionDetails.send.WhirlpoolAccount
import com.samourai.sentinel.ui.collectionDetails.send.accountNumberOf
import com.samourai.wallet.segwit.SegwitAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.bitcoinj.core.NetworkParameters

/**
 * Gap probe: looks for used addresses past the window a Dojo tracks
 * for an account.
 *
 * Dojo follows an xpub only up to its own gap limit past the last used
 * index it knows about. A payment further out (a wallet that handed out
 * many unused addresses, a failed mix, a restore with a bigger gap) is
 * never imported, and Sentinel shows a balance that is too low. Only the
 * Dojo operator can rescan with a bigger lookahead.
 *
 * The probe derives addresses locally, starting at the next unused index
 * the Dojo last reported for each chain ([PubKeyModel.account_index] and
 * [PubKeyModel.change_index], copied from `/wallet` on every refresh),
 * and asks the Dojo whether any of them were ever used. It is read
 * only: the default source is `GET /seen` ([DojoSeenSource]), which
 * asks the Dojo's indexer and stores nothing. `/wallet` with `active=`
 * imports every unknown address it is given, and `new=` stores them
 * without history, so neither is used. Nothing is sent with `pubkey=`.
 */
object GapProbeConfig {
    /** Addresses derived and checked per chain, past the Dojo's next index. */
    const val LOOKAHEAD = 1000

    /**
     * Addresses per `GET /seen`. 150 bech32 addresses come to about 6.8 KB
     * of query string, under the 8 KB request line of nginx's defaults,
     * with room for the access token.
     */
    const val CHUNK_SIZE = 150

    /**
     * A used address this close to the end of the checked range means
     * there may be more past it.
     */
    const val EDGE_MARGIN = 100

    /** How many used paths the result lists before it summarizes. */
    const val MAX_LISTED_PATHS = 10

    /**
     * Found addresses kept per chain of one account. Every refresh reads
     * the kept ones with `/wallet?active=`, [CHUNK_SIZE] to a request, so
     * this bounds the extra requests to two per chain (four per account).
     * The lowest indexes are kept: they are the ones closest to what the
     * Dojo tracks, so they are what an operator rescan reaches first.
     */
    const val MAX_FOUND_PER_CHAIN = 2 * CHUNK_SIZE

    /**
     * The probe stops when more than half of one batch comes back used.
     * The window starts at the Dojo's own next unused index, so a real
     * wallet has at most a scattering of used addresses here. A batch
     * that is mostly used means the Dojo has not imported this account's
     * history (a rescan is the fix) or its answers can't be trusted.
     * Batches smaller than [IMPLAUSIBLE_MIN_BATCH] are not judged.
     */
    const val IMPLAUSIBLE_MIN_BATCH = 20
}

/** True when [used] of a batch of [size] addresses is more than half of it. See [GapProbeConfig.IMPLAUSIBLE_MIN_BATCH]. */
internal fun isImplausibleBatch(size: Int, used: Int): Boolean =
    size >= GapProbeConfig.IMPLAUSIBLE_MIN_BATCH && used * 2 > size

const val CHAIN_RECEIVE = 0
const val CHAIN_CHANGE = 1

/** Indexes [start] until [endExclusive] on [chain]. */
data class ProbeWindow(val chain: Int, val start: Int, val endExclusive: Int) {
    val size: Int get() = endExclusive - start
}

/** One contiguous slice of a window, sent as one request. */
data class ProbeBatch(val chain: Int, val start: Int, val endExclusive: Int) {
    val size: Int get() = endExclusive - start
}

data class ProbeAddress(val chain: Int, val index: Int, val address: String)

/** What the source knows about one address. [balanceSats] is null when not reported. */
data class AddressActivity(val used: Boolean, val balanceSats: Long? = null)

/** xpub, ypub and zpub accounts. A standalone address has no window to probe. */
fun isProbeable(pub: PubKeyModel): Boolean =
    pub.type == AddressTypes.BIP44 || pub.type == AddressTypes.BIP49 || pub.type == AddressTypes.BIP84

/**
 * The window on [chain] that starts at [nextIndex] (the Dojo's next
 * unused index) and runs [lookahead] indexes. Kept inside the
 * non-hardened range.
 */
internal fun probeWindow(chain: Int, nextIndex: Int, lookahead: Int = GapProbeConfig.LOOKAHEAD): ProbeWindow {
    require(lookahead >= 0) { "lookahead must not be negative" }
    val start = nextIndex.coerceAtLeast(0)
    val end = (start.toLong() + lookahead).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return ProbeWindow(chain, start, end)
}

/** Receive then change, each starting at the index the Dojo last reported. */
fun probeWindows(pub: PubKeyModel, lookahead: Int = GapProbeConfig.LOOKAHEAD): List<ProbeWindow> =
    listOf(
        probeWindow(CHAIN_RECEIVE, pub.account_index, lookahead),
        probeWindow(CHAIN_CHANGE, pub.change_index, lookahead),
    )

/** Splits each window into requests of at most [chunkSize] addresses. A batch never spans two chains. */
internal fun planBatches(windows: List<ProbeWindow>, chunkSize: Int = GapProbeConfig.CHUNK_SIZE): List<ProbeBatch> {
    require(chunkSize > 0) { "chunkSize must be positive" }
    return windows.flatMap { w ->
        (w.start until w.endExclusive step chunkSize).map { s ->
            ProbeBatch(w.chain, s, minOf(s + chunkSize, w.endExclusive))
        }
    }
}

/** Derives the address at [index] on [chain]. */
fun interface AddressDeriver {
    fun address(chain: Int, index: Int): String
}

/**
 * Public derivation from the account key, the same shapes the receive
 * screen and the composer use: P2PKH for BIP44, P2SH-P2WPKH for BIP49,
 * P2WPKH for BIP84. Postmix is always P2WPKH, as the Dojo registers it.
 */
class HdAddressDeriver(
    private val params: NetworkParameters,
    pubKey: String,
    type: AddressTypes?,
) : AddressDeriver {
    private val account = HD_Account(params, pubKey, "", 0)
    private val shape: AddressTypes = when {
        WhirlpoolAccount.of(accountNumberOf(pubKey)) == WhirlpoolAccount.POSTMIX -> AddressTypes.BIP84
        type == AddressTypes.BIP44 || type == AddressTypes.BIP49 || type == AddressTypes.BIP84 -> type
        else -> throw IllegalArgumentException("not an account key type")
    }

    override fun address(chain: Int, index: Int): String {
        require(chain == CHAIN_RECEIVE || chain == CHAIN_CHANGE) { "chain must be 0 or 1" }
        val hd = account.getChain(chain).getAddressAt(index)
        return when (shape) {
            AddressTypes.BIP44 -> hd.addressString
            AddressTypes.BIP49 -> P2SH_P2WPKH(hd.ecKey.pubKey, params).addressAsString
            else -> SegwitAddress(hd.ecKey.pubKey, params).bech32AsString
        }
    }
}

/** Answers for a list of addresses. Addresses missing from the map are unknown. */
fun interface GapProbeSource {
    suspend fun check(addresses: List<String>): Map<String, AddressActivity>
}

/** The Dojo cannot answer for addresses it does not track (no `/seen`, or a bitcoind-only indexer). */
class GapProbeUnsupported(val reason: Reason) : Exception("gap probe unsupported: $reason") {
    enum class Reason { NO_SEEN_ENDPOINT, NO_INDEXER }
}

/** The Dojo answered with an error status. Only the code is kept. */
class GapProbeHttpError(val code: Int) : Exception("Dojo answered $code")

/** The Dojo answered with something that is not a `/seen` reply. */
class GapProbeBadReply : Exception("unexpected reply")

/**
 * How a run ended. [IMPLAUSIBLE]: a batch came back mostly used (see
 * [GapProbeConfig.IMPLAUSIBLE_MIN_BATCH]), so the run stopped there and
 * nothing it found is kept.
 */
enum class GapProbeStatus { COMPLETE, CANCELLED, FAILED, UNSUPPORTED, IMPLAUSIBLE }

data class UsedAddress(val chain: Int, val index: Int, val address: String, val balanceSats: Long?)

data class ChainReport(
    val window: ProbeWindow,
    /** Addresses sent in a request that came back. */
    val asked: Int,
    /** Of [asked], the ones the reply had no answer for. */
    val unknown: Int,
    val used: List<UsedAddress>,
) {
    val highestUsedIndex: Int? get() = used.maxOfOrNull { it.index }

    /** A used address within [GapProbeConfig.EDGE_MARGIN] of the end of the window. */
    val nearEdge: Boolean
        get() = highestUsedIndex?.let { it >= window.endExclusive - GapProbeConfig.EDGE_MARGIN } ?: false
}

data class GapProbeResult(
    val status: GapProbeStatus,
    val receive: ChainReport,
    val change: ChainReport,
    val total: Int,
    val error: Throwable? = null,
) {
    val asked: Int get() = receive.asked + change.asked
    val unknown: Int get() = receive.unknown + change.unknown
    val used: List<UsedAddress> get() = receive.used + change.used
    val anyUsed: Boolean get() = used.isNotEmpty()

    /** Some of the range was not checked: stopped early, or the Dojo skipped addresses. */
    val isPartial: Boolean get() = status != GapProbeStatus.COMPLETE || unknown > 0 || asked < total

    /**
     * Sum of the balances on the used addresses, or null when any of
     * them came back without one (the `/seen` source never reports one).
     */
    val balanceSats: Long?
        get() = used.fold(0L as Long?) { acc, u -> if (acc == null || u.balanceSats == null) null else acc + u.balanceSats }
}

/**
 * One probe run. [run] goes through the batches in order, one request
 * at a time so a slow Tor circuit or a busy Dojo sees no burst. Progress
 * is reported after each answered batch. A cancel propagates out of
 * [run]; [snapshot] then gives what was checked before it.
 */
class GapProbeRun(
    private val windows: List<ProbeWindow>,
    private val deriver: AddressDeriver,
    private val source: GapProbeSource,
    chunkSize: Int = GapProbeConfig.CHUNK_SIZE,
) {
    init {
        require(windows.map { it.chain }.toSet() == setOf(CHAIN_RECEIVE, CHAIN_CHANGE) && windows.size == 2) {
            "one receive and one change window"
        }
    }

    val batches: List<ProbeBatch> = planBatches(windows, chunkSize)
    val total: Int = windows.sumOf { it.size }

    private val lock = Any()
    private val asked = IntArray(2)
    private val unknown = IntArray(2)
    private val used = arrayOf(mutableListOf<UsedAddress>(), mutableListOf())

    suspend fun run(onProgress: (asked: Int, total: Int) -> Unit = { _, _ -> }): GapProbeResult {
        return try {
            for (batch in batches) {
                currentCoroutineContext().ensureActive()
                val addresses = (batch.start until batch.endExclusive).map {
                    ProbeAddress(batch.chain, it, deriver.address(batch.chain, it))
                }
                val reply = normalize(source.check(addresses.map { it.address }))
                currentCoroutineContext().ensureActive()
                val usedInBatch = record(addresses, reply)
                onProgress(synchronized(lock) { asked.sum() }, total)
                if (isImplausibleBatch(batch.size, usedInBatch)) return snapshot(GapProbeStatus.IMPLAUSIBLE)
            }
            snapshot(GapProbeStatus.COMPLETE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GapProbeUnsupported) {
            snapshot(GapProbeStatus.UNSUPPORTED, e)
        } catch (e: Exception) {
            snapshot(GapProbeStatus.FAILED, e)
        }
    }

    fun snapshot(status: GapProbeStatus, error: Throwable? = null): GapProbeResult = synchronized(lock) {
        fun report(chain: Int) = ChainReport(
            window = windows.first { it.chain == chain },
            asked = asked[chain],
            unknown = unknown[chain],
            used = used[chain].sortedBy { it.index },
        )
        GapProbeResult(status, report(CHAIN_RECEIVE), report(CHAIN_CHANGE), total, error)
    }

    /** Records one answered batch and returns how many of it came back used. */
    private fun record(addresses: List<ProbeAddress>, reply: Map<String, AddressActivity>): Int = synchronized(lock) {
        var usedHere = 0
        for (a in addresses) {
            asked[a.chain]++
            val activity = reply[normalizeAddress(a.address)]
            when {
                activity == null -> unknown[a.chain]++
                activity.used -> {
                    used[a.chain] += UsedAddress(a.chain, a.index, a.address, activity.balanceSats)
                    usedHere++
                }
            }
        }
        usedHere
    }

    private fun normalize(reply: Map<String, AddressActivity>): Map<String, AddressActivity> =
        reply.mapKeys { normalizeAddress(it.key) }
}

/** Bech32 is case-insensitive and Dojo lower-cases it; base58 is not. */
internal fun normalizeAddress(address: String): String {
    val lower = address.lowercase()
    return if (lower.startsWith("bc1") || lower.startsWith("tb1") || lower.startsWith("bcrt1")) lower else address
}
