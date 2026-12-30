package com.samourai.sentinel.util

import android.content.Context
import androidx.annotation.StringRes
import com.samourai.sentinel.R
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.wallet.segwit.bech32.Bech32Segwit
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PairPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.WildcardPathComponent
import java.nio.ByteBuffer
import org.bitcoinj.core.Address
import org.bitcoinj.core.Base58
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Utils
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bouncycastle.util.encoders.Hex
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One watch-only account (or loose address) a descriptor payload carries.
 *
 * [pubKey] is the account key with the SLIP-132 version bytes Sentinel
 * stores (tpub/xpub for BIP44, upub/ypub for BIP49, vpub/zpub for
 * BIP84), or the address for [AddressTypes.ADDRESS]. [fingerprint] and
 * [path] come from the key origin and are null when the descriptor has
 * none. [testnet] is null for a raw public key, which has no network of
 * its own. [chains] are the BIP32 chains the descriptor listed: 0 for
 * receive, 1 for change.
 */
internal data class DescriptorAccount(
    val type: AddressTypes,
    val pubKey: String,
    val fingerprint: String?,
    val path: String?,
    val testnet: Boolean?,
    val firstReceive: String?,
    val chains: Set<Int>,
    val notes: List<DescriptorNote>
)

/**
 * Why a descriptor was skipped. The confirm screen shows only these
 * fixed strings, never text from the payload.
 */
internal enum class DescriptorSkipReason(@StringRes val text: Int) {
    MISSING_CHECKSUM(R.string.descriptor_skip_missing_checksum),
    BAD_CHARACTER(R.string.descriptor_skip_bad_character),
    CHECKSUM_MISMATCH(R.string.descriptor_skip_checksum_mismatch),
    TOO_LONG(R.string.descriptor_skip_too_long),
    TOO_DEEP(R.string.descriptor_skip_too_deep),
    MALFORMED(R.string.descriptor_skip_malformed),
    UNSUPPORTED_SCRIPT(R.string.descriptor_skip_unsupported_script),
    MULTISIG(R.string.descriptor_skip_multisig),
    TAPROOT(R.string.descriptor_skip_taproot),
    SILENT_PAYMENTS(R.string.descriptor_skip_silent_payments),
    INVALID_KEY(R.string.descriptor_skip_invalid_key),
    UNCOMPRESSED_KEY(R.string.descriptor_skip_uncompressed_key),
    UNRECOGNIZED_KEY(R.string.descriptor_skip_unrecognized_key),
    NEEDS_KEY_AND_CHAIN_CODE(R.string.descriptor_skip_needs_key_and_chain_code),
    NOT_RANGED(R.string.descriptor_skip_not_ranged),
    HARDENED_AFTER_KEY(R.string.descriptor_skip_hardened_after_key),
    NONSTANDARD_DERIVATION(R.string.descriptor_skip_nonstandard_derivation),
    MALFORMED_ORIGIN(R.string.descriptor_skip_malformed_origin),
    ORIGIN_MISMATCH(R.string.descriptor_skip_origin_mismatch),
    CONFLICTING_ORIGIN(R.string.descriptor_skip_conflicting_origin),
    DUPLICATE(R.string.descriptor_skip_duplicate),
    INVALID_ADDRESS(R.string.descriptor_skip_invalid_address),
    MIXED_CASE_ADDRESS(R.string.descriptor_skip_mixed_case_address),
    REGTEST_ADDRESS(R.string.descriptor_skip_regtest_address),
    UNSUPPORTED_WITNESS_VERSION(R.string.descriptor_skip_witness_version)
}

/** A skipped descriptor: its 1-based position in the payload and why. */
internal data class DescriptorSkip(val position: Int, val reason: DescriptorSkipReason)

/** Why nothing in a payload was imported. */
internal enum class DescriptorRefusal(@StringRes val text: Int) {
    PRIVATE_KEY(R.string.descriptor_refused_private_key),
    MIXED_NETWORK(R.string.descriptor_refused_mixed_network),
    TOO_MANY(R.string.descriptor_refused_too_many),
    TOO_LARGE(R.string.descriptor_refused_too_large),
    CONFLICTING_ORIGIN(R.string.descriptor_refused_conflicting_origin)
}

/** A note shown with an imported account. */
internal enum class DescriptorNote(@StringRes val text: Int) {
    RECEIVE_ONLY(R.string.descriptor_note_receive_only),
    CHANGE_ONLY(R.string.descriptor_note_change_only),
    PURPOSE_MISMATCH(R.string.descriptor_note_purpose_mismatch)
}

/**
 * What to do when one key shows up with two different key origins.
 * Neither origin can be trusted over the other, so they are never merged.
 */
internal enum class OriginConflictPolicy {
    /** Skip every descriptor that carries the key and import the rest. */
    SKIP_DESCRIPTORS,

    /** Refuse the whole payload. */
    REFUSE_PAYLOAD
}

internal sealed class DescriptorImport {
    /** What can be imported, and every descriptor that can't, with its reason. */
    data class Parsed(
        val accounts: List<DescriptorAccount>,
        val skipped: List<DescriptorSkip>,
        /**
         * Every network the payload names, true for testnet, whether or not
         * the descriptor naming it could be imported. A skipped taproot
         * descriptor still says which network its key is for.
         */
        val networks: Set<Boolean> = accounts.mapNotNull { it.testnet }.toSet()
    ) : DescriptorImport()

    /** Nothing in the payload is imported, for [reason]. */
    data class Refused(val reason: DescriptorRefusal) : DescriptorImport()
}

/**
 * #617: BIP380 output descriptors on the add-key door.
 *
 * Text descriptors need a valid checksum. The functions Sentinel can
 * track are wpkh (BIP84), sh(wpkh) (BIP49) and pkh (BIP44) over an
 * account key ranged over both chains (<0;1>), receive (0) or change (1)
 * with a final wildcard, plus a non-taproot
 * addr() or a single public key, which become loose addresses. Taproot,
 * multisig and other scripts are named skips. Private keys anywhere in
 * the payload refuse all of it.
 */
internal object DescriptorImportParser {

    const val MAX_DESCRIPTORS = 64

    /** The longest payload, in characters, read as descriptors. */
    const val MAX_PAYLOAD_LENGTH = 64 * 1024

    /** The longest single descriptor, in characters. */
    const val MAX_DESCRIPTOR_LENGTH = 4096

    /** The deepest nesting of script expressions in one descriptor. */
    const val MAX_NESTING = 8

    /** The most script expressions ('(') across the whole payload. */
    const val MAX_PAYLOAD_NESTING = MAX_DESCRIPTORS * 4

    /** What a key with two different origins does to the payload. Switch to REFUSE_PAYLOAD to refuse it all. */
    val ORIGIN_CONFLICT_POLICY = OriginConflictPolicy.SKIP_DESCRIPTORS

    private val FUNCTION_START = Regex(
        "^(sh|wsh|pk|pkh|wpkh|combo|multi|sortedmulti|multi_a|sortedmulti_a|tr|rawtr|addr|raw|sp|musig)\\("
    )
    private const val B58 = "1-9A-HJ-NP-Za-km-z"
    private val EXTENDED_PRIVATE = Regex("[xtyzuvXTYZUV]prv[$B58]{20,}")
    private val B58_RUN = Regex("[$B58]+")
    private val HEX_RUN = Regex("[0-9a-fA-F]+")
    private val BECH32_RUN = Regex("[0-9A-Za-z]+")

    /** Lengths, in characters, of a Base58 extended public key and of a Base58 address. */
    private val EXTENDED_KEY_LENGTH = 111..112
    private val ADDRESS_LENGTH = 26..35
    private val COMPRESSED_HEX = Regex("^0[23][0-9a-fA-F]{64}$")
    private val UNCOMPRESSED_HEX = Regex("^04[0-9a-fA-F]{128}$")

    /** Every private extended-key version Sentinel knows (xprv/tprv, yprv/uprv, zprv/vprv, Yprv/Uprv, Zprv/Vprv). */
    private val PRIVATE_VERSIONS = setOf(
        0x0488ADE4, 0x04358394, 0x049D7878, 0x044A4E28, 0x04B2430C, 0x045F18BC,
        0x0295B005, 0x024285B5, 0x02AA7A99, 0x02575048
    )

    /**
     * The payload's descriptors, or null when [text] is not a descriptor
     * payload at all (a bare key, an address, pairing JSON, anything
     * else), so the existing arms see it unchanged.
     */
    fun parse(text: String, appTestnet: Boolean): DescriptorImport? {
        val trimmed = text.trim()
        val decoded = candidates(trimmed) ?: return null
        // The private-key check runs on the raw text and on every decoded
        // string (JSON unescaped, wrapped lines joined), so an escape or a
        // line break can't hide a key from it.
        if (containsPrivateKey(trimmed) || decoded.scanned.any { containsPrivateKey(it) }) {
            return DescriptorImport.Refused(DescriptorRefusal.PRIVATE_KEY)
        }
        val candidates = decoded.descriptors
        if (trimmed.length > MAX_PAYLOAD_LENGTH) return DescriptorImport.Refused(DescriptorRefusal.TOO_LARGE)
        if (candidates.size > MAX_DESCRIPTORS) return DescriptorImport.Refused(DescriptorRefusal.TOO_MANY)
        var opens = 0
        for (candidate in candidates) for (ch in candidate) if (ch == '(') opens++
        if (opens > MAX_PAYLOAD_NESTING) return DescriptorImport.Refused(DescriptorRefusal.TOO_LARGE)

        val items = ArrayList<Pair<Int, Partial>>()
        val seenBodies = HashSet<String>()
        val skipped = ArrayList<DescriptorSkip>()
        val networks = HashSet<Boolean>()
        candidates.forEachIndexed { index, candidate ->
            val position = index + 1
            when (val one = parseOne(candidate, appTestnet)) {
                is One.Skip -> {
                    skipped.add(DescriptorSkip(position, one.reason))
                    networks.addAll(one.networks)
                }
                is One.Item -> {
                    if (!seenBodies.add(one.body)) skipped.add(DescriptorSkip(position, DescriptorSkipReason.DUPLICATE))
                    else {
                        items.add(position to one.partial)
                        one.partial.testnet?.let { networks.add(it) }
                    }
                }
            }
        }

        // One network per payload, skipped descriptors included.
        if (networks.size > 1) {
            return DescriptorImport.Refused(DescriptorRefusal.MIXED_NETWORK)
        }
        val conflicted = conflictingKeys(items.map { it.second })
        if (conflicted.isNotEmpty() && ORIGIN_CONFLICT_POLICY == OriginConflictPolicy.REFUSE_PAYLOAD) {
            return DescriptorImport.Refused(DescriptorRefusal.CONFLICTING_ORIGIN)
        }
        val merged = LinkedHashMap<Pair<AddressTypes, String>, Partial>()
        for ((position, partial) in items) {
            if (partial.material != null && partial.material in conflicted) {
                skipped.add(DescriptorSkip(position, DescriptorSkipReason.CONFLICTING_ORIGIN))
                continue
            }
            val key = partial.type to partial.pubKey
            val existing = merged[key]
            merged[key] = existing?.mergeWith(partial) ?: partial
        }
        skipped.sortBy { it.position }
        val accounts = merged.values.map { it.toAccount() }
        return DescriptorImport.Parsed(accounts, skipped, networks)
    }

    /**
     * The networks a checksummed descriptor names, read from its extended
     * keys and addresses whether or not its script can be imported. Only a
     * descriptor whose checksum matches is read, so damaged text can't
     * claim a network. Raw public keys carry no network.
     */
    private fun networksOf(candidate: String): Set<Boolean> {
        if (candidate.length > MAX_PAYLOAD_LENGTH) return emptySet()
        val hash = candidate.lastIndexOf('#')
        if (hash < 0) return emptySet()
        val body = candidate.substring(0, hash)
        val expected = checksum(body) ?: return emptySet()
        if (candidate.length - hash - 1 != expected.length ||
            !candidate.regionMatches(hash + 1, expected, 0, expected.length)
        ) {
            return emptySet()
        }
        val found = HashSet<Boolean>()
        for (run in B58_RUN.findAll(body)) {
            // Only runs that could be an extended key or a Base58 address
            // are decoded: Base58 decoding is quadratic in the run's length.
            val length = run.value.length
            if (length !in EXTENDED_KEY_LENGTH && length !in ADDRESS_LENGTH) continue
            val raw = try {
                Base58.decodeChecked(run.value)
            } catch (_: Exception) {
                continue
            }
            when (raw.size) {
                78 -> when (ByteBuffer.wrap(raw).int) {
                    XPUB.MAGIC_XPUB, XPUB.MAGIC_YPUB, XPUB.MAGIC_ZPUB -> found.add(false)
                    XPUB.MAGIC_TPUB, XPUB.MAGIC_UPUB, XPUB.MAGIC_VPUB -> found.add(true)
                }
                21 -> when (raw[0].toInt() and 0xff) {
                    0x00, 0x05 -> found.add(false)
                    0x6f, 0xc4 -> found.add(true)
                }
            }
        }
        for (run in BECH32_RUN.findAll(body)) {
            val lower = run.value.lowercase()
            when {
                lower.startsWith("bcrt1") -> {}
                lower.startsWith("tb1") -> found.add(true)
                lower.startsWith("bc1") -> found.add(false)
            }
        }
        return found
    }

    /**
     * The key material (chain code and public key) that shows up with
     * more than one key origin. Such a key is never merged, and no
     * origin wins over another.
     */
    private fun conflictingKeys(partials: List<Partial>): Set<String> {
        val origins = HashMap<String, MutableSet<Pair<String, String?>>>()
        for (p in partials) {
            val material = p.material ?: continue
            val fingerprint = p.fingerprint ?: continue
            origins.getOrPut(material) { HashSet() }.add(fingerprint to p.path)
        }
        return origins.filterValues { it.size > 1 }.keys
    }

    /**
     * True when the payload carries a key for the other network. Runs
     * whether or not the wallet's network has been established yet.
     */
    fun wrongNetwork(parsed: DescriptorImport.Parsed, appTestnet: Boolean): Boolean =
        parsed.networks.any { it != appTestnet } ||
            parsed.accounts.any { it.testnet != null && it.testnet != appTestnet }

    /** The BIP380 checksum of [body], or null if [body] has a character outside the input charset. */
    fun checksum(body: String): String? {
        var c = 1L
        var cls = 0
        var clsCount = 0
        for (ch in body) {
            val pos = INPUT_CHARSET.indexOf(ch)
            if (pos == -1) return null
            c = polymod(c, pos and 31)
            cls = cls * 3 + (pos shr 5)
            if (++clsCount == 3) {
                c = polymod(c, cls)
                cls = 0
                clsCount = 0
            }
        }
        if (clsCount > 0) c = polymod(c, cls)
        repeat(8) { c = polymod(c, 0) }
        c = c xor 1L
        val out = StringBuilder()
        for (j in 0 until 8) out.append(CHECKSUM_CHARSET[((c ushr (5 * (7 - j))) and 31L).toInt()])
        return out.toString()
    }

    private const val INPUT_CHARSET =
        "0123456789()[],'/*abcdefgh@:$%{}" +
            "IJKLMNOPQRSTUVWXYZ&+-.;<=>?!^_|~" +
            "ijklmnopqrstuvwxyzABCDEFGH`#\"\\ "
    private const val CHECKSUM_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GENERATOR = longArrayOf(0xf5dee51989L, 0xa9fdca3312L, 0x1bab10e32dL, 0x3706b1677aL, 0x644d626ffdL)

    private fun polymod(c: Long, value: Int): Long {
        val c0 = c ushr 35
        var r = ((c and 0x7ffffffffL) shl 5) xor value.toLong()
        for (i in 0 until 5) {
            if (((c0 ushr i) and 1L) != 0L) r = r xor GENERATOR[i]
        }
        return r
    }

    /** The descriptors a payload carries, and every decoded string the private-key check reads. */
    private class Candidates(val descriptors: List<String>, val scanned: List<String>)

    /**
     * Descriptor strings out of plain text (Sparrow's paste or .txt
     * export: '#' comment lines skipped, a descriptor wrapped across
     * lines joined) or JSON (Bitcoin Core listdescriptors, or an array of
     * strings or {"desc": ...} objects).
     */
    private fun candidates(text: String): Candidates? {
        if (text.isEmpty()) return null
        if (text.startsWith("{") || text.startsWith("[")) return jsonCandidates(text)
        val out = ArrayList<StringBuilder>()
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            for (token in line.split(Regex("\\s+"))) {
                if (FUNCTION_START.containsMatchIn(token)) out.add(StringBuilder(token))
                else if (out.isEmpty()) return null
                else out.last().append(token)
            }
        }
        val descriptors = out.map { it.toString() }
        if (descriptors.isEmpty()) return null
        return Candidates(descriptors, descriptors)
    }

    private fun jsonCandidates(text: String): Candidates? {
        val root: Any
        val array: JSONArray
        try {
            if (text.startsWith("{")) {
                val obj = SafeJson.parseObject(text, JsonSource.LOCAL)
                root = obj
                array = obj.optJSONArray("descriptors") ?: return null
            } else {
                array = SafeJson.parseArray(text, JsonSource.LOCAL)
                root = array
            }
        } catch (_: JSONException) {
            return null
        }
        val out = ArrayList<String>()
        for (i in 0 until array.length()) {
            when (val entry = array.opt(i)) {
                is String -> out.add(entry.trim())
                is JSONObject -> entry.optString("desc", "").trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
        }
        if (out.isEmpty() || out.none { FUNCTION_START.containsMatchIn(it) }) return null
        return Candidates(out, jsonStrings(root))
    }

    /** Every string in a parsed JSON document, keys included. SafeJson already capped its depth. */
    private fun jsonStrings(root: Any): List<String> {
        val out = ArrayList<String>()
        val stack = ArrayDeque<Any>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val node = stack.removeLast()) {
                is String -> out.add(node)
                is JSONObject -> node.keys().forEach { key ->
                    out.add(key)
                    node.opt(key)?.let { stack.addLast(it) }
                }
                is JSONArray -> for (i in 0 until node.length()) node.opt(i)?.let { stack.addLast(it) }
            }
        }
        return out
    }

    /**
     * Any private key in [text]: an extended private key by prefix, by
     * version bytes or by a 0x00 key byte (a private key relabelled with
     * public version bytes), a WIF, or 64 hex digits.
     */
    internal fun containsPrivateKey(text: String): Boolean {
        if (EXTENDED_PRIVATE.containsMatchIn(text)) return true
        for (run in B58_RUN.findAll(text)) {
            val length = run.value.length
            if ((length == 51 || length == 52) && isWif(run.value)) return true
            if (length in 100..120 && isPrivateExtendedKey(run.value)) return true
        }
        return HEX_RUN.findAll(text).any { it.value.length == 64 }
    }

    private fun isPrivateExtendedKey(token: String): Boolean {
        val raw = try {
            Base58.decodeChecked(token)
        } catch (_: Exception) {
            return false
        }
        if (raw.size != 78) return false
        return ByteBuffer.wrap(raw).int in PRIVATE_VERSIONS || raw[45] == 0.toByte()
    }

    private fun isWif(token: String): Boolean = try {
        val bytes = Base58.decodeChecked(token)
        (bytes.size == 33 || (bytes.size == 34 && bytes[33] == 0x01.toByte())) &&
            (bytes[0] == 0x80.toByte() || bytes[0] == 0xef.toByte())
    } catch (_: Exception) {
        false
    }

    private sealed class One {
        class Skip(val reason: DescriptorSkipReason, val networks: Set<Boolean> = emptySet()) : One()
        class Item(val body: String, val partial: Partial) : One()
    }

    /**
     * The length first, then the checksum, then the nesting depth, all
     * in linear time, before anything reads the script.
     */
    private fun parseOne(candidate: String, appTestnet: Boolean): One {
        if (candidate.length > MAX_DESCRIPTOR_LENGTH) {
            // Already too long to import: skip it without reading its network.
            return One.Skip(DescriptorSkipReason.TOO_LONG)
        }
        val hash = candidate.lastIndexOf('#')
        if (hash < 0) return One.Skip(DescriptorSkipReason.MISSING_CHECKSUM)
        val body = candidate.substring(0, hash)
        val expected = checksum(body) ?: return One.Skip(DescriptorSkipReason.BAD_CHARACTER)
        if (candidate.length - hash - 1 != expected.length ||
            !candidate.regionMatches(hash + 1, expected, 0, expected.length)
        ) {
            return One.Skip(DescriptorSkipReason.CHECKSUM_MISMATCH)
        }
        if (nestingDepth(body) > MAX_NESTING) return One.Skip(DescriptorSkipReason.TOO_DEEP, networksOf(candidate))
        return when (val r = parseScript(body, appTestnet)) {
            is ScriptResult.Ok -> One.Item(body, r.partial)
            is ScriptResult.No -> One.Skip(r.reason, networksOf(candidate))
        }
    }

    /** The deepest '(' nesting in [body], in one pass. */
    internal fun nestingDepth(body: String): Int {
        var depth = 0
        var max = 0
        for (ch in body) {
            if (ch == '(') {
                depth++
                if (depth > max) max = depth
            } else if (ch == ')') {
                depth--
            }
        }
        return max
    }

    private sealed class ScriptResult {
        class Ok(val partial: Partial) : ScriptResult()
        class No(val reason: DescriptorSkipReason) : ScriptResult()
    }

    private fun split(expr: String): Pair<String, String>? {
        val open = expr.indexOf('(')
        if (open <= 0 || !expr.endsWith(")")) return null
        val inner = expr.substring(open + 1, expr.length - 1)
        var depth = 0
        for (ch in inner) {
            if (ch == '(') depth++
            if (ch == ')') depth--
            if (depth < 0) return null
        }
        if (depth != 0) return null
        return expr.substring(0, open) to inner
    }

    private fun parseScript(body: String, appTestnet: Boolean): ScriptResult {
        val (name, inner) = split(body) ?: return ScriptResult.No(DescriptorSkipReason.MALFORMED)
        return when (name) {
            "wpkh" -> parseKey(inner, AddressTypes.BIP84, appTestnet)
            "pkh" -> parseKey(inner, AddressTypes.BIP44, appTestnet)
            "sh" -> {
                val (innerName, innerArg) = split(inner) ?: return ScriptResult.No(DescriptorSkipReason.MALFORMED)
                when (innerName) {
                    "wpkh" -> parseKey(innerArg, AddressTypes.BIP49, appTestnet)
                    "wsh", "multi", "sortedmulti" -> ScriptResult.No(DescriptorSkipReason.MULTISIG)
                    else -> ScriptResult.No(DescriptorSkipReason.UNSUPPORTED_SCRIPT)
                }
            }
            "wsh", "multi", "sortedmulti", "multi_a", "sortedmulti_a", "musig" -> ScriptResult.No(DescriptorSkipReason.MULTISIG)
            "tr", "rawtr" -> ScriptResult.No(DescriptorSkipReason.TAPROOT)
            "addr" -> parseAddress(inner)
            "sp" -> ScriptResult.No(DescriptorSkipReason.SILENT_PAYMENTS)
            else -> ScriptResult.No(DescriptorSkipReason.UNSUPPORTED_SCRIPT)
        }
    }

    /** A parsed key origin: the master fingerprint and each step, hardened bit included. */
    private class Origin(val fingerprint: String, val steps: List<Int>) {
        val path: String?
            get() = steps.takeIf { it.isNotEmpty() }?.joinToString("/") { step ->
                if ((step and ChildNumber.HARDENED_BIT) != 0) "${step and ChildNumber.HARDENED_BIT.inv()}h" else "$step"
            }
    }

    private const val MAX_INDEX = 0x7fffffffL

    /**
     * A key origin "[fingerprint/step/...]". Each step is a decimal index
     * from 0 to 2^31-1, hardened only by 'h' or an apostrophe. Returns the
     * origin and where the key starts, or null.
     */
    private fun parseOrigin(arg: String): Pair<Origin, Int>? {
        val close = arg.indexOf(']')
        if (close < 0) return null
        val parts = arg.substring(1, close).split('/')
        val fingerprint = parts[0]
        if (fingerprint.length != 8 || fingerprint.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        if (parts.size - 1 > 255) return null
        val steps = ArrayList<Int>()
        for (part in parts.drop(1)) {
            val hardened = part.endsWith('h') || part.endsWith('\'')
            val digits = if (hardened) part.dropLast(1) else part
            if (digits.isEmpty() || digits.length > 10 || digits.any { it !in '0'..'9' }) return null
            val index = digits.toLong()
            if (index > MAX_INDEX) return null
            steps.add(if (hardened) index.toInt() or ChildNumber.HARDENED_BIT else index.toInt())
        }
        return Origin(fingerprint.lowercase(), steps) to close + 1
    }

    private fun parseKey(arg: String, type: AddressTypes, appTestnet: Boolean): ScriptResult {
        var rest = arg
        var origin: Origin? = null
        if (rest.startsWith("[")) {
            val (parsed, end) = parseOrigin(rest) ?: return ScriptResult.No(DescriptorSkipReason.MALFORMED_ORIGIN)
            origin = parsed
            rest = rest.substring(end)
        }
        if (COMPRESSED_HEX.matches(rest)) {
            if (!isPublicKey(Hex.decode(rest))) return ScriptResult.No(DescriptorSkipReason.INVALID_KEY)
            val address = scriptAddress(type, Hex.decode(rest), appTestnet)
            return ScriptResult.Ok(
                Partial(AddressTypes.ADDRESS, address, null, null, null, address, emptySet(), emptyList(), null)
            )
        }
        if (UNCOMPRESSED_HEX.matches(rest)) return ScriptResult.No(DescriptorSkipReason.UNCOMPRESSED_KEY)
        val slash = rest.indexOf('/')
        val keyText = if (slash >= 0) rest.substring(0, slash) else rest
        val suffix = if (slash >= 0) rest.substring(slash) else ""
        val raw = try {
            Base58.decodeChecked(keyText)
        } catch (_: Exception) {
            return ScriptResult.No(DescriptorSkipReason.UNRECOGNIZED_KEY)
        }
        if (raw.size != 78) return ScriptResult.No(DescriptorSkipReason.UNRECOGNIZED_KEY)
        val testnet = when (ByteBuffer.wrap(raw).int) {
            XPUB.MAGIC_XPUB, XPUB.MAGIC_YPUB, XPUB.MAGIC_ZPUB -> false
            XPUB.MAGIC_TPUB, XPUB.MAGIC_UPUB, XPUB.MAGIC_VPUB -> true
            else -> return ScriptResult.No(DescriptorSkipReason.UNRECOGNIZED_KEY)
        }
        val chains = when {
            suffix == "/<0;1>/*" -> setOf(0, 1)
            suffix == "/0/*" -> setOf(0)
            suffix == "/1/*" -> setOf(1)
            suffix.isEmpty() -> return ScriptResult.No(DescriptorSkipReason.NOT_RANGED)
            suffix.contains('h') || suffix.contains('H') || suffix.contains('\'') ->
                return ScriptResult.No(DescriptorSkipReason.HARDENED_AFTER_KEY)
            else -> return ScriptResult.No(DescriptorSkipReason.NONSTANDARD_DERIVATION)
        }
        val depth = raw[4].toInt() and 0xff
        val parentFingerprint = ByteBuffer.wrap(raw, 5, 4).int
        val child = ByteBuffer.wrap(raw, 9, 4).int
        val chainCode = raw.copyOfRange(13, 45)
        val pubKey = raw.copyOfRange(45, 78)
        // The origin has to describe this key: one step per level of
        // depth, and its last step is the key's child number.
        if (origin != null) {
            if (origin.steps.size != depth) return ScriptResult.No(DescriptorSkipReason.ORIGIN_MISMATCH)
            if (origin.steps.isNotEmpty() && origin.steps.last() != child) {
                return ScriptResult.No(DescriptorSkipReason.ORIGIN_MISMATCH)
            }
        }
        if (!isPublicKey(pubKey)) return ScriptResult.No(DescriptorSkipReason.INVALID_KEY)
        val partial = try {
            account(type, testnet, depth, parentFingerprint, child, chainCode, pubKey, origin?.fingerprint, origin?.path, chains)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return ScriptResult.No(DescriptorSkipReason.INVALID_KEY)
        return ScriptResult.Ok(partial)
    }

    /**
     * Bech32 is read per BIP173: a mixed-case address is skipped, and the
     * lowercase form is stored. Regtest (bcrt1) is not testnet and is
     * skipped too.
     */
    private fun parseAddress(arg: String): ScriptResult {
        val address = arg.trim()
        val lower = address.lowercase()
        if (lower.startsWith("bcrt1")) return ScriptResult.No(DescriptorSkipReason.REGTEST_ADDRESS)
        val hrp = when {
            lower.startsWith("tb1") -> "tb"
            lower.startsWith("bc1") -> "bc"
            else -> null
        }
        if (hrp != null) {
            if (address != lower && address != address.uppercase()) {
                return ScriptResult.No(DescriptorSkipReason.MIXED_CASE_ADDRESS)
            }
            // Taproot addresses are bech32m, which this decoder doesn't read,
            // so name them before decoding.
            if (lower.startsWith(hrp + "1p")) return ScriptResult.No(DescriptorSkipReason.TAPROOT)
            val decoded = try {
                Bech32Segwit.decode(hrp, lower)
            } catch (_: Exception) {
                null
            }
            val version = decoded?.left?.toInt() ?: return ScriptResult.No(DescriptorSkipReason.INVALID_ADDRESS)
            if (version == 1) return ScriptResult.No(DescriptorSkipReason.TAPROOT)
            if (version != 0) return ScriptResult.No(DescriptorSkipReason.UNSUPPORTED_WITNESS_VERSION)
            return ScriptResult.Ok(
                Partial(AddressTypes.ADDRESS, lower, null, null, hrp == "tb", lower, emptySet(), emptyList(), null)
            )
        }
        for ((params, testnet) in listOf(MainNetParams.get() to false, TestNet3Params.get() to true)) {
            try {
                Address.fromBase58(params, address)
                return ScriptResult.Ok(
                    Partial(AddressTypes.ADDRESS, address, null, null, testnet, address, emptySet(), emptyList(), null)
                )
            } catch (_: Exception) {
            }
        }
        return ScriptResult.No(DescriptorSkipReason.INVALID_ADDRESS)
    }

    /**
     * #617: Sparrow's Show QR. A ur:crypto-output carries one key and its
     * script, but no checksum (CBOR has its own integrity).
     */
    fun fromCryptoOutput(output: CryptoOutput, appTestnet: Boolean): DescriptorImport {
        val hd = output.hdKey
        val ec = output.ecKey
        // A private key is flagged, and its key data also starts with a
        // zero byte (BCR-2020-007); either one refuses the payload.
        if (hd?.isPrivateKey == true || ec?.isPrivateKey == true ||
            hd?.key?.firstOrNull() == 0.toByte()
        ) {
            return DescriptorImport.Refused(DescriptorRefusal.PRIVATE_KEY)
        }
        val exprs = output.scriptExpressions
        // The key's declared network counts even when the script is skipped.
        val declared: Set<Boolean> = when (hd?.useInfo?.network) {
            CryptoCoinInfo.Network.TESTNET -> setOf(true)
            CryptoCoinInfo.Network.MAINNET -> setOf(false)
            else -> emptySet()
        }
        fun skip(reason: DescriptorSkipReason) =
            DescriptorImport.Parsed(emptyList(), listOf(DescriptorSkip(1, reason)), declared)
        if (ScriptExpression.TAPROOT in exprs) return skip(DescriptorSkipReason.TAPROOT)
        if (output.multiKey != null || ScriptExpression.MULTISIG in exprs ||
            ScriptExpression.SORTED_MULTISIG in exprs || ScriptExpression.WITNESS_SCRIPT_HASH in exprs
        ) return skip(DescriptorSkipReason.MULTISIG)
        val type = when (exprs) {
            listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> AddressTypes.BIP84
            listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> AddressTypes.BIP49
            listOf(ScriptExpression.PUBLIC_KEY_HASH) -> AddressTypes.BIP44
            else -> return skip(DescriptorSkipReason.UNSUPPORTED_SCRIPT)
        }
        if (hd == null) {
            val data = ec?.data
            if (data == null || data.size != 33 || !isPublicKey(data)) return skip(DescriptorSkipReason.INVALID_KEY)
            val address = scriptAddress(type, data, appTestnet)
            return DescriptorImport.Parsed(
                listOf(Partial(AddressTypes.ADDRESS, address, null, null, null, address, emptySet(), emptyList(), null).toAccount()),
                emptyList()
            )
        }
        if (hd.key == null || hd.key.size != 33 || hd.chainCode == null || hd.chainCode.size != 32) {
            return skip(DescriptorSkipReason.NEEDS_KEY_AND_CHAIN_CODE)
        }
        val testnet = hd.useInfo?.network == CryptoCoinInfo.Network.TESTNET
        val origin: CryptoKeypath? = hd.origin
        var child = 0
        var path: String? = null
        if (origin != null && origin.components.isNotEmpty()) {
            if (origin.components.any { it !is IndexPathComponent }) return skip(DescriptorSkipReason.MALFORMED_ORIGIN)
            val steps = origin.components.map { it as IndexPathComponent }
            if (steps.any { it.index < 0 }) return skip(DescriptorSkipReason.MALFORMED_ORIGIN)
            // A depth that disagrees with the path is not this key's origin.
            if (origin.depth != null && origin.depth != steps.size) return skip(DescriptorSkipReason.ORIGIN_MISMATCH)
            child = ChildNumber(steps.last().index, steps.last().isHardened).i
            path = steps.joinToString("/") { it.index.toString() + (if (it.isHardened) "h" else "") }
        }
        // The CBOR depth stays an int; account() range-checks it instead
        // of truncating it to a byte.
        val depth: Int = origin?.depth ?: origin?.components?.size?.takeIf { it > 0 } ?: 1
        val parent = hd.parentFingerprint?.takeIf { it.size == 4 } ?: ByteArray(4)
        val fingerprint = origin?.sourceFingerprint?.takeIf { it.size == 4 }?.let { Hex.toHexString(it).lowercase() }
        val children = hd.children?.components
        val chains: Set<Int> = when {
            children == null || children.isEmpty() -> setOf(0, 1)
            children.size == 2 && children[1] is WildcardPathComponent &&
                !(children[1] as WildcardPathComponent).isHardened -> {
                when (val first = children[0]) {
                    is PairPathComponent ->
                        if (first.external.index == 0 && first.internal.index == 1 &&
                            !first.external.isHardened && !first.internal.isHardened
                        ) setOf(0, 1) else return skip(DescriptorSkipReason.NONSTANDARD_DERIVATION)
                    is IndexPathComponent ->
                        if (!first.isHardened && (first.index == 0 || first.index == 1)) setOf(first.index)
                        else return skip(DescriptorSkipReason.NONSTANDARD_DERIVATION)
                    else -> return skip(DescriptorSkipReason.NONSTANDARD_DERIVATION)
                }
            }
            else -> return skip(DescriptorSkipReason.NONSTANDARD_DERIVATION)
        }
        val partial = try {
            account(
                type, testnet, depth, ByteBuffer.wrap(parent).int, child, hd.chainCode, hd.key,
                fingerprint, path, chains
            ) ?: return skip(DescriptorSkipReason.ORIGIN_MISMATCH)
        } catch (_: IllegalArgumentException) {
            return skip(DescriptorSkipReason.INVALID_KEY)
        }
        return DescriptorImport.Parsed(listOf(partial.toAccount()), emptyList(), declared + setOf(testnet))
    }

    /** [depth] as a BIP32 depth byte, or null outside 0..255. */
    internal fun depthByte(depth: Int): Byte? = if (depth in 0..255) depth.toByte() else null

    /** The account, or null when [depth] doesn't fit a BIP32 key. */
    private fun account(
        type: AddressTypes,
        testnet: Boolean,
        depth: Int,
        parentFingerprint: Int,
        child: Int,
        chainCode: ByteArray,
        pubKey: ByteArray,
        fingerprint: String?,
        path: String?,
        chains: Set<Int>
    ): Partial? {
        val depthByte = depthByte(depth) ?: return null
        val version = when (type) {
            AddressTypes.BIP44 -> if (testnet) XPUB.MAGIC_TPUB else XPUB.MAGIC_XPUB
            AddressTypes.BIP49 -> if (testnet) XPUB.MAGIC_UPUB else XPUB.MAGIC_YPUB
            else -> if (testnet) XPUB.MAGIC_VPUB else XPUB.MAGIC_ZPUB
        }
        val key = XPUB.makeXPUB(version, depthByte, parentFingerprint, child, chainCode, pubKey)
        val notes = ArrayList<DescriptorNote>()
        val purpose = path?.substringBefore('/')
        val expected = purposeOf(type).toString() + "h"
        if (purpose != null && purpose in listOf("44h", "49h", "84h") && purpose != expected) {
            notes.add(DescriptorNote.PURPOSE_MISMATCH)
        }
        return Partial(
            type, key, fingerprint, path, testnet, firstReceive(type, chainCode, pubKey, testnet), chains, notes,
            Hex.toHexString(chainCode) + Hex.toHexString(pubKey)
        )
    }

    private class Partial(
        val type: AddressTypes,
        val pubKey: String,
        val fingerprint: String?,
        val path: String?,
        val testnet: Boolean?,
        val firstReceive: String?,
        val chains: Set<Int>,
        val notes: List<DescriptorNote>,
        /** Chain code and public key, whatever the version bytes; null for an address. */
        val material: String?
    ) {
        fun mergeWith(other: Partial) = Partial(
            type, pubKey, fingerprint ?: other.fingerprint, path ?: other.path, testnet, firstReceive,
            chains + other.chains, (notes + other.notes).distinct(), material
        )

        fun toAccount(): DescriptorAccount {
            val all = ArrayList(notes)
            if (type != AddressTypes.ADDRESS && chains == setOf(0)) all.add(DescriptorNote.RECEIVE_ONLY)
            if (type != AddressTypes.ADDRESS && chains == setOf(1)) all.add(DescriptorNote.CHANGE_ONLY)
            return DescriptorAccount(type, pubKey, fingerprint, path, testnet, firstReceive, chains, all)
        }
    }

    internal fun purposeOf(type: AddressTypes): Int = when (type) {
        AddressTypes.BIP49 -> 49
        AddressTypes.BIP84 -> 84
        else -> 44
    }

    internal fun isPublicKeyPoint(bytes: ByteArray): Boolean = isPublicKey(bytes)

    private fun isPublicKey(bytes: ByteArray): Boolean = try {
        ECKey.fromPublicOnly(bytes)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    /** The address [type]'s script makes for [pubKey]. */
    internal fun scriptAddress(type: AddressTypes, pubKey: ByteArray, testnet: Boolean): String {
        val params = if (testnet) TestNet3Params.get() else MainNetParams.get()
        val hash160 = Utils.sha256hash160(pubKey)
        return when (type) {
            AddressTypes.BIP44 -> Address(params, hash160).toString()
            AddressTypes.BIP49 ->
                Address.fromP2SHHash(params, Utils.sha256hash160(byteArrayOf(0x00, 0x14) + hash160)).toString()
            else -> Bech32Segwit.encode(if (testnet) "tb" else "bc", 0x00.toByte(), hash160)
        }
    }

    /** The account's first receive address, M/0/0, derived here and nowhere else. */
    internal fun firstReceive(type: AddressTypes, chainCode: ByteArray, pubKey: ByteArray, testnet: Boolean): String {
        val account = HDKeyDerivation.createMasterPubKeyFromBytes(pubKey, chainCode)
        val receive = HDKeyDerivation.deriveChildKey(account, ChildNumber(0, false))
        val first = HDKeyDerivation.deriveChildKey(receive, ChildNumber(0, false))
        return scriptAddress(type, first.pubKey, testnet)
    }
}

/** A short name for [type], as the confirm dialog shows it. */
internal fun descriptorTypeName(type: AddressTypes): String = when (type) {
    AddressTypes.BIP44 -> "BIP44 (legacy, pkh)"
    AddressTypes.BIP49 -> "BIP49 (nested SegWit, sh(wpkh))"
    AddressTypes.BIP84 -> "BIP84 (native SegWit, wpkh)"
    AddressTypes.ADDRESS -> "Address"
}

/** The label a key gets when a descriptor payload is imported as a collection. */
internal fun descriptorKeyLabel(account: DescriptorAccount): String = when (account.type) {
    AddressTypes.ADDRESS -> "Address"
    else -> "Deposit BIP" + DescriptorImportParser.purposeOf(account.type)
}

/**
 * The confirm dialog's text: for each account its type, fingerprint,
 * path and first receive address, then its notes, then every skip.
 * Skips and notes are fixed strings; nothing from the payload is shown
 * except the validated fingerprint, path and addresses.
 * Nothing in here has been sent anywhere.
 */
internal fun descriptorConfirmMessage(context: Context, parsed: DescriptorImport.Parsed): String {
    val parts = ArrayList<String>()
    if (parsed.accounts.isEmpty()) {
        parts.add(context.getString(R.string.descriptor_confirm_nothing))
    } else if (parsed.accounts.size > 1) {
        parts.add(context.getString(R.string.descriptor_confirm_many, parsed.accounts.size))
    }
    parsed.accounts.forEach { account ->
        val lines = ArrayList<String>()
        if (account.type == AddressTypes.ADDRESS) {
            lines.add(context.getString(R.string.descriptor_confirm_address, account.pubKey))
        } else {
            lines.add(context.getString(R.string.descriptor_confirm_type, descriptorTypeName(account.type)))
            lines.add(
                account.fingerprint?.let { context.getString(R.string.descriptor_confirm_fingerprint, it) }
                    ?: context.getString(R.string.descriptor_confirm_fingerprint_missing)
            )
            lines.add(
                account.path?.let { context.getString(R.string.descriptor_confirm_path, "m/$it") }
                    ?: context.getString(R.string.descriptor_confirm_path_missing)
            )
            lines.add(context.getString(R.string.descriptor_confirm_first_receive, account.firstReceive))
        }
        account.notes.forEach { lines.add(context.getString(R.string.descriptor_confirm_note, context.getString(it.text))) }
        parts.add(lines.joinToString("\n"))
    }
    if (parsed.skipped.isNotEmpty()) {
        parts.add(
            context.getString(R.string.descriptor_confirm_skipped) + "\n" +
                parsed.skipped.joinToString("\n") {
                    context.getString(R.string.descriptor_confirm_skip_line, it.position, context.getString(it.reason.text))
                }
        )
    }
    if (parsed.accounts.isNotEmpty()) {
        parts.add(
            context.getString(
                if (parsed.accounts.size == 1) R.string.descriptor_confirm_footer_one
                else R.string.descriptor_confirm_footer_many
            )
        )
    }
    return parts.joinToString("\n\n")
}
