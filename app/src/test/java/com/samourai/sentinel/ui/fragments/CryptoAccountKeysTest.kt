package com.samourai.sentinel.ui.fragments

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.util.SparrowDescriptorFixtures
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.URDecoder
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
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * UR crypto-account import. Three problems, each failing here before the
 * fix: an origin with no depth was unboxed into an Int (NPE), the parent
 * fingerprint was dropped whenever the origin carried no source
 * fingerprint, and a source fingerprint with no parent fingerprint
 * wrapped a null array (NPE). Pinned with the BCR-2020-015 test vector
 * (hummingbird's CryptoAccountTest) and a throwaway testnet account.
 */
class CryptoAccountKeysTest {

    @Test
    fun `the BCR crypto-account vector, whose origins carry no depth, decodes`() {
        val account = decode(BCR_ACCOUNT_UR)
        account.outputDescriptors.forEach { assertEquals(null, it.hdKey.origin.depth) }

        val decoded = cryptoAccountKeys(account, testnet = false)

        assertEquals(
            listOf(AddressTypes.BIP44, AddressTypes.BIP49, AddressTypes.BIP84),
            decoded.keys.map { it.type }
        )
        decoded.keys.forEach { key ->
            val xpub = XPUB(key.xpub)
            xpub.decode()
            assertEquals(3, xpub.depth.toInt())
        }
    }

    @Test
    fun `the parent fingerprint is kept when the origin has no source fingerprint`() {
        val account = decode(BCR_ACCOUNT_UR)
        val decoded = cryptoAccountKeys(account, testnet = false)

        decoded.keys.forEachIndexed { i, key ->
            val hdKey = account.outputDescriptors.first { output ->
                urAccountType(urPurposeFromPath(output.hdKey.origin.path)) == key.type
            }.hdKey
            assertEquals(null, hdKey.origin.sourceFingerprint)
            assertNotNull(hdKey.parentFingerprint)
            val xpub = XPUB(key.xpub)
            xpub.decode()
            assertEquals("key $i", ByteBuffer.wrap(hdKey.parentFingerprint).int, xpub.fingerprint)
        }
    }

    @Test
    fun `an account key without a source fingerprint matches the signer's own xpub`() {
        val signer = XPUB(SparrowDescriptorFixtures.BIP84_ACCOUNT_XPUB)
        signer.decode()
        val expected = XPUB.makeXPUB(
            XPUB.MAGIC_VPUB, signer.depth, signer.fingerprint, signer.child, signer.chain, signer.pubkey
        )
        val account = CryptoAccount(
            Hex.decode(SparrowDescriptorFixtures.MASTER_FINGERPRINT),
            listOf(
                CryptoOutput(
                    listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH),
                    hdKey(signer, sourceFingerprint = null, depth = 3)
                )
            )
        )

        val decoded = cryptoAccountKeys(account, testnet = true)

        assertEquals(listOf(expected), decoded.keys.map { it.xpub })
        // The duplicate check compares key strings, so the same account
        // pasted as an xpub earlier has to be recognised.
        val collection = PubKeyCollection(
            pubs = arrayListOf(PubKeyModel(pubKey = expected, label = "Pasted", type = AddressTypes.BIP84))
        )
        assertNotNull(collection.getPubKey(decoded.keys.single().xpub))
    }

    @Test
    fun `a source fingerprint without a parent fingerprint does not throw`() {
        val signer = XPUB(SparrowDescriptorFixtures.BIP84_ACCOUNT_XPUB)
        signer.decode()
        val key = CryptoHDKey(
            false, signer.pubkey, signer.chain,
            CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
            CryptoKeypath(path(), Hex.decode(SparrowDescriptorFixtures.MASTER_FINGERPRINT), 3),
            null,
            null
        )
        val account = CryptoAccount(
            Hex.decode(SparrowDescriptorFixtures.MASTER_FINGERPRINT),
            listOf(CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), key))
        )

        val decoded = cryptoAccountKeys(account, testnet = true)

        val xpub = XPUB(decoded.keys.single().xpub)
        xpub.decode()
        assertEquals(0, xpub.fingerprint)
        assertEquals(3, xpub.depth.toInt())
    }

    private fun hdKey(signer: XPUB, sourceFingerprint: ByteArray?, depth: Int?): CryptoHDKey =
        CryptoHDKey(
            false, signer.pubkey, signer.chain,
            CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.TESTNET),
            CryptoKeypath(path(), sourceFingerprint, depth),
            null,
            ByteBuffer.allocate(4).putInt(signer.fingerprint).array()
        )

    private fun path(): List<PathComponent> = listOf(
        IndexPathComponent(84, true),
        IndexPathComponent(1, true),
        IndexPathComponent(0, true)
    )

    private fun decode(ur: String): CryptoAccount {
        val decoder = URDecoder()
        decoder.receivePart(ur)
        return decoder.result.ur.decodeFromRegistry() as CryptoAccount
    }

    private companion object {
        // hummingbird CryptoAccountTest / BCR-2020-015 crypto-account vector.
        const val BCR_ACCOUNT_UR = "ur:crypto-account/oeadcyemrewytyaolttaadeetaadmutaaddloxaxhdclaxwmfmdeiamecsdsemgtvsjzcncygrkowtrontzschgezokstswkkscfmklrtauteyaahdcxiehfonurdppfyntapejpproypegrdawkgmaewejlsfdtsrfybdehcaflmtrlbdhpamtaaddyoyadlncsdwykaeykaeykaycynlytsnyltaadeetaadmhtaadmwtaaddloxaxhdclaostvelfemdyynwydwyaievosrgmambklovabdgypdglldvespsthysadamhpmjeinaahdcxntdllnaaeykoytdacygegwhgjsiyonpywmcmrpwphsvodsrerozsbyaxluzcoxdpamtaaddyoyadlncsehykaeykaeykaycypdbskeuytaadeetaadmwtaaddloxaxhdclaxzcfxeegdrpmogrgwkbzctlttweadkiengrwlhtprremouoluutqdpfbncedkynfhaahdcxjpwevdeogthttkmeswzcolcpsaahcfnshkhtehytclmnteatmoteadtlwynnftloamtaaddyoyadlncsghykaeykaeykaycybthlvytstaadeetaadmhtaaddloxaxhdclaxhhsnhdrpftdwuocntilydibehnecmovdfekpjkclcslasbhkpawsaddmcmmnahnyaahdcxlotedtndfymyltclhlmtpfsadscnhtztaolbnnkistaedegwfmmedreetnwmcycnamtaaddyoyadlfcsdpykaycyemrewytytaadeetaadmhtaadmetaaddloxaxhdclaxdwkswmztpytnswtsecnblfbayajkdldeclqzzolrsnhljedsgminetytbnahatbyaahdcxkkguwsvyimjkvwteytwztyswvendtpmncpasfrrylprnhtkblndrgrmkoyjtbkrpamtaaddyoyadlocsdyykaeykaeykadykaycyhkrpnddrtaadeetaadmetaaddloxaxhdclaohnhffmvsbndslrfgclpfjejyatbdpebacnzokotofxntaoemvskpaowmryfnotfgaahdcxdlnbvecentssfsssgylnhkrstoytecrdlyadrekirfaybglahltalsrfcaeerobwamtaaddyoyadlocsdyykaeykaeykaoykaycyhkrpnddrtaadeetaadnltaaddloxaxhdclaorkrhkeytwsoykorletwstbwycagtbsotmeptjkesgwrfcmveskvdmngujzttgtdpaahdcxgrfgmuvyylmwcxjtttechplslgoegagaptdniatidmhdmebdwfryfsnsdkcplyvaamtaaddyoyadlncshfykaeykaeykaycytostatbnfpghsgbd"
    }
}
