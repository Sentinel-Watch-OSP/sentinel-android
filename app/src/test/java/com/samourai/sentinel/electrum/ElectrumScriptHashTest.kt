package com.samourai.sentinel.electrum

import org.junit.Assert.assertEquals
import org.junit.Test

class ElectrumScriptHashTest {

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** The example in the Electrum protocol documentation (P2PKH of 1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa). */
    @Test
    fun `protocol documentation example`() {
        assertEquals(
            "8b01df4e368ea28f8dc0423bcf7a4923e3a12d307c875e47a0cfbf90b5c39161",
            electrumScriptHash(hex("76a91462e907b15cbf27d5425399ebf6f0fb50ebb88f1888ac"))
        )
    }

    @Test
    fun `p2wpkh of the BIP84 first receive address`() {
        assertEquals(
            "6e4f16236139f15046b38f399a683fb2aa8edf5fd128b3e5db017fb0ac74078a",
            electrumScriptHash(hex("0014c0cebcd6c3d3ca8c75dc5ec62ebe55330ef910e2"))
        )
    }
}
