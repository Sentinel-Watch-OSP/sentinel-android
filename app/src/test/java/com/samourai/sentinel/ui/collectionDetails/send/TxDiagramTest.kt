package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import org.bitcoinj.core.ECKey
import org.bitcoinj.params.MainNetParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #635: the pre-QR diagram builder. Pure JVM - the builder sees the
 * snapshot's inputs and outputs as plain data, so classification,
 * naming and the fee arithmetic run without Android or a PSBT.
 */
class TxDiagramTest {

    private val params = MainNetParams()
    private val destinationKey = ECKey.fromPrivate(ByteArray(32) { 0x42 })
    private val changeKey = ECKey.fromPrivate(ByteArray(32) { 0x43 })

    private fun addressOf(key: ECKey): String =
        SegwitAddress(key.pubKey, params).bech32AsString

    private fun scriptOf(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    @Test
    fun `payment and change classify by script, labels land on their rows`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(
                TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L),
                TxDiagramInput(outpoint = "tx-b:1", sats = 5_000L),
            ),
            outputs = listOf(
                TxDiagramOutput(scriptOf(destination), 12_000L),
                TxDiagramOutput(scriptOf(change), 1_700L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = mapOf("tx-a:0" to "labelled coin"),
            addressLabels = mapOf(destination to "payee"),
        )
        assertEquals(4, diagram.rows.size)
        val labelled = diagram.rows[0]
        assertEquals(TxDiagramRow.Kind.INPUT, labelled.kind)
        assertEquals("labelled coin", labelled.label)
        assertEquals(1, labelled.ordinal)
        assertEquals(10_000L, labelled.sats)
        val plain = diagram.rows[1]
        assertEquals(TxDiagramRow.Kind.INPUT, plain.kind)
        assertNull(plain.label)
        assertEquals(2, plain.ordinal)
        assertEquals(5_000L, plain.sats)
        val payment = diagram.rows[2]
        assertEquals(TxDiagramRow.Kind.DESTINATION, payment.kind)
        assertEquals("payee", payment.label)
        assertEquals(12_000L, payment.sats)
        val changeRow = diagram.rows[3]
        assertEquals(TxDiagramRow.Kind.CHANGE, changeRow.kind)
        assertEquals(1_700L, changeRow.sats)
        assertEquals(10_000L + 5_000L - 12_000L - 1_700L, diagram.feeSats)
        assertEquals(12_000L, diagram.paymentSats)
        assertFalse(diagram.spendsEntirely)
    }

    @Test
    fun `bip69 change-first order still classifies - first script match is the payment`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 20_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(change), 1_700L),
                TxDiagramOutput(scriptOf(destination), 12_000L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = mapOf(change to "my change"),
        )
        assertEquals(3, diagram.rows.size)
        assertEquals(TxDiagramRow.Kind.CHANGE, diagram.rows[1].kind)
        assertEquals("my change", diagram.rows[1].label)
        assertEquals(TxDiagramRow.Kind.DESTINATION, diagram.rows[2].kind)
        assertEquals(20_000L - 13_700L, diagram.feeSats)
        assertFalse(diagram.spendsEntirely)
    }

    @Test
    fun `a single output paying the destination spends entirely`() {
        val destination = addressOf(destinationKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertEquals(2, diagram.rows.size)
        assertEquals(TxDiagramRow.Kind.INPUT, diagram.rows[0].kind)
        assertEquals(TxDiagramRow.Kind.DESTINATION, diagram.rows[1].kind)
        assertTrue(diagram.spendsEntirely)
        assertEquals(100L, diagram.feeSats)
    }

    @Test
    fun `payment sats land on the diagram - zero when nothing matches`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val paying = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertEquals(9_900L, paying.paymentSats)
        val unmatched = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(change), 10_000L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertEquals(0L, unmatched.paymentSats)
        assertFalse(unmatched.spendsEntirely)
    }

    /**
     * #635: the zebra reveal's data - the destination row carries
     * the composer's To string verbatim, a change row carries its
     * script's resolved address, and inputs carry none.
     */
    @Test
    fun `rows carry their raw addresses - destination to string, change resolved`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(destination), 12_000L),
                TxDiagramOutput(scriptOf(change), 1_700L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertNull(diagram.rows[0].address)
        assertEquals(destination, diagram.rows[1].address)
        assertEquals(change, diagram.rows[2].address)
        // The label lookup keeps its miss shape: an unlabelled
        // destination still resolves, an unresolvable change stays
        // address-less without breaking the label lookup.
        val labelled = diagramFor(
            inputs = emptyList(),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 12_000L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = mapOf(destination to "payee"),
        )
        assertEquals("payee", labelled.rows[0].label)
        assertEquals(destination, labelled.rows[0].address)
    }

    // --- #729: own-collection identification on the payment row ---

    private fun match(id: String, label: String) =
        OwnOutputMatch(collectionId = id, collectionLabel = label, pubKey = "pub-$id", chain = 0, index = 0)

    @Test
    fun `#729 the payment row carries the matched collection names, change never does`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 20_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(change), 1_700L),
                TxDiagramOutput(scriptOf(destination), 12_000L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = mapOf(destination to "Rent"),
            // The change script is in the map too (a self-send's change is
            // also ours): only the payment row may take a name from it.
            ownOutputs = mapOf(
                ownScriptKey(scriptOf(destination)) to listOf(match("b", "Savings"), match("c", "Desktop")),
                ownScriptKey(scriptOf(change)) to listOf(match("a", "Spending")),
            ),
        )
        val changeRow = diagram.rows[1]
        assertEquals(TxDiagramRow.Kind.CHANGE, changeRow.kind)
        assertEquals(emptyList<String>(), changeRow.collections)
        val payment = diagram.rows[2]
        assertEquals(TxDiagramRow.Kind.DESTINATION, payment.kind)
        assertEquals(listOf("Savings", "Desktop"), payment.collections)
        // the manual label stays the row's own label, untouched
        assertEquals("Rent", payment.label)
        assertEquals(destination, payment.address)
        assertEquals(emptyList<String>(), diagram.rows[0].collections)
    }

    @Test
    fun `#729 an outside payment carries no collection`() {
        val destination = addressOf(destinationKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            ownOutputs = mapOf(ownScriptKey(scriptOf(addressOf(changeKey))) to listOf(match("a", "Spending"))),
        )
        assertEquals(emptyList<String>(), diagram.rows[1].collections)
    }

    @Test
    fun `#729 collection names drop blanks and repeats, keep order`() {
        assertEquals(
            listOf("Savings", "Desktop"),
            collectionNamesOf(listOf(match("a", " Savings "), match("b", ""), match("c", "Desktop"), match("d", "Savings"))),
        )
        assertEquals(emptyList<String>(), collectionNamesOf(null))
        assertEquals(emptyList<String>(), collectionNamesOf(listOf(match("a", "   "))))
    }

    @Test
    fun `#729 the payment title is the manual label or the generic name, never the collections`() {
        // The collections ride the row as chips; the title is the label alone.
        assertEquals("Rent", paymentRowTitle("Rent"))
        assertEquals("Rent", paymentRowTitle("  Rent "))
        assertNull(paymentRowTitle(null))
        assertNull(paymentRowTitle("   "))
    }

    @Test
    fun `#729 glyph per row kind - self-transfer only for an own payment`() {
        fun row(kind: TxDiagramRow.Kind, self: Boolean = false) =
            TxDiagramRow(kind = kind, label = null, ordinal = 0, sats = 1L, selfTransfer = self)
        assertEquals(TxDiagramGlyph.NONE, glyphOf(row(TxDiagramRow.Kind.INPUT)))
        assertEquals(TxDiagramGlyph.PAYMENT, glyphOf(row(TxDiagramRow.Kind.DESTINATION)))
        assertEquals(TxDiagramGlyph.SELF_TRANSFER, glyphOf(row(TxDiagramRow.Kind.DESTINATION, self = true)))
        assertEquals(TxDiagramGlyph.CHANGE, glyphOf(row(TxDiagramRow.Kind.CHANGE)))
        // selfTransfer on a change row (never built that way) still reads as change
        assertEquals(TxDiagramGlyph.CHANGE, glyphOf(row(TxDiagramRow.Kind.CHANGE, self = true)))
    }

    @Test
    fun `#729 an own payment is a self-transfer even when its collection has no name`() {
        val destination = addressOf(destinationKey)
        val change = addressOf(changeKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 20_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptOf(destination), 12_000L),
                TxDiagramOutput(scriptOf(change), 1_700L),
            ),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            ownOutputs = mapOf(
                ownScriptKey(scriptOf(destination)) to listOf(match("a", "  ")),
                ownScriptKey(scriptOf(change)) to listOf(match("b", "Spending")),
            ),
        )
        val payment = diagram.rows[1]
        assertTrue(payment.selfTransfer)
        assertEquals(emptyList<String>(), payment.collections)
        // change is never a self-transfer, even when its script is ours
        assertFalse(diagram.rows[2].selfTransfer)
        assertFalse(diagram.rows[0].selfTransfer)
    }

    @Test
    fun `#729 an outside payment is not a self-transfer`() {
        val destination = addressOf(destinationKey)
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 10_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 9_900L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )
        assertFalse(diagram.rows[1].selfTransfer)
        assertEquals(TxDiagramGlyph.PAYMENT, glyphOf(diagram.rows[1]))
    }

    @Test
    fun `#729 the address caption carries the full row title, then the collections`() {
        assertEquals(
            "March DCA savings, Desktop, Hardware signer",
            addressCaptionSubject("March DCA savings", listOf("Desktop", "Hardware signer")),
        )
        assertEquals("Payment, Desktop", addressCaptionSubject("Payment", listOf("Desktop")))
        // a long title is carried whole, never shortened
        val long = "Quarterly consolidation of the small deposits from the old cold storage wallet"
        assertEquals(long, addressCaptionSubject(long, emptyList()))
        assertEquals("$long, Desktop", addressCaptionSubject(long, listOf("Desktop")))
        assertEquals("Payment", addressCaptionSubject("Payment", emptyList()))
        assertEquals("Landlord", addressCaptionSubject("Landlord", emptyList()))
        assertEquals("Change", addressCaptionSubject("Change", emptyList()))
    }

    @Test
    fun `#729 the spoken row name carries the collections the chips show`() {
        assertEquals("Payment", rowSpokenName("Payment", emptyList()))
        assertEquals("Rent, Desktop", rowSpokenName("Rent", listOf("Desktop")))
        assertEquals("Rent, Desktop, Hardware signer", rowSpokenName("Rent", listOf("Desktop", "Hardware signer")))
    }

    private val taprootAddress = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"

    private fun taprootDiagram(destination: String, outputs: List<String>): TxDiagram =
        diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 100_000L)),
            outputs = outputs.mapIndexed { i, a -> TxDiagramOutput(scriptOf(a), 40_000L - i) },
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
        )

    @Test
    fun `#722 a Taproot payment row is flagged, change and inputs never are`() {
        val diagram = taprootDiagram(taprootAddress, listOf(taprootAddress, addressOf(changeKey)))
        val payment = diagram.rows.first { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertTrue(payment.taproot)
        assertTrue(diagram.rows.filter { it.kind != TxDiagramRow.Kind.DESTINATION }.none { it.taproot })
    }

    @Test
    fun `#722 a native SegWit payment is not flagged, and neither is P2WSH`() {
        val segwit = addressOf(destinationKey)
        assertFalse(
            taprootDiagram(segwit, listOf(segwit, addressOf(changeKey))).rows.any { it.taproot }
        )
        // P2WSH is also a 34-byte program but is not Taproot
        val p2wsh = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        assertFalse(taprootDiagram(p2wsh, listOf(p2wsh, segwit)).rows.any { it.taproot })
    }

    @Test
    fun `#722 only a P2TR script is Taproot`() {
        assertTrue(isTaprootScript(scriptOf(taprootAddress)))
        assertFalse(isTaprootScript(scriptOf(addressOf(destinationKey))))
        assertFalse(isTaprootScript(ByteArray(0)))
        assertFalse(isTaprootScript(byteArrayOf(0x51, 0x20) + ByteArray(31)))
        assertFalse(isTaprootScript(byteArrayOf(0x00, 0x20) + ByteArray(32)))
    }

    @Test
    fun `#722 the Taproot chip follows the collection chips and is spoken with the row`() {
        val taproot = TxDiagramRow(
            TxDiagramRow.Kind.DESTINATION, null, 0, 1_000L,
            collections = listOf("Desktop"), taproot = true,
        )
        assertEquals(listOf("Desktop", "Taproot"), rowChips(taproot, "Taproot"))
        assertEquals("Payment, Desktop, Taproot", rowSpokenName("Payment", rowChips(taproot, "Taproot")))
        assertEquals(listOf("Taproot"), rowChips(taproot.copy(collections = emptyList()), "Taproot"))
        assertEquals(emptyList<String>(), rowChips(taproot.copy(collections = emptyList(), taproot = false), "Taproot"))
        // the address caption still names collections only
        assertEquals("Payment, Desktop", addressCaptionSubject("Payment", taproot.collections))
    }

    private fun whirlpoolMatch(id: String, label: String, account: Int?) =
        OwnOutputMatch(collectionId = id, collectionLabel = label, pubKey = "pub-$id", chain = 0, index = 0, account = account)

    @Test
    fun `#729 Whirlpool accounts classify by their account numbers only`() {
        assertEquals(WhirlpoolAccount.PREMIX, WhirlpoolAccount.of(2147483645))
        assertEquals(WhirlpoolAccount.POSTMIX, WhirlpoolAccount.of(2147483646))
        assertEquals(WhirlpoolAccount.BAD_BANK, WhirlpoolAccount.of(2147483644))
        assertNull(WhirlpoolAccount.of(0))
        assertNull(WhirlpoolAccount.of(1))
        assertNull(WhirlpoolAccount.of(2147483647))
        assertNull(WhirlpoolAccount.of(2147483643))
        assertNull(WhirlpoolAccount.of(null))
    }

    @Test
    fun `#729 the Whirlpool advisory fires for Premix, Postmix and Bad Bank, never Deposit`() {
        for (account in WhirlpoolAccount.values()) {
            assertEquals(
                listOf(WhirlpoolAdvisory(account, listOf("Desktop Hardware signer"))),
                whirlpoolAdvisoriesFor(listOf(whirlpoolMatch("a", "Desktop Hardware signer", account.number)), fromPicker = false),
            )
        }
        // Deposit (account 0), a standalone address (null) and no match say nothing.
        assertEquals(emptyList<WhirlpoolAdvisory>(), whirlpoolAdvisoriesFor(listOf(whirlpoolMatch("a", "Desktop", 0)), false))
        assertEquals(emptyList<WhirlpoolAdvisory>(), whirlpoolAdvisoriesFor(listOf(whirlpoolMatch("a", "Desktop", null)), false))
        assertEquals(emptyList<WhirlpoolAdvisory>(), whirlpoolAdvisoriesFor(null, false))
        assertEquals(emptyList<WhirlpoolAdvisory>(), whirlpoolAdvisoriesFor(emptyList(), false))
    }

    @Test
    fun `#729 the Whirlpool advisory never fires for a picked destination`() {
        for (account in WhirlpoolAccount.values()) {
            assertEquals(
                emptyList<WhirlpoolAdvisory>(),
                whirlpoolAdvisoriesFor(listOf(whirlpoolMatch("a", "Desktop", account.number)), fromPicker = true),
            )
        }
    }

    @Test
    fun `#729 the Whirlpool advisory groups collections per account, in match order`() {
        val postmix = WhirlpoolAccount.POSTMIX.number
        val advisories = whirlpoolAdvisoriesFor(
            listOf(
                whirlpoolMatch("phone", "Phone", postmix),
                whirlpoolMatch("deposit", "Spending", 0),
                whirlpoolMatch("desktop", "Desktop", postmix),
                whirlpoolMatch("old", "  ", WhirlpoolAccount.BAD_BANK.number),
            ),
            fromPicker = false,
        )
        assertEquals(
            listOf(
                WhirlpoolAdvisory(WhirlpoolAccount.POSTMIX, listOf("Phone", "Desktop")),
                WhirlpoolAdvisory(WhirlpoolAccount.BAD_BANK, emptyList()),
            ),
            advisories,
        )
    }

    @Test
    fun `#729 the diagram carries the advisory for a pasted payment and drops it for a picked one`() {
        val destination = addressOf(destinationKey)
        fun build(fromPicker: Boolean) = diagramFor(
            inputs = listOf(TxDiagramInput(outpoint = "tx-a:0", sats = 20_000L)),
            outputs = listOf(TxDiagramOutput(scriptOf(destination), 12_000L)),
            destinationAddress = destination,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            ownOutputs = mapOf(
                ownScriptKey(scriptOf(destination)) to
                    listOf(whirlpoolMatch("a", "Desktop Hardware signer", WhirlpoolAccount.POSTMIX.number)),
            ),
            destinationFromPicker = fromPicker,
        )
        assertEquals(
            listOf(WhirlpoolAdvisory(WhirlpoolAccount.POSTMIX, listOf("Desktop Hardware signer"))),
            build(fromPicker = false).whirlpoolAdvisories,
        )
        assertEquals(emptyList<WhirlpoolAdvisory>(), build(fromPicker = true).whirlpoolAdvisories)
        // the row is a self-transfer either way
        assertTrue(build(fromPicker = true).rows[1].selfTransfer)
    }
}
