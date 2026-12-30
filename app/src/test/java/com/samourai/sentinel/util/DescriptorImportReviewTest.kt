package com.samourai.sentinel.util

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.util.SparrowDescriptorFixtures as F
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import java.nio.ByteBuffer
import java.security.SecureRandom
import org.bitcoinj.core.Base58
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.DeterministicKey
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.TestNet3Params
import org.bouncycastle.util.encoders.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The #822 review points on descriptor import. Private keys are built at
 * run time from a random seed and never stored; everything else is the
 * throwaway testnet fixture wallet.
 */
class DescriptorImportReviewTest {

    private val refusedPrivate = DescriptorImport.Refused(DescriptorRefusal.PRIVATE_KEY)

    // --- 1: private keys are found after decoding ------------------------------

    @Test
    fun `a private key behind a JSON unicode escape refuses the payload`() {
        val tprv = accountTprv()
        val escaped = "\\u0074" + tprv.substring(1)
        val body = "wpkh([59cf6b58/84h/1h/0h]$tprv/<0;1>/*)"
        val desc = withChecksum(body).replace(tprv, escaped)
        val json = "{\"descriptors\":[{\"desc\":\"" + F.BIP84_SETTINGS_DESCRIPTOR + "\"},{\"desc\":\"" + desc + "\"}]}"
        assertFalse(json.contains(tprv))
        assertEquals(refusedPrivate, DescriptorImportParser.parse(json, true))
        // In a field that isn't a descriptor too.
        val side = "{\"descriptors\":[{\"desc\":\"" + F.BIP84_SETTINGS_DESCRIPTOR + "\",\"note\":\"" + escaped + "\"}]}"
        assertEquals(refusedPrivate, DescriptorImportParser.parse(side, true))
    }

    @Test
    fun `a private key wrapped across lines refuses the payload`() {
        val tprv = accountTprv()
        val desc = withChecksum("wpkh([59cf6b58/84h/1h/0h]$tprv/<0;1>/*)")
        val wrapped = F.BIP84_SETTINGS_DESCRIPTOR + "\n" + desc.chunked(7).joinToString("\n")
        assertEquals(refusedPrivate, DescriptorImportParser.parse(wrapped, true))
        val wif = ECKey().getPrivateKeyAsWiF(TestNet3Params.get())
        val wifWrapped = F.BIP84_SETTINGS_DESCRIPTOR + "\n" + withChecksum("wpkh($wif)").chunked(9).joinToString("\n")
        assertEquals(refusedPrivate, DescriptorImportParser.parse(wifWrapped, true))
    }

    @Test
    fun `a private key relabelled with public version bytes refuses the payload`() {
        for (version in listOf(XPUB.MAGIC_TPUB, XPUB.MAGIC_VPUB, XPUB.MAGIC_XPUB)) {
            val relabelled = relabel(accountTprv(), version)
            assertFalse(relabelled.contains("prv"))
            val payload = F.BIP49_SETTINGS_DESCRIPTOR + "\n" + withChecksum("wpkh([59cf6b58/84h/1h/0h]$relabelled/<0;1>/*)")
            assertEquals(refusedPrivate, DescriptorImportParser.parse(payload, true))
        }
    }

    @Test
    fun `a 64-hex private key refuses the payload`() {
        val hex = Hex.toHexString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val payload = F.BIP84_SETTINGS_DESCRIPTOR + "\n" + withChecksum("wpkh($hex)")
        assertEquals(refusedPrivate, DescriptorImportParser.parse(payload, true))
    }

    @Test
    fun `a WIF in a Core JSON payload refuses it`() {
        val wif = ECKey().getPrivateKeyAsWiF(TestNet3Params.get())
        val json = "[\"" + F.BIP84_SETTINGS_DESCRIPTOR + "\",\"" + withChecksum("pkh($wif)") + "\"]"
        assertEquals(refusedPrivate, DescriptorImportParser.parse(json, true))
    }

    @Test
    fun `public descriptors still import`() {
        assertFalse(DescriptorImportParser.containsPrivateKey(F.CORE_LISTDESCRIPTORS_JSON))
        assertEquals(3, (DescriptorImportParser.parse(F.CORE_LISTDESCRIPTORS_JSON, true) as DescriptorImport.Parsed).accounts.size)
    }

    // --- 2: checksum first, linear work, caps ----------------------------------

    @Test(timeout = 5_000)
    fun `deep nesting is refused quickly`() {
        for (levels in listOf(80_000, 175_000)) {
            val body = "wpkh(".repeat(levels) + ")".repeat(levels)
            val started = System.nanoTime()
            val result = DescriptorImportParser.parse(body + "#aaaaaaaa", true)
            val millis = (System.nanoTime() - started) / 1_000_000
            assertEquals(DescriptorImport.Refused(DescriptorRefusal.TOO_LARGE), result)
            assertTrue("took $millis ms", millis < 1_000)
        }
    }

    @Test
    fun `nesting past the per-descriptor cap is skipped, after the checksum`() {
        val body = "sh(".repeat(9) + "wpkh(" + F.BIP84_ACCOUNT_XPUB + "/<0;1>/*)" + ")".repeat(9)
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.TOO_DEEP)), parsed(withChecksum(body)).skipped)
        // A wrong checksum is reported as such: nothing else is read first.
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.CHECKSUM_MISMATCH)), parsed("$body#aaaaaaaa").skipped)
    }

    @Test
    fun `an over-long descriptor is skipped and an over-nested payload refused`() {
        val long = withChecksum("addr(" + "q".repeat(DescriptorImportParser.MAX_DESCRIPTOR_LENGTH) + ")")
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.TOO_LONG)), parsed(long).skipped)
        val one = withChecksum("sh(sh(sh(sh(sh(raw(00))))))")
        val many = List(50) { one }.joinToString("\n")
        assertEquals(DescriptorImport.Refused(DescriptorRefusal.TOO_LARGE), DescriptorImportParser.parse(many, true))
        assertEquals(3, DescriptorImportParser.nestingDepth("sh(wsh(multi(1,a,b)))"))
    }

    // --- 5: key origins --------------------------------------------------------

    @Test
    fun `key origins are validated against the key`() {
        val key = F.BIP84_ACCOUNT_XPUB
        val cases = mapOf(
            "wpkh([59cf6b58/84H/1H/0H]$key/<0;1>/*)" to DescriptorSkipReason.MALFORMED_ORIGIN,
            "wpkh([59cf6b58/84h/1h/2147483648]$key/<0;1>/*)" to DescriptorSkipReason.MALFORMED_ORIGIN,
            "wpkh([59cf6b58/84h/1h/-0h]$key/<0;1>/*)" to DescriptorSkipReason.MALFORMED_ORIGIN,
            "wpkh([59cf6b58/84h/1h/0x]$key/<0;1>/*)" to DescriptorSkipReason.MALFORMED_ORIGIN,
            "wpkh([59cf6b5/84h/1h/0h]$key/<0;1>/*)" to DescriptorSkipReason.MALFORMED_ORIGIN,
            "wpkh([59cf6b58/84h/1h]$key/<0;1>/*)" to DescriptorSkipReason.ORIGIN_MISMATCH,
            "wpkh([59cf6b58/84h/1h/0h/0]$key/<0;1>/*)" to DescriptorSkipReason.ORIGIN_MISMATCH,
            "wpkh([59cf6b58/84h/1h/1h]$key/<0;1>/*)" to DescriptorSkipReason.ORIGIN_MISMATCH,
            "wpkh([59cf6b58/84h/1h/0]$key/<0;1>/*)" to DescriptorSkipReason.ORIGIN_MISMATCH,
            "wpkh([59cf6b58]$key/<0;1>/*)" to DescriptorSkipReason.ORIGIN_MISMATCH
        )
        cases.forEach { (body, reason) ->
            assertEquals(body, listOf(DescriptorSkip(1, reason)), parsed(withChecksum(body)).skipped)
        }
        // The largest index is in range, it just isn't this key's.
        assertEquals(
            DescriptorSkipReason.ORIGIN_MISMATCH,
            parsed(withChecksum("wpkh([59cf6b58/84h/1h/2147483647h]$key/<0;1>/*)")).skipped.single().reason
        )
        assertEquals(1, parsed(withChecksum("wpkh([59cf6b58/84'/1h/0']$key/<0;1>/*)")).accounts.size)
    }

    @Test
    fun `a crypto-output depth stays an int and is checked`() {
        assertNull(DescriptorImportParser.depthByte(256))
        assertNull(DescriptorImportParser.depthByte(-1))
        assertEquals(0xff.toByte(), DescriptorImportParser.depthByte(255))
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        for (keypath in listOf(
            CryptoKeypath(origin84(), Hex.decode(F.MASTER_FINGERPRINT), 259),
            CryptoKeypath(emptyList(), Hex.decode(F.MASTER_FINGERPRINT), 259)
        )) {
            val key = CryptoHDKey(
                false, x.pubkey, x.chain,
                CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
                keypath, null, ByteBuffer.allocate(4).putInt(x.fingerprint).array()
            )
            val result = DescriptorImportParser.fromCryptoOutput(CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), key), true)
            assertEquals(DescriptorSkipReason.ORIGIN_MISMATCH, (result as DescriptorImport.Parsed).skipped.single().reason)
            assertTrue(result.accounts.isEmpty())
        }
    }

    // --- 6: conflicting origins ------------------------------------------------

    @Test
    fun `a key with two different origins is skipped, not merged`() {
        val key = F.BIP84_ACCOUNT_XPUB
        assertEquals(OriginConflictPolicy.SKIP_DESCRIPTORS, DescriptorImportParser.ORIGIN_CONFLICT_POLICY)
        val otherFingerprint = withChecksum("wpkh([0badf00d/84h/1h/0h]$key/0/*)")
        val parsed = parsed(listOf(F.BIP84_SETTINGS_DESCRIPTOR, otherFingerprint, F.BIP49_SETTINGS_DESCRIPTOR).joinToString("\n"))
        assertEquals(
            listOf(DescriptorSkip(1, DescriptorSkipReason.CONFLICTING_ORIGIN), DescriptorSkip(2, DescriptorSkipReason.CONFLICTING_ORIGIN)),
            parsed.skipped
        )
        assertEquals(listOf(AddressTypes.BIP49), parsed.accounts.map { it.type })

        // The same key under another script and path conflicts too.
        val otherPath = withChecksum("sh(wpkh([59cf6b58/49h/1h/0h]$key/<0;1>/*))")
        val both = parsed(F.BIP84_SETTINGS_DESCRIPTOR + "\n" + otherPath)
        assertTrue(both.accounts.isEmpty())
        assertEquals(listOf(DescriptorSkipReason.CONFLICTING_ORIGIN, DescriptorSkipReason.CONFLICTING_ORIGIN), both.skipped.map { it.reason })

        // A descriptor without an origin adds no conflict.
        val merged = parsed(F.BIP84_SETTINGS_DESCRIPTOR + "\n" + F.BIP84_NO_ORIGIN_DESCRIPTOR.replace("<0;1>", "0").let {
            withChecksum(it.substringBefore('#'))
        })
        assertTrue(merged.skipped.isEmpty())
        assertEquals(F.MASTER_FINGERPRINT, merged.accounts.single().fingerprint)
    }

    // --- 7 and the smaller notes: addresses and networks -----------------------

    @Test
    fun `bech32 addresses are single-case and stored lowercase, and regtest is refused`() {
        val lower = F.BIP84_FIRST_RECEIVE
        val mixed = lower.substring(0, 6).uppercase() + lower.substring(6)
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.MIXED_CASE_ADDRESS)), parsed(withChecksum("addr($mixed)")).skipped)
        val upper = parsed(withChecksum("addr(" + lower.uppercase() + ")")).accounts.single()
        assertEquals(lower, upper.pubKey)
        assertEquals(lower, upper.firstReceive)
        val regtest = "bcrt1q" + lower.substring(4)
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.REGTEST_ADDRESS)), parsed(withChecksum("addr($regtest)")).skipped)
    }

    @Test
    fun `the network check needs no established network`() {
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        val xpub = XPUB.makeXPUB(XPUB.MAGIC_XPUB, x.depth, x.fingerprint, x.child, x.chain, x.pubkey)
        val mainnet = parsed(withChecksum("wpkh([59cf6b58/84h/0h/0h]$xpub/<0;1>/*)"))
        assertTrue(DescriptorImportParser.wrongNetwork(mainnet, true))
        assertFalse(DescriptorImportParser.wrongNetwork(mainnet, false))
        assertFalse(DescriptorImportParser.wrongNetwork(parsed(F.BIP84_SETTINGS_DESCRIPTOR), true))
    }

    // --- review round 2, item 2: networks of skipped descriptors ---------------

    @Test
    fun `a valid account plus a skipped descriptor on the other network is mixed`() {
        val main = mainnetKey(F.BIP84_ACCOUNT_XPUB)
        val mainAccount = withChecksum("wpkh([59cf6b58/84h/0h/0h]$main/<0;1>/*)")
        // Mainnet app: a mainnet account and a checksummed testnet taproot descriptor.
        val mixed = DescriptorImportParser.parse(mainAccount + "\n" + F.BIP86_SETTINGS_DESCRIPTOR, false)
        assertEquals(DescriptorImport.Refused(DescriptorRefusal.MIXED_NETWORK), mixed)
        // Testnet app, the other way round.
        val mainTaproot = withChecksum("tr([59cf6b58/86h/0h/0h]" + mainnetKey(F.BIP86_ACCOUNT_XPUB) + "/<0;1>/*)")
        val mixed2 = DescriptorImportParser.parse(F.BIP84_SETTINGS_DESCRIPTOR + "\n" + mainTaproot, true)
        assertEquals(DescriptorImport.Refused(DescriptorRefusal.MIXED_NETWORK), mixed2)
        // The same network throughout still imports, with the taproot skipped.
        val same = parsed(F.BIP84_SETTINGS_DESCRIPTOR + "\n" + F.BIP86_SETTINGS_DESCRIPTOR)
        assertEquals(1, same.accounts.size)
        assertEquals(setOf(true), same.networks)
    }

    @Test
    fun `a payload of only skipped descriptors keeps their network`() {
        val testTaproot = parsed(F.BIP86_SETTINGS_DESCRIPTOR)
        assertTrue(testTaproot.accounts.isEmpty())
        assertEquals(setOf(true), testTaproot.networks)
        assertTrue(DescriptorImportParser.wrongNetwork(testTaproot, false))
        assertFalse(DescriptorImportParser.wrongNetwork(testTaproot, true))

        val mainTaproot = withChecksum("tr([59cf6b58/86h/0h/0h]" + mainnetKey(F.BIP86_ACCOUNT_XPUB) + "/<0;1>/*)")
        val skippedMain = DescriptorImportParser.parse(mainTaproot, true) as DescriptorImport.Parsed
        assertTrue(skippedMain.accounts.isEmpty())
        assertTrue(DescriptorImportParser.wrongNetwork(skippedMain, true))
    }

    @Test
    fun `a skipped crypto-output keeps its declared network`() {
        val x = XPUB(F.BIP86_ACCOUNT_XPUB).also { it.decode() }
        val key = CryptoHDKey(
            false, x.pubkey, x.chain,
            CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
            CryptoKeypath(listOf(IndexPathComponent(86, true), IndexPathComponent(1, true), IndexPathComponent(0, true)), Hex.decode(F.MASTER_FINGERPRINT), 3),
            null,
            ByteBuffer.allocate(4).putInt(x.fingerprint).array()
        )
        val tr = DescriptorImportParser.fromCryptoOutput(
            CryptoOutput(listOf(ScriptExpression.TAPROOT), key), true
        ) as DescriptorImport.Parsed
        assertTrue(tr.accounts.isEmpty())
        assertEquals(setOf(true), tr.networks)
        assertTrue(DescriptorImportParser.wrongNetwork(tr, false))
    }

    // --- review round 3: networksOf stays cheap ---------------------------------

    /** A checksummed raw() descriptor whose one Base58 run has [runLength] characters. */
    private fun oversizedRaw(runLength: Int) = withChecksum("raw(" + "q".repeat(runLength) + ")")

    @Test(timeout = 5_000)
    fun `an oversized checksummed descriptor is refused quickly`() {
        for (runLength in listOf(30_000, 60_000)) {
            val payload = oversizedRaw(runLength)
            assertTrue(payload.length <= DescriptorImportParser.MAX_PAYLOAD_LENGTH)
            // Warm up the parser so class loading isn't timed.
            DescriptorImportParser.parse(oversizedRaw(5_000), true)
            val started = System.nanoTime()
            val result = parsed(payload)
            val millis = (System.nanoTime() - started) / 1_000_000
            assertTrue(result.accounts.isEmpty())
            assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.TOO_LONG)), result.skipped)
            assertTrue("took $millis ms", millis < 1_000)
        }
    }

    @Test(timeout = 5_000)
    fun `an oversized checksummed descriptor beside a valid account is refused quickly`() {
        val payload = F.BIP84_SETTINGS_DESCRIPTOR + "\n" + oversizedRaw(60_000)
        val started = System.nanoTime()
        val result = parsed(payload)
        val millis = (System.nanoTime() - started) / 1_000_000
        assertEquals(1, result.accounts.size)
        assertEquals(listOf(DescriptorSkip(2, DescriptorSkipReason.TOO_LONG)), result.skipped)
        assertTrue("took $millis ms", millis < 1_000)
    }

    @Test
    fun `a skipped descriptor keeps its network beside Base58 text that is no key or address`() {
        val taproot = "tr([59cf6b58/86h/1h/0h]" + F.BIP86_ACCOUNT_XPUB + "/<0;1>/*)"
        assertEquals(setOf(true), parsed(withChecksum(taproot)).networks)
        for (filler in listOf("q".repeat(60), "q".repeat(200), "q".repeat(1_500))) {
            val padded = withChecksum(taproot.dropLast(1) + ",raw(" + filler + "))")
            assertTrue(padded.length <= DescriptorImportParser.MAX_DESCRIPTOR_LENGTH)
            val result = parsed(padded)
            assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.TAPROOT)), result.skipped)
            assertEquals(filler.length.toString(), setOf(true), result.networks)
        }
    }

    @Test
    fun `a skipped descriptor keeps its network from a Base58 address`() {
        val result = parsed(withChecksum("tr(pk(" + F.BIP49_FIRST_RECEIVE + "))"))
        assertTrue(result.accounts.isEmpty())
        assertEquals(setOf(true), result.networks)
    }

    // --- helpers ---------------------------------------------------------------

    private fun parsed(payload: String): DescriptorImport.Parsed {
        val result = DescriptorImportParser.parse(payload, true)
        assertTrue(result.toString(), result is DescriptorImport.Parsed)
        return result as DescriptorImport.Parsed
    }

    private fun withChecksum(body: String) = body + "#" + DescriptorImportParser.checksum(body)

    private fun mainnetKey(tpub: String): String {
        val x = XPUB(tpub).also { it.decode() }
        return XPUB.makeXPUB(XPUB.MAGIC_XPUB, x.depth, x.fingerprint, x.child, x.chain, x.pubkey)
    }

    private fun accountTprv(): String {
        val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        val account = derive(master, 84 or ChildNumber.HARDENED_BIT, 1 or ChildNumber.HARDENED_BIT, ChildNumber.HARDENED_BIT)
        return account.serializePrivB58(TestNet3Params.get()).also { assertTrue(it.startsWith("tprv")) }
    }

    private fun relabel(extended: String, version: Int): String {
        val raw = Base58.decodeChecked(extended)
        ByteBuffer.wrap(raw).putInt(0, version)
        assertEquals(0.toByte(), raw[45])
        return Base58.encode(raw + Sha256Hash.hashTwice(raw).copyOf(4))
    }

    private fun derive(key: DeterministicKey, vararg path: Int): DeterministicKey =
        path.fold(key) { k, i -> HDKeyDerivation.deriveChildKey(k, ChildNumber(i)) }

    private fun origin84() = listOf(
        IndexPathComponent(84, true), IndexPathComponent(1, true), IndexPathComponent(0, true)
    )
}
