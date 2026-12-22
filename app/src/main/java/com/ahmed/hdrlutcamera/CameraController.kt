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
 * Owns the Camera2 preview session (GLSurfaceView SurfaceTexture) and a JPEG ImageReader
 * used by the Phase 1 shutter button.
 *
 * Threading:
 *  - All camera/session state lives on "CameraThread".
 *  - The JPEG ImageReader callback runs on "StillCaptureThread".
 *  - Every Image is closed right after its bytes are copied.
 */
class CameraController(
    private val context: Context,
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

    // The fields below are touched on the camera thread only.
    private var generation = 0
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var sensorOrientation = 90
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var noiseReductionModes: IntArray? = null
    private var edgeModes: IntArray? = null
    private var afModes: IntArray? = null
    private var awbModes: IntArray? = null
    private var stillInFlight = false

    private val executor = Executor { command -> cameraHandler.post(command) }

    /** Opens the camera and starts the preview into [previewTarget]. Safe to call repeatedly. */
    fun open(previewTarget: Surface) {
        cameraHandler.post {
            val gen = ++generation
            releaseInternal()
            openCamera(gen, previewTarget)
        }
    }

    /** Closes the capture session, camera device and JPEG reader. */
    fun close() {
        cameraHandler.post {
            generation++
            releaseInternal()
        }
    }

    /** Takes one still photo (camera JPEG) and saves it to MediaStore. */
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

            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                listener.onCameraError("The camera did not report its supported sizes.")
                return
            }
            val previewSize = choosePreviewSize(map.getOutputSizes(SurfaceTexture::class.java))
            val stillSize = chooseStillSize(map.getOutputSizes(ImageFormat.JPEG), previewSize)
            if (previewSize == null || stillSize == null) {
                listener.onCameraError("The camera did not report a usable preview size.")
                return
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

            val reader = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2)
            reader.setOnImageAvailableListener({ r -> onJpegAvailable(gen, r) }, captureHandler)
            jpegReader = reader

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
        val reader = jpegReader
        if (device == null || session == null || reader == null) {
            listener.onStillError("The camera is not ready yet.")
            return
        }
        if (stillInFlight) {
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
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
            // Turn off the phone maker's noise reduction and edge sharpening during capture.
            if (noiseReductionModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) == true) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            }
            if (edgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
            stillInFlight = true
            listener.onStillStarted()
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    if (gen == generation) {
                        stillInFlight = false
                        listener.onStillError("The photo capture failed.")
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            stillInFlight = false
            listener.onStillError("The photo capture could not start: ${e.message}")
        }
    }

    /** Runs on the capture thread. Copies the JPEG bytes, closes the Image at once, then saves. */
    private fun onJpegAvailable(gen: Int, reader: ImageReader) {
        val image: Image? = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            cameraHandler.post {
                if (gen == generation) {
                    stillInFlight = false
                    listener.onStillError("The photo could not be read from the camera.")
                }
            }
            return
        }

        val bytes: ByteArray
        try {
            val buffer = image.planes[0].buffer
            bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
        } catch (e: Exception) {
            cameraHandler.post {
                if (gen == generation) {
                    stillInFlight = false
                    listener.onStillError("The photo could not be copied: ${e.message}")
                }
            }
            return
        } finally {
            image.close()
        }

        val saved = try {
            Result.success(saveJpegToMediaStore(bytes))
        } catch (e: Exception) {
            Result.failure(e)
        }

        cameraHandler.post {
            if (gen == generation) stillInFlight = false
            saved.fold(
                onSuccess = { listener.onStillSaved(it) },
                onFailure = { listener.onStillError(saveErrorMessage(it)) }
            )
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

    private fun saveErrorMessage(error: Throwable): String {
        return if (error is SecurityException) {
            "Could not save to the gallery. This Android version asks for a storage permission " +
                "that this app does not request."
        } else {
            "Saving the photo failed: ${error.message}"
        }
    }

    private fun releaseInternal() {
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
            jpegReader?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        jpegReader = null
        stillInFlight = false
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

    /** Picks the largest JPEG size with the preview aspect ratio, up to 4096 px on the long edge. */
    private fun chooseStillSize(sizes: Array<Size>?, previewSize: Size?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        val previewAspect = if (previewSize != null) aspectOf(previewSize) else 4f / 3f
        val sameAspect = sizes.filter { kotlin.math.abs(aspectOf(it) - previewAspect) < 0.02f }
        val pool = if (sameAspect.isNotEmpty()) sameAspect else sizes.toList()
        val limited = pool.filter { maxOf(it.width, it.height) <= 4096 }
        val finalPool = if (limited.isNotEmpty()) limited else pool
        return finalPool.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun aspectOf(size: Size): Float =
        maxOf(size.width, size.height).toFloat() / minOf(size.width, size.height).toFloat()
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
