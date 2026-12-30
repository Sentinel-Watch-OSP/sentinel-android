package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.MainNetParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #729 item 3: when a payment destination is one of our own used
 * addresses, and which fresh address the Send screen offers instead.
 * The matches come from the device's own matcher ([identifyOwnOutputs])
 * on real keys, and every address from the app's own derivation, so a
 * verdict here is the verdict the device reaches.
 */
class ReusedOwnAddressTest {

    private val main: NetworkParameters = MainNetParams.get()

    private fun accountPub(seedByte: Int, purpose: Int, account: Int, magic: Int): String {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(account, true),
        )
        return XPUB.makeXPUB(magic, key.depth.toByte(), key.parentFingerprint, key.childNumber.i(), key.chainCode, key.pubKey)
    }

    private val deposit84 = accountPub(9, 84, 0, XPUB.MAGIC_ZPUB)
    private val deposit49 = accountPub(9, 49, 0, XPUB.MAGIC_YPUB)
    private val premix = accountPub(9, 84, PREMIX, XPUB.MAGIC_ZPUB)
    private val postmix = accountPub(9, 84, POSTMIX, XPUB.MAGIC_ZPUB)
    private val badbank = accountPub(9, 84, BAD_BANK, XPUB.MAGIC_ZPUB)

    private fun bip84(pub: String, chain: Int, index: Int): String =
        SegwitAddress(HD_Account(main, pub, "", 0).getChain(chain).getAddressAt(index).ecKey.pubKey, main).bech32AsString

    private fun bip49(pub: String, chain: Int, index: Int): String =
        P2SH_P2WPKH(HD_Account(main, pub, "", 0).getChain(chain).getAddressAt(index).ecKey.pubKey, main).addressAsString

    private fun pub(key: String, type: AddressTypes, receive: Int = 0, change: Int = 0, label: String = "Deposit") =
        PubKeyModel(pubKey = key, label = label, type = type, account_index = receive, change_index = change)

    private fun collection(
        id: String,
        label: String,
        vararg pubs: PubKeyModel,
        wallet: Boolean = false,
        lastRefreshed: Long = 0L,
    ) = PubKeyCollection(collectionLabel = label, id = id, pubs = arrayListOf(*pubs)).also {
        it.isImportFromWallet = wallet
        it.lastRefreshed = lastRefreshed
    }

    private fun verdict(
        address: String,
        collections: List<PubKeyCollection>,
        history: Map<String, Set<String>> = emptyMap(),
        labelled: Set<String> = emptySet(),
        recentlyPaid: Set<String> = emptySet(),
        failed: Set<String> = emptySet(),
        incomplete: Set<String> = emptySet(),
        unsynced: Set<String> = emptySet(),
        syncing: Boolean = false,
        lastSyncOf: (Collection<String>) -> Long = { 0L },
    ): ReusedOwnAddress? {
        val script = scriptForAddress(address, main)
        val matches = identifyOwnOutputs(listOf(script), collections, main, false)[ownScriptKey(script)].orEmpty()
        assertTrue("fixture: $address must be ours", matches.isNotEmpty())
        return reusedOwnAddressFor(
            address, script, matches, collections, false,
            historyOf = { collectionId, pubKey -> history["$collectionId|$pubKey"].orEmpty() },
            isLabelled = { it in labelled },
            isRecentlyPaid = { it in recentlyPaid },
            syncStateOf = { keys ->
                freshnessStateOf(
                    keys, roundInFlight = syncing,
                    isFailed = { it in failed }, isIncomplete = { it in incomplete },
                    hasSynced = { it !in unsynced },
                )
            },
            lastSyncOf = lastSyncOf,
        )
    }

    private val savings get() = collection("s", "Savings", pub(deposit84, AddressTypes.BIP84, receive = 10, change = 4))

    // --- receive chain ---

    @Test
    fun `a receive address the history pays has received funds before, and swaps within its own pub`() {
        val used = bip84(deposit84, 0, 12)
        val v = verdict(used, listOf(savings), history = mapOf("s|$deposit84" to setOf(used)))!!
        assertEquals(ReuseReason.RECEIVED_FUNDS, v.reason)
        assertEquals(0, v.chain)
        assertEquals(12, v.index)
        assertEquals("Savings", v.collectionLabel)
        assertNull(v.whirlpool)
        assertNull(v.noSwap)
        assertEquals(deposit84, v.target!!.pub.pubKey)
        assertEquals(10, v.target!!.start)
        assertEquals(FreshnessState.CONFIRMED, v.freshness)
    }

    @Test
    fun `below the stored counter with no history counts as already handed out`() {
        val v = verdict(bip84(deposit84, 0, 3), listOf(savings))
        assertNotNull("an address we passed is never bet on as unused", v)
        assertEquals(ReuseReason.HANDED_OUT, v!!.reason)
        assertEquals(3, v.index)
    }

    @Test
    fun `at or above the counter with no history and no label is not flagged`() {
        assertNull(verdict(bip84(deposit84, 0, 10), listOf(savings)))
        assertNull(verdict(bip84(deposit84, 0, 40), listOf(savings)))
    }

    @Test
    fun `a handed-out label above the counter counts as already handed out`() {
        val address = bip84(deposit84, 0, 15)
        assertEquals(ReuseReason.HANDED_OUT, verdict(address, listOf(savings), labelled = setOf(address))!!.reason)
    }

    @Test
    fun `an address a broadcast from this app just paid has received funds, before any sync`() {
        val address = bip84(deposit84, 0, 11)
        assertEquals(
            ReuseReason.RECEIVED_FUNDS,
            verdict(address, listOf(savings), recentlyPaid = setOf(address))!!.reason,
        )
    }

    // --- change chain: only when actually used ---

    @Test
    fun `a change address below the change counter but unused is not flagged`() {
        assertNull(verdict(bip84(deposit84, 1, 1), listOf(savings)))
        val labelled = bip84(deposit84, 1, 2)
        assertNull(verdict(labelled, listOf(savings), labelled = setOf(labelled)))
    }

    @Test
    fun `a change address the history pays is flagged and swaps to the receive chain of its pub`() {
        val used = bip84(deposit84, 1, 2)
        val v = verdict(used, listOf(savings), history = mapOf("s|$deposit84" to setOf(used)))!!
        assertEquals(1, v.chain)
        assertEquals(ReuseReason.RECEIVED_FUNDS, v.reason)
        assertEquals(deposit84, v.target!!.pub.pubKey)
    }

    // --- Whirlpool: only ever the Deposit ---

    private fun ashigaru(vararg extra: PubKeyModel) = collection(
        "w", "Ashigaru",
        pub(premix, AddressTypes.BIP84, receive = 5, label = "Premix"),
        pub(badbank, AddressTypes.BIP84, receive = 5, label = "Bad Bank"),
        pub(postmix, AddressTypes.BIP84, receive = 5, change = 5, label = "Postmix"),
        *extra,
        wallet = true,
    )

    @Test
    fun `a used postmix address swaps to the collection's deposit, never premix, postmix or bad bank`() {
        val wallet = ashigaru(
            pub(deposit49, AddressTypes.BIP49, receive = 2, label = "Deposit BIP49"),
            pub(deposit84, AddressTypes.BIP84, receive = 7, label = "Deposit BIP84"),
        )
        val v = verdict(bip84(postmix, 0, 1), listOf(wallet))!!
        assertEquals(WhirlpoolAccount.POSTMIX, v.whirlpool)
        assertEquals(deposit84, v.target!!.pub.pubKey)
        assertEquals(7, v.target!!.start)
        val fromBadbank = verdict(bip84(badbank, 0, 1), listOf(wallet))!!
        assertEquals(WhirlpoolAccount.BAD_BANK, fromBadbank.whirlpool)
        assertEquals(deposit84, fromBadbank.target!!.pub.pubKey)
        val fromPremix = verdict(bip84(premix, 0, 2), listOf(wallet))!!
        assertEquals(deposit84, fromPremix.target!!.pub.pubKey)
    }

    @Test
    fun `postmix like-typed change swaps to the deposit of the same script type`() {
        val wallet = ashigaru(
            pub(deposit84, AddressTypes.BIP84, label = "Deposit BIP84"),
            pub(deposit49, AddressTypes.BIP49, label = "Deposit BIP49"),
        )
        val wrapped = bip49(postmix, 1, 2)
        val v = verdict(wrapped, listOf(wallet), history = mapOf("w|$postmix" to setOf(wrapped)))!!
        assertEquals(1, v.chain)
        assertEquals(deposit49, v.target!!.pub.pubKey)
    }

    @Test
    fun `no deposit of the same script type means no swap`() {
        val v = verdict(bip84(postmix, 0, 1), listOf(ashigaru(pub(deposit49, AddressTypes.BIP49, label = "Deposit BIP49"))))!!
        assertNull(v.target)
        assertEquals(NoSwapReason.NO_DEPOSIT, v.noSwap)
    }

    @Test
    fun `a whirlpool-only manual collection offers no swap`() {
        val manual = collection("m", "Mix watch", pub(postmix, AddressTypes.BIP84, receive = 5, label = "my postmix"))
        val v = verdict(bip84(postmix, 0, 0), listOf(manual))!!
        assertEquals(NoSwapReason.NO_DEPOSIT, v.noSwap)
        assertNull(v.target)
    }

    // --- single watched addresses ---

    @Test
    fun `a used single watched address is flagged with no swap, taproot included`() {
        val taproot = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        val paper = collection("t", "Taproot paper", pub(taproot, AddressTypes.ADDRESS, label = "paper"))
        val v = verdict(taproot, listOf(paper), history = mapOf("t|$taproot" to setOf(taproot)))!!
        assertNull(v.chain)
        assertNull(v.target)
        assertEquals(NoSwapReason.SINGLE_ADDRESS, v.noSwap)
        val labelledOnly = verdict(taproot, listOf(paper), labelled = setOf(taproot))!!
        assertEquals(ReuseReason.HANDED_OUT, labelledOnly.reason)
        assertNull("an unused single address is not flagged", verdict(taproot, listOf(paper)))
    }

    // --- duplicates and sync ---

    @Test
    fun `the same key in two collections walks from the higher counter and both histories`() {
        val stale = collection("a", "Phone", pub(deposit84, AddressTypes.BIP84, receive = 3))
        val current = collection("b", "Desktop", pub(deposit84, AddressTypes.BIP84, receive = 9))
        val used = bip84(deposit84, 0, 1)
        val v = verdict(used, listOf(stale, current), history = mapOf("a|$deposit84" to setOf(used)))!!
        assertEquals("a", v.collectionId)
        assertEquals(9, v.target!!.start)
        assertEquals(listOf("a" to deposit84, "b" to deposit84), v.target!!.historyKeys)
    }

    @Test
    fun `a failed last sync keeps the swap and carries the last good sync time`() {
        val c = collection("s", "Savings", pub(deposit84, AddressTypes.BIP84, receive = 10), lastRefreshed = 1_764_000_000_000L)
        val v = verdict(bip84(deposit84, 0, 2), listOf(c), failed = setOf(deposit84), lastSyncOf = { 1_764_000_000_000L })!!
        assertEquals(FreshnessState.FAILED, v.freshness)
        assertEquals(1_764_000_000_000L, v.lastGoodSync)
        assertNotNull("the swap stays available", v.target)
    }

    @Test
    fun `a failed sync of the deposit alone also marks the verdict unverified`() {
        val wallet = ashigaru(pub(deposit84, AddressTypes.BIP84, label = "Deposit BIP84"))
        assertEquals(
            FreshnessState.FAILED,
            verdict(bip84(postmix, 0, 1), listOf(wallet), failed = setOf(deposit84))!!.freshness,
        )
        assertEquals(FreshnessState.CONFIRMED, verdict(bip84(postmix, 0, 1), listOf(wallet))!!.freshness)
    }

    @Test
    fun `the verdict carries each reason a fresh address cannot be confirmed, one decision`() {
        val c = listOf(savings)
        val a = bip84(deposit84, 0, 2)
        assertEquals(FreshnessState.SYNCING, verdict(a, c, syncing = true)!!.freshness)
        assertEquals(FreshnessState.INCOMPLETE, verdict(a, c, incomplete = setOf(deposit84))!!.freshness)
        assertEquals(FreshnessState.NOT_SYNCED, verdict(a, c, unsynced = setOf(deposit84))!!.freshness)
        // a failure outranks an incomplete history and a missing sync, and a running round outranks all
        assertEquals(
            FreshnessState.FAILED,
            verdict(a, c, failed = setOf(deposit84), incomplete = setOf(deposit84), unsynced = setOf(deposit84))!!.freshness,
        )
        assertEquals(
            FreshnessState.SYNCING,
            verdict(a, c, syncing = true, failed = setOf(deposit84))!!.freshness,
        )
    }

    // --- batching ---

    @Test
    fun `several payment outputs get one verdict each, keyed by script, unused ones absent`() {
        val used = bip84(deposit84, 0, 2)
        val fresh = bip84(deposit84, 0, 20)
        val scripts = listOf(used, fresh).associate { val s = scriptForAddress(it, main); ownScriptKey(s) to (it to s) }
        val own = identifyOwnOutputs(scripts.values.map { it.second }, listOf(savings), main, false)
        val out = reusedOwnAddressesFor(
            scripts, own, listOf(savings), false,
            historyOf = { _, _ -> emptySet() }, isLabelled = { false }, isRecentlyPaid = { false }, syncStateOf = { FreshnessState.CONFIRMED },
        )
        assertEquals(setOf(ownScriptKey(scriptForAddress(used, main))), out.keys)
        assertEquals(used, out.values.single().address)
    }

    // --- the account number the Whirlpool rules read ---

    @Test
    fun `the account number is read from the key itself`() {
        assertEquals(0, accountNumberOf(deposit84))
        assertEquals(PREMIX, accountNumberOf(premix))
        assertEquals(POSTMIX, accountNumberOf(postmix))
        assertEquals(BAD_BANK, accountNumberOf(badbank))
        assertNull(accountNumberOf("not a key"))
        assertNull(accountNumberOf("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"))
    }

    private companion object {
        const val PREMIX = 2147483645
        const val POSTMIX = 2147483646
        const val BAD_BANK = 2147483644
    }

    @Test
    fun `a key whose account number cannot be read is never a swap target`() {
        val garbled = pub("not-a-real-key", AddressTypes.BIP84, label = "garbled")
        val matched = pub(postmix, AddressTypes.BIP84, label = "Postmix")
        val onlyGarbled = collection("m", "Manual", matched, garbled)
        assertEquals(null, depositFor(onlyGarbled, matched, OwnScriptForm.P2WPKH, activeIsTestnet = false))
        val withDeposit = collection("m", "Manual", matched, garbled, pub(deposit84, AddressTypes.BIP84))
        assertEquals(deposit84, depositFor(withDeposit, matched, OwnScriptForm.P2WPKH, activeIsTestnet = false)?.pubKey)
    }

    @Test
    fun `only a readable non-whirlpool account number is plain`() {
        assertTrue(isPlainAccount(0))
        assertTrue(isPlainAccount(12))
        assertTrue(!isPlainAccount(null))
        assertTrue(!isPlainAccount(PREMIX))
        assertTrue(!isPlainAccount(POSTMIX))
        assertTrue(!isPlainAccount(BAD_BANK))
    }
}
