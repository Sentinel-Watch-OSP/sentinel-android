package com.samourai.sentinel.util

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.util.SparrowDescriptorFixtures as F
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.RegistryType
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.WildcardPathComponent
import java.nio.ByteBuffer
import java.security.SecureRandom
import org.bitcoinj.core.ECKey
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
 * #617 descriptor import, against throwaway testnet keys in the formats
 * Sparrow and Bitcoin Core export. Mainnet and private-key inputs are
 * built at test time and never stored in the tree.
 */
class DescriptorImportTest {

    private data class Expect(
        val type: AddressTypes,
        val accountXpub: String,
        val version: Int,
        val purpose: Int,
        val firstReceive: String
    )

    private val bip84 = Expect(AddressTypes.BIP84, F.BIP84_ACCOUNT_XPUB, XPUB.MAGIC_VPUB, 84, F.BIP84_FIRST_RECEIVE)
    private val bip49 = Expect(AddressTypes.BIP49, F.BIP49_ACCOUNT_XPUB, XPUB.MAGIC_UPUB, 49, F.BIP49_FIRST_RECEIVE)
    private val bip44 = Expect(AddressTypes.BIP44, F.BIP44_ACCOUNT_XPUB, XPUB.MAGIC_TPUB, 44, F.BIP44_FIRST_RECEIVE)

    // --- BIP380 checksum ---------------------------------------------------

    @Test
    fun `the BIP380 checksum vectors`() {
        assertEquals("89f8spxm", DescriptorImportParser.checksum("raw(deadbeef)"))
        assertNull(DescriptorImportParser.checksum("raw(Ü)"))
        assertEquals(DescriptorSkipReason.UNSUPPORTED_SCRIPT, skipsOf("raw(deadbeef)#89f8spxm").single())
        for (bad in listOf(
            "raw(deadbeef)#89f8spxmx", "raw(deadbeef)#89f8spx", "raw(deadbeef)#89f8spxn",
            "raw(deedbeef)#89f8spxm", "raw(deadbeef)##9f8spxm", "raw(deadbeef)#"
        )) {
            assertEquals(bad, DescriptorSkipReason.CHECKSUM_MISMATCH, skipsOf(bad).single())
        }
        assertEquals(DescriptorSkipReason.MISSING_CHECKSUM, skipsOf("raw(deadbeef)").single())
    }

    @Test
    fun `a descriptor without a checksum is rejected with a clear message`() {
        val body = F.BIP84_SETTINGS_DESCRIPTOR.substringBefore('#')
        val parsed = parsed(body)
        assertTrue(parsed.accounts.isEmpty())
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.MISSING_CHECKSUM)), parsed.skipped)
    }

    @Test
    fun `a descriptor with a wrong checksum is rejected with a clear message`() {
        val desc = F.BIP84_SETTINGS_DESCRIPTOR
        val wrong = desc.dropLast(1) + (if (desc.last() == 'q') 'p' else 'q')
        val parsed = parsed(wrong)
        assertTrue(parsed.accounts.isEmpty())
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.CHECKSUM_MISMATCH)), parsed.skipped)
    }

    // --- Sparrow ------------------------------------------------------------

    @Test
    fun `Sparrow's settings descriptor imports one account per script type`() {
        assertAccount(bip84, F.BIP84_SETTINGS_DESCRIPTOR, setOf(0, 1))
        assertAccount(bip49, F.BIP49_SETTINGS_DESCRIPTOR, setOf(0, 1))
        assertAccount(bip44, F.BIP44_SETTINGS_DESCRIPTOR, setOf(0, 1))
    }

    @Test
    fun `Sparrow's txt export is one account`() {
        assertAccount(bip84, F.BIP84_EXPORT_TXT, setOf(0, 1))
        assertAccount(bip49, F.BIP49_EXPORT_TXT, setOf(0, 1))
        assertAccount(bip44, F.BIP44_EXPORT_TXT, setOf(0, 1))
        assertTrue(F.BIP84_EXPORT_TXT.contains("# Receive and change descriptor:"))
    }

    @Test
    fun `a descriptor wrapped across lines is joined`() {
        val desc = F.BIP84_SETTINGS_DESCRIPTOR
        val wrapped = "# Receive and change descriptor:\n" + desc.chunked(40).joinToString("\n") + "\n"
        assertAccount(bip84, wrapped, setOf(0, 1))
    }

    @Test
    fun `apostrophe hardened steps are accepted and shown as h`() {
        assertTrue(F.BIP84_APOSTROPHE_DESCRIPTOR.contains("84'/1'/0'"))
        assertAccount(bip84, F.BIP84_APOSTROPHE_DESCRIPTOR, setOf(0, 1))
        assertAccount(bip49, F.BIP49_APOSTROPHE_DESCRIPTOR, setOf(0, 1))
        assertAccount(bip44, F.BIP44_APOSTROPHE_DESCRIPTOR, setOf(0, 1))
    }

    @Test
    fun `a descriptor without a key origin leaves fingerprint and path empty`() {
        val account = parsed(F.BIP84_NO_ORIGIN_DESCRIPTOR).accounts.single()
        assertEquals(slip132(bip84), account.pubKey)
        assertNull(account.fingerprint)
        assertNull(account.path)
        assertEquals(F.BIP84_FIRST_RECEIVE, account.firstReceive)
    }

    @Test
    fun `receive-only and change-only descriptors import the account with a note`() {
        val receive = parsed(F.BIP84_RECEIVE_DESCRIPTOR).accounts.single()
        assertEquals(setOf(0), receive.chains)
        assertEquals(slip132(bip84), receive.pubKey)
        assertEquals(DescriptorNote.RECEIVE_ONLY, receive.notes.single())
        val change = parsed(F.BIP84_CHANGE_DESCRIPTOR).accounts.single()
        assertEquals(setOf(1), change.chains)
        assertEquals(DescriptorNote.CHANGE_ONLY, change.notes.single())
    }

    @Test
    fun `the first receive address matches the wallet's own`() {
        assertEquals(F.BIP84_FIRST_RECEIVE, parsed(F.BIP84_SETTINGS_DESCRIPTOR).accounts.single().firstReceive)
        assertTrue(F.BIP84_FIRST_RECEIVE.startsWith("tb1q"))
        assertTrue(F.BIP49_FIRST_RECEIVE.startsWith("2"))
        // An independent check of the change side: the same derivation one chain over.
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        val change = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.createMasterPubKeyFromBytes(x.pubkey, x.chain), ChildNumber(1, false)
            ),
            ChildNumber(0, false)
        )
        assertEquals(F.BIP84_FIRST_CHANGE, DescriptorImportParser.scriptAddress(AddressTypes.BIP84, change.pubKey, true))
    }

    // --- refusals and skips -------------------------------------------------

    @Test
    fun `an extended private key refuses the whole payload`() {
        val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        val account = derive(master, 84 or ChildNumber.HARDENED_BIT, 1 or ChildNumber.HARDENED_BIT, ChildNumber.HARDENED_BIT)
        val tprv = account.serializePrivB58(TestNet3Params.get())
        assertTrue(tprv.startsWith("tprv"))
        val body = "wpkh([59cf6b58/84h/1h/0h]$tprv/<0;1>/*)"
        val payload = F.BIP49_SETTINGS_DESCRIPTOR + "\n" + withChecksum(body)
        val result = DescriptorImportParser.parse(payload, true)
        assertEquals(DescriptorImport.Refused(DescriptorRefusal.PRIVATE_KEY), result)
        assertFalse(result.toString().contains(tprv))
        // Without a checksum too: the key is never looked at as anything but a refusal.
        assertTrue(DescriptorImportParser.parse(body, true) is DescriptorImport.Refused)
    }

    @Test
    fun `a WIF private key refuses the whole payload`() {
        val wif = ECKey().getPrivateKeyAsWiF(TestNet3Params.get())
        val result = DescriptorImportParser.parse(withChecksum("wpkh($wif)"), true)
        assertEquals(DescriptorImport.Refused(DescriptorRefusal.PRIVATE_KEY), result)
        assertFalse(result.toString().contains(wif))
    }

    @Test
    fun `a bare private key is not a descriptor, so Sweep still sees it`() {
        val wif = ECKey().getPrivateKeyAsWiF(TestNet3Params.get())
        assertNull(DescriptorImportParser.parse(wif, true))
    }

    @Test
    fun `taproot is skipped by name`() {
        val parsed = parsed(F.BIP86_SETTINGS_DESCRIPTOR)
        assertTrue(parsed.accounts.isEmpty())
        assertEquals(listOf(DescriptorSkip(1, DescriptorSkipReason.TAPROOT)), parsed.skipped)
        val tr = parsed(withChecksum("addr(tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c)"))
        assertTrue(tr.accounts.isEmpty())
        assertEquals(DescriptorSkipReason.TAPROOT, tr.skipped.single().reason)
    }

    @Test
    fun `multisig is skipped by name`() {
        val a = F.BIP84_ACCOUNT_XPUB
        val b = F.BIP49_ACCOUNT_XPUB
        for (body in listOf(
            "wsh(sortedmulti(1,[59cf6b58/48h/1h/0h/2h]$a/<0;1>/*,[59cf6b58/48h/1h/0h/2h]$b/<0;1>/*))",
            "sh(wsh(multi(1,$a/0/*,$b/0/*)))",
            "sh(multi(1,$a/0/*,$b/0/*))"
        )) {
            val parsed = parsed(withChecksum(body))
            assertTrue(body, parsed.accounts.isEmpty())
            assertEquals(body, DescriptorSkipReason.MULTISIG, parsed.skipped.single().reason)
        }
    }

    @Test
    fun `hardened, unranged and non-standard derivations are skipped`() {
        val key = F.BIP84_ACCOUNT_XPUB
        val reasons = mapOf(
            "wpkh($key/0h/*)" to DescriptorSkipReason.HARDENED_AFTER_KEY,
            "wpkh($key/0/*h)" to DescriptorSkipReason.HARDENED_AFTER_KEY,
            "wpkh($key)" to DescriptorSkipReason.NOT_RANGED,
            "wpkh($key/2/*)" to DescriptorSkipReason.NONSTANDARD_DERIVATION,
            "wpkh($key/0/0/*)" to DescriptorSkipReason.NONSTANDARD_DERIVATION
        )
        reasons.forEach { (body, reason) ->
            val parsed = parsed(withChecksum(body))
            assertTrue(body, parsed.accounts.isEmpty())
            assertEquals(body, reason, parsed.skipped.single().reason)
        }
    }

    @Test
    fun `an origin purpose that disagrees with the script warns and the script decides`() {
        val body = "pkh([59cf6b58/84h/1h/0h]${F.BIP84_ACCOUNT_XPUB}/<0;1>/*)"
        val account = parsed(withChecksum(body)).accounts.single()
        assertEquals(AddressTypes.BIP44, account.type)
        assertTrue(account.pubKey.startsWith("tpub"))
        assertEquals(DescriptorNote.PURPOSE_MISMATCH, account.notes.single())
    }

    @Test
    fun `a duplicate descriptor in one payload is a named skip`() {
        val parsed = parsed(F.BIP84_SETTINGS_DESCRIPTOR + "\n" + F.BIP84_SETTINGS_DESCRIPTOR)
        assertEquals(1, parsed.accounts.size)
        assertEquals(DescriptorSkipReason.DUPLICATE, parsed.skipped.single().reason)
    }

    // --- networks -----------------------------------------------------------

    @Test
    fun `a mainnet descriptor maps to mainnet keys`() {
        val account = parsed(mainnetDescriptor()).accounts.single()
        assertEquals(false, account.testnet)
        assertTrue(account.pubKey.startsWith("zpub"))
        assertTrue(account.firstReceive!!.startsWith("bc1q"))
        assertEquals(true, parsed(F.BIP84_SETTINGS_DESCRIPTOR).accounts.single().testnet)
    }

    @Test
    fun `mixed networks refuse the payload`() {
        val result = DescriptorImportParser.parse(F.BIP84_SETTINGS_DESCRIPTOR + "\n" + mainnetDescriptor(), true)
        assertEquals(DescriptorImport.Refused(DescriptorRefusal.MIXED_NETWORK), result)
    }

    // --- loose addresses and single keys -------------------------------------

    @Test
    fun `addr and single-key descriptors become loose addresses`() {
        val addr = parsed(withChecksum("addr(${F.BIP84_FIRST_RECEIVE})")).accounts.single()
        assertEquals(AddressTypes.ADDRESS, addr.type)
        assertEquals(F.BIP84_FIRST_RECEIVE, addr.pubKey)
        assertEquals(true, addr.testnet)

        val legacy = parsed(withChecksum("addr(${F.BIP44_FIRST_RECEIVE})")).accounts.single()
        assertEquals(F.BIP44_FIRST_RECEIVE, legacy.pubKey)

        for ((expect, wrap) in listOf(
            bip84 to { k: String -> "wpkh($k)" },
            bip49 to { k: String -> "sh(wpkh($k))" },
            bip44 to { k: String -> "pkh($k)" }
        )) {
            val hex = Hex.toHexString(firstReceiveKey(expect.accountXpub))
            val account = parsed(withChecksum(wrap(hex))).accounts.single()
            assertEquals(AddressTypes.ADDRESS, account.type)
            assertEquals(expect.firstReceive, account.pubKey)
            assertNull(account.testnet)
            assertNull(account.fingerprint)
        }
    }

    // --- Bitcoin Core ------------------------------------------------------

    @Test
    fun `Core listdescriptors imports the trackable accounts and names the taproot skips`() {
        val parsed = parsed(F.CORE_LISTDESCRIPTORS_JSON)
        assertEquals(listOf(AddressTypes.BIP44, AddressTypes.BIP49, AddressTypes.BIP84).sorted(), parsed.accounts.map { it.type }.sorted())
        parsed.accounts.forEach {
            assertEquals(setOf(0, 1), it.chains)
            assertEquals(F.MASTER_FINGERPRINT, it.fingerprint)
            assertTrue(it.notes.isEmpty())
        }
        assertEquals(slip132(bip84), parsed.accounts.first { it.type == AddressTypes.BIP84 }.pubKey)
        assertEquals(2, parsed.skipped.size)
        parsed.skipped.forEach { assertEquals(DescriptorSkipReason.TAPROOT, it.reason) }
    }

    @Test
    fun `other payloads are not descriptors`() {
        listOf(
            F.BIP84_ACCOUNT_XPUB,
            F.BIP84_FIRST_RECEIVE,
            """{"pairing":{"type":"dojo.api"},"external":"x","payload":"y"}""",
            """{"descriptors":[]}""",
            "[1,2,3]",
            "hello world",
            "",
            "ur:crypto-account/abc"
        ).forEach { assertNull(it, DescriptorImportParser.parse(it, true)) }
    }

    // --- UR crypto-output (Sparrow's Show QR) ---------------------------------

    @Test
    fun `Sparrow's Show QR decodes to the same account as the text`() {
        for ((expect, ur, text) in listOf(
            Triple(bip84, F.BIP84_SHOW_QR_UR, F.BIP84_SETTINGS_DESCRIPTOR),
            Triple(bip49, F.BIP49_SHOW_QR_UR, F.BIP49_SETTINGS_DESCRIPTOR),
            Triple(bip44, F.BIP44_SHOW_QR_UR, F.BIP44_SETTINGS_DESCRIPTOR)
        )) {
            val decoder = URDecoder()
            decoder.receivePart(ur)
            val result = decoder.result
            assertEquals(RegistryType.CRYPTO_OUTPUT, result.ur.registryType)
            val output = result.ur.decodeFromRegistry() as CryptoOutput
            val parsed = DescriptorImportParser.fromCryptoOutput(output, true) as DescriptorImport.Parsed
            val account = parsed.accounts.single()
            assertTrue(parsed.skipped.isEmpty())
            assertEquals(expect.type, account.type)
            assertEquals(slip132(expect), account.pubKey)
            assertEquals(F.MASTER_FINGERPRINT, account.fingerprint)
            assertEquals("${expect.purpose}h/1h/0h", account.path)
            assertEquals(expect.firstReceive, account.firstReceive)
            assertEquals(setOf(0, 1), account.chains)
            assertEquals(parsed(text).accounts.single(), account)
        }
    }

    @Test
    fun `a crypto-output with taproot, another script or a private key is not imported`() {
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        val tr = DescriptorImportParser.fromCryptoOutput(CryptoOutput(listOf(ScriptExpression.TAPROOT), hdKey(x, x.pubkey)), true)
        assertEquals(DescriptorSkipReason.TAPROOT, (tr as DescriptorImport.Parsed).skipped.single().reason)
        val combo = DescriptorImportParser.fromCryptoOutput(
            CryptoOutput(listOf(ScriptExpression.COMBO), hdKey(x, x.pubkey)), true
        )
        assertTrue((combo as DescriptorImport.Parsed).accounts.isEmpty())
        assertEquals(DescriptorSkipReason.UNSUPPORTED_SCRIPT, combo.skipped.single().reason)
        val privateKey = ByteArray(33).also { SecureRandom().nextBytes(it); it[0] = 0 }
        for (flag in listOf(true, null)) {
            val priv = DescriptorImportParser.fromCryptoOutput(
                CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), hdKey(x, privateKey, flag)), true
            )
            assertEquals(DescriptorImport.Refused(DescriptorRefusal.PRIVATE_KEY), priv)
        }
        val notOnCurve = ByteArray(33).also { it[0] = 2; it.fill(0xff.toByte(), 1) }
        val bad = DescriptorImportParser.fromCryptoOutput(
            CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), hdKey(x, notOnCurve)), true
        )
        assertEquals(DescriptorSkipReason.INVALID_KEY, (bad as DescriptorImport.Parsed).skipped.single().reason)
    }

    @Test
    fun `a crypto-output with receive-only children and no origin depth`() {
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        val key = CryptoHDKey(
            false, x.pubkey, x.chain,
            CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
            CryptoKeypath(origin(84), Hex.decode(F.MASTER_FINGERPRINT)),
            CryptoKeypath(listOf(IndexPathComponent(0, false), WildcardPathComponent(false)), null),
            ByteBuffer.allocate(4).putInt(x.fingerprint).array()
        )
        val parsed = DescriptorImportParser.fromCryptoOutput(
            CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), key), true
        ) as DescriptorImport.Parsed
        val account = parsed.accounts.single()
        assertEquals(slip132(bip84), account.pubKey)
        assertEquals(setOf(0), account.chains)
        assertEquals(DescriptorNote.RECEIVE_ONLY, account.notes.single())
    }

    // --- helpers -------------------------------------------------------------

    private fun assertAccount(expect: Expect, payload: String, chains: Set<Int>) {
        val parsed = parsed(payload)
        assertTrue(parsed.skipped.toString(), parsed.skipped.isEmpty())
        val account = parsed.accounts.single()
        assertEquals(expect.type, account.type)
        assertEquals(slip132(expect), account.pubKey)
        assertEquals(F.MASTER_FINGERPRINT, account.fingerprint)
        assertEquals("${expect.purpose}h/1h/0h", account.path)
        assertEquals(expect.firstReceive, account.firstReceive)
        assertEquals(chains, account.chains)
        assertEquals(true, account.testnet)
        assertTrue(account.notes.toString(), account.notes.isEmpty())
    }

    private fun parsed(payload: String): DescriptorImport.Parsed {
        val result = DescriptorImportParser.parse(payload, true)
        assertTrue(result.toString(), result is DescriptorImport.Parsed)
        return result as DescriptorImport.Parsed
    }

    private fun skipsOf(payload: String): List<DescriptorSkipReason> = parsed(payload).skipped.map { it.reason }

    private fun withChecksum(body: String) = body + "#" + DescriptorImportParser.checksum(body)

    private fun slip132(expect: Expect): String {
        val x = XPUB(expect.accountXpub).also { it.decode() }
        return XPUB.makeXPUB(expect.version, x.depth, x.fingerprint, x.child, x.chain, x.pubkey)
    }

    private fun mainnetDescriptor(): String {
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        val xpub = XPUB.makeXPUB(XPUB.MAGIC_XPUB, x.depth, x.fingerprint, x.child, x.chain, x.pubkey)
        return withChecksum("wpkh([59cf6b58/84h/0h/0h]$xpub/<0;1>/*)")
    }

    private fun firstReceiveKey(accountXpub: String): ByteArray {
        val x = XPUB(accountXpub).also { it.decode() }
        val account = HDKeyDerivation.createMasterPubKeyFromBytes(x.pubkey, x.chain)
        return derive(account, 0, 0).pubKey
    }

    private fun derive(key: DeterministicKey, vararg path: Int): DeterministicKey =
        path.fold(key) { k, i -> HDKeyDerivation.deriveChildKey(k, ChildNumber(i)) }

    private fun origin(purpose: Int) = listOf(
        IndexPathComponent(purpose, true), IndexPathComponent(1, true), IndexPathComponent(0, true)
    )

    private fun hdKey(x: XPUB, key: ByteArray, privateKey: Boolean? = false) = CryptoHDKey(
        privateKey, key, x.chain,
        CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
        CryptoKeypath(origin(84), Hex.decode(F.MASTER_FINGERPRINT), 3),
        null,
        ByteBuffer.allocate(4).putInt(x.fingerprint).array()
    )
}
