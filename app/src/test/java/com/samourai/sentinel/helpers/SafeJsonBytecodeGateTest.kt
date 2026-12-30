package com.samourai.sentinel.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * #575. [SafeJsonSourceGateTest] scans source text by file name, which an
 * import alias, a typealias, a constructor reference, reflection, or a
 * second file with an allowlisted name can get past. This gate reads the
 * compiled classes instead (the app's Kotlin and Java output, and extlibj),
 * so whatever spelling the source used, a call to
 * `JSONObject(String)`, `JSONArray(String)`, `JSONTokener(...)` or
 * `JSONObject/JSONArray(JSONTokener)` shows up as a method reference in
 * the class's constant pool. A string constant naming one of those classes
 * (the reflective route) is flagged too.
 *
 * The allowlist is by fully qualified class (nested and synthetic classes
 * count toward their outer class), with closed counts.
 */
class SafeJsonBytecodeGateTest {

    @Test
    fun stringParsingOrgJsonConstructorsAreOnlyCalledFromAllowlistedClasses() {
        val roots = compiledRoots()
        val found = HashMap<String, Int>()
        val unexpected = ArrayList<String>()
        var scanned = 0
        val seen = HashSet<String>()
        forEachClass(roots) { name, bytes ->
            if (!seen.add(name)) return@forEachClass
            scanned++
            val hits = orgJsonParseRefs(bytes)
            if (hits.isEmpty()) return@forEachClass
            val owner = name.substringBefore('$')
            if (owner in ALLOWED) {
                found[owner] = (found[owner] ?: 0) + hits.size
            } else {
                hits.forEach { unexpected.add("$name: $it") }
            }
        }
        assertTrue("app classes were not found on the test classpath", "com/samourai/sentinel/helpers/SafeJson" in seen)
        assertTrue("extlibj classes were not found on the test classpath", "com/samourai/wallet/crypto/BackupCodec" in seen)
        assertTrue("too few classes scanned ($scanned)", scanned > 1_000)
        assertEquals("a string-parsing org.json constructor outside the allowlist", emptyList<String>(), unexpected)
        assertEquals(ALLOWED, found)
    }

    @Test
    fun theScannerSeesAConstructorReferenceAndAReflectiveName() {
        // This test class itself names org.json.JSONTokener reflectively.
        val self = javaClass.getResourceAsStream("/" + javaClass.name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        assertTrue(orgJsonParseRefs(self).any { it.startsWith("string ") })
        val probe = Probe::class.java
        val bytes = probe.getResourceAsStream("/" + probe.name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        val refs = orgJsonParseRefs(bytes)
        assertTrue(refs.toString(), refs.any { it.contains("org/json/JSONObject.<init>(Ljava/lang/String;)V") })
        assertTrue(refs.toString(), refs.any { it.contains("org/json/JSONArray.<init>(Ljava/lang/String;)V") })
        assertTrue(Class.forName(REFLECTIVE_NAME).name.endsWith("JSONTokener"))
    }

    /** Never called; compiled only so the scanner has something to find. */
    @Suppress("unused")
    private object Probe {
        fun viaAlias(text: String) = JSONObjectAlias(text)
        fun direct(text: String) = org.json.JSONArray(text)
    }

    /**
     * Where the app's Kotlin output, the app's Java output, and extlibj
     * (Kotlin and Java) were loaded from: one anchor class from each.
     */
    private fun compiledRoots(): List<File> {
        val anchors = listOf(
            SafeJson::class.java,
            com.samourai.sentinel.util.BlockedUTXO::class.java,
            com.samourai.wallet.crypto.BackupCodec::class.java,
            com.samourai.wallet.cahoots.Cahoots::class.java,
        )
        return anchors.map { anchor ->
            val location = anchor.protectionDomain?.codeSource?.location
                ?: error("no code source for ${anchor.name}")
            File(location.toURI())
        }.distinct()
    }

    private fun forEachClass(roots: List<File>, block: (String, ByteArray) -> Unit) {
        for (root in roots) {
            if (root.isDirectory) {
                root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { file ->
                    val name = file.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class")
                    block(name, file.readBytes())
                }
            } else if (root.isFile && root.name.endsWith(".jar")) {
                ZipFile(root).use { zip ->
                    zip.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { entry ->
                        block(entry.name.removeSuffix(".class"), zip.getInputStream(entry).use(InputStream::readBytes))
                    }
                }
            }
        }
    }

    /**
     * The org.json parse entry points [bytes] references: Methodref
     * constants for the constructors in [PARSE_CTORS], and String constants
     * naming an org.json class.
     */
    private fun orgJsonParseRefs(bytes: ByteArray): List<String> {
        val input = DataInputStream(bytes.inputStream())
        require(input.readInt() == 0xCAFEBABE.toInt()) { "not a class file" }
        input.readUnsignedShort()
        input.readUnsignedShort()
        val count = input.readUnsignedShort()
        val utf8 = arrayOfNulls<String>(count)
        val classIdx = IntArray(count)
        val stringIdx = IntArray(count)
        val refClass = IntArray(count)
        val refNat = IntArray(count)
        val natName = IntArray(count)
        val natType = IntArray(count)
        val methodRefs = ArrayList<Int>()
        val strings = ArrayList<Int>()
        var i = 1
        while (i < count) {
            when (val tag = input.readUnsignedByte()) {
                1 -> utf8[i] = input.readUTF()
                3, 4 -> input.readInt()
                5, 6 -> {
                    input.readLong()
                    i++
                }
                7 -> classIdx[i] = input.readUnsignedShort()
                8 -> {
                    stringIdx[i] = input.readUnsignedShort()
                    strings.add(i)
                }
                9, 10, 11 -> {
                    refClass[i] = input.readUnsignedShort()
                    refNat[i] = input.readUnsignedShort()
                    if (tag != 9) methodRefs.add(i)
                }
                12 -> {
                    natName[i] = input.readUnsignedShort()
                    natType[i] = input.readUnsignedShort()
                }
                15 -> {
                    input.readUnsignedByte()
                    input.readUnsignedShort()
                }
                16, 19, 20 -> input.readUnsignedShort()
                17, 18 -> input.readInt()
                else -> error("unknown constant pool tag $tag")
            }
            i++
        }
        val out = ArrayList<String>()
        for (m in methodRefs) {
            val owner = utf8[classIdx[refClass[m]]] ?: continue
            val name = utf8[natName[refNat[m]]]
            val desc = utf8[natType[refNat[m]]]
            val sig = "$owner.$name$desc"
            if (sig in PARSE_CTORS || (owner == "org/json/JSONTokener" && name == "<init>")) out.add("call $sig")
        }
        for (s in strings) {
            val value = utf8[stringIdx[s]] ?: continue
            if (value in REFLECTIVE_NAMES) out.add("string $value")
        }
        return out
    }

    private companion object {
        const val REFLECTIVE_NAME = "org.json.JSONTokener"

        val PARSE_CTORS = setOf(
            "org/json/JSONObject.<init>(Ljava/lang/String;)V",
            "org/json/JSONArray.<init>(Ljava/lang/String;)V",
            "org/json/JSONObject.<init>(Lorg/json/JSONTokener;)V",
            "org/json/JSONArray.<init>(Lorg/json/JSONTokener;)V",
        )

        val REFLECTIVE_NAMES = setOf(
            "org.json.JSONObject", "org.json.JSONArray", REFLECTIVE_NAME,
            "org/json/JSONObject", "org/json/JSONArray", "org/json/JSONTokener",
        )

        /**
         * Closed counts per class. SafeJson and StrictJsonScreen are the
         * parsers (one object and one array constructor each, behind the
         * iterative screen). The rest re-wrap JSON the app itself just
         * built (the same three files [SafeJsonSourceGateTest] allows).
         */
        val ALLOWED = mapOf(
            "com/samourai/sentinel/helpers/SafeJson" to 2,
            "com/samourai/wallet/util/StrictJsonScreen" to 2,
            "com/samourai/sentinel/util/ExportImportUtil" to 2,
            "com/samourai/sentinel/ui/settings/MainSettingsFragment" to 1,
        )
    }
}

/** A Kotlin import alias for the probe, to show aliasing does not hide the call. */
private typealias JSONObjectAlias = org.json.JSONObject
