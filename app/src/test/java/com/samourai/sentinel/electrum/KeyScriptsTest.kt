package com.samourai.sentinel.electrum

import com.samourai.sentinel.data.AddressTypes
import org.bitcoinj.params.MainNetParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Published vectors for the "abandon abandon ... about" test mnemonic, account 0:
 * BIP44, BIP49 and BIP84.
 */
class KeyScriptsTest {

    private val params = MainNetParams.get()

    private val xpub =
        "xpub6BosfCnifzxcFwrSzQiqu2DBVTshkCXacvNsWGYJVVhhawA7d4R5WSWGFNbi8Aw6ZRc1brxMyWMzG3DSSSSoekkudhUd9yLb6qx39T9nMdj"
    private val ypub =
        "ypub6Ww3ibxVfGzLrAH1PNcjyAWenMTbbAosGNB6VvmSEgytSER9azLDWCxoJwW7Ke7icmizBMXrzBx9979FfaHxHcrArf3zbeJJJUZPf663zsP"
    private val zpub =
        "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"

    @Test
    fun `BIP84 addresses and script`() {
        val keys = KeyScripts(zpub, AddressTypes.BIP84, params)
        assertEquals("bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu", keys.addressAt(0, 0))
        assertEquals("bc1qnjg0jd8228aq7egyzacy8cys3knf9xvrerkf9g", keys.addressAt(0, 1))
        assertEquals("bc1q8c6fshw2dlwun7ekn9qwf37cu2rn755upcp6el", keys.addressAt(1, 0))
        assertEquals("0014c0cebcd6c3d3ca8c75dc5ec62ebe55330ef910e2", keys.scriptAt(0, 0).toHex())
        assertEquals("6e4f16236139f15046b38f399a683fb2aa8edf5fd128b3e5db017fb0ac74078a", keys.scriptHashAt(0, 0))
    }

    @Test
    fun `BIP49 address and script form`() {
        val keys = KeyScripts(ypub, AddressTypes.BIP49, params)
        assertEquals("37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf", keys.addressAt(0, 0))
        val script = keys.scriptAt(0, 0).toHex()
        assertEquals(46, script.length)
        assertEquals("a914", script.take(4))
        assertEquals("87", script.takeLast(2))
    }

    @Test
    fun `BIP44 address and script form`() {
        val keys = KeyScripts(xpub, AddressTypes.BIP44, params)
        assertEquals("1LqBGSKuX5yYUonjxT5qGfpUsXKYYWeabA", keys.addressAt(0, 0))
        val script = keys.scriptAt(0, 0).toHex()
        assertEquals("76a914", script.take(6))
        assertEquals("88ac", script.takeLast(4))
    }

    @Test
    fun `script hash is the hash of the script`() {
        val keys = KeyScripts(zpub, AddressTypes.BIP84, params)
        assertEquals(electrumScriptHash(keys.scriptAt(1, 7)), keys.scriptHashAt(1, 7))
    }

    @Test
    fun `purpose follows the recorded type`() {
        assertEquals(44, KeyScripts.scanPurpose(xpub, AddressTypes.BIP44))
        assertEquals(49, KeyScripts.scanPurpose(ypub, AddressTypes.BIP49))
        assertEquals(84, KeyScripts.scanPurpose(zpub, AddressTypes.BIP84))
    }

    @Test
    fun `a loose address has no chains`() {
        assertThrows(IllegalArgumentException::class.java) { KeyScripts.scanPurpose(zpub, AddressTypes.ADDRESS) }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
