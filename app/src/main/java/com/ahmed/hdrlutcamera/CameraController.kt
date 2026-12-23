package com.ahmed.hdrlutcamera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.BlackLevelPattern
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.roundToLong

/**
 * Owns the Camera2 preview session (GLSurfaceView SurfaceTexture) and the RAW_SENSOR
 * ImageReader used by the shutter button.
 *
 * Phase 3 shutter flow: one 5-frame RAW burst with manual exposure taken from the latest
 * preview CaptureResult, at EV -2.0, -1.0, 0.0, 0.0, -1.0. The C++17 pipeline aligns,
 * merges, demosaics and renders the burst, then the JPEG goes to MediaStore.
 *
 * Threading:
 *  - All camera/session state lives on "CameraThread".
 *  - The RAW ImageReader and the burst CaptureCallback run on "StillCaptureThread", so
 *    every Image and its CaptureResult are paired by SENSOR_TIMESTAMP.
 *  - The C++17 pipeline and JPEG encoding run on "RawProcessThread".
 *  - Every Image is closed right after its RAW plane is copied into native memory.
 */
class CameraController(
    private val context: Context,
    private val lutAssetPath: String,
    private val listener: Listener
) {

    interface Listener {
        fun onPreviewStarted(previewSize: Size, sensorOrientation: Int)
        fun onCameraError(message: String)
        fun onStillStarted(fastMode: Boolean)
        fun onStillSaved(uri: String, fastMode: Boolean)
        fun onStillError(message: String)
        fun onCameraActive(cameraLabel: String, lensFacing: Int, hasFlash: Boolean, torchOn: Boolean)
        fun onCameraNotice(message: String)
        fun onRecordingStarted()
        fun onRecordingStopped(uri: String)
        fun onRecordingError(message: String)
    }

    /** Fast photo mode: one JPEG from the camera. HDR mode: the 5-frame RAW burst. */
    private enum class CaptureMode { HDR, FAST }

    private val cameraThread = HandlerThread("CameraThread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val captureThread = HandlerThread("StillCaptureThread").apply { start() }
    private val captureHandler = Handler(captureThread.looper)
    private val processThread = HandlerThread("RawProcessThread").apply { start() }
    private val processHandler = Handler(processThread.looper)

    // The fields below are touched on the camera thread only.
    @Volatile
    private var generation = 0
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var sensorOrientation = 90
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var noiseReductionModes: IntArray? = null
    private var edgeModes: IntArray? = null
    private var afModes: IntArray? = null
    private var awbModes: IntArray? = null
    private var blackPattern: BlackLevelPattern? = null
    private var exposureRange: Range<Long>? = null
    private var sensitivityRange: Range<Int>? = null
    private var latestExposureTimeNs: Long? = null
    private var latestSensitivity: Int? = null
    private var latestFrameDurationNs: Long? = null

    // Values set during openCamera() and read by the capture thread.
    @Volatile
    private var arrangement = -1
    @Volatile
    private var whiteLevel = 1023f
    @Volatile
    private var rawProcessor: RawProcessor? = null
    @Volatile
    private var pendingRotation = 0
    @Volatile
    private var zoomRatio = 1f
    @Volatile
    private var torchEnabled = false

    // Camera switching and preview request state (camera thread only).
    private var usableCameraIds: List<String> = emptyList()
    private var cameraIndex = 0
    private var activeArray: Rect? = null
    private var maxZoomRatio = 1f
    private var hasFlashUnit = false
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewCaptureCallback: CameraCaptureSession.CaptureCallback? = null
    private var lastPreviewTarget: Surface? = null

    // Photo / video mode state (camera thread only).
    private var captureMode = CaptureMode.HDR
    private var videoMode = false
    private var recording = false
    private var mediaRecorder: MediaRecorder? = null
    private var videoUri: Uri? = null
    private var videoPfd: ParcelFileDescriptor? = null
    private var videoSize: Size? = null
    private var videoStabModes: IntArray? = null

    private val executor = Executor { command -> cameraHandler.post(command) }

    // Shared state for one in-flight RAW burst. Guarded by rawLock.
    private val rawLock = Any()
    private var stillInFlight = false
    private var burstDispatched = false
    private var fastImageReceived = false
    private var imageCount = 0
    private var resultCount = 0
    private val receivedImages = ArrayList<RawImageData>()
    private val resultsByTimestamp = HashMap<Long, RawResultData>()
    private val matchedFrames = ArrayList<MatchedFrame>()

    private class RawImageData(val timestamp: Long, val slot: Int, val width: Int, val height: Int)

    private class RawResultData(
        val black: FloatArray,
        val gains: FloatArray,
        val ccm: FloatArray,
        val exposureTimeNs: Long
    )

    private class MatchedFrame(
        val timestamp: Long,
        val image: RawImageData,
        val result: RawResultData
    )

    private val captureTimeout = Runnable {
        var timedOut = false
        synchronized(rawLock) {
            if (stillInFlight && !burstDispatched) {
                clearBurstStateLocked()
                timedOut = true
            }
        }
        if (timedOut) {
            listener.onStillError("The camera did not deliver all 5 RAW frames in time. Please try again.")
        }
    }

    private val fastTimeout = Runnable {
        var timedOut = false
        synchronized(rawLock) {
            if (stillInFlight && !fastImageReceived) {
                clearBurstStateLocked()
                timedOut = true
            }
        }
        if (timedOut) {
            listener.onStillError("The photo did not save in time. Please try again.")
        }
    }

    /** Opens the camera and starts the preview into [previewTarget]. Safe to call repeatedly. */
    fun open(previewTarget: Surface) {
        lastPreviewTarget = previewTarget
        cameraHandler.post {
            val gen = ++generation
            releaseInternal()
            openCamera(gen, previewTarget)
        }
    }

    /** Closes the capture session, camera device and RAW reader. */
    fun close() {
        cameraHandler.post {
            generation++
            torchEnabled = false
            releaseInternal()
        }
    }

    /** Takes one photo: fast single JPEG or the 5-frame RAW HDR burst, saved to MediaStore. */
    fun takePicture() {
        cameraHandler.post { takePictureInternal() }
    }

    /** Chooses fast single-JPEG photos (about 1 s) or the 5-frame RAW HDR burst. */
    fun setFastPhotoMode(fast: Boolean) {
        cameraHandler.post {
            val newMode = if (fast) CaptureMode.FAST else CaptureMode.HDR
            if (newMode == captureMode) return@post
            captureMode = newMode
            reopenPreviewIfOpen()
        }
    }

    /** Switches between photo mode and video mode. Stops a running recording first. */
    fun setVideoMode(enabled: Boolean) {
        cameraHandler.post {
            if (videoMode == enabled) return@post
            if (recording) stopRecordingInternal()
            videoMode = enabled
        }
    }

    /** Starts video recording to the gallery. The caller must be in video mode. */
    fun startRecording() {
        cameraHandler.post { startRecordingInternal() }
    }

    /** Stops video recording and saves the clip to the gallery. */
    fun stopRecording() {
        cameraHandler.post { stopRecordingInternal() }
    }

    /** Switches to the next camera lens that supports HDR RAW capture. */
    fun switchCamera() {
        cameraHandler.post { switchCameraInternal() }
    }

    /** Sets the digital zoom for the viewfinder and the next HDR photo. */
    fun setZoom(ratio: Float) {
        cameraHandler.post {
            zoomRatio = ratio.coerceIn(1f, maxZoomRatio)
            applyPreviewRequest()
        }
    }

    /** Turns the continuous light (torch) on or off for the current back camera. */
    fun setTorch(enabled: Boolean) {
        cameraHandler.post {
            torchEnabled = enabled && hasFlashUnit
            applyPreviewRequest()
        }
    }

    /** Releases everything and stops the worker threads. Call from Activity.onDestroy(). */
    fun shutdown() {
        cameraHandler.post {
            generation++
            releaseInternal()
            cameraThread.quitSafely()
            captureThread.quitSafely()
            processHandler.post {
                rawProcessor?.close()
                rawProcessor = null
                processThread.quitSafely()
            }
        }
    }

    private fun openCamera(gen: Int, previewTarget: Surface) {
        try {
            if (!context.hasCameraPermission()) {
                listener.onCameraError("Camera permission is missing.")
                return
            }
            if (!previewTarget.isValid) {
                listener.onCameraError("The preview surface is not ready.")
                return
            }
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (manager == null) {
                listener.onCameraError("The camera service is not available on this device.")
                return
            }
            val ids = manager.cameraIdList
            if (ids.isEmpty()) {
                listener.onCameraError("No camera was found on this device.")
                return
            }
            // Only cameras with RAW and manual exposure can run the HDR burst.
            val usable = ids.filter { id ->
                val caps = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                    caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            }
            if (usable.isNotEmpty()) {
                usableCameraIds = usable
                if (cameraIndex !in usable.indices) cameraIndex = 0
            }
            val cameraId = if (usableCameraIds.isNotEmpty() && cameraIndex in usableCameraIds.indices) {
                usableCameraIds[cameraIndex]
            } else {
                val backId = ids.firstOrNull {
                    manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                }
                backId ?: ids[0]
            }
            val characteristics = manager.getCameraCharacteristics(cameraId)

            val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: IntArray(0)
            if (!capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                listener.onCameraError(
                    "This phone does not support RAW capture. The app needs RAW support for HDR, " +
                        "so the camera was not started."
                )
                return
            }

            // Read the Bayer arrangement instead of assuming RGGB.
            val arrangementValue =
                characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            if (arrangementValue == null || arrangementValue !in 0..3) {
                listener.onCameraError(
                    "This phone's RAW sensor does not use a Bayer pattern (RGGB, GRBG, GBRG or " +
                        "BGGR), so the app cannot process its RAW photos."
                )
                return
            }

            // HDR burst needs manual exposure, so the camera must support manual sensor control.
            if (!capabilities.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
                )
            ) {
                listener.onCameraError(
                    "This phone's RAW camera does not support manual exposure, so the HDR burst " +
                        "cannot run."
                )
                return
            }

            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                listener.onCameraError("The camera did not report its supported sizes.")
                return
            }
            val previewSize = choosePreviewSize(map.getOutputSizes(SurfaceTexture::class.java))
            val rawSize = chooseRawSize(map.getOutputSizes(ImageFormat.RAW_SENSOR))
            if (previewSize == null) {
                listener.onCameraError("The camera did not report a usable preview size.")
                return
            }
            if (rawSize == null) {
                listener.onCameraError("The camera did not report a usable RAW size.")
                return
            }

            // Prepare the native pipeline and its LUT before opening the camera.
            if (rawProcessor == null) {
                val processor = try {
                    val lut = context.assets.open(lutAssetPath).bufferedReader().use {
                        CubeLut.load(it)
                    }
                    RawProcessor().also { it.loadLut(lut) }
                } catch (e: Throwable) {
                    listener.onCameraError(
                        "The RAW processor could not start: ${e.message ?: e.javaClass.simpleName}"
                    )
                    return
                }
                rawProcessor = processor
            }

            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            noiseReductionModes = characteristics.get(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
            )
            edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            awbModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            blackPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            sensitivityRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                ?.toFloat() ?: 1023f
            arrangement = arrangementValue
            latestExposureTimeNs = null
            latestSensitivity = null
            latestFrameDurationNs = null
            activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            maxZoomRatio = (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?: 1f).coerceAtLeast(1f)
            zoomRatio = zoomRatio.coerceIn(1f, maxZoomRatio)
            hasFlashUnit = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                lensFacing == CameraCharacteristics.LENS_FACING_BACK
            torchEnabled = torchEnabled && hasFlashUnit
            videoStabModes = characteristics.get(
                CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
            )
            videoSize = chooseVideoSize(map.getOutputSizes(MediaRecorder::class.java))

            // Fast photo mode uses the camera's own JPEG encoder (one frame, about 1 s).
            // HDR mode uses the RAW_SENSOR reader for the 5-frame burst (7 buffers).
            val captureSurface: Surface
            if (captureMode == CaptureMode.FAST) {
                val jpegSize = choosePreviewSize(map.getOutputSizes(ImageFormat.JPEG)) ?: previewSize
                val jpeg = ImageReader.newInstance(
                    jpegSize.width,
                    jpegSize.height,
                    ImageFormat.JPEG,
                    JPEG_MAX_IMAGES
                )
                jpeg.setOnImageAvailableListener({ r -> onJpegImageAvailable(gen, r) }, captureHandler)
                jpegReader = jpeg
                captureSurface = jpeg.surface
            } else {
                val reader = ImageReader.newInstance(
                    rawSize.width,
                    rawSize.height,
                    ImageFormat.RAW_SENSOR,
                    RAW_MAX_IMAGES
                )
                reader.setOnImageAvailableListener({ r -> onRawImageAvailable(gen, r) }, captureHandler)
                rawReader = reader
                captureSurface = reader.surface
            }

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    createSession(gen, camera, previewTarget, captureSurface, previewSize)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (gen == generation) {
                        cameraDevice = null
                        captureSession = null
                        listener.onCameraError("The camera was disconnected.")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (gen == generation) {
                        cameraDevice = null
                        captureSession = null
                        listener.onCameraError("The camera reported an error (code $error).")
                    }
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            if (gen == generation) listener.onCameraError("The camera could not be opened: ${e.message}")
        } catch (e: SecurityException) {
            if (gen == generation) listener.onCameraError("Camera permission is missing.")
        } catch (e: Exception) {
            if (gen == generation) listener.onCameraError("The camera could not be started: ${e.message}")
        }
    }

    private fun createSession(
        gen: Int,
        camera: CameraDevice,
        previewTarget: Surface,
        captureSurface: Surface,
        previewSize: Size
    ) {
        try {
            val configs = listOf(
                OutputConfiguration(previewTarget),
                OutputConfiguration(captureSurface)
            )
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                configs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != generation) {
                            session.close()
                            return
                        }
                        captureSession = session
                        startPreview(gen, camera, session, previewTarget, previewSize)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen == generation) {
                            listener.onCameraError("The camera preview session failed to configure.")
                        }
                    }
                }
            )
            camera.createCaptureSession(sessionConfiguration)
        } catch (e: Exception) {
            if (gen == generation) {
                listener.onCameraError("The camera session could not be created: ${e.message}")
            }
        }
    }

    private fun startPreview(
        gen: Int,
        camera: CameraDevice,
        session: CameraCaptureSession,
        previewTarget: Surface,
        previewSize: Size
    ) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(previewTarget)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            if (awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) == true) {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }
            // Keep the latest preview exposure settings for the manual burst capture.
            val previewCallback = resultCallback(gen)
            previewRequestBuilder = builder
            previewCaptureCallback = previewCallback
            applyPreviewRequest()
            val facingName = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                "Front"
            } else {
                "Back"
            }
            val label = if (usableCameraIds.size > 1) {
                "$facingName camera ${cameraIndex + 1} of ${usableCameraIds.size}"
            } else {
                "$facingName camera"
            }
            listener.onCameraActive(label, lensFacing, hasFlashUnit, torchEnabled)
            listener.onPreviewStarted(previewSize, sensorOrientation)
        } catch (e: Exception) {
            if (gen == generation) {
                listener.onCameraError("The camera preview could not start: ${e.message}")
            }
        }
    }

    /** Saves the latest metered exposure values from the preview frames. */
    private fun resultCallback(gen: Int): CameraCaptureSession.CaptureCallback {
        return object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                s: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                if (gen != generation) return
                val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                if (exposure != null && exposure > 0L) latestExposureTimeNs = exposure
                val sensitivity = result.get(CaptureResult.SENSOR_SENSITIVITY)
                if (sensitivity != null && sensitivity > 0) latestSensitivity = sensitivity
                val frameDuration = result.get(CaptureResult.SENSOR_FRAME_DURATION)
                if (frameDuration != null && frameDuration > 0L) latestFrameDurationNs = frameDuration
            }
        }
    }

    /** Re-sends the preview request with the current zoom crop and torch state. */
    private fun applyPreviewRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val callback = previewCaptureCallback ?: return
        try {
            cropRegion()?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
            if (hasFlashUnit) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            session.setRepeatingRequest(builder.build(), callback, cameraHandler)
        } catch (e: Exception) {
            // The next preview frame or capture attempt will report any real failure.
        }
    }

    /** Centre crop of the active array for the current zoom ratio. */
    private fun cropRegion(): Rect? {
        val active = activeArray ?: return null
        val width = active.width()
        val height = active.height()
        if (width <= 0 || height <= 0) return null
        val zoom = zoomRatio.coerceIn(1f, maxZoomRatio)
        val cropWidth = (width / zoom).toInt().coerceAtLeast(2)
        val cropHeight = (height / zoom).toInt().coerceAtLeast(2)
        val left = active.left + (width - cropWidth) / 2
        val top = active.top + (height - cropHeight) / 2
        return Rect(left, top, left + cropWidth, top + cropHeight)
    }

    /** Cycles to the next RAW-capable camera. Runs on the camera thread. */
    private fun switchCameraInternal() {
        if (recording) {
            listener.onCameraNotice("Stop the video before you switch camera.")
            return
        }
        val target = lastPreviewTarget
        if (target == null || !target.isValid) {
            listener.onCameraNotice("The preview is not ready yet.")
            return
        }
        if (usableCameraIds.size <= 1) {
            listener.onCameraNotice("This phone has only one HDR camera.")
            return
        }
        cameraIndex = (cameraIndex + 1) % usableCameraIds.size
        torchEnabled = false
        val gen = ++generation
        releaseInternal()
        openCamera(gen, target)
    }

    /** Reopens the camera after a photo mode change so the session has the right reader. */
    private fun reopenPreviewIfOpen() {
        if (recording || videoMode) return
        val target = lastPreviewTarget ?: return
        if (!target.isValid || cameraDevice == null) return
        val gen = ++generation
        releaseInternal()
        openCamera(gen, target)
    }

    private fun takePictureInternal() {
        val gen = generation
        val device = cameraDevice
        val session = captureSession
        if (device == null || session == null) {
            listener.onStillError("The camera is not ready yet.")
            return
        }
        if (videoMode) {
            listener.onStillError("Photos are off in video mode.")
            return
        }
        if (captureMode == CaptureMode.FAST) {
            takeFastPhotoInternal(gen, device, session)
            return
        }
        val reader = rawReader
        if (reader == null) {
            listener.onStillError("The camera is not ready yet.")
            return
        }
        val busy = synchronized(rawLock) { stillInFlight }
        if (busy) {
            listener.onStillError("A photo is still being saved. Please wait.")
            return
        }
        if (!context.hasCameraPermission()) {
            listener.onStillError("Camera permission is missing.")
            return
        }
        // Manual exposure comes from the latest preview CaptureResult.
        val baseExposure = latestExposureTimeNs
        val baseSensitivity = latestSensitivity
        if (baseExposure == null || baseExposure <= 0L || baseSensitivity == null || baseSensitivity <= 0) {
            listener.onStillError("The camera is still preparing. Please wait a moment and try again.")
            return
        }
        val sensitivityBounds = sensitivityRange
        val sensitivity = if (sensitivityBounds != null) {
            baseSensitivity.coerceIn(sensitivityBounds.lower, sensitivityBounds.upper)
        } else {
            baseSensitivity
        }
        val exposureMin = exposureRange?.lower ?: 1L
        val exposureMax = exposureRange?.upper ?: Long.MAX_VALUE
        val frameDuration = latestFrameDurationNs
        try {
            val requests = ArrayList<CaptureRequest>(BURST_FRAMES)
            for (factor in BURST_EV_FACTORS) {
                val exposure = (baseExposure.toDouble() * factor).roundToLong()
                    .coerceIn(exposureMin, exposureMax)
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                builder.addTarget(reader.surface)
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                // Manual exposure: same ISO for all 5 frames, shorter exposure for -1 and -2 EV.
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, sensitivity)
                cropRegion()?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
                if (hasFlashUnit && torchEnabled) {
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
                if (frameDuration != null && frameDuration > 0L) {
                    builder.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(frameDuration, exposure))
                }
                if (awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) == true) {
                    builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                }
                // Turn off the phone maker's noise reduction and edge sharpening during capture.
                if (noiseReductionModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) == true) {
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                }
                if (edgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true) {
                    builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                }
                requests.add(builder.build())
            }
            pendingRotation = jpegOrientation()
            synchronized(rawLock) {
                clearBurstStateLocked()
                stillInFlight = true
            }
            listener.onStillStarted(false)
            cameraHandler.removeCallbacks(captureTimeout)
            cameraHandler.postDelayed(captureTimeout, RAW_CAPTURE_TIMEOUT_MS)
            session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    onRawCaptureCompleted(gen, result)
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    failRaw(gen, "One of the RAW burst photos failed. Please try again.")
                }

                override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
                    failRaw(gen, "The camera stopped the RAW burst. Please try again.")
                }
            }, captureHandler)
        } catch (e: Exception) {
            synchronized(rawLock) { clearBurstStateLocked() }
            cameraHandler.removeCallbacks(captureTimeout)
            listener.onStillError("The HDR photo capture could not start: ${e.message}")
        }
    }

    /** Fast photo mode: one JPEG from the camera, saved to MediaStore in about one second. */
    private fun takeFastPhotoInternal(gen: Int, device: CameraDevice, session: CameraCaptureSession) {
        val reader = jpegReader
        if (reader == null) {
            listener.onStillError("The camera is not ready yet.")
            return
        }
        val busy = synchronized(rawLock) { stillInFlight }
        if (busy) {
            listener.onStillError("A photo is still being saved. Please wait.")
            return
        }
        if (!context.hasCameraPermission()) {
            listener.onStillError("Camera permission is missing.")
            return
        }
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            if (awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) == true) {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }
            cropRegion()?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
            if (hasFlashUnit) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
            synchronized(rawLock) {
                clearBurstStateLocked()
                stillInFlight = true
            }
            listener.onStillStarted(true)
            cameraHandler.removeCallbacks(fastTimeout)
            cameraHandler.postDelayed(fastTimeout, FAST_CAPTURE_TIMEOUT_MS)
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    failFast(gen, "The photo capture failed. Please try again.")
                }

                override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
                    failFast(gen, "The camera stopped the photo capture. Please try again.")
                }
            }, captureHandler)
        } catch (e: Exception) {
            synchronized(rawLock) { clearBurstStateLocked() }
            cameraHandler.removeCallbacks(fastTimeout)
            listener.onStillError("The fast photo capture could not start: ${e.message}")
        }
    }

    /** Runs on the capture thread. Reads the JPEG from the camera and saves it to MediaStore. */
    private fun onJpegImageAvailable(gen: Int, reader: ImageReader) {
        val image: Image? = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            failFast(gen, "The photo could not be read from the camera.")
            return
        }
        val bytes: ByteArray? = try {
            val buffer = image.planes[0].buffer
            buffer.position(0)
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (e: Exception) {
            null
        } finally {
            image.close()
        }
        var accepted = false
        synchronized(rawLock) {
            if (gen == generation && stillInFlight && !fastImageReceived && bytes != null) {
                fastImageReceived = true
                accepted = true
            }
        }
        if (!accepted) {
            if (bytes == null) failFast(gen, "The photo could not be read from the camera.")
            return
        }
        val data = bytes ?: return
        processHandler.post {
            val outcome: Result<String> = try {
                Result.success(saveJpegToMediaStore(data, "Photo_"))
            } catch (e: SecurityException) {
                Result.failure(e)
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(e)
            }
            cameraHandler.post {
                if (gen == generation) {
                    cameraHandler.removeCallbacks(fastTimeout)
                    synchronized(rawLock) { clearBurstStateLocked() }
                }
                outcome.fold(
                    onSuccess = { uri -> listener.onStillSaved(uri, true) },
                    onFailure = { error -> listener.onStillError(stillErrorMessage(error)) }
                )
            }
        }
    }

    /** Marks the in-flight fast photo failed and reports the message once. */
    private fun failFast(gen: Int, message: String) {
        var report = false
        synchronized(rawLock) {
            if (gen == generation && stillInFlight && !fastImageReceived) {
                clearBurstStateLocked()
                report = true
            }
        }
        if (report) {
            cameraHandler.removeCallbacks(fastTimeout)
            listener.onStillError(message)
        }
    }

    /**
     * Runs on the capture thread. Copies the RAW plane into the next native slot, closes
     * the Image at once, and pairs the frame with its CaptureResult by SENSOR_TIMESTAMP.
     */
    private fun onRawImageAvailable(gen: Int, reader: ImageReader) {
        val image: Image? = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            failRaw(gen, "A RAW burst photo could not be read from the camera.")
            return
        }
        val timestamp = image.timestamp
        val width = image.width
        val height = image.height
        var slot = -1
        var copied = false
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.position(0)
            val processor = rawProcessor
            synchronized(rawLock) {
                if (gen == generation && stillInFlight && !burstDispatched && processor != null &&
                    imageCount < BURST_FRAMES && receivedImages.none { it.timestamp == timestamp }
                ) {
                    slot = imageCount
                    copied = processor.copyRaw(
                        slot,
                        buffer,
                        width,
                        height,
                        plane.rowStride,
                        plane.pixelStride
                    )
                }
            }
        } catch (e: Exception) {
            copied = false
        } finally {
            image.close()
        }
        if (!copied) {
            failRaw(gen, "A RAW burst photo could not be copied for processing.")
            return
        }

        var mismatch = false
        synchronized(rawLock) {
            if (gen != generation || !stillInFlight || burstDispatched) return
            imageCount++
            receivedImages.add(RawImageData(timestamp, slot, width, height))
            mismatch = matchLocked(gen)
        }
        if (mismatch) {
            failRaw(gen, "The camera burst frames did not match. Please try again.")
        }
    }

    /** Runs on the capture thread. Matches the CaptureResult to its RAW frame by timestamp. */
    private fun onRawCaptureCompleted(gen: Int, result: TotalCaptureResult) {
        if (gen != generation) return
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
        if (timestamp < 0L) {
            failRaw(gen, "The camera did not report a timestamp for a RAW burst frame.")
            return
        }
        val data = extractResult(result)
        if (data == null) {
            failRaw(gen, "The camera did not report the exposure data for a RAW burst frame.")
            return
        }
        var mismatch = false
        synchronized(rawLock) {
            if (gen != generation || !stillInFlight || burstDispatched) return
            if (resultCount >= BURST_FRAMES || resultsByTimestamp.containsKey(timestamp)) {
                mismatch = true
            } else {
                resultCount++
                resultsByTimestamp[timestamp] = data
                mismatch = matchLocked(gen)
            }
        }
        if (mismatch) {
            failRaw(gen, "The camera burst frames did not match. Please try again.")
        }
    }

    /**
     * Must be called while holding rawLock. Pairs images and results by timestamp and, when
     * all 5 frames are matched, dispatches the burst to the process thread in timestamp order.
     * Returns true when the camera data is inconsistent.
     */
    private fun matchLocked(gen: Int): Boolean {
        if (burstDispatched || gen != generation || !stillInFlight) return false
        for (image in receivedImages) {
            if (matchedFrames.any { it.timestamp == image.timestamp }) continue
            val result = resultsByTimestamp.remove(image.timestamp) ?: continue
            matchedFrames.add(MatchedFrame(image.timestamp, image, result))
        }
        if (matchedFrames.size == BURST_FRAMES) {
            if (imageCount != BURST_FRAMES || resultCount != BURST_FRAMES) return true
            if (resultsByTimestamp.isNotEmpty()) return true
            val ordered = matchedFrames.sortedBy { it.timestamp }
            for (i in 1 until ordered.size) {
                if (ordered[i].timestamp == ordered[i - 1].timestamp) return true
            }
            val width = ordered[0].image.width
            val height = ordered[0].image.height
            if (ordered.any { it.image.width != width || it.image.height != height }) return true
            val processor = rawProcessor ?: return true
            val frames = Array(BURST_FRAMES) { index ->
                val frame = ordered[index]
                BurstFrameSpec(
                    slot = frame.image.slot,
                    black = frame.result.black,
                    whiteLevel = whiteLevel,
                    exposureTimeNs = frame.result.exposureTimeNs
                )
            }
            val reference = ordered[REFERENCE_INDEX]
            val spec = BurstProcessSpec(
                width = width,
                height = height,
                arrangement = arrangement,
                frames = frames,
                referenceIndex = REFERENCE_INDEX,
                gains = reference.result.gains,
                ccm = reference.result.ccm,
                rotationDegrees = pendingRotation,
                zoom = zoomRatio
            )
            burstDispatched = true
            processHandler.post { runProcessing(gen, spec, processor) }
            return false
        }
        if (imageCount == BURST_FRAMES && resultCount == BURST_FRAMES) {
            // All frames arrived but some timestamps did not pair.
            return true
        }
        return false
    }

    private fun extractResult(result: TotalCaptureResult): RawResultData? {
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        if (exposure == null || exposure <= 0L) return null
        val dynamicBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = if (dynamicBlack != null && dynamicBlack.size == 4) {
            floatArrayOf(dynamicBlack[0], dynamicBlack[1], dynamicBlack[2], dynamicBlack[3])
        } else {
            val pattern = blackPattern
            if (pattern != null) {
                // copyTo returns the four offsets in R, Gr, Gb, B order.
                val values = IntArray(BlackLevelPattern.COUNT)
                pattern.copyTo(values, 0)
                floatArrayOf(
                    values[0].toFloat(),
                    values[1].toFloat(),
                    values[2].toFloat(),
                    values[3].toFloat()
                )
            } else {
                floatArrayOf(0f, 0f, 0f, 0f)
            }
        }
        val gainsVector = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val gains = if (gainsVector != null) {
            floatArrayOf(
                gainsVector.red,
                gainsVector.greenEven,
                gainsVector.greenOdd,
                gainsVector.blue
            )
        } else {
            floatArrayOf(1f, 1f, 1f, 1f)
        }
        val transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccm = FloatArray(9) { index ->
            val row = index / 3
            val column = index % 3
            val element = transform?.getElement(column, row)
            if (element != null && element.denominator != 0) {
                element.numerator.toFloat() / element.denominator.toFloat()
            } else if (row == column) {
                1f
            } else {
                0f
            }
        }
        return RawResultData(black, gains, ccm, exposure)
    }

    /** Runs on the process thread: native burst pipeline, JPEG encode, MediaStore save. */
    private fun runProcessing(gen: Int, spec: BurstProcessSpec, processor: RawProcessor) {
        val outcome: Result<String> = try {
            Result.success(saveJpegToMediaStore(processor.processToJpeg(spec)))
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: OutOfMemoryError) {
            Result.failure(
                IllegalStateException("The phone ran out of memory while merging the RAW burst.")
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
        cameraHandler.post {
            synchronized(rawLock) {
                if (gen == generation) {
                    stillInFlight = false
                    burstDispatched = false
                }
            }
            outcome.fold(
                onSuccess = { uri -> listener.onStillSaved(uri, false) },
                onFailure = { error -> listener.onStillError(stillErrorMessage(error)) }
            )
        }
    }

    /** Must be called while holding rawLock. Resets the burst state and frees native RAW buffers. */
    private fun clearBurstStateLocked() {
        stillInFlight = false
        burstDispatched = false
        fastImageReceived = false
        imageCount = 0
        resultCount = 0
        receivedImages.clear()
        resultsByTimestamp.clear()
        matchedFrames.clear()
        rawProcessor?.clearRaw()
    }

    /** Marks the in-flight burst failed and reports the message once. */
    private fun failRaw(gen: Int, message: String) {
        var report = false
        synchronized(rawLock) {
            if (gen == generation && stillInFlight && !burstDispatched) {
                clearBurstStateLocked()
                report = true
            }
        }
        if (report) {
            cameraHandler.removeCallbacks(captureTimeout)
            listener.onStillError(message)
        }
    }

    private fun saveJpegToMediaStore(bytes: ByteArray, namePrefix: String = "HDRLUT_"): String {
        val name = namePrefix + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val resolver = context.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/HDR LUT Camera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("MediaStore did not return a new entry")
        try {
            val output = resolver.openOutputStream(uri)
                ?: throw IOException("MediaStore did not open an output stream")
            output.use { it.write(bytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            return uri.toString()
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: Exception) {
                // Nothing else we can do; report the original error.
            }
            throw e
        }
    }

    private fun stillErrorMessage(error: Throwable): String {
        return when (error) {
            is SecurityException ->
                "Could not save to the gallery. This Android version asks for a storage permission " +
                    "that this app does not request."
            is IOException ->
                "Saving the photo to the gallery failed: ${error.message}"
            else ->
                "Processing the RAW burst failed: ${error.message}"
        }
    }

    private fun releaseInternal() {
        cameraHandler.removeCallbacks(captureTimeout)
        cameraHandler.removeCallbacks(fastTimeout)
        releaseRecorder()
        synchronized(rawLock) {
            clearBurstStateLocked()
        }
        latestExposureTimeNs = null
        latestSensitivity = null
        latestFrameDurationNs = null
        previewRequestBuilder = null
        previewCaptureCallback = null
        try {
            captureSession?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        cameraDevice = null
        try {
            rawReader?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        rawReader = null
        try {
            jpegReader?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        jpegReader = null
    }

    // ----- Video recording -----

    /** Starts a video recording into MediaStore. Runs on the camera thread. */
    private fun startRecordingInternal() {
        val gen = generation
        val device = cameraDevice
        val previewTarget = lastPreviewTarget
        if (device == null || previewTarget == null || !previewTarget.isValid) {
            listener.onRecordingError("The camera is not ready yet.")
            return
        }
        if (!videoMode) {
            listener.onRecordingError("Switch to VIDEO mode first.")
            return
        }
        if (recording) return
        val size = videoSize
        if (size == null) {
            listener.onRecordingError("This camera did not report a usable video size.")
            return
        }
        if (!context.hasCameraPermission()) {
            listener.onRecordingError("Camera permission is missing.")
            return
        }
        val withAudio = context.hasRecordAudioPermission()
        var recorder: MediaRecorder? = null
        var pfd: ParcelFileDescriptor? = null
        var uri: Uri? = null
        try {
            uri = createVideoMediaStoreEntry()
            pfd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IOException("MediaStore did not open the video file")
            recorder = newMediaRecorder()
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (withAudio) {
                recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            }
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setOutputFile(pfd.fileDescriptor)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(size.width, size.height)
            recorder.setVideoFrameRate(VIDEO_FPS)
            recorder.setVideoEncodingBitRate(videoBitrate(size))
            recorder.setOrientationHint(jpegOrientation())
            if (withAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(AUDIO_BITRATE)
                recorder.setAudioSamplingRate(AUDIO_SAMPLE_RATE)
            }
            recorder.prepare()
            val recorderSurface = recorder.surface
            mediaRecorder = recorder
            videoPfd = pfd
            videoUri = uri
            recording = true
            if (!withAudio) {
                listener.onCameraNotice("Recording video without sound. Allow Microphone to record sound.")
            }
            replaceSession(
                gen,
                device,
                previewTarget,
                recorderSurface,
                onConfigured = { session ->
                    startRecordingRequest(gen, device, session, previewTarget, recorderSurface)
                },
                onFailed = { failRecording(gen, "The video preview could not start.") }
            )
        } catch (e: Exception) {
            recording = false
            mediaRecorder = null
            videoPfd = null
            videoUri = null
            try {
                recorder?.release()
            } catch (ignored: Exception) {
                // Already released.
            }
            try {
                pfd?.close()
            } catch (ignored: Exception) {
                // Already closed.
            }
            if (uri != null) deleteQuietly(uri)
            listener.onRecordingError("Video recording could not start: ${e.message}")
        }
    }

    /** Replaces the preview session with preview plus one extra output surface. */
    private fun replaceSession(
        gen: Int,
        device: CameraDevice,
        previewTarget: Surface,
        extraSurface: Surface,
        onConfigured: (CameraCaptureSession) -> Unit,
        onFailed: () -> Unit
    ) {
        try {
            try {
                captureSession?.close()
            } catch (ignored: Exception) {
                // Already closed.
            }
            captureSession = null
            previewRequestBuilder = null
            previewCaptureCallback = null
            val configs = listOf(
                OutputConfiguration(previewTarget),
                OutputConfiguration(extraSurface)
            )
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                configs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != generation) {
                            session.close()
                            return
                        }
                        captureSession = session
                        onConfigured(session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen == generation) onFailed()
                    }
                }
            )
            device.createCaptureSession(sessionConfiguration)
        } catch (e: Exception) {
            if (gen == generation) onFailed()
        }
    }

    /** Sends the TEMPLATE_RECORD repeating request and starts the recorder. */
    private fun startRecordingRequest(
        gen: Int,
        device: CameraDevice,
        session: CameraCaptureSession,
        previewTarget: Surface,
        recorderSurface: Surface
    ) {
        val recorder = mediaRecorder
        if (!recording || recorder == null) {
            session.close()
            return
        }
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(previewTarget)
            builder.addTarget(recorderSurface)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } else if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            if (awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) == true) {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }
            if (videoStabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
            }
            cropRegion()?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
            if (hasFlashUnit) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            val callback = resultCallback(gen)
            previewRequestBuilder = builder
            previewCaptureCallback = callback
            session.setRepeatingRequest(builder.build(), callback, cameraHandler)
            recorder.start()
            listener.onRecordingStarted()
        } catch (e: Exception) {
            failRecording(gen, "Video recording could not start: ${e.message}")
        }
    }

    /** Stops recording, saves the clip and brings the photo preview session back. */
    private fun stopRecordingInternal() {
        if (!recording) return
        val recorder = mediaRecorder
        val uri = videoUri
        val gen = generation
        recording = false
        mediaRecorder = null
        videoUri = null
        try {
            captureSession?.stopRepeating()
        } catch (ignored: Exception) {
            // Session may already be closed.
        }
        var stopped = false
        try {
            recorder?.stop()
            stopped = true
        } catch (e: Exception) {
            stopped = false
        }
        try {
            recorder?.reset()
        } catch (ignored: Exception) {
            // Already reset.
        }
        try {
            recorder?.release()
        } catch (ignored: Exception) {
            // Already released.
        }
        try {
            videoPfd?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        videoPfd = null
        var savedUri: String? = null
        if (stopped && uri != null) {
            savedUri = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                }
                uri.toString()
            } catch (e: Exception) {
                null
            }
        }
        if (savedUri == null && uri != null) deleteQuietly(uri)
        if (savedUri != null) {
            listener.onRecordingStopped(savedUri)
        } else {
            listener.onRecordingError("The video was too short or could not be saved.")
        }
        val target = lastPreviewTarget
        if (gen == generation && target != null && target.isValid) {
            val newGen = ++generation
            releaseInternal()
            openCamera(newGen, target)
        }
    }

    /** Aborts a failed recording, reports the error and restores the preview. */
    private fun failRecording(gen: Int, message: String) {
        if (gen != generation) return
        releaseRecorder()
        listener.onRecordingError(message)
        val target = lastPreviewTarget
        if (target != null && target.isValid) {
            val newGen = ++generation
            releaseInternal()
            openCamera(newGen, target)
        }
    }

    /** Stops and releases the recorder. A running clip is saved when it can be finalized. */
    private fun releaseRecorder() {
        val recorder = mediaRecorder
        val uri = videoUri
        val wasRecording = recording
        recording = false
        mediaRecorder = null
        videoUri = null
        var stopped = false
        if (wasRecording) {
            try {
                recorder?.stop()
                stopped = true
            } catch (ignored: Exception) {
                stopped = false
            }
        }
        try {
            recorder?.reset()
        } catch (ignored: Exception) {
            // Already reset.
        }
        try {
            recorder?.release()
        } catch (ignored: Exception) {
            // Already released.
        }
        try {
            videoPfd?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        videoPfd = null
        if (uri == null) return
        if (wasRecording && stopped) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                }
            } catch (ignored: Exception) {
                // The file stays pending and hidden; the next recording is not affected.
            }
        } else {
            deleteQuietly(uri)
        }
    }

    private fun createVideoMediaStoreEntry(): Uri {
        val name = "VIDEO_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val resolver = context.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/HDR LUT Camera")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        return resolver.insert(collection, values)
            ?: throw IOException("MediaStore did not return a new video entry")
    }

    private fun deleteQuietly(uri: Uri) {
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (ignored: Exception) {
            // Nothing else we can do.
        }
    }

    private fun newMediaRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
    }

    private fun videoBitrate(size: Size): Int {
        return (size.width.toLong() * size.height.toLong() * 8L)
            .coerceIn(MIN_VIDEO_BITRATE, MAX_VIDEO_BITRATE)
            .toInt()
    }

    /** Prefers 1080p, then 720p, then the closest smaller size for video recording. */
    private fun chooseVideoSize(sizes: Array<Size>?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        val landscape = sizes.filter { it.width >= it.height }
        val pool = if (landscape.isNotEmpty()) landscape else sizes.toList()
        pool.firstOrNull { it.width == 1920 && it.height == 1080 }?.let { return it }
        pool.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }
        return pool.filter { it.width <= 1920 && it.height <= 1080 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: pool.minByOrNull { it.width.toLong() * it.height }
    }

    private fun jpegOrientation(): Int {
        val deviceDegrees = when (context.currentDisplayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + deviceDegrees) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }
    }

    /** Prefers the largest 4:3 preview (up to 4096x3072) so the viewfinder stays sharp. */
    private fun choosePreviewSize(sizes: Array<Size>?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        val capped = sizes.filter { it.width <= 4096 && it.height <= 3072 }
        val pool = if (capped.isNotEmpty()) capped else sizes.toList()
        return pool.sortedWith(
            compareBy<Size> { kotlin.math.abs(aspectOf(it) - 4f / 3f) }
                .thenByDescending { it.width.toLong() * it.height }
        ).first()
    }

    /** Picks the largest RAW_SENSOR size the camera reports. */
    private fun chooseRawSize(sizes: Array<Size>?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        return sizes.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun aspectOf(size: Size): Float =
        maxOf(size.width, size.height).toFloat() / minOf(size.width, size.height).toFloat()

    companion object {
        /** Number of RAW_SENSOR ImageReader buffers (the spec asks for maxImages >= 7). */
        private const val RAW_MAX_IMAGES = 7

        /** Burst frames in capture order: EV -2.0, -1.0, 0.0, 0.0, -1.0. */
        private const val BURST_FRAMES = 5
        private val BURST_EV_FACTORS = doubleArrayOf(0.25, 0.5, 1.0, 1.0, 0.5)

        /** First 0.0 EV frame: the alignment and colour reference. */
        private const val REFERENCE_INDEX = 2

        /** A burst that has not delivered all 5 frames and results in this time failed. */
        private const val RAW_CAPTURE_TIMEOUT_MS = 12000L

        /** JPEG ImageReader buffers for the fast photo mode. */
        private const val JPEG_MAX_IMAGES = 2

        /** A fast photo that has not arrived in this time failed. */
        private const val FAST_CAPTURE_TIMEOUT_MS = 8000L

        private const val VIDEO_FPS = 30
        private const val AUDIO_BITRATE = 128_000
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val MIN_VIDEO_BITRATE = 6_000_000L
        private const val MAX_VIDEO_BITRATE = 20_000_000L
    }
}

internal fun Context.hasCameraPermission(): Boolean =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

internal fun Context.hasRecordAudioPermission(): Boolean =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/** Current display rotation as a Surface.ROTATION_* constant. */
internal fun Context.currentDisplayRotation(): Int {
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (this as? Activity)?.display?.rotation ?: Surface.ROTATION_0
        } else {
            legacyDisplayRotation()
        }
    } catch (e: Exception) {
        Surface.ROTATION_0
    }
}

@Suppress("DEPRECATION")
private fun Context.legacyDisplayRotation(): Int {
    val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    return windowManager.defaultDisplay.rotation
}
