package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #729: own-collection identification of payment outputs, run against
 * real keys. Every expected address comes from the wallet's own
 * production derivation (HD_Account plus the per-type encoders the
 * Receive screen and the composer's change door use), so a match here
 * means the matcher agrees with the addresses the app actually hands
 * out, and a miss means it really is not ours.
 */
class OwnOutputIdentityTest {

    private val main: NetworkParameters = MainNetParams.get()
    private val test: NetworkParameters = TestNet3Params.get()

    /** An account key m/purpose'/coin'/account' as a SLIP-132 string. */
    private fun accountPub(seedByte: Int, purpose: Int, account: Int, magic: Int, coin: Int = 0): String {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                ChildNumber(coin, true),
            ),
            ChildNumber(account, true),
        )
        return XPUB.makeXPUB(magic, key.depth.toByte(), key.parentFingerprint, key.childNumber.i(), key.chainCode, key.pubKey)
    }

    private val zpubA = accountPub(1, 84, 0, XPUB.MAGIC_ZPUB)
    private val zpubB = accountPub(2, 84, 0, XPUB.MAGIC_ZPUB)
    private val ypubC = accountPub(3, 49, 0, XPUB.MAGIC_YPUB)
    private val xpubD = accountPub(4, 44, 0, XPUB.MAGIC_XPUB)

    /** The address the app derives: the Receive screen / change door encoders. */
    private fun derived(pub: String, type: AddressTypes, chain: Int, index: Int, params: NetworkParameters = main): String {
        val key = HD_Account(params, pub, "", 0).getChain(chain).getAddressAt(index)
        return when (type) {
            AddressTypes.BIP44 -> key.addressString
            AddressTypes.BIP49 -> P2SH_P2WPKH(key.ecKey.pubKey, params).addressAsString
            AddressTypes.BIP84 -> SegwitAddress(key.ecKey.pubKey, params).bech32AsString
            AddressTypes.ADDRESS -> error("not derived")
        }
    }

    private fun script(address: String, params: NetworkParameters = main) = scriptForAddress(address, params)

    private fun pub(key: String, type: AddressTypes, receive: Int = 0, change: Int = 0, label: String = "Deposit") =
        PubKeyModel(pubKey = key, label = label, type = type, account_index = receive, change_index = change)

    private fun collection(id: String, label: String, vararg pubs: PubKeyModel) =
        PubKeyCollection(collectionLabel = label, id = id, pubs = arrayListOf(*pubs))

    private fun identify(
        addresses: List<String>,
        collections: List<PubKeyCollection>,
        params: NetworkParameters = main,
        testnet: Boolean = false,
        gap: Int = OWN_OUTPUT_GAP,
        maxScan: Int = OWN_OUTPUT_MAX_SCAN,
    ) = identifyOwnOutputs(addresses.map { script(it, params) }, collections, params, testnet, gap, maxScan)

    private fun only(result: Map<String, List<OwnOutputMatch>>, address: String, params: NetworkParameters = main): OwnOutputMatch {
        val matches = result[ownScriptKey(script(address, params))]
        assertEquals("exactly one collection for $address", 1, matches?.size)
        return matches!![0]
    }

    // --- the happy paths: each wallet type, both chains ---

    @Test
    fun `a pasted fresh bip84 receive address names its collection`() {
        val address = derived(zpubA, AddressTypes.BIP84, 0, 7)
        val result = identify(listOf(address), listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 7))))
        val match = only(result, address)
        assertEquals("a", match.collectionId)
        assertEquals("Savings", match.collectionLabel)
        assertEquals(zpubA, match.pubKey)
        assertEquals(0, match.chain)
        assertEquals(7, match.index)
    }

    @Test
    fun `a used receive address below the counter still names its collection`() {
        val address = derived(zpubA, AddressTypes.BIP84, 0, 2)
        val match = only(identify(listOf(address), listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 40)))), address)
        assertEquals(0, match.chain)
        assertEquals(2, match.index)
    }

    @Test
    fun `a change chain address names its collection on chain 1`() {
        val address = derived(zpubA, AddressTypes.BIP84, 1, 3)
        val match = only(identify(listOf(address), listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, change = 3)))), address)
        assertEquals(1, match.chain)
        assertEquals(3, match.index)
    }

    @Test
    fun `bip49 and bip44 collections match their own script shapes`() {
        val p2sh = derived(ypubC, AddressTypes.BIP49, 0, 4)
        val p2pkh = derived(xpubD, AddressTypes.BIP44, 1, 5)
        val result = identify(
            listOf(p2sh, p2pkh),
            listOf(
                collection("c", "Nested", pub(ypubC, AddressTypes.BIP49)),
                collection("d", "Legacy", pub(xpubD, AddressTypes.BIP44)),
            ),
        )
        assertEquals("c", only(result, p2sh).collectionId)
        assertEquals(0, only(result, p2sh).chain)
        assertEquals("d", only(result, p2pkh).collectionId)
        assertEquals(1, only(result, p2pkh).chain)
        assertEquals(5, only(result, p2pkh).index)
    }

    @Test
    fun `a standalone address collection matches its address, in either bech32 case`() {
        val address = derived(zpubB, AddressTypes.BIP84, 0, 0)
        val lower = collection("s", "Paper", pub(address, AddressTypes.ADDRESS))
        assertEquals("s", only(identify(listOf(address), listOf(lower)), address).collectionId)
        val upper = collection("u", "Paper upper", pub(address.uppercase(), AddressTypes.ADDRESS))
        val match = only(identify(listOf(address), listOf(upper)), address)
        assertEquals("u", match.collectionId)
        assertNull(match.chain)
        assertNull(match.index)
    }

    @Test
    fun `a taproot output can only be matched by a standalone address collection`() {
        val taproot = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        val result = identify(
            listOf(taproot),
            listOf(
                collection("a", "Savings", pub(zpubA, AddressTypes.BIP84)),
                collection("t", "Taproot paper", pub(taproot, AddressTypes.ADDRESS)),
            ),
        )
        assertEquals("t", only(result, taproot).collectionId)
    }

    // --- never a false name ---

    @Test
    fun `an outside address matches nothing`() {
        val outside = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x55 }).pubKey, main).bech32AsString
        val result = identify(
            listOf(outside),
            listOf(
                collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 20, change = 20)),
                collection("c", "Nested", pub(ypubC, AddressTypes.BIP49)),
                collection("d", "Legacy", pub(xpubD, AddressTypes.BIP44)),
            ),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun `a pub only matches the script shape its type pays`() {
        // The same keys as zpubA, encoded P2SH-P2WPKH: a BIP84 deposit
        // account never pays that shape, so it is not ours.
        val key = HD_Account(main, zpubA, "", 0).getChain(0).getAddressAt(1)
        val wrapped = P2SH_P2WPKH(key.ecKey.pubKey, main).addressAsString
        val legacy = key.addressString
        val result = identify(listOf(wrapped, legacy), listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84))))
        assertTrue(result.isEmpty())
    }

    @Test
    fun `a pub with no type, or a key that does not parse, is skipped`() {
        val address = derived(zpubA, AddressTypes.BIP84, 0, 0)
        val result = identify(
            listOf(address),
            listOf(
                collection("n", "No type", PubKeyModel(pubKey = zpubA, label = "x", type = null)),
                collection("g", "Garbage", pub("zpub-not-a-key", AddressTypes.BIP84)),
                collection("w", "Wrong network address", pub("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", AddressTypes.ADDRESS)),
            ),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun `a cross-network pub is never matched, even when its keys pay the script`() {
        // The same account key as zpubA under a testnet vpub prefix: the
        // script bytes would match, but the collection is for the other
        // network (#654) and its wallet does not track this one.
        val vpub = accountPub(1, 84, 0, XPUB.MAGIC_VPUB)
        val address = derived(zpubA, AddressTypes.BIP84, 0, 0)
        assertTrue(identify(listOf(address), listOf(collection("v", "Test wallet", pub(vpub, AddressTypes.BIP84)))).isEmpty())
    }

    @Test
    fun `a testnet collection matches on testnet`() {
        val vpub = accountPub(1, 84, 0, XPUB.MAGIC_VPUB, coin = 1)
        val address = derived(vpub, AddressTypes.BIP84, 0, 3, test)
        assertTrue(address.startsWith("tb1"))
        val result = identify(listOf(address), listOf(collection("v", "Test wallet", pub(vpub, AddressTypes.BIP84))), test, testnet = true)
        assertEquals("v", only(result, address, test).collectionId)
        // ...and the same app on mainnet refuses that pub outright.
        val zpub = accountPub(1, 84, 0, XPUB.MAGIC_ZPUB, coin = 1)
        val onMain = derived(zpub, AddressTypes.BIP84, 0, 3)
        assertTrue(identify(listOf(onMain), listOf(collection("v", "Test wallet", pub(vpub, AddressTypes.BIP84)))).isEmpty())
    }

    // --- the scan window ---

    @Test
    fun `the scan reaches exactly gap indexes past the stored counter`() {
        val counter = 10
        val gap = 5
        val lastInside = derived(zpubA, AddressTypes.BIP84, 0, counter + gap - 1)
        val firstOutside = derived(zpubA, AddressTypes.BIP84, 0, counter + gap)
        val wallet = listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = counter)))
        val result = identify(listOf(lastInside, firstOutside), wallet, gap = gap)
        assertEquals(counter + gap - 1, only(result, lastInside).index)
        assertNull(result[ownScriptKey(script(firstOutside))])
    }

    @Test
    fun `each chain is scanned from its own counter`() {
        val wallet = listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 0, change = 50)))
        val change = derived(zpubA, AddressTypes.BIP84, 1, 52)
        val receive = derived(zpubA, AddressTypes.BIP84, 0, 52)
        val result = identify(listOf(change, receive), wallet, gap = 5)
        assertEquals(1, only(result, change).chain)
        assertNull(result[ownScriptKey(script(receive))])
    }

    @Test
    fun `an inflated counter keeps the scan bounded to the newest indexes`() {
        assertEquals(0 until 105, ownScanRange(5, gap = 100, maxScan = 1_000))
        assertEquals(900 until 1_100, ownScanRange(1_000, gap = 100, maxScan = 200))
        assertEquals(0 until 100, ownScanRange(-3, gap = 100, maxScan = 1_000))
        val top = ownScanRange(Int.MAX_VALUE, gap = 100, maxScan = 1_000)
        assertEquals(Int.MAX_VALUE, top.last + 1)
        assertEquals(1_000, top.count())
        // A real wallet at the bounded top is still recognised.
        val wallet = listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 1_000)))
        val recent = derived(zpubA, AddressTypes.BIP84, 0, 1_050)
        val ancient = derived(zpubA, AddressTypes.BIP84, 0, 10)
        val result = identify(listOf(recent, ancient), wallet, gap = 100, maxScan = 200)
        assertEquals(1_050, only(result, recent).index)
        assertNull(result[ownScriptKey(script(ancient))])
    }

    // --- several collections, several outputs ---

    @Test
    fun `the same key imported in two collections names both, in collection order`() {
        val address = derived(zpubA, AddressTypes.BIP84, 0, 1)
        val result = identify(
            listOf(address),
            listOf(
                collection("first", "Phone", pub(zpubA, AddressTypes.BIP84)),
                collection("other", "Outside", pub(zpubB, AddressTypes.BIP84)),
                collection("second", "Desktop", pub(zpubA, AddressTypes.BIP84)),
            ),
        )
        val matches = result[ownScriptKey(script(address))]!!
        assertEquals(listOf("first", "second"), matches.map { it.collectionId })
    }

    @Test
    fun `one collection holding the address twice is named once`() {
        val address = derived(zpubA, AddressTypes.BIP84, 0, 0)
        val result = identify(
            listOf(address),
            listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84), pub(address, AddressTypes.ADDRESS))),
        )
        assertEquals(1, result[ownScriptKey(script(address))]!!.size)
    }

    @Test
    fun `several payment outputs are each matched in one call`() {
        val toA = derived(zpubA, AddressTypes.BIP84, 0, 2)
        val toB = derived(zpubB, AddressTypes.BIP84, 0, 9)
        val toC = derived(ypubC, AddressTypes.BIP49, 0, 0)
        val outside = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x66 }).pubKey, main).bech32AsString
        val result = identify(
            listOf(toA, toB, toC, outside),
            listOf(
                collection("a", "Savings", pub(zpubA, AddressTypes.BIP84)),
                collection("b", "Spending", pub(zpubB, AddressTypes.BIP84)),
                collection("c", "Nested", pub(ypubC, AddressTypes.BIP49)),
            ),
        )
        assertEquals("a", only(result, toA).collectionId)
        assertEquals("b", only(result, toB).collectionId)
        assertEquals("c", only(result, toC).collectionId)
        assertNull(result[ownScriptKey(script(outside))])
        assertEquals(3, result.size)
    }

    @Test
    fun `nothing to check returns nothing`() {
        assertTrue(identifyOwnOutputs(emptyList(), listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84))), main, false).isEmpty())
        assertTrue(identify(listOf(derived(zpubA, AddressTypes.BIP84, 0, 0)), emptyList()).isEmpty())
    }

    // --- Whirlpool: a wallet-paired collection ---

    @Test
    fun `a paired wallet's premix, postmix and bad bank accounts are recognised`() {
        val seed = 9
        val deposit = accountPub(seed, 84, 0, XPUB.MAGIC_ZPUB)
        val premix = accountPub(seed, 84, 2147483645, XPUB.MAGIC_ZPUB)
        val postmix = accountPub(seed, 84, 2147483646, XPUB.MAGIC_ZPUB)
        val badbank = accountPub(seed, 84, 2147483644, XPUB.MAGIC_ZPUB)
        val wallet = collection(
            "w", "Ashigaru",
            pub(deposit, AddressTypes.BIP84, label = "Deposit BIP84"),
            pub(premix, AddressTypes.BIP84, label = "Premix"),
            pub(postmix, AddressTypes.BIP84, label = "Postmix"),
            pub(badbank, AddressTypes.BIP84, label = "Bad Bank"),
        )
        val toPostmix = derived(postmix, AddressTypes.BIP84, 0, 4)
        val toBadbank = derived(badbank, AddressTypes.BIP84, 1, 1)
        val result = identify(listOf(toPostmix, toBadbank), listOf(wallet))
        assertEquals(postmix, only(result, toPostmix).pubKey)
        assertEquals(badbank, only(result, toBadbank).pubKey)
    }

    @Test
    fun `postmix like-typed change is recognised on the change chain only`() {
        val postmix = accountPub(9, 84, 2147483646, XPUB.MAGIC_ZPUB)
        val wallet = listOf(collection("w", "Ashigaru", pub(postmix, AddressTypes.BIP84, label = "Postmix")))
        val changeKey = HD_Account(main, postmix, "", 0).getChain(1).getAddressAt(2)
        val changeP2sh = P2SH_P2WPKH(changeKey.ecKey.pubKey, main).addressAsString
        val changeP2pkh = changeKey.addressString
        val receiveKey = HD_Account(main, postmix, "", 0).getChain(0).getAddressAt(2)
        val receiveP2sh = P2SH_P2WPKH(receiveKey.ecKey.pubKey, main).addressAsString
        val result = identify(listOf(changeP2sh, changeP2pkh, receiveP2sh), wallet)
        assertEquals(1, only(result, changeP2sh).chain)
        assertEquals(2, only(result, changeP2sh).index)
        assertEquals(1, only(result, changeP2pkh).chain)
        assertNull(result[ownScriptKey(script(receiveP2sh))])
        // A plain deposit account never pays like-typed change.
        val deposit = accountPub(9, 84, 0, XPUB.MAGIC_ZPUB)
        val depositChange = HD_Account(main, deposit, "", 0).getChain(1).getAddressAt(2)
        val depositWrapped = P2SH_P2WPKH(depositChange.ecKey.pubKey, main).addressAsString
        assertTrue(
            identify(listOf(depositWrapped), listOf(collection("d", "Deposit", pub(deposit, AddressTypes.BIP84)))).isEmpty()
        )
    }

    // --- the matcher and the picker's own derivation agree ---

    @Test
    fun `every index the picker's walk could hand out is recognised at its own index`() {
        // derivedReceiveAddress is the walk's door; it reads the active
        // network, so the same HD_Account + SegwitAddress steps stand in.
        val wallet = listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 0)))
        val addresses = (0 until OWN_OUTPUT_GAP).map { derived(zpubA, AddressTypes.BIP84, 0, it) }
        val result = identify(addresses, wallet)
        addresses.forEachIndexed { index, address ->
            val match = only(result, address)
            assertEquals(0, match.chain)
            assertEquals(index, match.index)
        }
    }

    // --- the key cache ---

    @Test
    fun `a warm cache answers exactly like a cold one, without deriving again`() {
        val cache = OwnKeyHashCache()
        val wallet = listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84, receive = 3, change = 2)))
        val outside = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x77 }).pubKey, main).bech32AsString
        val ours = derived(zpubA, AddressTypes.BIP84, 1, 7)
        val scripts = listOf(script(outside), script(ours))
        val cold = identifyOwnOutputs(scripts, wallet, main, false, gap = 10, cache = cache)
        // receive 0..12 and change 0..11, both scanned in full (the
        // outside address keeps the scan from stopping early)
        assertEquals(13 + 12, cache.size())
        val warm = identifyOwnOutputs(scripts, wallet, main, false, gap = 10, cache = cache)
        assertEquals(cold, warm)
        assertEquals(13 + 12, cache.size())
        assertEquals(7, only(warm, ours).index)
        assertNull(warm[ownScriptKey(script(outside))])
    }

    @Test
    fun `the cache derives once per index and remembers a child that does not derive`() {
        val cache = OwnKeyHashCache()
        var calls = 0
        val hash = ByteArray(20) { 1 }
        assertEquals(hash.toList(), cache.hashAt(main, "pub", 0, 5) { calls++; hash }!!.toList())
        assertEquals(hash.toList(), cache.hashAt(main, "pub", 0, 5) { calls++; ByteArray(20) }!!.toList())
        assertEquals(1, calls)
        assertNull(cache.hashAt(main, "pub", 0, 6) { calls++; null })
        assertNull(cache.hashAt(main, "pub", 0, 6) { calls++; hash })
        assertEquals(2, calls)
        // another chain, pub or network is another entry
        cache.hashAt(main, "pub", 1, 5) { calls++; hash }
        cache.hashAt(main, "other", 0, 5) { calls++; hash }
        cache.hashAt(test, "pub", 0, 5) { calls++; hash }
        assertEquals(5, calls)
    }

    @Test
    fun `the cache stays bounded`() {
        val cache = OwnKeyHashCache(maxChains = 2, maxPerChain = 3)
        for (i in 0 until 3) cache.hashAt(main, "a", 0, i) { ByteArray(20) }
        assertEquals(3, cache.size())
        cache.hashAt(main, "a", 0, 3) { ByteArray(20) }
        assertEquals(1, cache.size())
        cache.hashAt(main, "b", 0, 0) { ByteArray(20) }
        cache.hashAt(main, "c", 0, 0) { ByteArray(20) }
        // "a" was least recently used and is gone
        assertEquals(2, cache.size())
        var derived = false
        cache.hashAt(main, "a", 0, 3) { derived = true; ByteArray(20) }
        assertTrue(derived)
    }

    @Test
    fun `an Error or a cancellation while scanning is never swallowed`() {
        val cache = OwnKeyHashCache()
        try {
            cache.hashAt(main, "pub", 0, 0) { throw StackOverflowError("deep") }
            org.junit.Assert.fail("the Error must propagate")
        } catch (e: StackOverflowError) {
            assertEquals("deep", e.message)
        }
        assertEquals(0, cache.size())
        val wallet = listOf(collection("a", "Savings", pub(zpubA, AddressTypes.BIP84)))
        var checks = 0
        try {
            identifyOwnOutputs(
                listOf(script(derived(zpubB, AddressTypes.BIP84, 0, 0))), wallet, main, false,
                cache = OwnKeyHashCache(),
                checkCancelled = { if (++checks > 3) throw kotlinx.coroutines.CancellationException("gone") },
            )
            org.junit.Assert.fail("the cancellation must propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("gone", e.message)
        }
    }
}
