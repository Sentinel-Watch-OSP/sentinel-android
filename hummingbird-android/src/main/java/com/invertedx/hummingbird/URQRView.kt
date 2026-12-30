package com.invertedx.hummingbird


import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import com.google.zxing.BarcodeFormat
import com.invertedx.hummingbird.encoder.Contents
import com.invertedx.hummingbird.encoder.encode.QRCodeEncoder
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.registry.RegistryType
import kotlinx.coroutines.*
import java.nio.charset.Charset


//Draws animated QR codes
class URQRView : View {

    private var _minFragmentLength = 10
    private var _maxFragmentLength = 100
    private var _currentFrame = 0
    private var _qrMargin = 1
    private var qrRect = Rect(0, 0, width, height)
    private var _job: Job? = null
    private val bitmapList = arrayListOf<Bitmap?>()
    private var _fps = 12
    private var _ur: UR? = null
    private var _content: String = ""
    private var scope = CoroutineScope(Dispatchers.Unconfined) + SupervisorJob()
    private var onFramesReady: (() -> Unit)? = null
    private var urTransmissionListener: (totalFrames: Int, currentFrame: Int) -> Unit = { _, _ -> }

    var fps: Int?
        get() = _fps
        set(value) {
            if (value != null) {
                _fps = value
                restart()
            }
        }


    var maxFragmentLength: Int?
        get() = _maxFragmentLength
        set(value) {
            if (value != null) {
                _maxFragmentLength = value
                makeUR()
            }
        }

    var content: String?
        get() = _content
        set(value) {
            if (value != null) {
                _content = value
                this._ur = UR.fromBytes(_content.toByteArray())
                makeUR()
            }
        }


    var qrMargin: Int?
        get() = _qrMargin
        set(value) {
            if (value != null) {
                _qrMargin = value
                makeUR()
            }
        }

    fun setContent(type: RegistryType, content: String) {
        this._ur = UR.fromBytes(type.type, content.toByteArray())
        this._content = content
        this.makeUR()
    }

    fun getUR(): UR? {
        return this._ur
    }

    fun setContent(ur: UR) {
        this._ur = ur
        this._content = ur.toBytes().decodeToString()
        this.makeUR()
    }

    var minFragmentLength: Int?
        get() = _minFragmentLength
        set(value) {
            if (value != null) {
                _minFragmentLength = value
                makeUR()
            }
        }

    fun setUrTransmissionListener(callback: (totalFrames: Int, currentFrame: Int) -> Unit) {
        this.urTransmissionListener = callback
    }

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


    private fun init(attrs: AttributeSet?, defStyle: Int) {
        val a = context.obtainStyledAttributes(
            attrs, R.styleable.URQRView, defStyle, 0
        )
        _qrMargin = a.getInt(R.styleable.URQRView_margin, 1)
        a.getString(R.styleable.URQRView_qrcontent)?.let {
            _content = it
            this._ur = UR.fromBytes(it.toByteArray())
        }
        _fps = a.getInt(R.styleable.URQRView_fps, 12)
        a.recycle()
        makeUR()
    }


    // #706: bumped on every makeUR and on clear(), so a build for a
    // superseded content never lands over a newer one - and stops
    // encoding frames nobody will see (the setters below each call
    // makeUR, so one compose used to encode the previous PSBT's frames
    // first).
    @Volatile
    private var generation = 0

    // The encode in flight, so a newer build, clear() or detach cancels it.
    private var encodeJob: Job? = null

    // The width the frames on screen were encoded at; 0 when the view had
    // no width yet (still GONE) - the frames are then rebuilt on size.
    private var encodedSize = -1

    /**
     * #785: an unavailable QR is not necessarily a broken PSBT. The frame
     * cap is a transport limitation and has a file-export fallback; an
     * encoder exception remains a fail-closed review error.
     */
    enum class FrameFailure {
        FRAME_LIMIT_EXCEEDED,
        ENCODING_FAILED,
    }

    private var onFramesFailed: ((FrameFailure) -> Unit)? = null

    /**
     * Test seams, not for production callers. A superseding build normally
     * cancels the encode in flight AND stops it through the generation
     * counter; switching the cancel off lets a test see that the counter
     * alone keeps a stale build from landing or running on.
     */
    @Volatile
    var cancelSupersededBuilds = true

    /** Frames encoded since creation, for the same tests. */
    val framesEncoded = java.util.concurrent.atomic.AtomicInteger()

    /**
     * #706: called on the main thread once the frames of the latest
     * content are built and the loop is running. Not called for a
     * build that was superseded, cancelled or failed.
     */
    fun setOnFramesReadyListener(callback: (() -> Unit)?) {
        onFramesReady = callback
    }

    /**
     * #706/#785: called on the main thread when the latest content cannot
     * be drawn as an animated QR. The reason distinguishes the frame cap
     * from an encoding exception. The view is left empty. Never called
     * for a superseded or cancelled build.
     */
    fun setOnFramesFailedListener(callback: ((FrameFailure) -> Unit)?) {
        onFramesFailed = callback
    }

    /**
     * #706: drop everything - cancel the encode, stop the loop, recycle
     * the frames, forget the content and the listeners. The Send screen
     * calls this when a review closes or is cancelled, so a late encode
     * can never paint frames of a PSBT that is no longer reviewed.
     */
    fun clear() {
        generation++
        encodeJob?.cancel()
        encodeJob = null
        stopLoop()
        recycleFrames()
        _ur = null
        _content = ""
        encodedSize = -1
        onFramesReady = null
        onFramesFailed = null
        invalidate()
    }

    private fun recycleFrames() {
        val old = ArrayList(bitmapList)
        bitmapList.clear()
        old.forEach { if (it != null && !it.isRecycled) it.recycle() }
    }

    //calculates the QR frames and create QR bitmaps
    //#706: the zxing encode and the bitmap fill of every frame ran on the
    //caller's thread (Dispatchers.Unconfined) - the main thread for the
    //Send review, seconds for a many-input PSBT. Frames are now built on
    //Dispatchers.Default and swapped in on the main thread. Setters are
    //main-thread doors, as before.
    //[keepFrames]: a rebuild at a new width keeps the frames on screen
    //until the new ones land, so the card does not blink.
    private fun makeUR(keepFrames: Boolean = false) {
        val gen = ++generation
        if (cancelSupersededBuilds) encodeJob?.cancel()
        encodeJob = null
        if (!keepFrames) {
            stopLoop()
            recycleFrames()
        }
        val ur = _ur ?: return
        val maxLength = _maxFragmentLength
        val minLength = _minFragmentLength
        val margin = _qrMargin
        val size = width.coerceAtMost(MAX_BITMAP_PX)
        encodeJob = CoroutineScope(Dispatchers.Default).launch {
            val frames = arrayListOf<Bitmap?>()
            var failure: FrameFailure? = null
            try {
                val encoder = UREncoder(ur, maxLength, minLength, 0)
                if (encoder.isSinglePart) {
                    val qrCodeEncoder = QRCodeEncoder(
                        ur.toBytes().toString(Charset.defaultCharset()),
                        null,
                        Contents.Type.TEXT,
                        BarcodeFormat.QR_CODE.toString(),
                        size,
                        1
                    )
                    frames.add(qrCodeEncoder.encodeAsBitmap())
                    framesEncoded.incrementAndGet()
                } else if (encoder.seqLen > MAX_FRAMES) {
                    // A payload this large would hold hundreds of bitmaps.
                    // #785: the bytes remain exportable; only QR is unavailable.
                    failure = FrameFailure.FRAME_LIMIT_EXCEEDED
                } else {
                    while (!encoder.isComplete) {
                        ensureActive()
                        if (gen != generation) return@launch
                        val qrCodeEncoder = QRCodeEncoder(
                            encoder.nextPart(),
                            null,
                            Contents.Type.TEXT,
                            BarcodeFormat.QR_CODE.toString(),
                            size,
                            margin
                        )
                        frames.add(qrCodeEncoder.encodeAsBitmap())
                        framesEncoded.incrementAndGet()
                    }
                }
            } catch (e: CancellationException) {
                frames.recycleAll()
                throw e
            } catch (e: OutOfMemoryError) {
                // Bitmap allocation can exhaust the heap. Use the same
                // fail-closed path as an encoder exception; the frames are
                // recycled below and PSBT contents are never logged.
                failure = FrameFailure.ENCODING_FAILED
            } catch (e: Exception) {
                // Other Errors, such as stack overflow, are not caught.
                // Nothing is logged: the release logcat gate allows no
                // new log site here, and the PSBT must not reach one.
                failure = FrameFailure.ENCODING_FAILED
            }
            if (failure != null) frames.recycleAll()
            withContext(Dispatchers.Main) {
                if (gen != generation) {
                    frames.recycleAll()
                    return@withContext
                }
                val result = failure
                if (result != null) {
                    if (!keepFrames) encodedSize = -1
                    onFramesFailed?.invoke(result)
                    return@withContext
                }
                stopLoop()
                recycleFrames()
                bitmapList.addAll(frames)
                encodedSize = size
                startLoop()
                invalidate()
                onFramesReady?.invoke()
            }
        }
    }

    private fun MutableList<Bitmap?>.recycleAll() {
        forEach { if (it != null && !it.isRecycled) it.recycle() }
        clear()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        qrRect = Rect(0, 0, width, height)
        // #706: frames encoded while the view had no width (it starts GONE
        // inside the review sheet) are the minimum size - rebuild them at
        // the real width once it is known.
        if (_ur != null && w > 0 && encodedSize != w.coerceAtMost(MAX_BITMAP_PX)) {
            makeUR(keepFrames = true)
        }
    }

    private fun startLoop() {
        // #706: frames land asynchronously now - a loop over no frames
        // would walk past the list's end once they do.
        if (bitmapList.isEmpty()) return
        if (bitmapList.size == 1) {
            invalidate()
            return
        }
        _job = scope.launch {
            while (scope.isActive) {
                delay((1000 / _fps).toLong())
                if (bitmapList.size == _currentFrame + 1) {
                    _currentFrame = 0
                } else {
                    _currentFrame += 1
                }
                withContext(Dispatchers.Main) {
                    urTransmissionListener.invoke(bitmapList.size, _currentFrame)
                    invalidate()
                }
            }
        }
    }

    private fun restart() {
        stopLoop()
        startLoop()
    }

    private fun stopLoop() {
        _job?.cancel()
        _currentFrame = 0
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (_currentFrame < bitmapList.size) {
            bitmapList[_currentFrame]?.let {
                if (!it.isRecycled) canvas.drawBitmap(it, null, qrRect, null)
            }
        }
    }

    override fun onDetachedFromWindow() {
        // #706: a detached view neither keeps encoding nor holds frames.
        generation++
        encodeJob?.cancel()
        encodeJob = null
        _job?.cancel()
        recycleFrames()
        encodedSize = -1
        super.onDetachedFromWindow()
    }

    companion object {
        private const val TAG = "URQRView"

        /**
         * #706: most animated frames the view will build. 40-byte
         * fragments put this near 8 KB of PSBT; larger goes to the
         * file/share doors.
         */
        const val MAX_FRAMES = 200

        /** #706: widest bitmap a frame is encoded at, in pixels. */
        private const val MAX_BITMAP_PX = 720
    }
}
