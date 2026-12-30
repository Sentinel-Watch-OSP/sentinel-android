package com.samourai.sentinel.api

/**
 * A pushtx error that means the node already has this transaction
 * (in the mempool or in a block). Recording its outputs on the
 * recently-paid list is always safe: the worst case is skipping an
 * address the chain already shows as used.
 *
 * Matching is tight on purpose and is limited to the documented
 * Bitcoin Core 25-28 sendrawtransaction replies: the reject-reason
 * tokens txn-already-in-mempool and txn-already-known (whole tokens)
 * and the human-readable phrases "Transaction already in block chain"
 * (and close wording variants) and Core 28+ RPC -27 "Transaction
 * outputs already in utxo set" (word boundaries). A sentence that
 * merely contains "already in mempool" or "already known" is not
 * treated as a duplicate.
 */
internal fun isAlreadyKnownBroadcastMessage(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val m = message.lowercase()
    if (ALREADY_KNOWN_TOKENS.any { hasRejectToken(m, it) }) return true
    return ALREADY_KNOWN_PHRASES.any { hasPhrase(m, it) }
}

/** Hyphenated reject reasons, matched as a whole token. */
private val ALREADY_KNOWN_TOKENS = listOf(
    "txn-already-in-mempool",
    "txn-already-known",
)

/**
 * Human-readable Core replies, including pre-28
 * "Transaction already in block chain" and Core 28+ RPC -27
 * "Transaction outputs already in utxo set".
 */
private val ALREADY_KNOWN_PHRASES = listOf(
    "already in block chain",
    "already in the block chain",
    "already in blockchain",
    "already in the blockchain",
    "already in utxo set",
)

private fun isTokenChar(c: Char): Boolean = c.isLetterOrDigit() || c == '-'

/** True when [token] appears in [message] as a whole reject-reason token. */
private fun hasRejectToken(message: String, token: String): Boolean {
    var start = 0
    while (true) {
        val i = message.indexOf(token, start)
        if (i < 0) return false
        val beforeOk = i == 0 || !isTokenChar(message[i - 1])
        val after = i + token.length
        val afterOk = after == message.length || !isTokenChar(message[after])
        if (beforeOk && afterOk) return true
        start = i + 1
    }
}

/** True when [phrase] appears in [message] with word boundaries on both sides. */
private fun hasPhrase(message: String, phrase: String): Boolean {
    var start = 0
    while (true) {
        val i = message.indexOf(phrase, start)
        if (i < 0) return false
        val beforeOk = i == 0 || !message[i - 1].isLetterOrDigit()
        val after = i + phrase.length
        val afterOk = after == message.length || !message[after].isLetterOrDigit()
        if (beforeOk && afterOk) return true
        start = i + 1
    }
}
