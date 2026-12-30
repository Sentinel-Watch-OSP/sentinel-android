package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.invertedx.hummingbird.URQRView
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #706: the review's QR frames were encoded on the caller's thread -
 * the main thread, inside the Compose tap - so a many-input PSBT froze
 * the screen for seconds and the compose bar never drew. The frames are
 * built off the main thread now and handed back on it: setContent
 * returns before any frame exists, and the ready listener fires once,
 * on the main thread, for the latest content only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UrQrFramesOffMainTest {

    // Large enough to need many 40-byte fragments, like a many-input PSBT.
    private fun bigUr(seed: Int): UR =
        UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(4000) { (it * seed).toByte() })

    private fun view(): URQRView =
        URQRView(ApplicationProvider.getApplicationContext<Application>())

    private fun idleUntil(timeoutMs: Long = 20_000, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `setContent returns before the frames are built and ready fires after`() {
        val qr = view()
        var ready = 0
        var readyOnMain = true
        qr.setOnFramesReadyListener {
            ready++
            readyOnMain = readyOnMain && Looper.myLooper() == Looper.getMainLooper()
        }
        qr.maxFragmentLength = 40
        qr.setContent(bigUr(3))
        // The encode is off this thread: nothing can have landed yet,
        // because the hand-back is a main-thread message we have not run.
        assertEquals(0, ready)
        idleUntil { ready > 0 }
        assertEquals(1, ready)
        assertEquals(true, readyOnMain)
    }

    @Test
    fun `a superseded build never reports ready - only the latest content does`() {
        val qr = view()
        var ready = 0
        qr.setOnFramesReadyListener { ready++ }
        qr.maxFragmentLength = 40
        qr.setContent(bigUr(3))
        qr.setContent(bigUr(5))
        idleUntil { ready > 0 }
        // Give a stale hand-back a chance to (wrongly) land too.
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(1, ready)
    }

    private fun tinyUr(seed: Int): UR =
        UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(10) { (it + seed).toByte() })

    private fun settle(ms: Long = 400) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `the swap-in check alone refuses a superseded build's hand-back`() {
        // Cancellation off: only the generation check stands between the
        // stale hand-back and the screen.
        val qr = view()
        qr.cancelSupersededBuilds = false
        var ready = 0
        qr.setOnFramesReadyListener { ready++ }
        qr.maxFragmentLength = 40
        qr.setContent(tinyUr(1))
        qr.setContent(tinyUr(2))
        settle()
        assertEquals(1, ready)
    }

    @Test
    fun `the in-loop check alone stops a superseded build from encoding on`() {
        val qr = view()
        qr.cancelSupersededBuilds = false
        var ready = 0
        qr.setOnFramesReadyListener { ready++ }
        qr.maxFragmentLength = 40
        val big = UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(5000) { (it * 7).toByte() })
        val total = com.sparrowwallet.hummingbird.UREncoder(big, 40, 10, 0).seqLen
        assertTrue("fixture needs many frames: $total", total in 60..URQRView.MAX_FRAMES)
        qr.setContent(big)
        qr.setContent(tinyUr(3))
        settle(1000)
        assertEquals(1, ready)
        // The tiny build encoded one frame; the stale one stopped well short of all of its own.
        assertTrue("encoded ${qr.framesEncoded.get()} of $total + 1", qr.framesEncoded.get() < total / 2)
    }

    @Test
    fun `a payload over the frame cap reports that limit and never ready`() {
        val qr = view()
        var ready = 0
        var failure: URQRView.FrameFailure? = null
        qr.setOnFramesReadyListener { ready++ }
        qr.setOnFramesFailedListener { failure = it }
        qr.maxFragmentLength = 40
        val huge = UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(40_000) { it.toByte() })
        assertTrue(com.sparrowwallet.hummingbird.UREncoder(huge, 40, 10, 0).seqLen > URQRView.MAX_FRAMES)
        qr.setContent(huge)
        idleUntil { failure != null }
        settle(100)
        // #785: this is a QR transport limit, not a broken PSBT. The
        // review uses this distinction to retain the file-export path.
        assertEquals(URQRView.FrameFailure.FRAME_LIMIT_EXCEEDED, failure)
        assertEquals(0, ready)
        assertEquals(0, qr.framesEncoded.get())
    }

    @Test
    fun `clear cancels the build in flight and forgets the content`() {
        val qr = view()
        var ready = 0
        qr.setOnFramesReadyListener { ready++ }
        qr.maxFragmentLength = 40
        qr.setContent(bigUr(3))
        qr.clear()
        settle(600)
        assertEquals(0, ready)
        assertEquals(null, qr.getUR())
    }

    @Test
    fun `a superseded build never reports failure either`() {
        val qr = view()
        var failed = 0
        qr.setOnFramesFailedListener { failed++ }
        qr.maxFragmentLength = 40
        qr.setContent(UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(40_000) { it.toByte() }))
        qr.setContent(tinyUr(4))
        settle(500)
        assertEquals(0, failed)
    }
}
