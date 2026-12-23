package com.ahmed.hdrlutcamera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraExtensionSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import com.ahmed.hdrlutcamera.media.ExifData
import com.ahmed.hdrlutcamera.media.MediaSaver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.Executor

/** Which hardware vendor extensions the camera supports (Android 12+). */
data class ExtensionSupport(
    val night: Boolean = false,
    val hdr: Boolean = false,
    val bokeh: Boolean = false
) {
    fun isEmpty(): Boolean = !night && !hdr && !bokeh
}

/**
 * Mode B of the capture pipeline: Hardware Vendor Extensions.
 *
 * Runs EXTENSION_NIGHT, EXTENSION_HDR or EXTENSION_BOKEH in a CameraExtensionSession.
 * The vendor extension does its own multi-frame processing (low light, HDR merge or depth
 * blur) and returns a JPEG. Preview runs on the same extension session, so the viewfinder
 * shows what the extension will capture.
 *
 * Everything runs on its own HandlerThread("ExtensionCamera"); JPEG bytes are saved to
 * MediaStore on Dispatchers.IO.
 */
class ExtensionsManager(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onExtensionPreviewStarted(previewSize: Size, sensorOrientation: Int)
        fun onExtensionNotice(message: String)
        fun onExtensionError(message: String)
        fun onExtensionCaptureStarted()
        fun onExtensionCaptureSaved(uri: String, thumbnail: Bitmap?)
        fun onExtensionCaptureFailed(message: String)
    }

    private val thread = HandlerThread("ExtensionCamera").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(context.mainLooper)
    private val executor = Executor { command -> handler.post(command) }
    private val ioScope = CoroutineScope(Dispatchers.IO + Job())
    private val mainScope = CoroutineScope(Dispatchers.Main + Job())

    // Camera thread only.
    private var generation = 0
    private var device: CameraDevice? = null
    private var session: CameraExtensionSession? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null

    @Volatile
    private var activeExtension: Int = -1

    @Volatile
    private var torchOn: Boolean = false

    @Volatile
    private var zoomRatio: Float = 1f

    private var cameraId: String = ""
    private var sensorOrientation = 90
    private var activeArray: Rect? = null
    private var hasFlash = false
    private var captureInFlight = false
    private var latestIso = 0
    private var latestExposureNs = 0L
    private var latestFocalMm = 0f
    private var latestAperture = 0f

    @Volatile
    private var extensionChars: CameraExtensionCharacteristics? = null

    /** Reads the supported extensions for [cameraId]. Safe on any thread. */
    fun querySupport(cameraId: String): ExtensionSupport {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return ExtensionSupport()
        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return ExtensionSupport()
            val chars = manager.getCameraExtensionCharacteristics(cameraId)
            val caps = chars.supportedExtensions
            ExtensionSupport(
                night = caps.contains(CameraExtensionCharacteristics.EXTENSION_NIGHT),
                hdr = caps.contains(CameraExtensionCharacteristics.EXTENSION_HDR),
                bokeh = caps.contains(CameraExtensionCharacteristics.EXTENSION_BOKEH)
            )
        } catch (e: Exception) {
            ExtensionSupport()
        }
    }

    /** True when [mode] is an extension mode (NIGHT, HDR or BOKEH). */
    fun isExtensionMode(mode: CaptureMode): Boolean {
        return mode == CaptureMode.EXTENSION_NIGHT ||
            mode == CaptureMode.EXTENSION_HDR ||
            mode == CaptureMode.EXTENSION_BOKEH
    }

    /** Opens a CameraExtensionSession on [cameraId] with the given preview surface. */
    fun open(cameraId: String, surface: Surface, mode: CaptureMode) {
        handler.post {
            closeInternal()
            val gen = ++generation
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                listener.onExtensionError("Camera extensions need Android 12 or newer.")
                return@post
            }
            if (!surface.isValid) {
                listener.onExtensionError("The preview surface is not ready.")
                return@post
            }
            val ext = extensionFor(mode)
            if (ext < 0) {
                listener.onExtensionError("Unknown camera extension mode.")
                return@post
            }
            previewSurface = surface
            this.cameraId = cameraId
            activeExtension = ext
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (manager == null) {
                listener.onExtensionError("The camera service is not available.")
                return@post
            }
            try {
                val chars = manager.getCameraExtensionCharacteristics(cameraId)
                extensionChars = chars
                if (!chars.supportedExtensions.contains(ext)) {
                    listener.onExtensionError(extensionName(ext) + " is not supported on this phone.")
                    return@post
                }
                val characteristics = manager.getCameraCharacteristics(cameraId)
                sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                latestFocalMm = focal?.firstOrNull() ?: 0f
                val apertures = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                latestAperture = apertures?.firstOrNull() ?: 0f

                val jpegSize = chooseJpegSize(chars.getExtensionSupportedSizes(ext, ImageFormat.JPEG))
                val reader = ImageReader.newInstance(
                    jpegSize.width,
                    jpegSize.height,
                    ImageFormat.JPEG,
                    2
                )
                reader.setOnImageAvailableListener({ r -> onJpegAvailable(gen, r) }, handler)
                jpegReader = reader

                manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (gen != generation) {
                            camera.close()
                            return
                        }
                        device = camera
                        createSession(gen, camera, surface, reader, ext)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (gen == generation) {
                            device = null
                            session = null
                            listener.onExtensionError("The camera was disconnected.")
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (gen == generation) {
                            device = null
                            session = null
                            listener.onExtensionError("The camera reported an error (code $error).")
                        }
                    }
                }, handler)
            } catch (e: Exception) {
                if (gen == generation) {
                    listener.onExtensionError("The camera extension could not start: ${e.message}")
                }
            }
        }
    }

    /** Takes one photo with the active extension. */
    fun takePhoto() {
        handler.post {
            val gen = generation
            val device = device
            val session = session
            val reader = jpegReader
            if (device == null || session == null || reader == null || activeExtension < 0) {
                listener.onExtensionCaptureFailed("The extension camera is not ready yet.")
                return@post
            }
            if (captureInFlight) {
                listener.onExtensionCaptureFailed("A photo is still being saved. Please wait.")
                return@post
            }
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                builder.addTarget(reader.surface)
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                if (activeExtension == CameraExtensionCharacteristics.EXTENSION_NIGHT) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                }
                captureInFlight = true
                listener.onExtensionCaptureStarted()
                session.capture(
                    builder.build(),
                    executor,
                    object : CameraExtensionSession.ExtensionCaptureCallback() {
                        override fun onCaptureProcessStarted(
                            s: CameraExtensionSession,
                            request: CaptureRequest
                        ) {
                            // The vendor extension is processing; the JPEG arrives when done.
                        }

                        override fun onCaptureResultAvailable(
                            s: CameraExtensionSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                            if (iso != null && iso > 0) latestIso = iso
                            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                            if (exposure != null && exposure > 0L) latestExposureNs = exposure
                        }

                        override fun onCaptureFailed(
                            s: CameraExtensionSession,
                            request: CaptureRequest,
                            error: Int
                        ) {
                            failCapture(gen, "The extension photo failed (error $error). Please try again.")
                        }

                        override fun onCaptureSequenceAborted(
                            s: CameraExtensionSession,
                            sequenceId: Int
                        ) {
                            failCapture(gen, "The camera stopped the extension photo. Please try again.")
                        }

                        override fun onCaptureSequenceCompleted(
                            s: CameraExtensionSession,
                            sequenceId: Int
                        ) {
                            // Saving happens in onJpegAvailable.
                        }
                    }
                )
            } catch (e: Exception) {
                captureInFlight = false
                listener.onExtensionCaptureFailed("The extension photo could not start: ${e.message}")
            }
        }
    }

    fun setTorch(enabled: Boolean) {
        handler.post {
            torchOn = enabled && hasFlash
            applyPreviewRequest()
        }
    }

    fun setZoom(ratio: Float) {
        handler.post {
            zoomRatio = ratio.coerceAtLeast(1f)
            applyPreviewRequest()
        }
    }

    fun close() {
        handler.post {
            generation++
            closeInternal()
        }
    }

    fun shutdown() {
        handler.post {
            generation++
            closeInternal()
            thread.quitSafely()
        }
    }

    // ----- Camera thread internals -----

    private fun closeInternal() {
        try {
            session?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        session = null
        try {
            device?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        device = null
        try {
            jpegReader?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        jpegReader = null
        captureInFlight = false
        activeExtension = -1
    }

    private fun createSession(
        gen: Int,
        camera: CameraDevice,
        preview: Surface,
        reader: ImageReader,
        extension: Int
    ) {
        try {
            val configs = listOf(
                OutputConfiguration(preview),
                OutputConfiguration(reader.surface)
            )
            val configuration = ExtensionSessionConfiguration(
                extension,
                configs,
                executor,
                object : CameraExtensionSession.StateCallback() {
                    override fun onConfigured(session: CameraExtensionSession) {
                        if (gen != generation) {
                            session.close()
                            return
                        }
                        this@ExtensionsManager.session = session
                        startPreview(gen, camera, session, preview)
                    }

                    override fun onConfigureFailed(session: CameraExtensionSession) {
                        if (gen == generation) {
                            listener.onExtensionError(
                                extensionName(extension) + " could not be configured on this camera."
                            )
                        }
                    }
                }
            )
            camera.createExtensionSession(configuration)
        } catch (e: Exception) {
            if (gen == generation) {
                listener.onExtensionError("The camera extension session failed: ${e.message}")
            }
        }
    }

    private fun startPreview(
        gen: Int,
        camera: CameraDevice,
        session: CameraExtensionSession,
        preview: Surface
    ) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (hasFlash) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            cropRect()?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
            session.setRepeatingRequest(
                builder.build(),
                executor,
                object : CameraExtensionSession.ExtensionCaptureCallback() {
                    override fun onCaptureResultAvailable(
                        s: CameraExtensionSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (gen != generation) return
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                        if (iso != null && iso > 0) latestIso = iso
                        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        if (exposure != null && exposure > 0L) latestExposureNs = exposure
                    }
                }
            )
            val previewSize = choosePreviewSize(
                (extensionChars?.getExtensionSupportedSizes(activeExtension, SurfaceTexture::class.java))
            )
            listener.onExtensionPreviewStarted(previewSize, sensorOrientation)
        } catch (e: Exception) {
            if (gen == generation) {
                listener.onExtensionError("The extension viewfinder could not start: ${e.message}")
            }
        }
    }

    /** Re-sends the preview request with the current zoom and torch state. */
    private fun applyPreviewRequest() {
        val device = device ?: return
        val session = session ?: return
        val preview = previewSurface ?: return
        if (!preview.isValid) return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (hasFlash) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            cropRect()?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
            session.setRepeatingRequest(
                builder.build(),
                executor,
                object : CameraExtensionSession.ExtensionCaptureCallback() {}
            )
        } catch (e: Exception) {
            // The next frame or capture will report a real failure.
        }
    }

    private fun cropRect(): Rect? {
        val active = activeArray ?: return null
        val w = active.width()
        val h = active.height()
        if (w <= 0 || h <= 0) return null
        val zoom = zoomRatio.coerceAtLeast(1f)
        val cw = (w / zoom).toInt().coerceAtLeast(2)
        val ch = (h / zoom).toInt().coerceAtLeast(2)
        val left = active.left + (w - cw) / 2
        val top = active.top + (h - ch) / 2
        return Rect(left, top, left + cw, top + ch)
    }

    private fun onJpegAvailable(gen: Int, reader: ImageReader) {
        val image: Image? = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            failCapture(gen, "The extension photo could not be read from the camera.")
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
        if (gen != generation || !captureInFlight) return
        if (bytes == null) {
            failCapture(gen, "The extension photo could not be read from the camera.")
            return
        }
        val exif = ExifData(
            focalLengthMm = latestFocalMm,
            aperture = latestAperture,
            iso = latestIso,
            exposureTimeNs = latestExposureNs,
            lensLabel = extensionName(activeExtension)
        )
        ioScope.launch {
            try {
                val uri: Uri = MediaSaver.saveJpeg(context, bytes, exif, ultraHdr = false)
                val thumb = MediaSaver.loadThumbnail(context, uri)
                mainScope.launch {
                    handler.post {
                        if (gen == generation) captureInFlight = false
                    }
                    listener.onExtensionCaptureSaved(uri.toString(), thumb)
                }
            } catch (e: IOException) {
                mainScope.launch {
                    handler.post {
                        if (gen == generation) captureInFlight = false
                    }
                    listener.onExtensionCaptureFailed("Saving the extension photo failed: ${e.message}")
                }
            } catch (e: Exception) {
                mainScope.launch {
                    handler.post {
                        if (gen == generation) captureInFlight = false
                    }
                    listener.onExtensionCaptureFailed("Saving the extension photo failed: ${e.message}")
                }
            }
        }
    }

    private fun failCapture(gen: Int, message: String) {
        if (gen != generation) return
        captureInFlight = false
        listener.onExtensionCaptureFailed(message)
    }

    private fun extensionFor(mode: CaptureMode): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return -1
        return when (mode) {
            CaptureMode.EXTENSION_NIGHT -> CameraExtensionCharacteristics.EXTENSION_NIGHT
            CaptureMode.EXTENSION_HDR -> CameraExtensionCharacteristics.EXTENSION_HDR
            CaptureMode.EXTENSION_BOKEH -> CameraExtensionCharacteristics.EXTENSION_BOKEH
            else -> -1
        }
    }

    private fun extensionName(extension: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "Extension"
        return when (extension) {
            CameraExtensionCharacteristics.EXTENSION_NIGHT -> "Night mode"
            CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR extension"
            CameraExtensionCharacteristics.EXTENSION_BOKEH -> "Portrait mode"
            else -> "Extension"
        }
    }

    private fun jpegOrientation(): Int {
        val deviceDegrees = when (displayRotationDegrees()) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
        return (sensorOrientation - deviceDegrees + 360) % 360
    }

    private fun displayRotationDegrees(): Int {
        return try {
            val service = context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
            val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                service?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
            when (rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
    }

    private fun chooseJpegSize(sizes: List<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(1920, 1440)
        val capped = sizes.filter { it.width <= 4096 && it.height <= 3072 }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.sortedWith(
            compareBy<Size> { kotlin.math.abs(aspect(it) - 4f / 3f) }
                .thenByDescending { it.width.toLong() * it.height }
        ).first()
    }

    private fun choosePreviewSize(sizes: List<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(1920, 1440)
        val capped = sizes.filter { it.width <= 1920 && it.height <= 1440 }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.sortedWith(
            compareBy<Size> { kotlin.math.abs(aspect(it) - 4f / 3f) }
                .thenByDescending { it.width.toLong() * it.height }
        ).first()
    }

    private fun aspect(size: Size): Float =
        maxOf(size.width, size.height).toFloat() / minOf(size.width, size.height).toFloat()
}
