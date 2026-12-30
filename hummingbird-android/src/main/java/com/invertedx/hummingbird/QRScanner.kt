package com.invertedx.hummingbird

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.common.util.concurrent.ListenableFuture
import com.google.zxing.Result
import com.sparrowwallet.hummingbird.ResultType
import com.sparrowwallet.hummingbird.URDecoder
import timber.log.Timber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt


enum class QrDetectType {
    AUTO,
    QR_ONLY,
    UR_ONLY
}

class QRScanner : FrameLayout, DefaultLifecycleObserver {
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var _decodeURCallback: (result: kotlin.Result<URDecoder.Result>) -> Unit = { _ -> }
    private var _decodeQrCallback: (result: String) -> Unit = {}
    private var _type = QrDetectType.AUTO
    private val _decoder = URDecoder()
    // URDecoder is not thread-safe. setScanResult used to launch one
    // Dispatchers.Default coroutine per decoded frame, so two frames could
    // be inside receivePart at once. The lock covers the decoder read that
    // follows receivePart as well: the UI snapshot has to match the part
    // just applied, and a later frame must not paint older progress over it.
    private val decoderMutex = Mutex()
    private var _progressIndicator: CircularProgressIndicator? = null
    private var _progressMessage: TextView? = null
    private var _enableURProgress = true
    private var _scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var _urTransmissionListener: (totalFrames: Int, processedFrames: Int, progress: Double) -> Unit =
        { _, _, _ -> }
    private var cameraProviderFuture: ListenableFuture<ProcessCameraProvider> =
        ProcessCameraProvider.getInstance(this.context)
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var previewView: PreviewView? = null

    private var isScannerRunning = false
        private set
    private var lifecycleOwner: LifecycleOwner? = null
    // #71: set when a scan with camera permission starts. A re-bind while
    // that scan is still running stays in the same QRPerf session.
    private var perfSessionOpen = false

    constructor(context: Context) : super(context) {
        init(null, 0)
    }

    constructor(context: Context, attrs: AttributeSet) : super(context, attrs) {
        init(attrs, 0)
    }

    constructor(context: Context, attrs: AttributeSet, defStyle: Int) : super(
        context,
        attrs,
        defStyle
    ) {
        init(attrs, defStyle)
    }

    fun isScannerRunning(): Boolean {
        return isScannerRunning
    }

    fun setLifeCycleOwner(lifecycleOwner: LifecycleOwner) {
        lifecycleOwner.lifecycle.addObserver(this)
        this.lifecycleOwner = lifecycleOwner
    }

    override fun onResume(owner: LifecycleOwner) {
        if (!isScannerRunning) {
            startScanner()
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        if (isScannerRunning) {
            stopScanner()
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        if (isScannerRunning) {
            stopScanner()
        }
        releaseResources()
    }

    private fun releaseResources() {
        if (isScannerRunning) {
            stopScanner()
        }

        cameraExecutor.shutdown()
        try {
            if (!cameraExecutor.awaitTermination(1, TimeUnit.SECONDS)) {
                cameraExecutor.shutdownNow()
            }
        } catch (e: InterruptedException) {
            cameraExecutor.shutdownNow()
        }

        _scope.cancel()

        previewView = null
        _progressIndicator = null
        _progressMessage = null

    }

    fun setUrTransmissionListener(callback: (totalFrames: Int, processedFrames: Int, progress: Double) -> Unit) {
        this._urTransmissionListener = callback
    }

    private fun init(attrs: AttributeSet?, defStyle: Int) {
        val attributeSet = context.obtainStyledAttributes(
            attrs, R.styleable.QRScanner, defStyle, 0
        )
        inflate(context, R.layout.layout_scanner_view, this)
        _type = QrDetectType.values()[attributeSet.getInt(R.styleable.QRScanner_enableQrMode, 0)]
        previewView = findViewById(R.id.preview)
        _progressIndicator = findViewById(R.id.progressBar)
        _progressMessage = findViewById(R.id.progressMessage)
        _progressMessage?.visibility = View.GONE
    }


    fun startScanner() {
        isScannerRunning = true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            if (!perfSessionOpen) {
                perfSessionOpen = true
                QrPerf.onSessionStart()
            }
            cameraProviderFuture.addListener({
                cameraProvider = cameraProviderFuture.get()
                cameraProvider!!.unbindAll()
                val cameraSelector =
                    CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK)
                        .build()
                val viewFrameRect = Rect()
                this.getGlobalVisibleRect(viewFrameRect)
                val previewBuilder = Preview.Builder()
                preview =
                    previewBuilder.build()
                        .apply { setSurfaceProvider(previewView?.surfaceProvider) }
                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build().also {
                        it.setAnalyzer(cameraExecutor, QrCodeAnalyzer { qrResult ->
                            setScanResult(qrResult)
                        })
                    }
                camera = cameraProvider?.bindToLifecycle(
                    lifecycleOwner!!, cameraSelector, preview, imageAnalysis
                )

            }, ContextCompat.getMainExecutor(this.context))

        } else {
            Toast.makeText(context, "Permission not granted", Toast.LENGTH_SHORT).show()
        }
    }

    fun stopScanner() {
        val closingPerfSession = perfSessionOpen
        perfSessionOpen = false
        isScannerRunning = false
        cameraProvider?.unbindAll()
        camera = null
        preview = null
        cameraProvider = null
        if (closingPerfSession) {
            QrPerf.onSessionStop()
        }
    }

    private fun setScanType(type: QrDetectType) {
        this._type = type
    }

    fun setURDecodeListener(callback: (result: kotlin.Result<URDecoder.Result>) -> Unit) {
        this._decodeURCallback = callback
    }

    fun showURProgress(enable: Boolean) {
        this._enableURProgress = enable
        this.invalidate()
    }

    /**
     * Same ring and caption the UR path uses, with an exact collected/total
     * instead of the fountain percent. Callers pass a newly stored part;
     * a repeat should not call this.
     */
    @SuppressLint("SetTextI18n")
    fun showPartCount(collected: Int, total: Int) {
        if (total <= 0) return
        val shown = collected.coerceIn(0, total)
        _progressIndicator?.visibility = View.VISIBLE
        _progressIndicator?.max = total
        _progressIndicator?.setProgressCompat(shown, false)
        _progressMessage?.visibility = View.VISIBLE
        _progressMessage?.text = "$shown/$total"
    }

    /** Hides the part ring after the label scan is started over. */
    fun clearPartCount() {
        _progressIndicator?.visibility = View.GONE
        _progressMessage?.visibility = View.GONE
    }

    fun setQRDecodeListener(callback: (result: String) -> Unit) {
        this._decodeQrCallback = callback
    }

    @SuppressLint("SetTextI18n")
    private fun setScanResult(it: Result) {
        val string = it.text
        // #246: ONE dispatch point per decoded frame. This coroutine used to
        // mirror the arm below: QR_ONLY fired here AND below, and AUTO fired
        // every plain QR here AND again below through the receivePart
        // fallthrough - so each decoded frame reached the app listener
        // twice. The arm below is now the single dispatch: QR_ONLY fires
        // once on Main; AUTO routes a plain QR through its single
        // receivePart fallthrough; UR frames keep the decoder machinery.
        _scope.launch {
            try {
                if (_type == QrDetectType.QR_ONLY) {
                    withContext(Dispatchers.Main){
                        _decodeQrCallback.invoke(string)
                    }
                    return@launch
                }
                decoderMutex.withLock {
                    val snap = receivePartLocked(string)
                    if (!snap.receivedPart && snap.expectedPartCount == 0) {
                        withContext(Dispatchers.Main){
                            _decodeQrCallback.invoke(string)
                        }
                        return@withLock
                    }
                    withContext(Dispatchers.Main) {
                        if (_enableURProgress) {
                            _progressIndicator?.visibility = View.VISIBLE
                            _progressMessage?.visibility = View.VISIBLE
                            _progressIndicator?.max = 100
                            _progressIndicator?.setProgressCompat(
                                (snap.estimatedPercentComplete * 100).roundToInt(),
                                false
                            )
                            _progressMessage?.text =
                                "${(snap.estimatedPercentComplete * 100).roundToInt()}%"
                        } else {
                            _progressIndicator?.visibility = View.GONE
                            _progressMessage?.visibility = View.GONE
                        }
                        if (snap.expectedPartCount != 0) {
                            _urTransmissionListener.invoke(
                                snap.expectedPartCount,
                                snap.processedPartsCount,
                                snap.estimatedPercentComplete
                            )
                        }
                        if (snap.result != null && snap.result.type == ResultType.SUCCESS) {
                            // Once per session: a finished decoder stays in frame and
                            // this branch runs again on every later decode.
                            if (perfSessionOpen) {
                                QrPerf.onSessionComplete()
                            }
                            _progressIndicator?.setProgressCompat(
                                100,
                                false
                            )
                            _progressMessage?.text =
                                "100%"
                            val result = kotlin.Result.success(snap.result)
                            _decodeURCallback.invoke(result)
                            return@withContext
                        }
                    }
                }
            } catch (e: CancellationException) {
                // #812: cancelling _scope (for example in releaseResources()
                // when the lifecycle owner is destroyed) is not a decode
                // failure. Rethrow so the coroutine ends quietly instead of
                // logging a decode error, resetting the progress UI, or
                // handing a failure to the UR listener.
                throw e
            } catch (e: Exception) {
                Timber.e("ur-decode %s", e.javaClass.simpleName)
                withContext(Dispatchers.Main){
                    _progressIndicator?.setProgressCompat(
                        0,
                        false
                    )
                    _progressMessage?.text =
                        "0%"
                    withContext(Dispatchers.Main) {
                        val result = kotlin.Result.failure<URDecoder.Result>(Throwable(e))
                        _decodeURCallback.invoke(result)
                    }
                }
            }
        }
    }

    /**
     * Caller holds [decoderMutex]. Reads the decoder only here so the
     * snapshot cannot tear against another frame.
     */
    private fun receivePartLocked(string: String): DecoderSnap {
        val hadResult = _decoder.result != null
        val processedBefore = _decoder.processedPartsCount
        val receivedPart = _decoder.receivePart(string)
        QrPerf.noteUrOutcome(
            classifyUrPartOutcome(
                text = string,
                received = receivedPart,
                processedBefore = processedBefore,
                processedAfter = _decoder.processedPartsCount,
                hadResultBefore = hadResult,
                hasResultAfter = _decoder.result != null
            )
        )
        return DecoderSnap(
            receivedPart = receivedPart,
            expectedPartCount = _decoder.expectedPartCount,
            processedPartsCount = _decoder.processedPartsCount,
            estimatedPercentComplete = _decoder.estimatedPercentComplete,
            result = _decoder.result
        )
    }

    private data class DecoderSnap(
        val receivedPart: Boolean,
        val expectedPartCount: Int,
        val processedPartsCount: Int,
        val estimatedPercentComplete: Double,
        val result: URDecoder.Result?
    )

}