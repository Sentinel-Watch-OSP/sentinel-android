package com.samourai.sentinel.ui.fragments

import com.sparrowwallet.hummingbird.ResultType
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException

/**
 * #697 / #709: every way a scanned UR frame can fail to decode into a
 * labels JSONL line makes labelsFromUR answer null, so the sheet shows
 * its own decode error. Each case runs the real hummingbird URDecoder
 * (the parser the scanner uses) and the real labelsFromUR. Nothing
 * outside the named decode failures is caught: the method is called
 * through reflection and an unexpected exception reaches the test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportLabelsUrDecodeTest {

    private val jsonl = "{\"type\":\"tx\",\"ref\":\"aa\",\"label\":\"hi\"}"

    /** CBOR byte string (0x58, one length byte) wrapping [payload]. */
    private fun cborBytes(payload: ByteArray): ByteArray {
        require(payload.size in 24..255)
        return byteArrayOf(0x58, payload.size.toByte()) + payload
    }

    /** One single-part frame through the real URDecoder. */
    private fun frame(registry: RegistryType, cbor: ByteArray): URDecoder.Result {
        val decoder = URDecoder()
        decoder.receivePart(UREncoder.encode(UR(registry, cbor)))
        val result = decoder.result
        assertEquals(ResultType.SUCCESS, result?.type)
        return result!!
    }

    private fun labelsFromUR(result: URDecoder.Result): String? {
        val method = ImportLabelsScanBottomSheet::class.java
            .getDeclaredMethod("labelsFromUR", URDecoder.Result::class.java)
            .apply { isAccessible = true }
        return try {
            method.invoke(ImportLabelsScanBottomSheet(), result) as String?
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    private fun libraryFailure(result: URDecoder.Result): Throwable? =
        try {
            result.ur.decodeFromRegistry()
            null
        } catch (e: Throwable) {
            e
        }

    @Test
    fun `a bytes UR with truncated CBOR is refused as null`() {
        // A byte string that announces 5 bytes and carries 1: the CBOR
        // decoder fails and the library reports it as InvalidCBORException.
        val result = frame(RegistryType.BYTES, byteArrayOf(0x58, 0x05, 0x01))
        assertTrue(
            "library threw ${libraryFailure(result)}",
            libraryFailure(result) is UR.InvalidCBORException
        )
        assertNull(labelsFromUR(result))
    }

    @Test
    fun `a bytes UR whose CBOR is not a byte string is refused as null`() {
        // CBOR integer 1: decodes, but is not the ByteString the bytes
        // registry type promises, so the library's own cast fails.
        val result = frame(RegistryType.BYTES, byteArrayOf(0x01))
        assertTrue(
            "library threw ${libraryFailure(result)}",
            libraryFailure(result) is ClassCastException
        )
        assertNull(labelsFromUR(result))
    }

    @Test
    fun `a UR of another registry type is refused before it is decoded`() {
        // cose-key is a registry type the library decodes to null, and
        // casting that null to ByteArray would throw a NullPointerException
        // the narrow catch does not cover. The bytes gate keeps it out.
        val result = frame(RegistryType.COSE_KEY, cborBytes(jsonl.toByteArray(Charsets.UTF_8)))
        assertEquals(RegistryType.COSE_KEY, result.ur.registryType)
        assertNull(libraryFailure(result))
        assertNull(labelsFromUR(result))
    }

    @Test
    fun `a bytes UR holding text that is not labels JSONL is refused as null`() {
        val text = "not a labels file, just some text in a scan"
        val result = frame(RegistryType.BYTES, cborBytes(text.toByteArray(Charsets.UTF_8)))
        assertNull(labelsFromUR(result))
    }

    /**
     * A real hummingbird UR whose decodeFromRegistry is replaced, so a
     * test can tell whether labelsFromUR reached the library.
     */
    private class CountingUr(cbor: ByteArray) : UR(RegistryType.BYTES, cbor) {
        var decodeCalls = 0
        override fun decodeFromRegistry(): Any? {
            decodeCalls++
            return super.decodeFromRegistry()
        }
    }

    private fun resultOf(ur: UR) = URDecoder.Result(ResultType.SUCCESS, ur, null)

    @Test
    fun `a bytes UR with empty CBOR is refused before the library decodes it`() {
        // The empty-payload guard returns null before decodeFromRegistry
        // runs. Without it the library throws IndexOutOfBoundsException,
        // which the catch below also turns into null, so only the call
        // count tells the two apart.
        val ur = CountingUr(ByteArray(0))
        assertEquals(0, ur.cborBytes.size)
        assertNull(labelsFromUR(resultOf(ur)))
        assertEquals("decodeFromRegistry was called", 0, ur.decodeCalls)
    }

    @Test
    fun `an IndexOutOfBoundsException from the library decode is refused as null`() {
        // A non-empty payload, so the empty-payload guard does not apply,
        // and the library decode throws the IndexOutOfBoundsException that
        // hummingbird raises for an empty CBOR list. The catch must turn
        // it into null.
        val ur = object : UR(RegistryType.BYTES, cborBytes(jsonl.toByteArray(Charsets.UTF_8))) {
            override fun decodeFromRegistry(): Any? = throw IndexOutOfBoundsException("Index 0 out of bounds for length 0")
        }
        assertNull(labelsFromUR(resultOf(ur)))
    }

    @Test
    fun `a bytes UR holding a labels JSONL line decodes to it`() {
        val result = frame(RegistryType.BYTES, cborBytes(jsonl.toByteArray(Charsets.UTF_8)))
        assertEquals(jsonl, labelsFromUR(result))
    }
}
