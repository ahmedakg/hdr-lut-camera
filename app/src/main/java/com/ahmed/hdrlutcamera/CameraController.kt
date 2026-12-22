package com.ahmed.hdrlutcamera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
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
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Owns the Camera2 preview session (GLSurfaceView SurfaceTexture) and the RAW_SENSOR
 * ImageReader used by the shutter button.
 *
 * Threading:
 *  - All camera/session state lives on "CameraThread".
 *  - The RAW ImageReader and the CaptureCallback run on "StillCaptureThread", so the Image
 *    and its CaptureResult are paired by SENSOR_TIMESTAMP without locks around camera state.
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
        fun onStillStarted()
        fun onStillSaved(uri: String)
        fun onStillError(message: String)
    }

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
    private var sensorOrientation = 90
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var noiseReductionModes: IntArray? = null
    private var edgeModes: IntArray? = null
    private var afModes: IntArray? = null
    private var awbModes: IntArray? = null
    private var blackPattern: BlackLevelPattern? = null

    // Values set during openCamera() and read by the capture thread.
    @Volatile
    private var arrangement = -1
    @Volatile
    private var whiteLevel = 1023f
    @Volatile
    private var rawProcessor: RawProcessor? = null
    @Volatile
    private var pendingRotation = 0

    private val executor = Executor { command -> cameraHandler.post(command) }

    // Shared state for one in-flight RAW capture. Guarded by rawLock.
    private val rawLock = Any()
    private var stillInFlight = false
    private var rawMatched = false
    private var pendingImage: RawImageData? = null
    private val resultsByTimestamp = HashMap<Long, RawResultData>()

    private class RawImageData(val timestamp: Long, val width: Int, val height: Int)

    private class RawResultData(val black: FloatArray, val gains: FloatArray, val ccm: FloatArray)

    private val captureTimeout = Runnable {
        var timedOut = false
        synchronized(rawLock) {
            if (stillInFlight && !rawMatched) {
                stillInFlight = false
                pendingImage = null
                resultsByTimestamp.clear()
                timedOut = true
            }
        }
        if (timedOut) {
            listener.onStillError("The camera did not deliver the RAW photo in time. Please try again.")
        }
    }

    /** Opens the camera and starts the preview into [previewTarget]. Safe to call repeatedly. */
    fun open(previewTarget: Surface) {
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
            releaseInternal()
        }
    }

    /** Takes one RAW photo, processes it in C++ and saves the JPEG to MediaStore. */
    fun takePicture() {
        cameraHandler.post { takePictureInternal() }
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
            val backId = ids.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }
            val cameraId = backId ?: ids[0]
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
            whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                ?.toFloat() ?: 1023f
            arrangement = arrangementValue

            // Max supported RAW resolution, with 4 buffers so the camera never stalls.
            val reader = ImageReader.newInstance(
                rawSize.width,
                rawSize.height,
                ImageFormat.RAW_SENSOR,
                RAW_MAX_IMAGES
            )
            reader.setOnImageAvailableListener({ r -> onRawImageAvailable(gen, r) }, captureHandler)
            rawReader = reader

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    createSession(gen, camera, previewTarget, reader, previewSize)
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
        reader: ImageReader,
        previewSize: Size
    ) {
        try {
            val configs = listOf(
                OutputConfiguration(previewTarget),
                OutputConfiguration(reader.surface)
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
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
            listener.onPreviewStarted(previewSize, sensorOrientation)
        } catch (e: Exception) {
            if (gen == generation) {
                listener.onCameraError("The camera preview could not start: ${e.message}")
            }
        }
    }

    private fun takePictureInternal() {
        val gen = generation
        val device = cameraDevice
        val session = captureSession
        val reader = rawReader
        if (device == null || session == null || reader == null) {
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
            pendingRotation = jpegOrientation()
            synchronized(rawLock) {
                stillInFlight = true
                rawMatched = false
                pendingImage = null
                resultsByTimestamp.clear()
            }
            listener.onStillStarted()
            cameraHandler.removeCallbacks(captureTimeout)
            cameraHandler.postDelayed(captureTimeout, RAW_CAPTURE_TIMEOUT_MS)
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    failRaw(gen, "The RAW photo capture failed. Please try again.")
                }

                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    onRawCaptureCompleted(gen, result)
                }
            }, captureHandler)
        } catch (e: Exception) {
            synchronized(rawLock) { stillInFlight = false }
            cameraHandler.removeCallbacks(captureTimeout)
            listener.onStillError("The photo capture could not start: ${e.message}")
        }
    }

    /**
     * Runs on the capture thread. Copies the RAW plane into native memory, closes the Image
     * at once, and pairs the frame with its CaptureResult by SENSOR_TIMESTAMP.
     */
    private fun onRawImageAvailable(gen: Int, reader: ImageReader) {
        val image: Image? = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            failRaw(gen, "The RAW photo could not be read from the camera.")
            return
        }
        val timestamp = image.timestamp
        val width = image.width
        val height = image.height
        var copied = false
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.position(0)
            val processor = rawProcessor
            synchronized(rawLock) {
                if (gen == generation && stillInFlight && processor != null) {
                    copied = processor.copyRaw(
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
            failRaw(gen, "The RAW photo could not be copied for processing.")
            return
        }

        var mismatch = false
        synchronized(rawLock) {
            if (gen != generation || !stillInFlight) return
            val result = resultsByTimestamp.remove(timestamp)
            if (result != null) {
                if (resultsByTimestamp.isNotEmpty()) {
                    resultsByTimestamp.clear()
                    mismatch = true
                } else {
                    pendingImage = null
                    rawMatched = true
                    startProcessingLocked(gen, RawImageData(timestamp, width, height), result)
                }
            } else if (resultsByTimestamp.isNotEmpty()) {
                // A CaptureResult with a different timestamp is waiting: the camera data is
                // inconsistent, so do not pair the wrong metadata with this frame.
                resultsByTimestamp.clear()
                mismatch = true
            } else {
                pendingImage = RawImageData(timestamp, width, height)
            }
        }
        if (mismatch) {
            failRaw(gen, "The camera result did not match the RAW image. Please try again.")
        }
    }

    /** Runs on the capture thread. Matches the CaptureResult to the RAW frame by timestamp. */
    private fun onRawCaptureCompleted(gen: Int, result: TotalCaptureResult) {
        if (gen != generation) return
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
        if (timestamp < 0L) {
            failRaw(gen, "The camera did not report a timestamp for the RAW photo.")
            return
        }
        val data = extractResult(result)
        var mismatch = false
        synchronized(rawLock) {
            if (gen != generation || !stillInFlight) return
            val image = pendingImage
            if (image != null) {
                if (image.timestamp == timestamp) {
                    pendingImage = null
                    rawMatched = true
                    startProcessingLocked(gen, image, data)
                } else {
                    pendingImage = null
                    mismatch = true
                }
            } else if (resultsByTimestamp.isNotEmpty()) {
                // More than one result for a single-frame capture: keep state clean.
                resultsByTimestamp.clear()
                mismatch = true
            } else {
                resultsByTimestamp[timestamp] = data
            }
        }
        if (mismatch) {
            failRaw(gen, "The camera result did not match the RAW image. Please try again.")
        }
    }

    /** Must be called while holding rawLock. Dispatches the C++ pipeline to its thread. */
    private fun startProcessingLocked(gen: Int, image: RawImageData, result: RawResultData) {
        val processor = rawProcessor
        if (processor == null) {
            stillInFlight = false
            listener.onStillError("The RAW processor is not ready.")
            return
        }
        val spec = RawProcessSpec(
            width = image.width,
            height = image.height,
            arrangement = arrangement,
            black = result.black,
            whiteLevel = whiteLevel,
            gains = result.gains,
            ccm = result.ccm,
            rotationDegrees = pendingRotation
        )
        processHandler.post { runProcessing(gen, spec, processor) }
    }

    private fun extractResult(result: TotalCaptureResult): RawResultData {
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
        return RawResultData(black, gains, ccm)
    }

    /** Runs on the process thread: native pipeline, JPEG encode, MediaStore save. */
    private fun runProcessing(gen: Int, spec: RawProcessSpec, processor: RawProcessor) {
        val outcome: Result<String> = try {
            Result.success(saveJpegToMediaStore(processor.processToJpeg(spec)))
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: OutOfMemoryError) {
            Result.failure(IllegalStateException("The phone ran out of memory while processing the RAW photo."))
        } catch (e: Exception) {
            Result.failure(e)
        }
        cameraHandler.post {
            synchronized(rawLock) {
                if (gen == generation) {
                    stillInFlight = false
                    rawMatched = false
                }
            }
            outcome.fold(
                onSuccess = { uri -> listener.onStillSaved(uri) },
                onFailure = { error -> listener.onStillError(stillErrorMessage(error)) }
            )
        }
    }

    /** Marks the in-flight capture failed and reports the message once. */
    private fun failRaw(gen: Int, message: String) {
        var report = false
        synchronized(rawLock) {
            if (gen == generation && stillInFlight) {
                stillInFlight = false
                rawMatched = false
                pendingImage = null
                resultsByTimestamp.clear()
                report = true
            }
        }
        if (report) {
            cameraHandler.removeCallbacks(captureTimeout)
            listener.onStillError(message)
        }
    }

    private fun saveJpegToMediaStore(bytes: ByteArray): String {
        val name = "HDRLUT_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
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
                "Processing the RAW photo failed: ${error.message}"
        }
    }

    private fun releaseInternal() {
        cameraHandler.removeCallbacks(captureTimeout)
        synchronized(rawLock) {
            stillInFlight = false
            rawMatched = false
            pendingImage = null
            resultsByTimestamp.clear()
        }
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

    /** Prefers 4:3 previews up to 1920x1440 so the viewfinder stays light. */
    private fun choosePreviewSize(sizes: Array<Size>?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        val small = sizes.filter { it.width <= 1920 && it.height <= 1440 }
        val pool = if (small.isNotEmpty()) small else sizes.toList()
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
        /** Number of RAW_SENSOR ImageReader buffers (the spec asks for maxImages >= 4). */
        private const val RAW_MAX_IMAGES = 4

        /** A single RAW capture that has not delivered image and result in this time failed. */
        private const val RAW_CAPTURE_TIMEOUT_MS = 8000L
    }
}

internal fun Context.hasCameraPermission(): Boolean =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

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
