package com.samourai.sentinel.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #567. CI gate for `JSONObject(String)`, `JSONArray(String)` and
 * `JSONTokener`. The only production caller is [SafeJson]. The only
 * allowlist is JSON the app itself just built.
 *
 * Local import parsers that still construct org.json from a string
 * are named below. A new call in one of them, or in any other file,
 * fails the build. [SafeJsonBytecodeGateTest] checks the same rule on the
 * compiled classes (#575), which this text scan cannot be relied on for.
 */
class SafeJsonSourceGateTest {

    @Test
    fun stringConstructorsStayInsideSafeJsonOrTheAppGeneratedAllowlist() {
        val root = mainJava()
        val found = HashMap<String, Int>()
        val unexpected = ArrayList<String>()
        root.walkTopDown().filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
            .forEach { file ->
                val calls = stringConstructors(maskComments(file.readText()))
                if (calls.isEmpty()) return@forEach
                val name = file.name
                when {
                    name == "SafeJson.kt" -> {
                        // The org.json calls live here, behind the pre-scan.
                    }
                    name in APP_GENERATED || name in LOCAL_IMPORT_FOLLOW_UP ->
                        found[name] = calls.size
                    else -> calls.forEach { call ->
                        unexpected.add("${file.path.substringAfter("java/")}:$call")
                    }
                }
            }

        assertEquals(
            "a new string constructor is not on the app-generated allowlist",
            emptyList<String>(),
            unexpected,
        )
        assertEquals(APP_GENERATED, found.filterKeys { it in APP_GENERATED })
        assertEquals(LOCAL_IMPORT_FOLLOW_UP, found.filterKeys { it in LOCAL_IMPORT_FOLLOW_UP })
        val known = APP_GENERATED.keys + LOCAL_IMPORT_FOLLOW_UP.keys
        assertEquals(known, found.keys)
    }

    @Test
    fun authAndFeesAreCappedAtSixtyFourKibAndPairingParsesBeforeTheMainThread() {
        val api = readMain("com/samourai/sentinel/api/ApiService.kt")
        val refresh = api.substringAfter("fun refreshDojoToken").substringBefore("fun checkImportStatus")
        val login = api.substringAfter("fun authenticateDojo(").substringBefore("fun getTx(")
        val fees = api.substringAfter("fun getFees()").substringBefore("fun getWallet(")
        assertTrue(refresh.contains("maxBodyBytes = SafeJson.AUTH_MAX_BYTES"))
        assertTrue(login.contains("maxBodyBytes = SafeJson.AUTH_MAX_BYTES"))
        assertTrue(fees.contains("maxBodyBytes = SafeJson.FEES_MAX_BYTES"))

        val sheet = readMain("com/samourai/sentinel/ui/dojo/DojoConfigureBottomSheet.kt")
        val callback = sheet.substringAfter("override fun onResponse")
        // The login answer is read and its tokens parsed in readPairingLogin,
        // on this callback's thread, before anything is posted to main.
        val parse = callback.indexOf("readPairingLogin(response)")
        val post = callback.indexOf("mainHandler.post { commitPairing")
        assertTrue(parse in 0 until post)
        assertTrue(!callback.substring(post).contains("readDojoAuthTokens"))
        assertTrue(!callback.substring(post).contains("readPairingLogin"))
        assertTrue(!callback.substring(post).contains("toString()"))
        assertTrue(callback.contains("catch (e: Exception)"))
        assertTrue(callback.contains("dojo pairing response was not usable") ||
            callback.contains("Dojo pairing response was not usable"))
        // #575: the callback is the top-level PairingLoginCallback, and
        // setDojoPost enqueues it with commitPairing behind mainHandler.
        val callbackClass = sheet.substringAfter("internal class PairingLoginCallback(").substringBefore("\n}\n")
        val classParse = callbackClass.indexOf("readPairingLogin(response)")
        assertTrue(classParse >= 0 && classParse < callbackClass.indexOf("onLogin(login)"))
        val post575 = sheet.substringAfter("private fun setDojoPost()").substringBefore("\n    }\n")
        assertTrue(post575.contains("PairingLoginCallback("))
        assertTrue(post575.contains("onLogin = { login -> mainHandler.post { commitPairing(pairing, login) } }"))
        val reader = sheet.substringAfter("internal fun readPairingLogin(").substringBefore("\n}\n")
        assertTrue(reader.contains("readUtf8Capped(SafeJson.AUTH_MAX_BYTES)"))
        assertTrue(reader.contains("readDojoAuthTokens(body)"))
    }

    @Test
    fun walletAndTxsShareTheWalletBodyCap() {
        val api = readMain("com/samourai/sentinel/api/ApiService.kt")
        val wallet = api.substringAfter("fun getWallet(").substringBefore("fun getTxs(")
        val txs = api.substringAfter("fun getTxs(").substringBefore("fun request(")
        assertTrue(wallet.contains("maxBodyBytes = SafeJson.WALLET_MAX_BYTES"))
        assertTrue(txs.contains("maxBodyBytes = SafeJson.WALLET_MAX_BYTES"))
    }

    /** #575: every POST /xpub reply is read under the 64 KiB cap. */
    @Test
    fun xpubPostsAreCappedAtSixtyFourKib() {
        val api = readMain("com/samourai/sentinel/api/ApiService.kt")
        val importXpub = api.substringAfter("suspend fun importXpub(").substringBefore("\n    }\n")
        val rescan = api.substringAfter("suspend fun rescanPubKey(").substringBefore("fun dojoSegwitParam(")
        val importAddress = api.substringAfter("suspend fun importAddress(").substringBefore("\n    }\n")
        for (body in listOf(importXpub, rescan, importAddress)) {
            assertTrue(body.contains("/xpub"))
            assertTrue(body.contains("maxBodyBytes = SafeJson.SMALL_BODY_MAX_BYTES"))
        }
    }

    /**
     * #575: Dojo replies parsed by Gson go through the strict, screened
     * fromUntrustedJson, never the lenient fromJSON; the websocket frame
     * reader does not use runCatching.
     */
    @Test
    fun dojoRepliesUseTheStrictGsonVariant() {
        val root = mainJava().resolve("com/samourai/sentinel")
        listOf(
            "api/ApiService.kt",
            "data/repository/TransactionsRepository.kt",
            "data/repository/TxHistoryPaging.kt",
            "service/WebSocketHandler.kt",
        ).forEach { rel ->
            val text = maskComments(root.resolve(rel).readText())
            assertTrue("$rel: lenient fromJSON on a Dojo reply", !Regex("""\bfromJSON\s*[<(]""").containsMatchIn(text))
            assertTrue("$rel: runCatching around SafeJson", !Regex("""runCatching\s*\{[^}]*SafeJson""").containsMatchIn(text))
        }
        val ws = maskComments(root.resolve("service/WebSocketHandler.kt").readText())
        assertTrue(ws.contains("readDojoWsFrame(webSocket, text)"))
        assertTrue(ws.contains("SafeJson.parseObject(text, maxChars = WS_MAX_FRAME_CHARS)"))
    }

    @Test
    fun safeJsonCatchesOnlyStackOverflowError() {
        val source = mainJava().resolve(
            "com/samourai/sentinel/helpers/SafeJson.kt",
        ).readText()
        val catchText = "catch (overflow: StackOverflowError)"
        assertEquals(
            "one StackOverflowError backstop per constructor",
            2,
            Regex(Regex.escape(catchText)).findAll(source).count(),
        )
        // Each constructor must sit inside its own try, with the catch
        // after it and before the next function, so deleting either
        // catch (or moving it off the constructor) fails this test.
        assertBackstop(source, "fun parseObject(", "fun parseArray(", "JSONObject(body)")
        assertBackstop(source, "fun parseArray(", "internal fun screen(", "JSONArray(body)")
        assertTrue(!source.contains("catch (t: Throwable)"))
        assertTrue(!source.contains("catch (e: Error)"))
        assertTrue(!source.contains("catch (error: Error)"))
    }

    private fun assertBackstop(source: String, from: String, to: String, constructor: String) {
        val start = source.indexOf(from)
        val end = source.indexOf(to, start + from.length)
        assertTrue("$from not found", start >= 0 && end > start)
        val body = source.substring(start, end)
        val tryAt = body.indexOf("try {")
        val ctorAt = body.indexOf(constructor)
        val catchAt = body.indexOf("catch (overflow: StackOverflowError)")
        val throwAt = body.indexOf("UnsafeJsonException(PARSER_OVERFLOW)")
        assertTrue("$from has no try", tryAt >= 0)
        assertTrue("$from has no $constructor", ctorAt > tryAt)
        assertTrue("$from lost its StackOverflowError backstop", catchAt > ctorAt)
        assertTrue("$from must rethrow as UnsafeJsonException", throwAt > catchAt)
    }

    /**
     * #555 review L1 to L3. A call site around SafeJson must not use
     * runCatching (it catches Throwable), and the coroutine and intake
     * catch-all sites must rethrow cancellation first.
     */
    @Test
    fun callSitesDoNotSwallowErrorsOrCancellation() {
        val root = mainJava().resolve("com/samourai/sentinel")
        listOf(
            "ui/fragments/AddNewPubKeyBottomSheet.kt",
            "ui/fragments/ImportLabelsScanBottomSheet.kt",
        ).forEach { rel ->
            val text = maskComments(root.resolve(rel).readText())
            assertTrue("$rel: runCatching must not wrap SafeJson", !Regex("""runCatching\s*\{[^}]*SafeJson""").containsMatchIn(text))
            assertTrue("$rel: catch JSONException", text.contains("catch (_: JSONException)"))
        }
        listOf(
            "ui/settings/ImportBackUpActivity.kt",
            "ui/settings/ImportPayloadIntake.kt",
            "ui/MigrationActivity.kt",
        ).forEach { rel ->
            val text = maskComments(root.resolve(rel).readText())
            val rethrow = text.indexOf("catch (e: CancellationException)")
                .takeIf { it >= 0 } ?: text.indexOf("catch (ex: CancellationException)")
            assertTrue("$rel must rethrow CancellationException", rethrow >= 0)
        }
        val migration = maskComments(root.resolve("ui/MigrationActivity.kt").readText())
        assertTrue(
            "MigrationActivity must not show raw exception text",
            !migration.contains("\"Error: \${ex.message}\""),
        )
    }

    /**
     * Drop comments without shifting lines, and without treating `//`
     * inside a string as a comment. Strings are copied through so a
     * constructor argument is still visible.
     */
    private fun maskComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            if (source.startsWith("\"\"\"", i)) {
                val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                out.append(source, i, end)
                i = end
                continue
            }
            val c = source[i]
            if (c == '/' && i + 1 < source.length && source[i + 1] == '/') {
                out.append("  ")
                i += 2
                while (i < source.length && source[i] != '\n') {
                    out.append(' ')
                    i++
                }
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '*') {
                out.append("  ")
                i += 2
                while (i < source.length && !source.startsWith("*/", i)) {
                    out.append(if (source[i] == '\n') '\n' else ' ')
                    i++
                }
                if (i < source.length) {
                    out.append("  ")
                    i += 2
                }
                continue
            }
            if (c == '"') {
                out.append(c)
                i++
                while (i < source.length) {
                    val s = source[i]
                    out.append(s)
                    i++
                    if (s == '\\' && i < source.length) {
                        out.append(source[i])
                        i++
                        continue
                    }
                    if (s == '"') break
                }
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun stringConstructors(masked: String): List<String> {
        val calls = ArrayList<String>()
        var i = 0
        while (i < masked.length) {
            val kind = CONSTRUCTORS.firstOrNull { name ->
                masked.startsWith(name, i) && (i == 0 || !masked[i - 1].isLetterOrDigit())
            }
            if (kind == null) {
                i++
                continue
            }
            var j = i + kind.length
            while (j < masked.length && masked[j].isWhitespace()) j++
            if (j >= masked.length || masked[j] != '(') {
                i++
                continue
            }
            val args = readArgs(masked, j)
            if (args.trim().isNotEmpty()) {
                val line = masked.substring(0, i).count { it == '\n' } + 1
                calls.add("$line ${kind}(${args.trim()})")
            }
            i = j + 1
        }
        return calls
    }

    private fun readArgs(text: String, openParen: Int): String {
        var depth = 0
        var i = openParen
        val start = openParen + 1
        var inString = false
        var escaped = false
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else if (c == '"') {
                inString = true
            } else if (c == '(') {
                depth++
            } else if (c == ')') {
                depth--
                if (depth == 0) return text.substring(start, i)
            }
            i++
        }
        return text.substring(start)
    }

    private fun readMain(relative: String): String = mainJava().resolve(relative).readText()

    private fun mainJava(): File {
        val found = listOf(File("app/src/main/java"), File("src/main/java")).firstOrNull { it.isDirectory }
        return found ?: error("main sources not found from ${File(".").absolutePath}")
    }

    private companion object {
        val CONSTRUCTORS = listOf("JSONTokener", "JSONObject", "JSONArray")

        /** JSON the app just built. A network body must not be added here. */
        val APP_GENERATED = mapOf(
            "MainSettingsFragment.kt" to 1,
        )

        /**
         * String constructors that remain outside SafeJson: the two in
         * ExportImportUtil.makePayload re-wrap the app's own export
         * output and never see imported text. The counts are closed.
         * A new call fails.
         */
        val LOCAL_IMPORT_FOLLOW_UP = mapOf(
            "ExportImportUtil.kt" to 2,
        )
    }
}
