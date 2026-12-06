package com.samourai.sentinel.electrum

import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ElectrumServersTest {

    private val onion = "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.onion"

    @Test
    fun `the user's server wins over the Dojo's`() {
        val choice = chooseElectrumServer("ssl://mine.example:50002", "tcp://$onion:50001")
        assertEquals(ElectrumServerChoice(ElectrumEndpoint("mine.example", 50002, true), ElectrumServerChoice.Source.CUSTOM), choice)
    }

    @Test
    fun `the Dojo's server when the user has none or an unreadable one`() {
        val dojo = ElectrumServerChoice(ElectrumEndpoint(onion, 50001, false), ElectrumServerChoice.Source.DOJO)
        assertEquals(dojo, chooseElectrumServer(null, "tcp://$onion:50001"))
        assertEquals(dojo, chooseElectrumServer("http://nope", "tcp://$onion:50001"))
        assertNull(chooseElectrumServer(null, null))
        assertNull(chooseElectrumServer("", "garbage url"))
    }

    @Test
    fun `reads the indexer from a Dojo services answer`() {
        val body = """{"services":[{"type":"explorer","url":"http://x.onion"},""" +
            """{"type":"indexer","kind":"fulcrum","url":"tcp://$onion:50001"}]}"""
        assertEquals(ElectrumEndpoint(onion, 50001, false), parseDojoIndexer(body))
    }

    @Test
    fun `no indexer in a Dojo services answer`() {
        listOf(
            null, "", "not json", "[]", "{}", """{"services":{}}""", """{"services":[]}""",
            """{"services":[{"type":"indexer","url":"http://bad/path"}]}""",
            """{"services":[{"type":"explorer","url":"tcp://$onion:50001"}]}""",
        ).forEach { assertNull("$it", parseDojoIndexer(it)) }
    }

    @Test
    fun `verdict against the Dojo's next unused indices`() {
        fun result(receive: Int, change: Int) = DeepScanResult(
            ChainScan(0, 0, receive, 0, false), ChainScan(1, 0, change, 0, false), 0
        )
        assertEquals(DeepScanVerdict.NOTHING_FOUND, deepScanVerdict(result(-1, -1), 0, 0))
        assertEquals(DeepScanVerdict.WITHIN_DOJO, deepScanVerdict(result(9, 4), 10, 5))
        assertEquals(DeepScanVerdict.BEYOND_DOJO, deepScanVerdict(result(10, 4), 10, 5))
        assertEquals(DeepScanVerdict.BEYOND_DOJO, deepScanVerdict(result(-1, 5), 10, 5))
        assertEquals(DeepScanVerdict.BEYOND_DOJO, deepScanVerdict(result(0, -1), 0, 0))
    }

    @Test
    fun `labels shorten onions only`() {
        assertEquals("abcdefghij…onion:50002 (TLS)", shortElectrumLabel(ElectrumEndpoint(onion, 50002, true)))
        assertEquals("example.com:50001", shortElectrumLabel(ElectrumEndpoint("example.com", 50001, false)))
    }

    @Test
    fun `genesis headers hash to the published genesis blocks`() {
        assertEquals(GENESIS_MAINNET, genesisHashOfHeader(MAINNET_GENESIS_HEADER))
        assertEquals(GENESIS_TESTNET3, genesisHashOfHeader(TESTNET3_GENESIS_HEADER))
        assertEquals(GENESIS_MAINNET, genesisHashOfHeader(MAINNET_GENESIS_HEADER.uppercase()))
    }

    @Test
    fun `a header that is not 80 bytes of hex is refused`() {
        listOf("", "00", MAINNET_GENESIS_HEADER + "00", "zz" + MAINNET_GENESIS_HEADER.drop(2)).forEach {
            assertThrows(ElectrumProtocolException::class.java) { genesisHashOfHeader(it) }
        }
    }

    @Test
    fun `network check accepts the right chain and refuses the other`() {
        verifyElectrumNetwork(headerClient(MAINNET_GENESIS_HEADER), MainNetParams.get())
        verifyElectrumNetwork(headerClient(TESTNET3_GENESIS_HEADER), TestNet3Params.get())
        assertThrows(ElectrumWrongNetwork::class.java) {
            verifyElectrumNetwork(headerClient(TESTNET3_GENESIS_HEADER), MainNetParams.get())
        }
        assertThrows(ElectrumWrongNetwork::class.java) {
            verifyElectrumNetwork(headerClient(MAINNET_GENESIS_HEADER), TestNet3Params.get())
        }
    }

    @Test
    fun `test networks accept every test chain and never mainnet`() {
        assertEquals(setOf(GENESIS_MAINNET), acceptedGenesis(isMainnet = true))
        assertEquals(
            setOf(GENESIS_TESTNET3, GENESIS_TESTNET4, GENESIS_SIGNET, GENESIS_REGTEST),
            acceptedGenesis(isMainnet = false)
        )
    }

    @Test
    fun `a header reply that is not text is a protocol error`() {
        val client = ElectrumClient(
            ByteArrayInputStream("{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"hex\":\"00\"}}\n".toByteArray()),
            ByteArrayOutputStream(),
        )
        assertThrows(ElectrumProtocolException::class.java) { verifyElectrumNetwork(client, MainNetParams.get()) }
    }

    private fun headerClient(header: String) = ElectrumClient(
        ByteArrayInputStream("{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":\"$header\"}\n".toByteArray()),
        ByteArrayOutputStream(),
    )

    private companion object {
        const val MAINNET_GENESIS_HEADER =
            "0100000000000000000000000000000000000000000000000000000000000000000000003ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a29ab5f49ffff001d1dac2b7c"
        const val TESTNET3_GENESIS_HEADER =
            "0100000000000000000000000000000000000000000000000000000000000000000000003ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4adae5494dffff001d1aa4ae18"
    }
}
