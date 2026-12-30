package com.samourai.sentinel.ui.fragments

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.util.SparrowDescriptorFixtures as F
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.registry.CryptoAccount
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PathComponent
import java.nio.ByteBuffer
import org.bouncycastle.util.encoders.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UR crypto-account network, script and key-material checks. The keys are
 * the throwaway testnet fixture wallet; private key bytes are made up.
 */
class CryptoAccountReviewTest {

    private val signer = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
    private val wpkh = listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH)

    @Test
    fun `a testnet account is refused on mainnet and imported on testnet`() {
        val account = account(hdKey(network = CryptoCoinInfo.Network.TESTNET))
        val onMainnet = cryptoAccountKeys(account, testnet = false)
        assertEquals(URAccountRefusal.WRONG_NETWORK, onMainnet.refusal)
        assertTrue(onMainnet.keys.isEmpty())

        val onTestnet = cryptoAccountKeys(account, testnet = true)
        assertNull(onTestnet.refusal)
        assertEquals(listOf(AddressTypes.BIP84), onTestnet.keys.map { it.type })
        assertTrue(onTestnet.keys.single().xpub.startsWith("vpub"))
    }

    @Test
    fun `a mainnet account is refused on testnet and imported on mainnet`() {
        val account = account(hdKey(network = CryptoCoinInfo.Network.MAINNET))
        val onTestnet = cryptoAccountKeys(account, testnet = true)
        assertEquals(URAccountRefusal.WRONG_NETWORK, onTestnet.refusal)
        assertTrue(onTestnet.keys.isEmpty())

        val onMainnet = cryptoAccountKeys(account, testnet = false)
        assertNull(onMainnet.refusal)
        assertTrue(onMainnet.keys.single().xpub.startsWith("zpub"))

        // No use info means mainnet.
        assertEquals(URAccountRefusal.WRONG_NETWORK, cryptoAccountKeys(account(hdKey(network = null)), testnet = true).refusal)
        assertNull(cryptoAccountKeys(account(hdKey(network = null)), testnet = false).refusal)
        // One key for the other network refuses the whole account.
        val mixed = CryptoAccount(
            Hex.decode(F.MASTER_FINGERPRINT),
            listOf(
                CryptoOutput(wpkh, hdKey(network = CryptoCoinInfo.Network.MAINNET)),
                CryptoOutput(wpkh, hdKey(network = CryptoCoinInfo.Network.TESTNET))
            )
        )
        assertEquals(URAccountRefusal.WRONG_NETWORK, cryptoAccountKeys(mixed, testnet = false).refusal)
    }

    @Test
    fun `a script expression that disagrees with the origin purpose is skipped`() {
        val pkh = cryptoAccountKeys(account(hdKey(), listOf(ScriptExpression.PUBLIC_KEY_HASH)), testnet = true)
        assertTrue(pkh.keys.isEmpty())
        assertEquals(listOf(UR_SKIP_SCRIPT_PURPOSE), pkh.skipped)

        val shWpkh = cryptoAccountKeys(
            account(hdKey(), listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH)),
            testnet = true
        )
        assertEquals(listOf(UR_SKIP_SCRIPT_PURPOSE), shWpkh.skipped)

        val taproot = cryptoAccountKeys(account(hdKey(), listOf(ScriptExpression.TAPROOT)), testnet = true)
        assertTrue(taproot.keys.isEmpty())
        assertEquals(listOf(UR_SKIP_SCRIPT_PURPOSE), taproot.skipped)

        // A matching script, and no script at all, still import.
        assertEquals(1, cryptoAccountKeys(account(hdKey()), testnet = true).keys.size)
        assertEquals(1, cryptoAccountKeys(account(hdKey(), emptyList()), testnet = true).keys.size)

        // A BIP49 purpose with sh(wpkh) imports as BIP49.
        val bip49 = XPUB(F.BIP49_ACCOUNT_XPUB).also { it.decode() }
        val ok = cryptoAccountKeys(
            account(
                hdKey(key = bip49, purpose = 49)
            , listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH)),
            testnet = true
        )
        assertEquals(listOf(AddressTypes.BIP49), ok.keys.map { it.type })
    }

    @Test
    fun `malformed key material is a named skip`() {
        val short = cryptoAccountKeys(account(hdKey(keyBytes = signer.pubkey.copyOf(32))), testnet = true)
        assertTrue(short.keys.isEmpty())
        assertEquals(listOf(UR_SKIP_MALFORMED_KEY), short.skipped)

        val shortChain = cryptoAccountKeys(account(hdKey(chain = signer.chain.copyOf(31))), testnet = true)
        assertEquals(listOf(UR_SKIP_MALFORMED_KEY), shortChain.skipped)

        val notOnCurve = ByteArray(33) { 0x05 }
        val bad = cryptoAccountKeys(account(hdKey(keyBytes = notOnCurve)), testnet = true)
        assertEquals(listOf(UR_SKIP_MALFORMED_KEY), bad.skipped)

        // A malformed key is skipped, and the good one beside it still imports.
        val mixed = CryptoAccount(
            Hex.decode(F.MASTER_FINGERPRINT),
            listOf(CryptoOutput(wpkh, hdKey(keyBytes = notOnCurve)), CryptoOutput(wpkh, hdKey()))
        )
        val decoded = cryptoAccountKeys(mixed, testnet = true)
        assertEquals(1, decoded.keys.size)
        assertEquals(listOf(UR_SKIP_MALFORMED_KEY), decoded.skipped)
    }

    @Test
    fun `private key material refuses the whole account`() {
        val privateBytes = signer.pubkey.copyOf().also { it[0] = 0 }
        for (key in listOf(
            hdKey(keyBytes = privateBytes),
            hdKey(keyBytes = privateBytes, privateFlag = null),
            hdKey(privateFlag = true)
        )) {
            val decoded = cryptoAccountKeys(account(key), testnet = true)
            assertEquals(URAccountRefusal.PRIVATE_KEY, decoded.refusal)
            assertTrue(decoded.keys.isEmpty())
        }
        val beside = CryptoAccount(
            Hex.decode(F.MASTER_FINGERPRINT),
            listOf(CryptoOutput(wpkh, hdKey()), CryptoOutput(wpkh, hdKey(privateFlag = true)))
        )
        assertEquals(URAccountRefusal.PRIVATE_KEY, cryptoAccountKeys(beside, testnet = true).refusal)
    }

    private fun account(key: CryptoHDKey, exprs: List<ScriptExpression> = wpkh) =
        CryptoAccount(Hex.decode(F.MASTER_FINGERPRINT), listOf(CryptoOutput(exprs, key)))

    private fun hdKey(
        network: CryptoCoinInfo.Network? = CryptoCoinInfo.Network.TESTNET,
        exprs: List<ScriptExpression> = wpkh,
        purpose: Int = 84,
        key: XPUB = signer,
        keyBytes: ByteArray = key.pubkey,
        chain: ByteArray = key.chain,
        privateFlag: Boolean? = false
    ): CryptoHDKey {
        val path: List<PathComponent> = listOf(
            IndexPathComponent(purpose, true), IndexPathComponent(1, true), IndexPathComponent(0, true)
        )
        return CryptoHDKey(
            privateFlag, keyBytes, chain,
            network?.let { CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, it) },
            CryptoKeypath(path, Hex.decode(F.MASTER_FINGERPRINT), 3),
            null,
            ByteBuffer.allocate(4).putInt(key.fingerprint).array()
        )
    }
}
