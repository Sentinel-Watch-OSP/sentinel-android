package com.samourai.sentinel.electrum

import java.security.MessageDigest

/**
 * The Electrum protocol's name for an output script: the SHA-256 of the
 * script, byte order reversed, as lowercase hex. Servers index history by it
 * instead of by address, so the same lookup works for every script type.
 */
fun electrumScriptHash(script: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(script)
    digest.reverse()
    return digest.joinToString("") { "%02x".format(it) }
}
