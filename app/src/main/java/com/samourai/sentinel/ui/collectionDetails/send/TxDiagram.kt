package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.util.FormatsUtilGeneric
import org.bitcoinj.core.Address
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.script.Script
import org.bitcoinj.script.ScriptBuilder
import org.bouncycastle.util.encoders.Hex

/**
 * #635: the pre-QR transaction diagram, Sparrow-style.
 *
 * The builder is pure: it sees the snapshot's inputs and outputs as
 * plain data, never the composer, the pool, or Android. The screen
 * walks the parsed snapshot into [TxDiagramInput]/[TxDiagramOutput]
 * and paints whatever comes back; every string resource stays in the
 * fragment, so this file stays JVM-testable.
 *
 * Destination is classified by script match - the composer's
 * receivers map is keyed by address (one output per key), so exactly
 * one output pays the destination and every other output is change.
 * Input values come from the pool the snapshot was composed from; a
 * reviewed input that left the pool closes the review (#566) before
 * this ever runs. Fee is the snapshot's own arithmetic - inputs minus
 * outputs - which agrees with the compose fee by construction.
 */

/** One snapshot input: its "txid:vout" key and its value in sats. */
internal class TxDiagramInput(
    val outpoint: String,
    val sats: Long,
)

/** One snapshot output: its scriptPubKey and its value in sats. */
internal class TxDiagramOutput(
    val script: ByteArray,
    val sats: Long,
)

/**
 * One painted diagram row. [label] is the stored name, when one
 * exists. [address] is the raw address the row pays - the
 * destination row's To string verbatim, a change row's resolved
 * script address - or null when the row carries none (inputs,
 * unresolvable scripts). #635/#729: the full-width address panel's
 * zebra stripe paints this, never the label.
 */
internal data class TxDiagramRow(
    val kind: Kind,
    val label: String?,
    val ordinal: Int,
    val sats: Long,
    val address: String? = null,
    /**
     * #729: the names of the imported collections a payment row pays,
     * proven from the collections' own keys (OwnOutputIdentity.kt),
     * in collection order with the picked collection first. Empty for
     * an outside address and for every input and change row. Kept
     * apart from [label]: the label is the user's own word for the
     * payment and is the only thing tx history keeps; the collection
     * names are painted on the review only.
     */
    val collections: List<String> = emptyList(),
    /**
     * #729: true when the payment output is proven to pay one of the
     * user's own imported collections (any match, even one whose
     * collection carries no name to show). The row then wears the
     * self-transfer glyph instead of the external payment arrow.
     * Always false for input and change rows.
     */
    val selfTransfer: Boolean = false,
    /**
     * #722: true when a payment row pays a Taproot (P2TR) script. The
     * review shows a quiet Taproot chip on it. Taproot is payments only,
     * so this is always false for input and change rows.
     */
    val taproot: Boolean = false,
) {
    enum class Kind { INPUT, DESTINATION, CHANGE }
}

/**
 * #729: a payment that lands in a Whirlpool account other than
 * Deposit, pasted or scanned rather than picked. [collections] are
 * the names of the collections holding that account (blank names
 * dropped, picked-first order kept), possibly empty.
 */
internal data class WhirlpoolAdvisory(
    val account: WhirlpoolAccount,
    val collections: List<String>,
)

internal data class TxDiagram(
    val rows: List<TxDiagramRow>,
    val feeSats: Long,
    /**
     * #644 slice 3: the payment's own sats - the matched destination
     * output's value, or 0 when nothing matched - so the high-fee
     * test (fee strictly above 10% of the payment) reads pure data.
     */
    val paymentSats: Long,
    /**
     * True when the snapshot has no change output: a single output
     * paying the destination - the spend-all remap shape. The screen
     * says this out loud instead of implying a dropped change.
     */
    val spendsEntirely: Boolean,
    /**
     * #729: the non-blocking Whirlpool advisories for the payment, one
     * per Whirlpool account it pays, in match order. Empty when the
     * payment pays no Premix, Postmix or Bad Bank account, and always
     * empty for a destination the own-collection picker chose.
     */
    val whirlpoolAdvisories: List<WhirlpoolAdvisory> = emptyList(),
    /**
     * #729 item 3: payment outputs that still pay a used own address,
     * in output order (one per output, ready for batching #722). The
     * review says so in amber; it never blocks.
     */
    val reusedAddresses: List<ReusedOwnAddress> = emptyList(),
    /**
     * #729: payments to an own address picked or swapped while Sentinel
     * could not confirm it unused (sync running, failed, incomplete or
     * not done since launch). A neutral line on the review; one entry
     * per such output, in output order. Never blocks.
     */
    val unconfirmedFreshness: List<FreshnessNote> = emptyList(),
)

internal fun diagramFor(
    inputs: List<TxDiagramInput>,
    outputs: List<TxDiagramOutput>,
    destinationAddress: String,
    params: NetworkParameters,
    coinLabels: Map<String, String>,
    addressLabels: Map<String, String>,
    ownOutputs: Map<String, List<OwnOutputMatch>> = emptyMap(),
    destinationFromPicker: Boolean = false,
    reusedOutputs: Map<String, ReusedOwnAddress> = emptyMap(),
    ownFreshness: FreshnessNote? = null,
): TxDiagram {
    val destinationScript = scriptForAddress(destinationAddress, params)
    val rows = mutableListOf<TxDiagramRow>()
    var advisories: List<WhirlpoolAdvisory> = emptyList()
    val reused = mutableListOf<ReusedOwnAddress>()
    inputs.forEachIndexed { index, input ->
        rows.add(
            TxDiagramRow(
                kind = TxDiagramRow.Kind.INPUT,
                label = coinLabels[input.outpoint],
                ordinal = index + 1,
                sats = input.sats,
            )
        )
    }
    var destinationSeen = false
    var paymentSats = 0L
    outputs.forEach { output ->
        val isDestination = !destinationSeen && output.script.contentEquals(destinationScript)
        if (isDestination) {
            destinationSeen = true
            paymentSats = output.sats
        }
        // #635: the row's own address, resolved once for both the
        // label lookup and the zebra reveal. A destination row pays
        // the composer's To string verbatim; every other output is
        // change, resolved from its script, or null when it does not
        // resolve (the label lookup keeps its ""-keyed miss).
        val rowAddress: String? = if (isDestination) {
            destinationAddress
        } else {
            addressOfScript(output.script, params)
        }
        // #729: only a payment row is checked against the collections;
        // change keeps its own treatment.
        val matches = if (isDestination) ownOutputs[ownScriptKey(output.script)] else null
        if (isDestination) {
            advisories = whirlpoolAdvisoriesFor(matches, destinationFromPicker)
            reusedOutputs[ownScriptKey(output.script)]?.let { reused += it }
        }
        rows.add(
            TxDiagramRow(
                kind = if (isDestination) {
                    TxDiagramRow.Kind.DESTINATION
                } else {
                    TxDiagramRow.Kind.CHANGE
                },
                label = addressLabels[rowAddress ?: ""],
                ordinal = 0,
                sats = output.sats,
                address = rowAddress,
                collections = collectionNamesOf(matches),
                selfTransfer = !matches.isNullOrEmpty(),
                taproot = isDestination && isTaprootScript(output.script),
            )
        )
    }
    return TxDiagram(
        rows = rows,
        feeSats = inputs.sumOf { it.sats } - outputs.sumOf { it.sats },
        paymentSats = paymentSats,
        spendsEntirely = outputs.size == 1 &&
            outputs[0].script.contentEquals(destinationScript),
        whirlpoolAdvisories = advisories,
        reusedAddresses = reused,
        unconfirmedFreshness = listOfNotNull(ownFreshness),
    )
}

/**
 * #729: the Whirlpool advisories for a payment's [matches]: one per
 * Premix, Postmix or Bad Bank account matched, first-seen order, each
 * naming the collections that hold it. A Deposit (or any other
 * account) match and a standalone-address match say nothing.
 *
 * [fromPicker] is true when the own-collection picker chose this
 * destination: the picker only ever walks a collection's receive
 * account, so it never warns, whatever else holds the address.
 */
internal fun whirlpoolAdvisoriesFor(
    matches: List<OwnOutputMatch>?,
    fromPicker: Boolean,
): List<WhirlpoolAdvisory> {
    if (fromPicker) return emptyList()
    val byAccount = LinkedHashMap<WhirlpoolAccount, MutableList<OwnOutputMatch>>()
    for (match in matches.orEmpty()) {
        val account = WhirlpoolAccount.of(match.account) ?: continue
        byAccount.getOrPut(account) { mutableListOf() } += match
    }
    return byAccount.map { (account, held) ->
        WhirlpoolAdvisory(account, collectionNamesOf(held))
    }
}

/**
 * #729: the names a payment row shows for [matches]: each matched
 * collection's name once, in match order, blank names dropped (a
 * collection saved without a name has nothing to show, and the row
 * falls back to its label or the generic Payment name).
 */
internal fun collectionNamesOf(matches: List<OwnOutputMatch>?): List<String> =
    matches.orEmpty()
        .map { it.collectionLabel.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/**
 * #729: what a payment row is called on the review: the user's own
 * label when there is one, otherwise null and the screen shows the
 * generic Payment name. Collection names are never folded into the
 * title; they ride the row as one chip each ([TxDiagramRow.collections]),
 * so a long label can shorten without hiding which collection is paid.
 */
internal fun paymentRowTitle(label: String?): String? =
    label?.trim()?.takeIf { it.isNotEmpty() }

/** #722: a P2TR script: OP_1 then a 32-byte push (BIP341), 34 bytes in all. */
internal fun isTaprootScript(script: ByteArray): Boolean =
    script.size == 34 && script[0] == 0x51.toByte() && script[1] == 0x20.toByte()

/**
 * #722: the chips a row wears, in order: the collection names it pays,
 * then the Taproot tag when the payment is Taproot. [taprootLabel] is the
 * screen's string, so this stays JVM-testable.
 */
internal fun rowChips(row: TxDiagramRow, taprootLabel: String): List<String> =
    if (row.taproot) row.collections + taprootLabel else row.collections

/** #729: the decorative marker a diagram row wears in its icon slot. */
internal enum class TxDiagramGlyph { NONE, PAYMENT, SELF_TRANSFER, CHANGE, FEE }

/**
 * #729: the marker for [row]: inputs wear none, a payment to one of
 * the user's own collections wears the self-transfer elbow, any other
 * payment the straight exit arrow, change its U-turn. The fee row is
 * not a [TxDiagramRow]; the screen gives it [TxDiagramGlyph.FEE].
 */
internal fun glyphOf(row: TxDiagramRow): TxDiagramGlyph = when (row.kind) {
    TxDiagramRow.Kind.INPUT -> TxDiagramGlyph.NONE
    TxDiagramRow.Kind.DESTINATION ->
        if (row.selfTransfer) TxDiagramGlyph.SELF_TRANSFER else TxDiagramGlyph.PAYMENT
    TxDiagramRow.Kind.CHANGE -> TxDiagramGlyph.CHANGE
}

/**
 * #729: who the full-width address panel says the address belongs
 * to: the row's FULL title (a row shortens a long title to one
 * ellipsized line, the panel never does), then the collections the
 * payment pays when it pays our own. The screen appends " address",
 * and the panel's caption wraps rather than cut it.
 */
internal fun addressCaptionSubject(title: String, collections: List<String>): String =
    rowSpokenName(title, collections)

/**
 * #729: how TalkBack names a row: its title, then the collections it
 * pays (the chips are hidden from accessibility, so the row says them).
 */
internal fun rowSpokenName(title: String, collections: List<String>): String =
    if (collections.isEmpty()) title else "$title, ${collections.joinToString(", ")}"

/**
 * The script the composer would pay [address] - the same split as
 * TransactionComposer's own scriptForAddress (bech32 vs base58), so
 * the match inside [diagramFor] agrees with the output the composer
 * actually built.
 */
internal fun scriptForAddress(address: String, params: NetworkParameters): ByteArray =
    if (FormatsUtilGeneric.getInstance().isValidBech32(address)) {
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
    } else {
        ScriptBuilder.createOutputScript(Address.fromBase58(params, address)).program
    }

/**
 * The address a script pays, or null when it does not resolve. The
 * same read as Utxo.getOutPoints: bech32 scripts via Bech32UtilGeneric,
 * everything else via bitcoinj.
 */
internal fun addressOfScript(scriptBytes: ByteArray, params: NetworkParameters): String? =
    try {
        val script = Hex.toHexString(scriptBytes)
        if (Bech32UtilGeneric.getInstance().isBech32Script(script)) {
            Bech32UtilGeneric.getInstance().getAddressFromScript(script, params)
        } else {
            Script(scriptBytes).getToAddress(params).toString()
        }
    } catch (t: Throwable) {
        null
    }
