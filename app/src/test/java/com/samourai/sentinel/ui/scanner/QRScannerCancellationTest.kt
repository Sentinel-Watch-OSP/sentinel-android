package com.samourai.sentinel.ui.scanner

import android.app.Application
import android.content.Context
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.zxing.BarcodeFormat
import com.google.zxing.Result
import com.invertedx.hummingbird.QRScanner
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.registry.RegistryType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #812: cancelling the scanner scope while a UR frame is being decoded must
 * end that coroutine quietly. It must not be logged as a decode error, must
 * not be reported to the UR listener as a decode failure, and must not reset
 * the progress ring and caption to 0%. A real decode exception keeps the
 * existing error path.
 *
 * The scanner keeps its scope, decoder lock, and progress views private, so
 * the tests reach them through reflection and drive the private per-frame
 * entry point the camera analyzer calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QRScannerCancellationTest {

    private val outcomes = CopyOnWriteArrayList<kotlin.Result<URDecoder.Result>>()
    private val logLines = CopyOnWriteArrayList<String>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            logLines.add(message)
        }
    }

    @Before
    fun plantTree() {
        Timber.plant(tree)
    }

    @After
    fun uprootTree() {
        Timber.uproot(tree)
    }

    private fun field(scanner: QRScanner, name: String): Any? =
        QRScanner::class.java.getDeclaredField(name).apply { isAccessible = true }.get(scanner)

    private fun newScanner(): QRScanner {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.setTheme(com.samourai.sentinel.R.style.AppThemeV3)
        val scanner = QRScanner(context as Context)
        scanner.setURDecodeListener { outcomes.add(it) }
        return scanner
    }

    private fun scan(scanner: QRScanner, text: String) {
        val method = QRScanner::class.java.getDeclaredMethod("setScanResult", Result::class.java)
        method.isAccessible = true
        method.invoke(scanner, Result(text, null, null, BarcodeFormat.QR_CODE))
    }

    private fun urPart(): String {
        val ur = UR.fromBytes(RegistryType.CRYPTO_PSBT.type, ByteArray(400) { (it * 3).toByte() })
        val encoder = UREncoder(ur, 30, 10, 0)
        assertTrue(encoder.seqLen > 1)
        return encoder.nextPart()
    }

    private fun caption(scanner: QRScanner) = field(scanner, "_progressMessage") as TextView
    private fun ring(scanner: QRScanner) = field(scanner, "_progressIndicator") as CircularProgressIndicator

    private fun presetProgress(scanner: QRScanner) {
        caption(scanner).text = "42%"
        ring(scanner).setProgressCompat(42, false)
    }

    private fun cancelScope(scanner: QRScanner) {
        (field(scanner, "_scope") as CoroutineScope).cancel()
    }

    private fun settle() {
        val deadline = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun decodeLogs() = logLines.filter { it.startsWith("ur-decode") }

    private fun assertCancellationWasQuiet() {
        assertEquals("cancellation was logged as a decode error", emptyList<String>(), decodeLogs())
        assertTrue("cancelled frame reported an outcome: $outcomes", outcomes.isEmpty())
    }

    @Test
    fun cancellingScopeWhileFrameWaitsOnDecoderLockIsNotADecodeFailure() {
        val scanner = newScanner()
        presetProgress(scanner)
        val mutex = field(scanner, "decoderMutex") as Mutex
        runBlocking { mutex.lock() }
        scan(scanner, urPart())
        // Give the frame coroutine time to reach the decoder lock.
        Thread.sleep(300)
        cancelScope(scanner)
        mutex.unlock()
        settle()

        assertCancellationWasQuiet()
        assertEquals("42%", caption(scanner).text.toString())
        assertEquals(42, ring(scanner).progress)
    }

    @Test
    fun cancellingScopeWhileFrameWaitsForMainIsNotADecodeFailure() {
        val scanner = newScanner()
        presetProgress(scanner)
        // The main looper stays paused, so the frame coroutine suspends on
        // the switch to Main after decoding the part.
        scan(scanner, urPart())
        Thread.sleep(300)
        cancelScope(scanner)
        settle()

        assertCancellationWasQuiet()
        assertEquals("42%", caption(scanner).text.toString())
        assertEquals(42, ring(scanner).progress)
    }

    @Test
    fun realDecodeExceptionStillReachesListenerAsFailure() {
        val scanner = newScanner()
        presetProgress(scanner)
        scanner.setUrTransmissionListener { _, _, _ -> throw IllegalStateException("decode broke") }
        scan(scanner, urPart())
        settle()

        assertEquals(1, outcomes.size)
        val failure = outcomes[0]
        assertTrue(failure.isFailure)
        assertEquals("decode broke", failure.exceptionOrNull()?.cause?.message)
        assertEquals(listOf("ur-decode IllegalStateException"), decodeLogs())
        assertEquals("0%", caption(scanner).text.toString())
        assertEquals(0, ring(scanner).progress)
    }
}
