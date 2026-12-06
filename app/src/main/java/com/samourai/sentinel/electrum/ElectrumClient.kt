package com.samourai.sentinel.electrum

import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The server answered a request with a JSON-RPC error. */
class ElectrumRpcException(message: String) : IOException(message)

/** A reply line was longer than the client accepts. */
class ElectrumReplyTooLarge(limit: Int) : IOException("Electrum reply is longer than $limit bytes")

/** The server's answer could not be read as JSON-RPC. */
class ElectrumProtocolException(message: String) : IOException(message)

/** One entry of `blockchain.scripthash.get_history`. Height 0 or below is unconfirmed. */
data class ElectrumHistoryItem(val txHash: String, val height: Int)

/**
 * Electrum protocol client over an already open connection: JSON-RPC 2.0, one
 * request or batch per line, one reply per line.
 *
 * Not thread safe and blocking: call it from one coroutine on an IO
 * dispatcher. [close] closes both streams, which also unblocks a read in
 * progress, so cancelling a scan means closing its client.
 *
 * Every reply line is capped at [maxLineBytes] and parsed through [SafeJson],
 * the same depth, size and value limits as a Dojo reply.
 */
class ElectrumClient(
    input: InputStream,
    private val output: OutputStream,
    private val maxLineBytes: Int = SafeJson.MAX_JSON_BYTES,
) : Closeable {

    private val input = BufferedInputStream(input)
    private var nextId = 0L

    /**
     * `server.version`. Fulcrum and electrs expect it before anything else
     * and close the connection on a protocol they do not speak. Returns the
     * server's software string and the protocol version it agreed to.
     */
    fun serverVersion(clientName: String, protocolVersion: String): List<String> {
        val result = call("server.version", JSONArray().put(clientName).put(protocolVersion))
        val array = result as? JSONArray
            ?: throw ElectrumProtocolException("server.version did not return a list")
        return (0 until array.length()).map { array.optString(it) }
    }

    /** `blockchain.scripthash.get_history` for each of [scriptHashes], in one batch. */
    fun scriptHashHistories(scriptHashes: List<String>): List<List<ElectrumHistoryItem>> =
        batch("blockchain.scripthash.get_history", scriptHashes.map { JSONArray().put(it) })
            .map { parseHistory(it) }

    /** One request. Returns the `result` value: a JSONObject, JSONArray, String, Number, Boolean or null. */
    fun call(method: String, params: JSONArray = JSONArray()): Any? {
        val id = nextId++
        send(request(id, method, params).toString())
        return awaitResults(listOf(id)).getValue(id)
    }

    /** The same [method] once per entry of [paramsList], sent as one batch. Results keep that order. */
    fun batch(method: String, paramsList: List<JSONArray>): List<Any?> {
        if (paramsList.isEmpty()) return emptyList()
        val ids = paramsList.map { nextId++ }
        val requests = JSONArray()
        ids.forEachIndexed { i, id -> requests.put(request(id, method, paramsList[i])) }
        send(requests.toString())
        val results = awaitResults(ids)
        return ids.map { results[it] }
    }

    override fun close() {
        try {
            input.close()
        } catch (_: IOException) {
        }
        try {
            output.close()
        } catch (_: IOException) {
        }
    }

    private fun request(id: Long, method: String, params: JSONArray) =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)

    private fun send(line: String) {
        output.write((line + "\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /**
     * Reads reply lines until every id in [ids] has an answer. A batch may be
     * answered as one array or, by some servers, one object per line, in any
     * order. Notifications (no id) and answers to other ids are skipped.
     */
    private fun awaitResults(ids: List<Long>): Map<Long, Any?> {
        val wanted = ids.toHashSet()
        val results = HashMap<Long, Any?>(ids.size * 2)
        while (results.size < wanted.size) {
            val line = readLine().trim()
            if (line.isEmpty()) continue
            val replies: List<JSONObject> = try {
                if (line.startsWith("[")) {
                    val array = SafeJson.parseArray(line)
                    (0 until array.length()).map {
                        array.optJSONObject(it)
                            ?: throw ElectrumProtocolException("Batch reply holds a non-object")
                    }
                } else {
                    listOf(SafeJson.parseObject(line))
                }
            } catch (e: ElectrumProtocolException) {
                throw e
            } catch (e: Exception) {
                throw ElectrumProtocolException("Reply is not JSON-RPC")
            }
            for (reply in replies) {
                if (!reply.has("id") || reply.isNull("id")) continue
                val id = reply.optLong("id", -1L)
                if (id !in wanted) continue
                val error = reply.opt("error")
                if (error != null && error != JSONObject.NULL) {
                    val message = (error as? JSONObject)?.optString("message")
                        ?.takeIf { it.isNotBlank() }
                        ?: error.toString()
                    throw ElectrumRpcException(message)
                }
                results[id] = reply.opt("result").takeUnless { it == JSONObject.NULL }
            }
        }
        return results
    }

    private fun readLine(): String {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (buffer.size() == 0) throw EOFException("Electrum server closed the connection")
                break
            }
            if (b == '\n'.code) break
            if (buffer.size() >= maxLineBytes) throw ElectrumReplyTooLarge(maxLineBytes)
            buffer.write(b)
        }
        return buffer.toString("UTF-8")
    }

    private fun parseHistory(result: Any?): List<ElectrumHistoryItem> {
        val array = result as? JSONArray
            ?: throw ElectrumProtocolException("get_history did not return a list")
        return (0 until array.length()).map { i ->
            val entry = array.optJSONObject(i)
                ?: throw ElectrumProtocolException("get_history entry is not an object")
            val hash = entry.optString("tx_hash")
            if (!TXID.matches(hash)) throw ElectrumProtocolException("get_history entry has no tx_hash")
            ElectrumHistoryItem(hash.lowercase(), entry.optInt("height", 0))
        }
    }

    private companion object {
        val TXID = Regex("^[0-9a-fA-F]{64}$")
    }
}
