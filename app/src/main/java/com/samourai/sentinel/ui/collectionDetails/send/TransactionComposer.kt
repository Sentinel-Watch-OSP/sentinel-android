package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SentinelState.Companion.bDust
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SendFactory
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.send.MyTransactionOutPoint
import com.samourai.wallet.send.UTXO
import com.samourai.wallet.util.FormatsUtilGeneric
import com.samourai.wallet.util.XPUB
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.commons.codec.binary.Hex
import org.apache.commons.lang3.tuple.Triple
import org.bitcoinj.core.Address
import org.bitcoinj.core.WrongNetworkException
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.ScriptBuilder
import com.samourai.sentinel.helpers.SafeJson
import org.koin.java.KoinJavaComponent
import timber.log.Timber
import java.math.BigInteger
import java.util.Collections
import java.util.Vector


/**
 * sentinel-android
 */
class TransactionComposer {

    open class ComposeException(displayMessage: String) : Exception(displayMessage)

    /**
     * The destination pays this wallet's next change script, so the
     * payment amount would be overwritten in the receivers map. The
     * send screen names this instead of the generic compose refusal.
     */
    class ChangeIsDestinationException :
        ComposeException("Change address is the destination")

    /**
     * #612: the previous transaction of an input could not be checked.
     * [dojoUnreachable] is true when the Dojo did not answer usefully (a
     * transport failure, an expired login the refresh could not renew, or
     * a server error), so trying again can work. False when the Dojo
     * answered and the answer did not verify. The message is the same
     * generic sentence either way and names no input.
     */
    class PrevTxException(val dojoUnreachable: Boolean, displayMessage: String) :
        ComposeException(displayMessage)

    /**
     * #190: a pinned (explicit) input set that cannot cover the amount plus
     * the fee at the selected rate. Separate from [ComposeException] so the
     * send screen can say "your selected coins are not enough" instead of
     * the undifferentiated cannot-compose message.
     */
    class InsufficientSelectionException(val selectedSats: Long, val requiredSats: Long) :
        Exception("Selected coins ($selectedSats sats) do not cover amount + fee ($requiredSats sats)")

    /**
     * #722: two payments of one batch pay the same output script. The
     * receivers map is keyed by address, so one would overwrite the
     * other; a batch pays each destination once.
     */
    class DuplicateDestinationException :
        ComposeException("Two payments go to the same destination")

    /**
     * #722: one output of a batch. [amountSats] is whole sats. With
     * [spendAll] true, [amountSats] is ignored and the output takes
     * whatever the coins hold after the other payments and the fee; a
     * batch has at most one such output.
     */
    data class Payment(
        val address: String,
        val amountSats: Long,
        val spendAll: Boolean = false,
    )

    private var changeECKey: ECKey? = null
    private var changeIndex: Int? = null
    private var psbt: PSBT? = null
    private var balance: Long = 0L
    private var selectedUtxos: ArrayList<UTXO> = arrayListOf()
    private var selectPubKeyModel: List<PubKeyModel?> = listOf();
    private var amount: Long = 0L
    private var selectedFee = 0L;
    private var receivers: HashMap<String, BigInteger> = hashMapOf()
    private var feeCallBack: ((Long, minerFee: Long) -> Unit)? = null;
    private val minerFeeChannel = Channel<Long>()
    private val apiService: ApiService by KoinJavaComponent.inject(ApiService::class.java)
    private val HARDENED = 2147483648
    private val composeMutex = Mutex()

    /**
     * #612: prev-tx hex by txid, kept for the life of this composer (one
     * Send screen) once it has hashed to its txid. A prev tx never changes,
     * so a recompose (fee slider, a new coin, Retry) does not fetch every
     * input over Tor again. The output index, value and script are still
     * checked against it on every compose. Only touched under [composeMutex].
     */
    private val verifiedPrevTxHex = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > PREV_TX_CACHE_MAX
    }

    fun setBalance(value: Long) {
        this.balance = value;
    }

    fun getMinerFee(): Channel<Long> {
        return minerFeeChannel
    }

    /**
     * #612: the payment output of the last compose that succeeded, in
     * sats. For a spend-all this is the coins' total minus the fee. Null
     * until a compose succeeds, and from the start of each compose.
     */
    @Volatile
    private var composedAmountSats: Long? = null

    fun getComposedAmountSats(): Long? = composedAmountSats

    /**
     * #722: the payments of the last successful compose, in the order they
     * were given, with a spend-all output (or a single payment whose typed
     * amount was the whole selection) at the value actually sent. Null
     * until a compose succeeds.
     */
    private var composedPayments: List<Payment>? = null

    fun getComposedPayments(): List<Payment>? = composedPayments

    /** #612: the miner fee of the last compose that succeeded, in sats. */
    @Volatile
    private var composedFeeSats: Long? = null

    fun getComposedFeeSats(): Long? = composedFeeSats

    fun setPubKey(selectPubKeyModel: List<PubKeyModel>) {
        this.selectPubKeyModel = selectPubKeyModel
    }

    /**
     * Builds the PSBT.
     *
     * #190: with [explicitSelection] false (the default) [inputUtxos] is a
     * candidate pool and the automatic selection below picks from it. With
     * [explicitSelection] true the caller has pinned the input set: every
     * coin in [inputUtxos] is spent and nothing else is, so the automatic
     * passes are skipped. Fee, change and dust are computed the same way
     * against whichever set was selected, and the PSBT is assembled by the
     * same SendFactory.makeTransaction call either way.
     *
     * #612: [inputAmountSats] is whole sats. It used to be a Double that
     * the screen had divided by 1e8 and multiplied back, which could land
     * one sat low and then miss the spend-all branch below.
     *
     * #612: [spendAll] is the user tapping the available total. Every coin
     * in [inputUtxos] is spent to one output of their sum minus the
     * one-output fee, with no change. [inputAmountSats] is ignored then,
     * so a figure that lags the coins cannot turn a max send into a dust
     * failure or a send that quietly leaves change. Read the amount that
     * was actually sent from [getComposedAmountSats].
     *
     * #722: this is the single-payment entry point the Send screen uses.
     * It is a batch of one [Payment] through [composePayments], and builds
     * the same PSBT it did before the batch model existed.
     */
    suspend fun compose(
        inputUtxos: ArrayList<Utxo>,
        inputAddress: String,
        inputFee: Long,
        inputAmountSats: Long,
        explicitSelection: Boolean = false,
        spendAll: Boolean = false
    ): Boolean = composePayments(
        inputUtxos = inputUtxos,
        payments = listOf(Payment(inputAddress, inputAmountSats, spendAll)),
        inputFee = inputFee,
        explicitSelection = explicitSelection,
    )

    /**
     * #722: builds one PSBT that pays every entry of [payments] from the
     * account, plus change when there is any. Selection, the fee, the
     * change and the PSBT are built as described on [compose]; with one
     * payment this is exactly that path.
     *
     * Refused before any coin is picked:
     * - an empty list, or more than one spend-all payment;
     * - a fixed payment below the dust limit;
     * - fixed payments whose total does not fit in the money supply;
     * - two payments to the same output script
     *   ([DuplicateDestinationException]).
     * Refused once the change address is known: change that pays any
     * destination's script ([ChangeIsDestinationException]).
     *
     * The fee counts every payment by its own script type. The change type
     * (only a Postmix account reads it) follows the most common change
     * type: each payment is mapped to a change type first (P2WSH and P2TR
     * to bech32 P2WPKH), then the majority wins; a tie goes to the earliest
     * payment among the tied types. A single payment is therefore unchanged.
     *
     * With a spend-all payment every coin in [inputUtxos] is spent and that
     * output takes the rest after the fixed payments and the no-change fee.
     * Without one, a single payment whose amount equals the selection still
     * pays the fee out of the payment, as before; a batch of two or more
     * never takes the fee out of a fixed payment. If the coins exactly
     * equal the payments plus the no-change fee, the PSBT has no change
     * output and the payments stay at the amounts given. That is the same
     * for a single payment of (coins minus that fee).
     */
    suspend fun composePayments(
        inputUtxos: ArrayList<Utxo>,
        payments: List<Payment>,
        inputFee: Long,
        explicitSelection: Boolean = false,
    ): Boolean {
        composeMutex.withLock {
            // #635: the null check was dead - the field is declared
            // non-null, so a compose before any setPubKey crashed later
            // at selectPubKeyModel[0]. An empty list is the real "no
            // account" state; refuse it here - the send screen already
            // turns a false return into its cannot-compose message.
            if (selectPubKeyModel.isEmpty()) {
                return false;
            }
            receivers = hashMapOf()
            selectedUtxos = arrayListOf()
            balance = 0L
            composedAmountSats = null
            composedFeeSats = null
            composedPayments = null
            if (payments.isEmpty()) {
                throw ComposeException("No payments")
            }
            val payments = payments.mapIndexed { i, payment ->
                payment.copy(address = normalizePaymentAddress(payment.address, i))
            }
            val spendAllIndex = payments.indexOfFirst { it.spendAll }
            if (payments.count { it.spendAll } > 1) {
                throw ComposeException("Only one payment can spend the rest")
            }
            val spendAll = spendAllIndex >= 0
            // The total of the fixed payments. A single payment keeps its
            // old meaning: the typed amount (ignored for a spend-all).
            var fixedTotal = 0L
            for (payment in payments) {
                if (payment.spendAll) continue
                fixedTotal = try {
                    Math.addExact(fixedTotal, payment.amountSats)
                } catch (e: ArithmeticException) {
                    throw ComposeException("Total payment is too large")
                }
            }
            amount = if (payments.size == 1) payments[0].amountSats else fixedTotal
            selectedFee = inputFee
            var totalValueSelected = 0L
            var change: Long
            var fee = 0L

            val xpub = XPUB(this.selectPubKeyModel[0]!!.pubKey)
            xpub.decode()
            val accountIdx1 = (xpub.child + HARDENED)

            val utxos: ArrayList<UTXO> = arrayListOf();
            for (utxoCoin in inputUtxos) {
                if (!selectPubKeyModel.any{it!!.pubKey == utxoCoin.pubKey}) {
                    // #190: a pinned coin outside the account being spent
                    // from must not be dropped quietly - the PSBT would then
                    // spend a different set than the one the user chose.
                    if (explicitSelection) {
                        throw ComposeException("Pinned coin is not in the selected account")
                    }
                    continue
                } else {
                    val u = UTXO()
                    val outs: MutableList<MyTransactionOutPoint> = ArrayList()
                    outs.add(utxoCoin.getOutPoints())
                    u.outpoints = outs
                    utxos.add(u)
                }
            }
            // sort in ascending order by value
            Collections.sort(utxos, UTXO.UTXOComparator())
            utxos.reverse()
            if (spendAll) {
                // #612: the amount is whatever these coins hold. The
                // max-send branch below then takes the one-output fee off it.
                if (utxos.isEmpty()) {
                    throw ComposeException("No coins to spend")
                }
                amount = utxos.sumOf { it.value }
                if (!explicitSelection) {
                    for (u in utxos) {
                        selectedUtxos.add(u)
                        totalValueSelected += u.value
                    }
                }
            }
            // #722: every fee below counts each output by its own script
            // type (a Taproot or P2WSH payment is 43 vB, not 33), so the
            // payment scripts and the change script are known first. A change
            // address that cannot be built is still refused where it always
            // was, after the amount checks; until then it counts as a
            // standard output.
            val paymentScripts = payments.map { outputScriptFor(it.address) }
            checkPayments(payments, paymentScripts, fixedTotal, bDust.toLong())
            val changeAddressForFee = getNextChangeAddress(accountIdx1, changeTypeForPayments(payments))
            val changeScriptForFee = changeAddressForFee?.takeIf { it.isNotEmpty() }
                ?.let { outputScriptFor(it) }
            fun feeForOutputs(types: Triple<Int, Int, Int>, withChange: Boolean): Long =
                feeSats(
                    FeeUtil.getInstance().estimatedFeeForOutputs(
                        types.left,
                        types.middle,
                        types.right,
                        outputScriptsForFee(paymentScripts, changeScriptForFee, withChange)
                    )
                )
            if (explicitSelection) {
                // #190: the pinned set is the selection. No threshold loops.
                if (utxos.isEmpty()) {
                    throw ComposeException("No coins selected")
                }
                for (u in utxos) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                }
                if (totalValueSelected < amount) {
                    throw InsufficientSelectionException(totalValueSelected, amount)
                }
            }
            // get smallest 1 UTXO > than spend + fee + dust
            for (u in utxos) {
                if (explicitSelection || spendAll) break
                val outpointTypes: Triple<Int, Int, Int> =
                    FeeUtil.getInstance().getOutpointCount(Vector(u.outpoints))
                if (u.value >= amount + bDust.toLong() +
                    feeForOutputs(outpointTypes, withChange = true)
                ) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                    Timber.i("single output")
                    Timber.i("amount:$amount")
                    Timber.i("value selected:" + u.value)
                    Timber.i("total value selected:$totalValueSelected")
                    Timber.i("nb inputs:" + u.outpoints.size)
                    break
                }
            }

            if (selectedUtxos.size == 0 && !explicitSelection && !spendAll) {
                // sort in descending order by value
                Collections.sort(utxos, UTXO.UTXOComparator())
                var selected = 0
                var p2pkh = 0
                var p2sh_p2wpkh = 0
                var p2wpkh = 0

                // get largest UTXOs > than spend + fee + dust
                for (u in utxos) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                    selected += u.outpoints.size

                    val outpointTypes: Triple<Int, Int, Int> =
                        FeeUtil.getInstance().getOutpointCount(Vector(u.outpoints))
                    p2pkh += outpointTypes.left
                    p2sh_p2wpkh += outpointTypes.middle
                    p2wpkh += outpointTypes.right
                    if (totalValueSelected >= amount + bDust.toLong() +
                        feeForOutputs(Triple.of(p2pkh, p2sh_p2wpkh, p2wpkh), withChange = true)
                    ) {

                        break
                    }
                }
            }

            change = totalValueSelected - (amount + fee)

            // #190: this pre-fee check is skipped for a pinned set - a set
            // that covers the amount but not the fee would read as "dust"
            // here. The post-fee checks below cover both outcomes.
            // #722: also skip it when the leftover is exactly the no-change
            // fee, so an exact fill can become a no-change transaction
            // instead of being refused as dust before the fee is known.
            if (!explicitSelection && !spendAll && change > 0L && change < bDust.toLong()) {
                val preview = ArrayList<MyTransactionOutPoint?>()
                for (utxo in selectedUtxos) {
                    preview.addAll(utxo.outpoints)
                }
                val previewTypes = FeeUtil.getInstance().getOutpointCount(Vector(preview))
                val feeNoChange = feeForOutputs(previewTypes, withChange = false)
                if (change != feeNoChange) {
                    // Leftover below the no-change fee cannot
                    // cover the transaction. That is not dust
                    // change; it is not enough funds.
                    if (change < feeNoChange) {
                        throw ComposeException("Not enough funds")
                    }
                    throw ComposeException("Change is dust 1")
                }
            }

            val outpoints: MutableList<MyTransactionOutPoint?> = ArrayList()

            for (utxo in selectedUtxos) {
                balance += utxo.value
            }
//            List<UTXO> utxos = preselectedUTXOs;
            // sort in descending order by value
            for (utxo in selectedUtxos) {
                outpoints.addAll(utxo.outpoints)
            }
            val outpointTypes = FeeUtil.getInstance().getOutpointCount(Vector(outpoints))
            fee = feeForOutputs(outpointTypes, withChange = true)
            // #722: the output that absorbs the fee when nothing is left
            // for change: the spend-all payment, or a single payment whose
            // amount is the whole selection. A batch without a spend-all
            // payment never has one; its fee comes out of change.
            val absorbingIndex = when {
                spendAll -> spendAllIndex
                payments.size == 1 && amount == balance -> 0
                else -> -1
            }
            val sentAmounts = payments.map { it.amountSats }.toMutableList()
            if (absorbingIndex >= 0) {
                fee = feeForOutputs(outpointTypes, withChange = false)
                amount -= fee
                // what is left for the absorbing output after the other
                // payments; with one payment that is the amount itself
                val absorbed = if (payments.size == 1) amount else amount - fixedTotal
                if (absorbed < 0L) {
                    // #722: a spend-all whose fixed payments already exceed
                    // the coins (or the coins minus the fee) is not dust.
                    throw ComposeException("Not enough funds")
                }
                if (absorbed < bDust.toLong()) {
                    throw ComposeException("Amount after fee is dust")
                }
                sentAmounts[absorbingIndex] = absorbed

                // #635: spend-all exact-zero invariant. This branch fires
                // when the pre-fee amount equalled the selected balance,
                // so selected - amount - fee must be exactly zero here.
                // Any drift - a rounding change, a fee edit - would
                // otherwise surface as dust or a stray change output in a
                // PSBT whose numbers no longer match what was reviewed.
                val spendAllRemainder =
                    totalValueSelected - (amount + fee) +
                        remainderDriftForTest
                if (spendAllRemainder != 0L) {
                    throw ComposeException(
                        "Spend-all remainder is not zero ($spendAllRemainder)"
                    )
                }

            }

            // #722: coins that exactly equal the payments plus the
            // no-change fee make a no-change transaction. The payments
            // stay at the amounts given; the fee is not taken out of
            // them. A with-change fee would go a few sats over and used
            // to be reported as dust or as not enough funds.
            if (absorbingIndex < 0) {
                val feeNoChange = feeForOutputs(outpointTypes, withChange = false)
                if (totalValueSelected - amount == feeNoChange) {
                    fee = feeNoChange
                }
            }
            change = totalValueSelected - (amount + fee)
            if (explicitSelection && change < 0L) {
                // #190: the auto passes can always reach for another coin;
                // a pinned set cannot. Say so rather than reporting dust.
                throw InsufficientSelectionException(
                    totalValueSelected,
                    amount + fee
                )
            }
            //
            //                    Log.d("SendActivity", "change:" + change);

            // allow change to be 0 to make full UTXO spends.
            if (change < 0L) {
                // #722: a negative remainder is not dust. The coins do not
                // cover the payments plus the fee. (A pinned set already
                // threw InsufficientSelectionException above.)
                throw ComposeException("Not enough funds")
            }
            if (change < bDust.toLong() && change != 0L) {
                throw ComposeException("Change is dust 2")
            }
            val changeAddress = changeAddressForFee
                ?: throw ComposeException("Change address is invalid");

            // #635: receivers is keyed by address, so a change address
            // equal to the destination would overwrite the payment amount
            // with the change value on the next line. Refused always -
            // including a spend-all whose zero-value entry would be
            // stripped a few lines down - so the rule never depends on
            // downstream cleanup staying correct. #722: against every
            // payment of the batch, by output script.
            if (payments.any { sameOutputScript(changeAddress, it.address) }) {
                throw ChangeIsDestinationException()
            }
            // #722: one entry per payment. Duplicate scripts were refused
            // above, so no two payments share an address key, and the
            // change key differs from all of them.
            for ((i, payment) in payments.withIndex()) {
                receivers[payment.address] = BigInteger.valueOf(sentAmounts[i])
            }
            receivers[changeAddress] = BigInteger.valueOf(change)


            val outPoints: ArrayList<MyTransactionOutPoint> = ArrayList()


            for (u in selectedUtxos) {
                outPoints.addAll(u.outpoints)
            }

            val iterator = receivers.iterator()
            while (iterator.hasNext()) {
                val receiver = iterator.next()
                if (receiver.value.toLong() == 0L) {
                    iterator.remove()
                }
            }

            val transaction = try {
                SendFactory.getInstance()
                    .makeTransaction(accountIdx1.toInt(), outPoints, receivers)
            } catch (e: CancellationException) {
                // A cancelled compose is not an "Unable to create tx".
                throw e
            } catch (e: Exception) {
                throw ComposeException("Unable to create tx").apply { initCause(e) }
            }

            psbt = PSBT(transaction)

            val networkParameters = SentinelState.getNetworkParam();
            val type = if (networkParameters is MainNetParams) 0 else 1

            val purpose1 = selectPubKeyModel[0]?.getPurpose();
            val fingerprint = fingerprintBytes(selectPubKeyModel[0]?.fingerPrint)

            /*
        psbt!!.addOutput(
            networkParameters,
            fingerprint,
            changeECKey,
            purpose!!,
            type,
            getAccount()!!.id,
            1,
            changeIndex!!
        )

         */

            //external receiving address output
            /*
        psbt!!.addOutput(
            PSBT.PSBT_OUT_BIP32_DERIVATION,
            //org.bouncycastle.util.encoders.Hex.decode("028aeea96b86f67d91af6f3bee75abbd5e85976a4fe489b0d1c4851f744b58e2b5"),
            changeECKey!!.getPubKey(),
            PSBT.writeBIP32Derivation(fingerprint, purpose!!, type, getAccount()!!.id, 0, changeIndex!!)
        )

         */

            // #668: outputs are shuffled at compose, so the change output is
            // not a fixed index. A signer that trusts PSBT_OUT_BIP32_DERIVATION
            // will display that output as change, so the derivation belongs
            // only on the output whose script is the wallet change path.
            // Spend-all / sweep drops the zero-value change receiver and must
            // not label the payment as change. One map per real output.
            // #722: the account in the path is the one on the xpub
            // (accountIdx1), the same value the input maps use. getAccount()
            // is always built with child 0, so its id would label Postmix
            // change as account 0, and a hardware signer could not verify
            // that the output returns to this wallet.
            val purpose = purpose1!!
            val changeScript = if (change > 0L) scriptForAddress(changeAddress) else null
            for (out in transaction.outputs) {
                if (changeScript != null && out.scriptBytes.contentEquals(changeScript)) {
                    psbt!!.addOutput(
                        PSBT.PSBT_OUT_BIP32_DERIVATION,
                        changeECKey!!.getPubKey(),
                        PSBT.writeBIP32Derivation(
                            fingerprint,
                            purpose,
                            type,
                            accountIdx1.toInt(),
                            1,
                            changeIndex!!
                        )
                    )
                }
                psbt!!.addOutputSeparator()
            }

            /*
        psbt!!.addOutput(
            networkParameters,
            fingerprint,
            changeECKey,
            purpose,
            type,
            getAccount()!!.id,
            0,
            changeIndex!!
        )
         */

            // A global xpub record is not written: extlibj
            // PSBT.serialize emits only the unsigned transaction
            // in the global map, so the record would never reach
            // a hardware signer. Change and input derivation maps
            // are what a signer sees, and those already use the
            // account from the xpub (accountIdx1).
            psbt?.addGlobalUnsignedTx(String(Hex.encodeHex(transaction.bitcoinSerialize())));
            psbt?.addGlobalSeparator();

            for (outPoint in outPoints) {
                for (input in inputUtxos) {
                    if (input.txHash == outPoint.hash.toString() && outPoint.txOutputN == input.txOutputN) {
                        val inputXpub = XPUB(input.pubKey)
                        inputXpub.decode()
                        val accountIdx = (inputXpub.child + HARDENED)
                        val purpose = selectPubKeyModel.filter { it?.pubKey.equals(input.pubKey) }[0]?.getPurpose()!!

                        val path: String = input.path;
                        val addressIndex: Int = path.split("/".toRegex()).toTypedArray()[2].toInt()
                        val chainIndex = path.split("/".toRegex()).toTypedArray()[1].toInt()
                        val derivedAddress = if (chainIndex == 1) {
                            getAccount(input.pubKey)?.change?.getAddressAt(addressIndex)
                        } else {
                            getAccount(input.pubKey)?.receive?.getAddressAt(addressIndex)
                        }
                        val eckeyInput = derivedAddress?.ecKey

                        val (prevTxHex, verifiedValue, prevScript) = verifyPrevTx(outPoint)
                        // #477: the prev tx must pay the script this wallet
                        // derives for the input's own path. Purpose comes
                        // from the wallet's own model, the key from the
                        // wallet's own derivation - never from the Dojo
                        // payload. A mismatch is a lying Dojo serving an
                        // input the wallet does not control: fail closed
                        // before any input map is built.
                        val derivedScript = derivedInputScript(
                            purpose,
                            derivedAddress?.addressString,
                            eckeyInput,
                            SentinelState.getNetworkParam()
                                ?: throw ComposeException("Network parameters unavailable")
                        ) ?: throw ComposeException(
                            "Cannot derive script for purpose $purpose (${input.txHash})"
                        )
                        if (!derivedScript.contentEquals(prevScript)) {
                            throw ComposeException(
                                "Prev tx script does not match derived address (${input.txHash})"
                            )
                        }
                        if (purpose == 84 && FormatsUtil.isValidBech32(input.addr!!)) {
                            psbt?.addInput(
                                networkParameters,
                                fingerprint,
                                eckeyInput,
                                verifiedValue,
                                purpose,
                                type,
                                accountIdx.toInt(),
                                chainIndex,
                                addressIndex,
                                prevTxHex,
                                input.txOutputN!!
                            )
                        } else if (purpose == 49 || Address.fromBase58(
                                SentinelState.getNetworkParam(),
                                input.addr!!
                            ).isP2SHAddress
                        ) {
                                psbt!!.addInputCompatibility(
                                    networkParameters,
                                    fingerprint,
                                    eckeyInput,
                                    verifiedValue,
                                    purpose,
                                    type,
                                    accountIdx.toInt(),
                                    chainIndex,
                                    addressIndex,
                                    prevTxHex,
                                    input.txOutputN!!
                                );
                        } else if (purpose == 44 || !FormatsUtil.isValidBech32(input.addr!!)) {

                            psbt?.addInputLegacy(
                                networkParameters,
                                fingerprint,
                                eckeyInput,
                                verifiedValue,
                                purpose,
                                type,
                                accountIdx.toInt(),
                                chainIndex,
                                addressIndex,
                                prevTxHex,
                                input.txOutputN!!
                            );
                        }
                        break
                    }
                }
            }

            if (psbt != null) {
                Timber.i("compose: ${fee} ${feeCallBack.hashCode()}")
            }

            composedAmountSats = amount
            composedPayments = payments.mapIndexed { i, payment ->
                payment.copy(amountSats = sentAmounts[i])
            }
            composedFeeSats = fee
            // #612: the fee is announced only once the PSBT exists. It used
            // to go out before the prev-tx fetches, so Total miner fee could
            // show next to a button that was still waiting on the Dojo, or
            // that the compose then failed.
            minerFeeChannel.send(fee)
            return true
        }
    }

    /**
     * #469: fetches the prev transaction for [outPoint] and checks it against
     * what Dojo reported, before any input map is built.
     *
     * A SegWit signature commits to PSBT_IN_WITNESS_UTXO and a legacy
     * signature commits to the whole prev tx, so a compromised Dojo could
     * otherwise have the wallet sign whatever amount it reported: the
     * native-SegWit branch (84) never fetched the prev tx at all, and the
     * other two fetched it but trusted it.
     *
     * Returns the prev-tx hex, the on-chain output value, and the output's
     * scriptPubKey; every branch consumes those. Fails closed with [ComposeException] on any fetch,
     * parse, hash, bounds or value problem - the send screen reports
     * cannot-compose instead of building a PSBT from unverified data.
     * The exception text is the generic [R.string.send_error_prev_tx_unverified]
     * sentence. It does not carry the input txid or the HTTP status, and
     * this path does not log them.
     *
     * #612: the hex is fetched once per Send screen; see [verifiedPrevTxHex].
     *
     * The hash check compares Transaction.getHash objects: getHash()
     * serializes with TransactionOptions.NONE (no witness bytes, no
     * marker/flag) before the double-SHA256, which is exactly the txid Dojo
     * quotes for both SegWit and legacy prev txs. Never hash
     * bitcoinSerialize() here - the public serializer includes witness
     * bytes and would not match a txid for a witnessed prev tx.
     */
    private suspend fun verifyPrevTx(outPoint: MyTransactionOutPoint): kotlin.Triple<String, Long, ByteArray> {
        val txid = outPoint.hash.toString()
        val cached = verifiedPrevTxHex[txid]
        val hex = cached ?: fetchPrevTxHex(txid)
        val prevTx = try {
            Transaction(SentinelState.getNetworkParam(), Hex.decodeHex(hex.toCharArray()))
        } catch (e: Exception) {
            throw unverifiedPrevTx(e)
        }
        if (prevTx.hash != outPoint.hash) {
            throw unverifiedPrevTx()
        }
        if (cached == null) {
            verifiedPrevTxHex[txid] = hex
        }
        val outputIndex = outPoint.txOutputN
        if (outputIndex < 0 || outputIndex >= prevTx.outputs.size) {
            throw unverifiedPrevTx()
        }
        val prevOutput = prevTx.getOutput(outputIndex.toLong())
        val verifiedValue = prevOutput.value.value
        if (verifiedValue != outPoint.value.value) {
            throw unverifiedPrevTx()
        }
        // #477: the output's scriptPubKey rides along so the compose loop
        // can hold it against the wallet's own derivation for the input's
        // path - a genuine prev tx with the right value still must pay a
        // script this wallet controls, or a lying Dojo can make the wallet
        // build inputs it does not own.
        return kotlin.Triple(hex, verifiedValue, prevOutput.scriptBytes)
    }

    /**
     * The prev-tx hex for [txid] from the Dojo. getTxHex refreshes an
     * expired login once and resends (the same retry Rescan Xpub uses), so
     * a 401 that reaches here is one the refresh could not fix.
     */
    private suspend fun fetchPrevTxHex(txid: String): String {
        // #503: same transport as the sweep prev-tx fetch. getTxHex caps
        // the body while the socket is read; a check of the string below
        // would already be holding the whole response.
        val response = try {
            apiService.getTxHex(txid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.samourai.sentinel.util.ImportTooLargeException) {
            // The Dojo answered, with more than a prev tx can be.
            throw unverifiedPrevTx(e)
        } catch (e: Exception) {
            throw unverifiedPrevTx(e, dojoUnreachable = true)
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw unverifiedPrevTx(dojoUnreachable = isDojoUnavailableStatus(code))
        }
        val hex = try {
            val body = response.body?.string()
            val json = body?.let { SafeJson.parseObject(it) }
            if (json != null && json.has("data")) json.getString("data") else null
        } catch (e: Exception) {
            null
        }
        if (hex.isNullOrEmpty()) {
            throw unverifiedPrevTx()
        }
        return hex
    }

    /**
     * Same refusal for every closed failure in [verifyPrevTx]. The text
     * is the resource, so a log of the exception and any UI that shows
     * [ComposeException.message] stay on that sentence.
     */
    private fun unverifiedPrevTx(
        cause: Exception? = null,
        dojoUnreachable: Boolean = false,
    ): ComposeException {
        val failure = PrevTxException(dojoUnreachable, unverifiedPrevTxMessage())
        if (cause != null) failure.initCause(cause)
        return failure
    }

    private fun unverifiedPrevTxMessage(): String =
        KoinJavaComponent.get(Context::class.java)
            .getString(R.string.send_error_prev_tx_unverified)


    private fun getAccount(pubkeyStr: String? = null): HD_Account? {
        //TODO: check what this method is used for and if we can make selectPubkeyModel a list of deposit pubs
        var pubKey = this.selectPubKeyModel[0]?.pubKey;
        if (pubkeyStr != null)
            pubKey = pubkeyStr
        return when (this.selectPubKeyModel[0]?.type) {
            AddressTypes.BIP44 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0);
            }
            AddressTypes.BIP49 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0)
            }
            AddressTypes.BIP84 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0)
            }
            AddressTypes.ADDRESS -> {
                return null;
            }
            else -> null
        }
    }

    /**
     * The address type the change is asked for (only a Postmix account
     * reads it; the other account types derive the change from their own
     * purpose). #722: the most common payment script type, with a tie
     * going to the earliest payment among the tied types, after each
     * payment is mapped to its change type. A single payment is the
     * type of that payment, as before.
     */
    private fun changeTypeForPayments(payments: List<Payment>): String =
        changeTypeForPayments(payments.map { it.address })

    private fun getNextChangeAddress(accountIdx: Long = 0L, toAddrType: String = ""): String? {
        val pubKey = this.selectPubKeyModel[0];
        changeIndex = pubKey?.change_index!!
        val account = getAccount()

        return when (this.selectPubKeyModel[0]?.type) {
            AddressTypes.BIP44 -> {
                val address = account?.change?.getAddressAt(changeIndex!!)
                changeECKey = address?.ecKey
                address?.addressString
            }
            AddressTypes.BIP49 -> {
                val address = account?.change?.getAddressAt(changeIndex!!)
                changeECKey = address?.ecKey
                val p2shP2wpkH = P2SH_P2WPKH(changeECKey?.pubKey, SentinelState.getNetworkParam())
                p2shP2wpkH.addressAsString
            }
            AddressTypes.BIP84 -> {
                val address = account?.getChain(1)?.getAddressAt(changeIndex!!)
                val ecKey = address?.ecKey
                var changeAddress = ""
                changeECKey = address?.ecKey
                val segwitAddress = SegwitAddress(ecKey?.pubKey, SentinelState.getNetworkParam())
                if (accountIdx == 2147483646L && toAddrType == "P2SH") {
                    changeAddress = segwitAddress.address.toString()
                }
                else if (accountIdx == 2147483646L && toAddrType == "P2PKH") {
                    changeAddress = address!!.address.toString()
                }
                else {
                    changeAddress = segwitAddress.bech32AsString
                }
                changeAddress
            }
            AddressTypes.ADDRESS -> {
                pubKey.pubKey
            }
            else -> ""
        }
    }

    fun getPSBT(): PSBT? {
        return psbt;
    }

    /**
     * Output script [SendFactory] would put on the wire for [address].
     * Matching this against [org.bitcoinj.core.Transaction.getOutputs] is what
     * keeps the change derivation on the change output whatever the output order.
     */
    private fun scriptForAddress(address: String): ByteArray = outputScriptFor(address)

    /**
     * Test seam, inert (0) in production: added to the spend-all
     * remainder so a test can drive the refusal the invariant exists for.
     */
    @VisibleForTesting
    internal var remainderDriftForTest: Long = 0L

    companion object {
        private const val TAG = "TransactionComposer"

        /**
         * The output script [address] pays on the wire. An address that
         * does not decode throws (callers treat that as a refusal).
         */
        internal fun outputScriptFor(address: String): ByteArray {
            val params = SentinelState.getNetworkParam()
            return if (FormatsUtil.isValidBech32(address)) {
                Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            } else {
                ScriptBuilder.createOutputScript(
                    Address.fromBase58(params, address)
                ).program
            }
        }

        /**
         * #722: a fee in sats, or a compose refusal if it would overflow
         * a signed long (BigInteger.longValue() would wrap to a negative).
         */
        internal fun feeSats(fee: BigInteger): Long = try {
            FeeUtil.feeSats(fee)
        } catch (e: ArithmeticException) {
            throw ComposeException("Fee is too large")
        }

        /**
         * #722: the output scripts the fee is sized for: the payment, plus
         * the change when there is one. A change script that is not known
         * is passed as an empty script, which counts as a standard output
         * (the old flat size).
         */
        internal fun outputScriptsForFee(
            paymentScripts: List<ByteArray>,
            changeScript: ByteArray?,
            withChange: Boolean,
        ): List<ByteArray> =
            if (withChange) paymentScripts + listOf(changeScript ?: ByteArray(0))
            else paymentScripts

        /**
         * #722: the checks a batch passes before any coin is picked. Every
         * fixed payment is at least [dustSats], the fixed total fits in the
         * money supply, and no two payments pay the same output script.
         * A spend-all payment's amount is ignored here; it is checked
         * against dust once the fee is known.
         */
        internal fun checkPayments(
            payments: List<Payment>,
            paymentScripts: List<ByteArray>,
            fixedTotal: Long,
            dustSats: Long,
        ) {
            for ((i, payment) in payments.withIndex()) {
                if (!payment.spendAll && payment.amountSats < dustSats) {
                    throw ComposeException("Payment ${i + 1} is dust")
                }
            }
            if (fixedTotal > MAX_MONEY_SATS) {
                throw ComposeException("Total payment is too large")
            }
            for (i in paymentScripts.indices) {
                for (j in i + 1 until paymentScripts.size) {
                    if (paymentScripts[i].contentEquals(paymentScripts[j])) {
                        throw DuplicateDestinationException()
                    }
                }
            }
        }

        /** 21 million BTC in sats. */
        internal const val MAX_MONEY_SATS = 2_100_000_000_000_000L

        /**
         * #635: two addresses are the same destination when they pay the
         * same output script - whatever the casing or encoding of the
         * string. Receivers are keyed by script, so this is the question
         * that matters; a string compare answered a different one.
         */
        internal fun sameOutputScript(a: String, b: String): Boolean =
            outputScriptFor(a).contentEquals(outputScriptFor(b))

        /**
         * #722: the wire script type of [address]: P2WPKH, P2WSH, P2TR,
         * P2SH or P2PKH. Bech32 that is not one of the three known witness
         * programs counts as P2WPKH, which is how a Postmix change address
         * is asked for.
         */
        internal fun paymentScriptType(address: String): String {
            if (FormatsUtilGeneric.getInstance().isValidBech32(address)) {
                val script = outputScriptFor(address)
                if (script.size == 22) return "P2WPKH"
                if (script.size == 34 && (script[0].toInt() and 0xff) == 0x51) return "P2TR"
                if (script.size == 34 && (script[0].toInt() and 0xff) == 0x00) return "P2WSH"
                return "P2WPKH"
            }
            if (Address.fromBase58(SentinelState.getNetworkParam(), address).isP2SHAddress) {
                return "P2SH"
            }
            return "P2PKH"
        }

        /**
         * The change address type a Postmix account derives for [address],
         * as before #722: P2SH and P2PKH keep their type, everything else
         * (P2WPKH, P2WSH, P2TR) is bech32 P2WPKH.
         */
        internal fun changeTypeFor(address: String): String =
            changeTypeOfScript(paymentScriptType(address))

        /**
         * The change address type a Postmix account derives for a payment
         * of this script type.
         */
        internal fun changeTypeOfScript(scriptType: String): String =
            if (scriptType == "P2SH" || scriptType == "P2PKH") scriptType else "P2WPKH"

        /**
         * #722: the change address type for a batch. Each payment is
         * mapped to a change type first (so P2WPKH, P2WSH and P2TR all
         * count as bech32 P2WPKH), then the majority wins; a tie goes to
         * the type of the earliest payment among those tied. A single
         * payment is that payment's type, as before #722.
         */
        internal fun changeTypeForPayments(addresses: List<String>): String {
            val types = addresses.map { changeTypeFor(it) }
            val counts = HashMap<String, Int>()
            val firstIndex = HashMap<String, Int>()
            for ((i, type) in types.withIndex()) {
                counts[type] = (counts[type] ?: 0) + 1
                if (type !in firstIndex) firstIndex[type] = i
            }
            return counts.keys.minWith(
                compareByDescending<String> { counts.getValue(it) }
                    .thenBy { firstIndex.getValue(it) }
            )
        }

        /**
         * Bytes for [PSBT.writeBIP32Derivation]. Only exactly eight
         * ASCII hex digits (any case, after trim) are accepted.
         * Anything else, including blank, non-hex, or the wrong
         * length, is treated as unknown (00000000). A short or empty
         * array would shift the path, and a non-hex value would fail
         * compose with a generic decode error.
         */
        internal fun fingerprintBytes(fingerPrint: String?): ByteArray {
            val raw = fingerPrint?.trim().orEmpty()
            val hex = if (raw.length == 8 && raw.all { it in HEX_DIGITS }) raw else "00000000"
            return Hex.decodeHex(hex.toCharArray())
        }

        private const val HEX_DIGITS = "0123456789abcdefABCDEF"

        /**
         * #722: trims a payment address, accepts all-lowercase or
         * all-uppercase bech32 (BIP173) by folding it to lowercase, and
         * refuses mixed-case bech32, a wrong-network address, or a string
         * that does not decode, each as a [ComposeException].
         */
        internal fun normalizePaymentAddress(address: String, index: Int): String {
            val n = index + 1
            val trimmed = address.trim()
            if (trimmed.isEmpty()) {
                throw ComposeException("Payment $n is not a valid address")
            }
            // Refuse any non-ASCII character before case folding.
            // lowercase() maps some look-alikes (for example the
            // Kelvin sign U+212A) onto ASCII letters, which would
            // silently accept a string that is not the address it
            // appears to be.
            if (trimmed.any { it.code > 127 }) {
                throw ComposeException("Payment $n is not a valid address")
            }
            val looksBech32 = trimmed.length >= 3 &&
                trimmed.substring(0, 3).lowercase() in setOf("bc1", "tb1")
            val normalized = if (looksBech32) {
                val letters = trimmed.filter { it.isLetter() }
                if (letters.any { it.isUpperCase() } && letters.any { it.isLowerCase() }) {
                    throw ComposeException("Payment $n is not a valid address")
                }
                trimmed.lowercase()
            } else {
                trimmed
            }
            val hrp = if (normalized.length >= 2) normalized.substring(0, 2) else ""
            if (hrp == "bc" || hrp == "tb") {
                val wrong = if (SentinelState.isTestNet()) hrp == "bc" else hrp == "tb"
                if (wrong) {
                    throw ComposeException("Payment $n is on the wrong network")
                }
            }
            try {
                outputScriptFor(normalized)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wrongNetwork = e is WrongNetworkException ||
                    decodesOnTheOtherNetwork(normalized)
                throw ComposeException(
                    if (wrongNetwork) "Payment $n is on the wrong network"
                    else "Payment $n is not a valid address"
                )
            }
            return normalized
        }

        /** True when [address] is a valid base58 address, but on the other chain. */
        private fun decodesOnTheOtherNetwork(address: String): Boolean {
            val other = if (SentinelState.isTestNet()) MainNetParams.get() else TestNet3Params.get()
            return try {
                Address.fromBase58(other, address)
                true
            } catch (e: Exception) {
                false
            }
        }

        /** Prev txs kept per Send screen. A max send of more coins refetches the rest. */
        internal const val PREV_TX_CACHE_MAX = 500

        /**
         * #612: answers that mean the Dojo could not serve the request
         * right now (login, rate limit, server or gateway trouble), as
         * opposed to answering about the transaction itself.
         */
        internal fun isDojoUnavailableStatus(code: Int): Boolean =
            code == 401 || code == 403 || code == 408 || code == 429 || code >= 500
    }

}

/**
 * #477: the script the wallet itself derives for an input's path, per the
 * account type - P2PKH for 44, P2SH-P2WPKH for 49, P2WPKH for 84. This is
 * the independent side of the prev-tx script agreement check: it is derived
 * from the wallet's own model and keys, never from the Dojo payload. Null
 * for an unknown purpose or a missing derivation - callers fail closed.
 */
internal fun derivedInputScript(
    purpose: Int,
    addressString: String?,
    ecKey: ECKey?,
    params: NetworkParameters
): ByteArray? = when (purpose) {
    44 -> addressString?.let {
        ScriptBuilder.createOutputScript(Address.fromBase58(params, it)).program
    }
    49 -> ecKey?.let { key ->
        val address = P2SH_P2WPKH(key.pubKey, params).addressAsString
        ScriptBuilder.createOutputScript(Address.fromBase58(params, address)).program
    }
    84 -> ecKey?.let { key ->
        val address = SegwitAddress(key.pubKey, params).bech32AsString
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
    }
    else -> null
}