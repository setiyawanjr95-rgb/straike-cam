package id.straikcam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.Executor

/**
 * Back camera -> H.264 encoder. Encoded frames go to the [ClipRecorder], which
 * decides whether they are kept in the pre-roll buffer or written to a file.
 */
class VideoEngine(
    context: Context,
    private val support: CameraSupport,
    private val height: Int,
    private val fps: Int,
    private val sink: ClipRecorder,
    private val stabilize: Boolean,
    maxBitrate: Int,
    private val onError: (String) -> Unit,
) {
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("video").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var running = false

    /** The frame rate the camera will really deliver (may be lower than asked). */
    val actualFps: Int = support.effectiveFps(fps)

    /** Bitrate taken from the phone's own camera profile (see [CameraSupport.videoBitrate]). */
    val bitrate: Int = support.videoBitrate(height, actualFps, maxBitrate)

    /**
     * Every timestamp in the app (audio, trigger, video) lives on the elapsedRealtime clock.
     * Phones disagree on which clock the camera uses (and some encoders re-base to zero),
     * so the first video frame decides how to convert.
     */
    fun nowUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000

    // --- diagnosis: what the camera/encoder really deliver (read by the service watchdog) ---
    @Volatile private var lastFrameMs = 0L
    @Volatile var statsText = "menunggu frame..."
        private set
    @Volatile private var sensorMs = 0f
    @Volatile private var stabMode = -1
    @Volatile private var captureFailed = 0
    @Volatile private var appliedRange = ""
    private var statFrames = 0
    private var statStartMs = 0L
    private var statMaxGapMs = 0L
    private var lastLogFrameMs = 0L

    /** Milliseconds since the last encoded frame came out (0 while the camera is not running). */
    fun frameAgeMs(): Long = if (!running || lastFrameMs == 0L) 0L else SystemClock.elapsedRealtime() - lastFrameMs

    /** True from start() until stop()/release(): the camera should be running, even if the system took it away. */
    @Volatile private var wanted = false
    private var reopenPending = false
    private var reopenAttempts = 0

    /** Closes and reopens the camera + encoder (used when frames stopped coming). */
    fun restart() = handler.post { scheduleReopen("tidak ada frame", 0L) }

    /**
     * The system (or another app with higher priority) can take the camera at any time.
     * That must not end standby: keep trying to get it back, slowly, until stop()/release().
     */
    private fun scheduleReopen(why: String, delayMs: Long = REOPEN_DELAY_MS) {
        if (!wanted || reopenPending) return
        reopenPending = true
        reopenAttempts++
        statsText = "kamera terputus ($why), mencoba lagi #$reopenAttempts"
        Log.w("StraikCam", statsText)
        handler.postDelayed({
            reopenPending = false
            if (!wanted) return@postDelayed
            close()
            try {
                open()
            } catch (e: Exception) {
                close()
                scheduleReopen("gagal buka: ${e.message}", minOf(REOPEN_DELAY_MS * reopenAttempts, 15_000L))
            }
        }, delayMs)
    }

    private fun onFrameOut() {
        val now = SystemClock.elapsedRealtime()
        if (lastLogFrameMs != 0L) statMaxGapMs = maxOf(statMaxGapMs, now - lastLogFrameMs)
        lastLogFrameMs = now
        lastFrameMs = now
        reopenAttempts = 0
        if (statStartMs == 0L) statStartMs = now
        statFrames++
        val span = now - statStartMs
        if (span >= 5000) {
            statsText = "video %.1f fps (minta %d, sensor %.1f ms, jeda max %d ms, stab %d, gagal %d, AE %s)".format(
                statFrames * 1000f / span, actualFps, sensorMs, statMaxGapMs, stabMode, captureFailed, appliedRange,
            )
            Log.i("StraikCam", statsText)
            statFrames = 0; statStartMs = now; statMaxGapMs = 0
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            sensorMs = (result.get(android.hardware.camera2.CaptureResult.SENSOR_FRAME_DURATION) ?: 0L) / 1_000_000f
            stabMode = result.get(android.hardware.camera2.CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) ?: -1
        }

        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
            captureFailed++
        }
    }

    private var clockMode = -1 // 0 realtime, 1 uptime, 2 relative to first frame
    private var relativeShiftUs = 0L

    private fun toRealtimeUs(raw: Long): Long {
        val realUs = SystemClock.elapsedRealtimeNanos() / 1000
        val upUs = System.nanoTime() / 1000
        if (clockMode < 0) {
            val dReal = Math.abs(raw - realUs)
            val dUp = Math.abs(raw - upUs)
            clockMode = when {
                minOf(dReal, dUp) > 10_000_000L -> 2
                dUp < dReal -> 1
                else -> 0
            }
            if (clockMode == 2) relativeShiftUs = realUs - raw
        }
        return when (clockMode) {
            1 -> raw + (realUs - upUs)
            2 -> raw + relativeShiftUs
            else -> raw
        }
    }

    fun start() = handler.post {
        wanted = true
        if (running) return@post
        try {
            open()
        } catch (e: Exception) {
            close()
            onError("Kamera gagal dibuka: ${e.message}")
        }
    }

    fun stop() = handler.post { wanted = false; close() }

    fun release() {
        wanted = false
        handler.post { wanted = false; close() }
        thread.quitSafely()
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        clockMode = -1
        lastFrameMs = SystemClock.elapsedRealtime()
        lastLogFrameMs = 0L; statStartMs = 0L; statFrames = 0; statMaxGapMs = 0; captureFailed = 0
        val size = support.sizeFor(height) ?: throw IllegalStateException("Resolusi ${height}p tidak didukung")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, actualFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val data = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(data)
                        sink.onSample(EncodedSample(data, toRealtimeUs(info.presentationTimeUs), info.flags, isVideo = true))
                        onFrameOut()
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (e: IllegalStateException) {
                    // Codec is being stopped.
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                onError("Encoder video error: ${e.diagnosticInfo}")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                try { sink.setVideoFormat(format) } catch (e: Exception) { onError("Gagal menyiapkan video: ${e.message}") }
            }
        }
        c.setCallback(callback, handler)
        // Kamera bawaan memakai H.264 High profile (gambar lebih detail di bitrate yang sama).
        // Kalau encoder menolak, ulang dengan pengaturan standar.
        val high = runCatching {
            c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).profileLevels
                .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                .maxByOrNull { it.level }
        }.getOrNull()
        val configured = high != null && runCatching {
            val f = MediaFormat(format).apply {
                setInteger(MediaFormat.KEY_PROFILE, high.profile)
                setInteger(MediaFormat.KEY_LEVEL, high.level)
            }
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }.isSuccess
        if (!configured) {
            if (high != null) c.reset()
            c.setCallback(callback, handler)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val s = c.createInputSurface()
        c.start()
        codec = c
        surface = s
        running = true

        cameraManager.openCamera(support.cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (!running) {
                    device.close()
                    return
                }
                camera = device
                try {
                    createSession(device, s)
                } catch (e: Exception) {
                    onError("Kamera gagal mulai: ${e.message}")
                }
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                camera = null
                if (running) scheduleReopen("dipakai aplikasi lain")
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                camera = null
                if (running) scheduleReopen("error kode $error")
            }
        }, handler)
    }

    private fun createSession(device: CameraDevice, target: Surface) {
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(target)),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) {
                        s.close()
                        return
                    }
                    session = s
                    val chars = support.characteristics
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(target)
                            val range = pickFpsRange(chars)
                            appliedRange = "${range.lower}-${range.upper}"
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                            // TEMPLATE_RECORD = olahan gambar yang disetel vendor untuk video (sama
                            // dengan kamera bawaan). Pastikan 3A otomatis dan fokus kontinu video.
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            val af = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                            if (af?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            if (stabilize) {
                                val eis = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                                val ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                                // Meniru kamera bawaan: OIS (kalau ada) dan EIS dinyalakan bersamaan.
                                // Android 13+ memakai mode PREVIEW_STABILIZATION (yang dipakai kamera bawaan) kalau tersedia.
                                if (ois?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                                }
                                val previewStab = android.os.Build.VERSION.SDK_INT >= 33 &&
                                    eis?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) == true
                                if (previewStab) {
                                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                                } else if (eis?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                                }
                            }
                            if (android.os.Build.VERSION.SDK_INT >= 30 && support.zoomRatio != 1f) {
                                set(CaptureRequest.CONTROL_ZOOM_RATIO, support.zoomRatio)
                            }
                        }
                        s.setRepeatingRequest(request.build(), captureCallback, handler)
                    } catch (e: Exception) {
                        onError("Kamera gagal mulai: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onError("Kamera menolak pengaturan video ini")
                }
            },
        )
        device.createCaptureSession(config)
    }

    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int> {
        val f = actualFps
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return Range(f, f)
        return ranges.firstOrNull { it.lower == f && it.upper == f }
            ?: ranges.filter { it.upper == f }.maxByOrNull { it.lower }
            ?: ranges.filter { it.upper >= f }.minByOrNull { it.upper }
            ?: ranges.maxByOrNull { it.upper } ?: Range(f, f)
    }

    private companion object {
        const val REOPEN_DELAY_MS = 3000L
    }

    private fun close() {
        running = false
        try { session?.close() } catch (e: Exception) { }
        session = null
        try { camera?.close() } catch (e: Exception) { }
        camera = null
        try { codec?.stop() } catch (e: Exception) { }
        try { codec?.release() } catch (e: Exception) { }
        codec = null
        surface?.release()
        surface = null
    }
}
