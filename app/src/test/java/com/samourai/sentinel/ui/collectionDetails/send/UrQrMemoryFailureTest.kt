package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.invertedx.hummingbird.URQRView
import com.invertedx.hummingbird.encoder.encode.QRCodeEncoder
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UrQrMemoryFailureTest {

    @Test
    @Config(
        sdk = [34],
        application = Application::class,
        shadows = [OutOfMemoryQrEncoderShadow::class],
    )
    fun `bitmap memory failure reports encoding failure instead of escaping`() {
        val qr = URQRView(
            ApplicationProvider.getApplicationContext<Application>()
        )
        var ready = 0
        var failure: URQRView.FrameFailure? = null
        qr.setOnFramesReadyListener { ready++ }
        qr.setOnFramesFailedListener { failure = it }
        qr.maxFragmentLength = 40

        val small = UR.fromBytes(
            RegistryType.CRYPTO_PSBT.type,
            ByteArray(10) { (it + 8).toByte() },
        )
        qr.setContent(small)

        val deadline = System.currentTimeMillis() + 1_000
        while (failure == null && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }

        // #785: allocation pressure must use the same fail-closed callback
        // as other encoder failures, not kill the worker and leave no outcome.
        assertEquals(URQRView.FrameFailure.ENCODING_FAILED, failure)
        assertEquals(0, ready)
    }
}

@Implements(QRCodeEncoder::class)
class OutOfMemoryQrEncoderShadow {
    @Implementation
    fun encodeAsBitmap(): Bitmap =
        throw OutOfMemoryError("controlled bitmap allocation failure")
}
