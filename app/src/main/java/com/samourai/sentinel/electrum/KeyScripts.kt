package com.samourai.sentinel.electrum

import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.hd.HD_Address
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.ui.collectionDetails.send.derivedInputScript
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.NetworkParameters

/**
 * Derives, on the phone, the output scripts of one extended public key, so an
 * Electrum server can be asked about each address without ever seeing the key.
 *
 * Uses the same derivation as sending ([derivedInputScript]): P2PKH for BIP44,
 * P2SH-P2WPKH for BIP49, P2WPKH for BIP84.
 */
class KeyScripts(pubKey: String, type: AddressTypes, private val params: NetworkParameters) {

    private val account = HD_Account(params, pubKey, "", 0)
    private val purpose = scanPurpose(pubKey, type)

    /** The output script of the address at [chain] (0 receive, 1 change) and [index]. */
    fun scriptAt(chain: Int, index: Int): ByteArray {
        val address = account.getChain(chain).getAddressAt(index)
        return derivedInputScript(purpose, address.addressString, address.ecKey, params)
            ?: throw IllegalStateException("No script for purpose $purpose")
    }

    /** The address at [chain] and [index], as text. */
    fun addressAt(chain: Int, index: Int): String =
        scriptAddress(purpose, account.getChain(chain).getAddressAt(index), params)

    fun scriptHashAt(chain: Int, index: Int): String = electrumScriptHash(scriptAt(chain, index))

    companion object {
        private const val HARDENED = 2147483648L

        /** Account 2147483646 - Whirlpool post-mix - is BIP84 whatever its recorded type. */
        private const val POSTMIX_CHILD = 2147483646L

        fun scanPurpose(pubKey: String, type: AddressTypes): Int {
            val xpub = XPUB(pubKey)
            xpub.decode()
            if (xpub.child.toLong() + HARDENED == POSTMIX_CHILD) return 84
            return when (type) {
                AddressTypes.BIP44 -> 44
                AddressTypes.BIP49 -> 49
                AddressTypes.BIP84 -> 84
                AddressTypes.ADDRESS -> throw IllegalArgumentException("A loose address has no chains to scan")
            }
        }

        private fun scriptAddress(
            purpose: Int,
            address: HD_Address,
            params: NetworkParameters,
        ): String = when (purpose) {
            49 -> P2SH_P2WPKH(address.ecKey.pubKey, params).addressAsString
            84 -> SegwitAddress(address.ecKey.pubKey, params).bech32AsString
            else -> address.addressString
        }
    }
}
