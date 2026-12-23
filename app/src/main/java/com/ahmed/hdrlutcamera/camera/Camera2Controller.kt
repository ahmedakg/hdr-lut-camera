package com.ahmed.hdrlutcamera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.ahmed.hdrlutcamera.BurstFrameSpec
import com.ahmed.hdrlutcamera.BurstProcessSpec
import com.ahmed.hdrlutcamera.CubeLut
import com.ahmed.hdrlutcamera.RawProcessor
import com.ahmed.hdrlutcamera.hasCameraPermission
import com.ahmed.hdrlutcamera.media.DngFrame
import com.ahmed.hdrlutcamera.media.ExifData
import com.ahmed.hdrlutcamera.media.MediaSaver
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** One rear lens that the app can open (physical sub-camera, or the logical camera). */
data class LensInfo(
    val id: String,
    val label: String,
    val focalLength35mm: Float,
    val baseZoom: Float,
    val focalLengthMm: Float,
    val aperture: Float
)

/** Output of the natural capture pipeline. */
enum class OutputFormat(val pill: String) {
    DNG("RAW"),
    ULTRA_HDR("JPEG_R"),
    JPEG("BURST")
}

/** Capture mode: the natural RAW burst stack, or a hardware vendor extension. */
enum class CaptureMode(val title: String) {
    NATURAL("Natural"),
    EXTENSION_NIGHT("Night"),
    EXTENSION_HDR("HDR"),
    EXTENSION_BOKEH("Portrait")
}

/** Manual override values. Zero or negative values mean "not set". */
data class ManualControls(
    val enabled: Boolean = false,
    val iso: Int = 100,
    val exposureTimeNs: Long = 10_000_000L,
    val focusDistance: Float = 0f,
    val whiteBalanceKelvin: Int = 5200
)

/** Everything the Compose UI needs. Published from the camera thread. */
data class CameraState(
    val lenses: List<LensInfo> = emptyList(),
    val selectedLensId: String? = null,
    val zoomRatio: Float = 1f,
    val minZoom: Float = 0.5f,
    val maxZoom: Float = 10f,
    val exposureCompensation: Int = 0,
    val minExposureCompensation: Int = 0,
    val maxExposureCompensation: Int = 0,
    val isoRange: IntRange = 100..3200,
    val exposureTimeRangeNs: LongRange = 1_000_000L..100_000_000L,
    val minFocusDistance: Float = 0f,
    val maxFocusDistance: Float = 10f,
    val supportsFlash: Boolean = false,
    val flashOn: Boolean = false,
    val manual: ManualControls = ManualControls(),
    val format: OutputFormat = OutputFormat.ULTRA_HDR,
    val mode: CaptureMode = CaptureMode.NATURAL,
    val supportedModes: List<CaptureMode> = listOf(CaptureMode.NATURAL),
    val capturing: Boolean = false,
    val zebra: Boolean = false,
    val peaking: Boolean = false,
    val histogramEnabled: Boolean = false,
    val histogram: List<Int> = List(32) { 0 }
)

/**
 * Raw Camera2 capture controller for the Pixel 8 Pro (no CameraX).
 *
 * Mode A: Natural RAW burst stack. The repeating viewfinder request also targets a
 * RAW_SENSOR ImageReader, so the last 5 full-resolution RAW frames sit in a Zero-Shutter-Lag
 * ring buffer. A shutter press snapshots the ring and the C++17 pipeline aligns and merges
 * the frames (lucky imaging), demosaics, applies white balance + CCM, a neutral filmic
 * roll-off and encodes. Output: RAW DNG, sRGB JPEG, or Ultra HDR JPEG_R.
 *
 * Mode B: Hardware vendor extensions (Night / HDR / Portrait) run in [ExtensionsManager].
 *
 * Threading:
 *  - "CameraBackground": all Camera2 session state, requests and mode switches.
 *  - "CameraZslThread": RAW ImageReader, repeating-request results, ring buffer writes.
 *  - "RawProcessThread": native burst merge, JPEG encoding and MediaStore saving.
 *  - "ExtensionCamera": the extension session (see [ExtensionsManager]).
 *  - The UI only calls methods on this class and receives [Listener] calls on the main thread.
 */
class Camera2Controller(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onStateChanged(state: CameraState)
        fun onPreviewStarted(previewSize: Size, sensorOrientation: Int)
        fun onNotice(message: String)
        fun onError(message: String)
        fun onCaptureStarted()
        fun onCaptureSaved(uri: String, thumbnail: Bitmap?)
        fun onCaptureFailed(message: String)
    }

    private class RawMeta(
        val black: FloatArray,
        val gains: FloatArray,
        val ccm: FloatArray,
        val exposureTimeNs: Long
    )

    private class RingFrame(
        val timestamp: Long,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val data: ByteBuffer
    )

    private val mainHandler = Handler(context.mainLooper)
    private val cameraThread = HandlerThread("CameraBackground").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val zslThread = HandlerThread("CameraZslThread").apply { start() }
    private val zslHandler = Handler(zslThread.looper)
    private val processThread = HandlerThread("RawProcessThread").apply { start() }
    private val processHandler = Handler(processThread.looper)
    private val executor = Executor { command -> cameraHandler.post(command) }

    private val extensionsManager = ExtensionsManager(context, object : ExtensionsManager.Listener {
        override fun onExtensionPreviewStarted(previewSize: Size, sensorOrientation: Int) {
            mainHandler.post { listener.onPreviewStarted(previewSize, sensorOrientation) }
        }

        override fun onExtensionNotice(message: String) {
            mainHandler.post { listener.onNotice(message) }
        }

        override fun onExtensionError(message: String) {
            mainHandler.post { listener.onError(message) }
        }

        override fun onExtensionCaptureStarted() {
            mainHandler.post { listener.onCaptureStarted() }
        }

        override fun onExtensionCaptureSaved(uri: String, thumbnail: Bitmap?) {
            mainHandler.post {
                listener.onCaptureSaved(uri, thumbnail)
                publishState { it.copy(capturing = false) }
            }
        }

        override fun onExtensionCaptureFailed(message: String) {
            mainHandler.post {
                listener.onCaptureFailed(message)
                publishState { it.copy(capturing = false) }
            }
        }
    })

    @Volatile
    private var state: CameraState = CameraState()

    // Camera thread only.
    private var generation = 0
    private var cameraManager: CameraManager? = null
    private var logicalRearId: String = ""
    private var openCameraId: String = ""
    private var lensToCameraId: Map<String, String> = emptyMap()
    private var previewSurface: Surface? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewCallback: CameraCaptureSession.CaptureCallback? = null
    private var sensorOrientation = 90
    private var activeArray: Rect? = null
    private var whiteLevel = 1023
    private var cfaArrangement = 0
    private var blackPattern: BlackLevelPattern? = null
    private var afModes: IntArray? = null
    private var awbModes: IntArray? = null
    private var noiseModes: IntArray? = null
    private var edgeModes: IntArray? = null
    private var zoomRange: Range<Float>? = null
    private var maxDigitalZoom = 1f
    private var lensFocalMm = 4.3f
    private var lensAperture = 1.68f
    private var lensBaseZoom = 1f
    private var cameraZoom = 1f
    private var minFocusDistance = 0f
    private var meteringPoint: PointF? = null
    private var latestIso = 100
    private var latestExposureNs = 10_000_000L
    private var latestFrameDurationNs = 16_666_666L
    private var latestTransform: android.hardware.camera2.params.ColorSpaceTransform? = null

    // Values captured from preview results / ring, shared with the ZSL thread via ringLock.
    private val ringLock = Any()
    private val ring = ArrayDeque<RingFrame>()
    private val metaByTimestamp = LinkedHashMap<Long, RawMeta>()

    // Capture request snapshot taken at the shutter press (camera thread only).
    private var pendingZsl = false
    private var pendingFormat = OutputFormat.ULTRA_HDR
    private var pendingRotation = 0
    private var pendingZoom = 1f
    private var pendingExif: ExifData? = null
    private var captureInFlight = false

    private val zslTimeout = Runnable {
        if (pendingZsl) {
            pendingZsl = false
            failCapture("The camera is still starting. Please try again in a moment.")
        }
    }

    // Process thread only.
    private var rawProcessor: RawProcessor? = null

    // ----- Public API (safe from any thread) -----

    /** Called by the viewfinder when its GL surface is ready. */
    fun attachPreview(surface: Surface) {
        cameraHandler.post {
            previewSurface = surface
            openActiveMode()
        }
    }

    /** Called when the viewfinder surface goes away (pause). */
    fun detachPreview() {
        cameraHandler.post {
            previewSurface = null
            generation++
            extensionsManager.close()
            releaseRegular()
        }
    }

    /** Releases the camera and stops all worker threads. Call from onDestroy. */
    fun shutdown() {
        cameraHandler.post {
            generation++
            previewSurface = null
            extensionsManager.shutdown()
            releaseRegular()
            cameraThread.quitSafely()
            zslThread.quitSafely()
            processHandler.post {
                rawProcessor?.close()
                rawProcessor = null
                processThread.quitSafely()
            }
        }
    }

    fun selectZoomPreset(zoom: Float) {
        cameraHandler.post { applyUiZoom(zoom) }
    }

    /** Smooth pinch zoom: ratio is relative to the 1x main lens. */
    fun setZoomRatio(zoom: Float) {
        cameraHandler.post { applyUiZoom(zoom) }
    }

    fun cycleFormat() {
        cameraHandler.post {
            val next = when (state.format) {
                OutputFormat.DNG -> OutputFormat.ULTRA_HDR
                OutputFormat.ULTRA_HDR -> OutputFormat.JPEG
                OutputFormat.JPEG -> OutputFormat.DNG
            }
            publishState { it.copy(format = next) }
            mainHandler.post { listener.onNotice("Format: " + next.pill) }
        }
    }

    fun setFormat(format: OutputFormat) {
        cameraHandler.post { publishState { it.copy(format = format) } }
    }

    fun setMode(mode: CaptureMode) {
        cameraHandler.post {
            if (mode == state.mode) return@post
            if (mode !in state.supportedModes) {
                mainHandler.post { listener.onNotice("This camera does not support " + mode.title + ".") }
                return@post
            }
            publishState { it.copy(mode = mode, capturing = false) }
            pendingZsl = false
            captureInFlight = false
            openActiveMode()
        }
    }

    fun setFlash(torch: Boolean) {
        cameraHandler.post {
            if (!state.supportsFlash) {
                mainHandler.post { listener.onNotice("This camera has no flash.") }
                return@post
            }
            publishState { it.copy(flashOn = torch) }
            if (state.mode == CaptureMode.NATURAL) {
                applyPreviewRequest()
            } else {
                extensionsManager.setTorch(torch)
            }
        }
    }

    fun setExposureCompensation(index: Int) {
        cameraHandler.post {
            val clamped = index.coerceIn(state.minExposureCompensation, state.maxExposureCompensation)
            publishState { it.copy(exposureCompensation = clamped) }
            applyPreviewRequest()
        }
    }

    fun setManual(controls: ManualControls) {
        cameraHandler.post {
            val iso = controls.iso.coerceIn(state.isoRange.first, state.isoRange.last)
            val exposure = controls.exposureTimeNs
                .coerceIn(state.exposureTimeRangeNs.first, state.exposureTimeRangeNs.last)
            val focus = controls.focusDistance.coerceIn(0f, max(state.maxFocusDistance, 0.01f))
            val wb = controls.whiteBalanceKelvin.coerceIn(2000, 9000)
            val clamped = controls.copy(iso = iso, exposureTimeNs = exposure, focusDistance = focus, whiteBalanceKelvin = wb)
            publishState { it.copy(manual = clamped) }
            applyPreviewRequest()
        }
    }

    /** Toggles manual mode on and seeds its values from the latest metered exposure. */
    fun setManualEnabled(enabled: Boolean) {
        cameraHandler.post {
            val current = state.manual
            val seeded = if (enabled && !current.enabled) {
                current.copy(
                    enabled = true,
                    iso = latestIso.coerceIn(state.isoRange.first, state.isoRange.last),
                    exposureTimeNs = latestExposureNs
                        .coerceIn(state.exposureTimeRangeNs.first, state.exposureTimeRangeNs.last)
                )
            } else {
                current.copy(enabled = enabled)
            }
            publishState { it.copy(manual = seeded) }
            applyPreviewRequest()
        }
    }

    /** Tap to focus: nx and ny are 0..1 in the upright viewfinder. */
    fun focusAt(nx: Float, ny: Float) {
        cameraHandler.post {
            meteringPoint = PointF(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
            applyPreviewRequest()
        }
    }

    fun setZebra(enabled: Boolean) {
        publishState { it.copy(zebra = enabled) }
    }

    fun setPeaking(enabled: Boolean) {
        publishState { it.copy(peaking = enabled) }
    }

    fun setHistogramEnabled(enabled: Boolean) {
        publishState { it.copy(histogramEnabled = enabled) }
    }

    /** Called from the GL thread about twice a second with 32 luminance bins. */
    fun updateHistogram(bins: IntArray) {
        val list = List(bins.size) { bins[it] }
        state = state.copy(histogram = list)
        mainHandler.post { listener.onStateChanged(state) }
    }

    /** Shutter press. Timer countdown and haptics are handled by the UI. */
    fun takePhoto() {
        cameraHandler.post { takePhotoInternal() }
    }

    // ----- Camera thread: open / mode handling -----

    private fun cameraManagerOrError(): CameraManager? {
        if (cameraManager == null) {
            cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        }
        if (cameraManager == null) {
            mainHandler.post { listener.onError("The camera service is not available on this device.") }
        }
        return cameraManager
    }

    private fun openActiveMode() {
        val surface = previewSurface
        if (surface == null || !surface.isValid) return
        if (!context.hasCameraPermission()) {
            mainHandler.post { listener.onError("Camera permission is missing.") }
            return
        }
        val mode = state.mode
        if (mode != CaptureMode.NATURAL) {
            releaseRegular()
            val id = logicalRearId.ifEmpty { findLogicalRearId() ?: return }
            extensionsManager.open(id, surface, mode)
            extensionsManager.setZoom(state.zoomRatio)
            extensionsManager.setTorch(state.flashOn)
        } else {
            extensionsManager.close()
            openRegular()
        }
    }

    private fun openRegular() {
        val surface = previewSurface ?: return
        if (!surface.isValid) return
        val manager = cameraManagerOrError() ?: return
        generation++
        releaseRegular()
        val gen = generation
        try {
            if (state.lenses.isEmpty()) {
                val loaded = loadLenses(manager)
                if (loaded.isEmpty()) {
                    mainHandler.post { listener.onError("No rear camera with RAW support was found.") }
                    return
                }
                val defaultLens = loaded.minByOrNull { abs(it.baseZoom - 1f) } ?: loaded.first()
                publishState {
                    it.copy(
                        lenses = loaded,
                        selectedLensId = defaultLens.id,
                        zoomRatio = defaultLens.baseZoom,
                        minZoom = loaded.first().baseZoom,
                        maxZoom = max(loaded.last().baseZoom * 4f, 5f)
                    )
                }
            }
            val lens = pickLensForZoom(state.zoomRatio) ?: state.lenses.firstOrNull() ?: return
            val openId = lensToCameraId[lens.id] ?: lens.id
            lensBaseZoom = lens.baseZoom
            cameraZoom = (state.zoomRatio / lens.baseZoom).coerceAtLeast(1f)
            lensFocalMm = lens.focalLengthMm
            lensAperture = lens.aperture
            openCameraId = lens.id
            openCamera(manager, gen, openId, surface, lens)
        } catch (e: CameraAccessException) {
            mainHandler.post { listener.onError("The camera could not be opened: ${e.message}") }
        } catch (e: SecurityException) {
            mainHandler.post { listener.onError("Camera permission is missing.") }
        } catch (e: Exception) {
            mainHandler.post { listener.onError("The camera could not be started: ${e.message}") }
        }
    }

    private fun findLogicalRearId(): String? {
        val manager = cameraManagerOrError() ?: return null
        logicalRearId = findLogicalRearId(manager)
        return logicalRearId.ifEmpty { null }
    }

    private fun findLogicalRearId(manager: CameraManager): String {
        val ids = manager.cameraIdList
        val back = ids.filter {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        val logical = back.firstOrNull { id ->
            val caps = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
        } ?: back.firstOrNull() ?: ids.firstOrNull() ?: ""
        return logical
    }

    /**
     * Enumerates the logical rear camera and its physical sub-cameras (0.5x ultrawide,
     * 1x main, 5x telephoto). Only physical cameras with RAW + MANUAL_SENSOR are listed.
     */
    private fun loadLenses(manager: CameraManager): List<LensInfo> {
        val logicalId = findLogicalRearId(manager)
        logicalRearId = logicalId
        if (logicalId.isEmpty()) return emptyList()
        val logicalChars = manager.getCameraCharacteristics(logicalId)
        val physicalIds = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) logicalChars.physicalCameraIds else emptySet()
        } catch (e: Exception) {
            emptySet()
        }
        val candidates = physicalIds.filter { id ->
            try {
                val caps = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                    caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
                    manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } catch (e: Exception) {
                false
            }
        }.sortedBy { id -> focal35(manager, id) }

        val usingPhysical = candidates.isNotEmpty()
        val ids = if (usingPhysical) candidates else listOf(logicalId)
        val map = HashMap<String, String>()
        data class RawLens(val id: String, val f35: Float, val focal: Float, val aperture: Float)

        val raw = ids.mapNotNull { id ->
            try {
                val c = manager.getCameraCharacteristics(id)
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.3f
                val aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.7f
                val f35 = focal35(manager, id)
                map[id] = id
                RawLens(id, f35, focal, aperture)
            } catch (e: Exception) {
                null
            }
        }
        if (raw.isEmpty()) return emptyList()
        // The main 1x lens is the rear lens whose 35 mm equivalent is closest to 24 mm.
        val main = raw.minByOrNull { abs(it.f35 - 24f) } ?: raw.first()
        val main35 = main.f35.coerceAtLeast(1f)
        return raw.map { lens ->
            val base = lens.f35 / main35
            LensInfo(
                id = lens.id,
                label = formatZoomLabel(base),
                focalLength35mm = lens.f35,
                baseZoom = base,
                focalLengthMm = lens.focal,
                aperture = lens.aperture
            )
        }.sortedBy { it.baseZoom }.also { lenses ->
            lensToCameraId = map
            publishState { it.copy(minZoom = lenses.first().baseZoom, maxZoom = max(lenses.last().baseZoom * 4f, 5f)) }
        }
    }

    private fun focal35(manager: CameraManager, id: String): Float {
        return try {
            val c = manager.getCameraCharacteristics(id)
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.3f
            val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val diag = if (sensor != null) kotlin.math.sqrt(sensor.width * sensor.width + sensor.height * sensor.height) else 0f
            if (diag > 0.1f) focal * 43.2666f / diag else focal * 6f
        } catch (e: Exception) {
            24f
        }
    }

    private fun formatZoomLabel(base: Float): String {
        val rounded = (base * 10f).roundToInt() / 10f
        return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
            "${rounded.roundToInt()}x"
        } else {
            String.format(java.util.Locale.US, "%.1fx", rounded)
        }
    }

    private fun pickLensForZoom(zoom: Float): LensInfo? {
        val lenses = state.lenses
        if (lenses.isEmpty()) return null
        val atOrBelow = lenses.filter { it.baseZoom <= zoom + 0.05f }
        return if (atOrBelow.isNotEmpty()) atOrBelow.maxByOrNull { it.baseZoom } else lenses.minByOrNull { it.baseZoom }
    }

    /** Changes the zoom ratio: switches physical lens when needed and reopens if it changed. */
    private fun applyUiZoom(zoom: Float) {
        val clamped = zoom.coerceIn(state.minZoom, state.maxZoom)
        val lens = pickLensForZoom(clamped) ?: return
        val sameLens = lens.id == openCameraId
        publishState { it.copy(zoomRatio = clamped, selectedLensId = lens.id) }
        if (state.mode != CaptureMode.NATURAL) {
            extensionsManager.setZoom(clamped)
            return
        }
        if (!sameLens && previewSurface?.isValid == true) {
            openRegular()
            return
        }
        cameraZoom = (clamped / lens.baseZoom).coerceAtLeast(1f)
        applyPreviewRequest()
    }

    private fun openCamera(
        manager: CameraManager,
        gen: Int,
        cameraId: String,
        previewTarget: Surface,
        lens: LensInfo
    ) {
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
            mainHandler.post { listener.onError("This lens does not support RAW capture.") }
            return
        }
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        cfaArrangement = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        blackPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        awbModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        noiseModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val sensitivityRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val ecRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val maxFocus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        minFocusDistance = maxFocus
        zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else {
            null
        }
        maxDigitalZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val extensionSupport = extensionsManager.querySupport(logicalRearId.ifEmpty { cameraId })
        val supportedModes = ArrayList<CaptureMode>()
        supportedModes += CaptureMode.NATURAL
        if (extensionSupport.night) supportedModes += CaptureMode.EXTENSION_NIGHT
        if (extensionSupport.hdr) supportedModes += CaptureMode.EXTENSION_HDR
        if (extensionSupport.bokeh) supportedModes += CaptureMode.EXTENSION_BOKEH
        val minEc = ecRange?.lower ?: 0
        val maxEc = ecRange?.upper ?: 0
        publishState {
            it.copy(
                selectedLensId = lens.id,
                zoomRatio = cameraZoom * lens.baseZoom,
                exposureCompensation = it.exposureCompensation.coerceIn(minEc, maxEc),
                minExposureCompensation = minEc,
                maxExposureCompensation = maxEc,
                isoRange = (sensitivityRange?.lower ?: 100)..(sensitivityRange?.upper ?: 3200),
                exposureTimeRangeNs = (exposureRange?.lower ?: 1_000_000L)..(exposureRange?.upper ?: 100_000_000L),
                minFocusDistance = 0f,
                maxFocusDistance = max(maxFocus, 0f),
                supportsFlash = hasFlash,
                supportedModes = supportedModes
            )
        }

        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            mainHandler.post { listener.onError("The camera did not report its supported sizes.") }
            return
        }
        val previewSize = choosePreviewSize(map.getOutputSizes(android.graphics.SurfaceTexture::class.java))
        val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
        if (rawSize == null) {
            mainHandler.post { listener.onError("This camera did not report a RAW size.") }
            return
        }
        val reader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, RAW_MAX_IMAGES)
        reader.setOnImageAvailableListener({ r -> onRawImageAvailable(gen, r) }, zslHandler)
        rawReader = reader

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    createSession(gen, camera, previewTarget, reader.surface, previewSize)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (gen == generation) {
                        cameraDevice = null
                        captureSession = null
                        mainHandler.post { listener.onError("The camera was disconnected.") }
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (gen == generation) {
                        cameraDevice = null
                        captureSession = null
                        mainHandler.post { listener.onError("The camera reported an error (code $error).") }
                    }
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            mainHandler.post { listener.onError("The camera could not be opened: ${e.message}") }
        } catch (e: SecurityException) {
            mainHandler.post { listener.onError("Camera permission is missing.") }
        }
    }

    private fun createSession(
        gen: Int,
        camera: CameraDevice,
        previewTarget: Surface,
        rawSurface: Surface,
        previewSize: Size
    ) {
        try {
            val previewConfig = OutputConfiguration(previewTarget)
            val rawConfig = OutputConfiguration(rawSurface)
            // Bind the surface to the selected physical rear sub-camera when it differs
            // from the logical camera, so each stream comes from that physical sensor.
            val openId = openCameraId
            val boundPhysical = lensToCameraId[openId] ?: openId
            if (boundPhysical.isNotEmpty() && boundPhysical != logicalRearId) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    rawConfig.setPhysicalCameraId(boundPhysical)
                }
            }
            val configuration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(previewConfig, rawConfig),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != generation) {
                            session.close()
                            return
                        }
                        captureSession = session
                        startPreview(gen, camera, session, previewTarget, rawSurface, previewSize)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen == generation) {
                            mainHandler.post { listener.onError("The camera preview session could not start.") }
                        }
                    }
                }
            )
            camera.createCaptureSession(configuration)
        } catch (e: Exception) {
            if (gen == generation) {
                mainHandler.post { listener.onError("The camera session could not be created: ${e.message}") }
            }
        }
    }

    private fun startPreview(
        gen: Int,
        camera: CameraDevice,
        session: CameraCaptureSession,
        previewTarget: Surface,
        rawSurface: Surface,
        previewSize: Size
    ) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(previewTarget)
            builder.addTarget(rawSurface)
            val callback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    onResult(gen, result)
                }

                override fun onCaptureProgressed(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    partial: CaptureResult
                ) {
                    if (gen != generation) return
                    val ts = partial.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    val exposure = partial.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    if (exposure != null && exposure > 0L) {
                        synchronized(ringLock) {
                            val latest = metaByTimestamp[ts]
                            if (latest != null) {
                                metaByTimestamp[ts] = RawMeta(latest.black, latest.gains, latest.ccm, exposure)
                            }
                        }
                    }
                }
            }
            previewBuilder = builder
            previewCallback = callback
            applyPreviewRequest()
            mainHandler.post { listener.onPreviewStarted(previewSize, sensorOrientation) }
            if (previewSize.width <= 0) {
                mainHandler.post { listener.onError("The camera reported an empty preview size.") }
            }
        } catch (e: Exception) {
            if (gen == generation) {
                mainHandler.post { listener.onError("The camera preview could not start: ${e.message}") }
            }
        }
    }

    /** Re-sends the repeating preview request with the current zoom, exposure, focus and manual controls. */
    private fun applyPreviewRequest() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val callback = previewCallback ?: return
        try {
            // Zoom: CONTROL_ZOOM_RATIO on Android 11+, crop region otherwise.
            val zr = zoomRange
            if (zr != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val z = cameraZoom.coerceIn(zr.lower, zr.upper)
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
            } else {
                cropRectForZoom(cameraZoom.coerceIn(1f, maxDigitalZoom))?.let {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, it)
                }
            }
            if (state.supportsFlash) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (state.flashOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            // No OEM noise reduction / sharpening: keep natural texture in the preview.
            val edges = edgeModes
            if (edges != null) {
                builder.set(CaptureRequest.EDGE_MODE, bestMode(edges, CaptureRequest.EDGE_MODE_OFF, CaptureRequest.EDGE_MODE_FAST))
            }
            val noise = noiseModes
            if (noise != null) {
                builder.set(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    bestMode(noise, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                )
            }
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

            // Tap-to-focus / metering regions.
            val region = meteringRect()
            if (region != null) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            } else {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            }

            val manual = state.manual
            if (manual.enabled) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, manual.iso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manual.exposureTimeNs)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, max(latestFrameDurationNs, manual.exposureTimeNs))
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manual.focusDistance.coerceIn(0f, max(minFocusDistance, 0.01f)))
                if (awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_OFF) == true) {
                    builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                }
                val gains = whiteBalanceGains(manual.whiteBalanceKelvin)
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(gains[0], gains[1], gains[1], gains[2]))
                val transform = latestTransform
                if (transform != null) {
                    builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                    builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, transform)
                }
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    state.exposureCompensation.coerceIn(state.minExposureCompensation, state.maxExposureCompensation)
                )
                if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                if (awbModes?.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) == true) {
                    builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                }
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
            }
            session.setRepeatingRequest(builder.build(), callback, cameraHandler)
        } catch (e: Exception) {
            // The next preview frame or capture reports a real failure.
        }
    }

    private fun bestMode(available: IntArray, preferred: Int, fallback: Int): Int {
        return when {
            available.contains(preferred) -> preferred
            available.contains(fallback) -> fallback
            else -> available.firstOrNull() ?: fallback
        }
    }

    private fun cropRectForZoom(zoom: Float): Rect? {
        val active = activeArray ?: return null
        val w = active.width()
        val h = active.height()
        if (w <= 0 || h <= 0) return null
        val cw = (w / zoom).toInt().coerceAtLeast(2)
        val ch = (h / zoom).toInt().coerceAtLeast(2)
        val left = active.left + (w - cw) / 2
        val top = active.top + (h - ch) / 2
        return Rect(left, top, left + cw, top + ch)
    }

    private fun meteringRect(): MeteringRectangle? {
        val point = meteringPoint ?: return null
        val active = activeArray ?: return null
        val sensor = displayToSensor(point.x, point.y)
        val size = (minOf(active.width(), active.height()) * METERING_SIZE).toInt().coerceAtLeast(16)
        val left = (active.left + (sensor.x * active.width()).toInt() - size / 2)
            .coerceIn(active.left, active.right - size)
        val top = (active.top + (sensor.y * active.height()).toInt() - size / 2)
            .coerceIn(active.top, active.bottom - size)
        return MeteringRectangle(left, top, size, size, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    /** Upright display-normalised point -> sensor-normalised point. */
    private fun displayToSensor(nx: Float, ny: Float): PointF {
        val displayDeg = when (displayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val delta = ((sensorOrientation - displayDeg) % 360 + 360) % 360
        return when (delta) {
            90 -> PointF(ny, 1f - nx)
            180 -> PointF(1f - nx, 1f - ny)
            270 -> PointF(1f - ny, nx)
            else -> PointF(nx, ny)
        }
    }

    private fun releaseRegular() {
        cameraHandler.removeCallbacks(zslTimeout)
        try {
            captureSession?.close()
        } catch (ignored: Exception) {
            // Already closed.
        }
        captureSession = null
        previewBuilder = null
        previewCallback = null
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
        synchronized(ringLock) {
            ring.clear()
            metaByTimestamp.clear()
        }
        pendingZsl = false
        captureInFlight = false
    }

    // ----- ZSL RAW ring buffer (ZSL thread) -----

    private fun onRawImageAvailable(gen: Int, reader: ImageReader) {
        val acquired: Image? = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        }
        if (acquired == null) return
        val image: Image = acquired
        if (gen != generation) {
            image.close()
            return
        }
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.position(0)
            val copy = ByteBuffer.allocateDirect(buffer.remaining())
            copy.put(buffer)
            copy.position(0)
            synchronized(ringLock) {
                ring.addLast(
                    RingFrame(image.timestamp, image.width, image.height, plane.rowStride, plane.pixelStride, copy)
                )
                while (ring.size > ZSL_RING_CAPACITY) ring.removeFirst()
            }
        } catch (e: Exception) {
            // Drop this frame; the ring keeps the earlier ones.
        } finally {
            image.close()
        }
    }

    private fun onResult(gen: Int, result: TotalCaptureResult) {
        if (gen != generation) return
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        val frameDuration = result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L
        val transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val meta = buildMeta(result, exposure)
        synchronized(ringLock) {
            if (timestamp >= 0L && meta != null) {
                metaByTimestamp[timestamp] = meta
                while (metaByTimestamp.size > META_CAPACITY) {
                    val oldest = metaByTimestamp.keys.first()
                    metaByTimestamp.remove(oldest)
                }
            }
        }
        cameraHandler.post {
            if (gen != generation) return@post
            if (exposure > 0L) latestExposureNs = exposure
            if (iso > 0) latestIso = iso
            if (frameDuration > 0L) latestFrameDurationNs = frameDuration
            if (transform != null) latestTransform = transform
            if (pendingZsl) tryFulfillPendingZsl()
        }
    }

    private fun buildMeta(result: TotalCaptureResult, exposureTimeNs: Long): RawMeta? {
        if (exposureTimeNs <= 0L) return null
        val dynamicBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = if (dynamicBlack != null && dynamicBlack.size == 4) {
            floatArrayOf(dynamicBlack[0], dynamicBlack[1], dynamicBlack[2], dynamicBlack[3])
        } else {
            val pattern = blackPattern
            if (pattern != null) {
                val values = IntArray(BlackLevelPattern.COUNT)
                pattern.copyTo(values, 0)
                floatArrayOf(values[0].toFloat(), values[1].toFloat(), values[2].toFloat(), values[3].toFloat())
            } else {
                floatArrayOf(0f, 0f, 0f, 0f)
            }
        }
        val gainsVector = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val gains = if (gainsVector != null) {
            floatArrayOf(gainsVector.red, gainsVector.greenEven, gainsVector.greenOdd, gainsVector.blue)
        } else {
            floatArrayOf(1f, 1f, 1f, 1f)
        }
        val transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccm = FloatArray(9) { index ->
            val row = index / 3
            val col = index % 3
            val element = transform?.getElement(col, row)
            if (element != null && element.denominator != 0) {
                element.numerator.toFloat() / element.denominator.toFloat()
            } else if (row == col) {
                1f
            } else {
                0f
            }
        }
        return RawMeta(black, gains, ccm, exposureTimeNs)
    }

    // ----- Shutter (camera thread) -----

    private fun takePhotoInternal() {
        val mode = state.mode
        if (mode != CaptureMode.NATURAL) {
            publishState { it.copy(capturing = true) }
            extensionsManager.takePhoto()
            return
        }
        val device = cameraDevice
        if (device == null || captureSession == null || rawReader == null) {
            failCapture("The camera is not ready yet.")
            return
        }
        if (captureInFlight || pendingZsl) {
            mainHandler.post { listener.onNotice("A photo is still being saved. Please wait.") }
            return
        }
        pendingFormat = state.format
        pendingRotation = jpegOrientation()
        pendingZoom = cameraZoom.coerceAtLeast(1f)
        pendingExif = ExifData(
            focalLengthMm = lensFocalMm,
            aperture = lensAperture,
            iso = if (state.manual.enabled) state.manual.iso else latestIso,
            exposureTimeNs = if (state.manual.enabled) state.manual.exposureTimeNs else latestExposureNs,
            lensLabel = state.lenses.firstOrNull { it.id == state.selectedLensId }?.label ?: "Rear"
        )
        pendingZsl = true
        captureInFlight = true
        publishState { it.copy(capturing = true) }
        mainHandler.post { listener.onCaptureStarted() }
        tryFulfillPendingZsl()
        if (pendingZsl) {
            cameraHandler.removeCallbacks(zslTimeout)
            cameraHandler.postDelayed(zslTimeout, ZSL_WAIT_TIMEOUT_MS)
        }
    }

    private fun tryFulfillPendingZsl() {
        if (!pendingZsl) return
        val snapshot: List<Pair<RingFrame, RawMeta>> = synchronized(ringLock) {
            val ready = ring.filter { metaByTimestamp.containsKey(it.timestamp) }
            if (ready.size < ZSL_FRAMES) {
                emptyList()
            } else {
                ready.sortedBy { it.timestamp }.takeLast(ZSL_FRAMES).map { frame ->
                    frame to metaByTimestamp.getValue(frame.timestamp)
                }
            }
        }
        if (snapshot.size < ZSL_FRAMES) return
        pendingZsl = false
        cameraHandler.removeCallbacks(zslTimeout)
        val format = pendingFormat
        val rotation = pendingRotation
        val zoom = pendingZoom
        val exif = pendingExif ?: ExifData(lensFocalMm, lensAperture, latestIso, latestExposureNs, "Rear")
        val cfa = cfaArrangement
        val white = whiteLevel
        val wbGains = snapshot[ZSL_FRAMES / 2].second.gains
        val ccm = snapshot[ZSL_FRAMES / 2].second.ccm
        val blackAvg = snapshot[ZSL_FRAMES / 2].second.black.average().toFloat()
        processHandler.post {
            processSnapshot(snapshot, format, rotation, zoom, exif, cfa, white, blackAvg, wbGains, ccm)
        }
    }

    private fun failCapture(message: String) {
        pendingZsl = false
        captureInFlight = false
        cameraHandler.removeCallbacks(zslTimeout)
        publishState { it.copy(capturing = false) }
        mainHandler.post { listener.onCaptureFailed(message) }
    }

    // ----- Processing (process thread) -----

    private fun processor(): RawProcessor? {
        var p = rawProcessor
        if (p == null) {
            p = try {
                RawProcessor().also { proc ->
                    proc.loadLut(CubeLut.identity())
                }
            } catch (e: Throwable) {
                mainHandler.post { listener.onCaptureFailed("The RAW processor could not start: ${e.message}") }
                return null
            }
            rawProcessor = p
        }
        return p
    }

    private fun processSnapshot(
        snapshot: List<Pair<RingFrame, RawMeta>>,
        format: OutputFormat,
        rotation: Int,
        zoom: Float,
        exif: ExifData,
        cfa: Int,
        white: Int,
        blackAvg: Float,
        wbGains: FloatArray,
        ccm: FloatArray
    ) {
        try {
            val savedUri: android.net.Uri = when (format) {
                OutputFormat.DNG -> {
                    val frame = snapshot.last().first
                    val meta = snapshot.last().second
                    val rawBytes = ByteArray(frame.data.capacity())
                    frame.data.position(0)
                    frame.data.get(rawBytes)
                    frame.data.position(0)
                    val dng = DngFrame(
                        width = frame.width,
                        height = frame.height,
                        rowStride = frame.rowStride,
                        pixelStride = frame.pixelStride,
                        bytes = rawBytes,
                        cfaArrangement = cfa,
                        blackLevel = blackAvg,
                        whiteLevel = white,
                        gains = meta.gains,
                        ccm = meta.ccm,
                        exposureTimeNs = meta.exposureTimeNs,
                        iso = exif.iso,
                        orientationDegrees = rotation,
                        lensLabel = exif.lensLabel
                    )
                    runBlocking { MediaSaver.saveDng(context, dng) }
                }
                OutputFormat.JPEG, OutputFormat.ULTRA_HDR -> {
                    val proc = processor() ?: throw IllegalStateException("RAW processor is not ready.")
                    val frames = Array(ZSL_FRAMES) { index ->
                        val (ringFrame, meta) = snapshot[index]
                        ringFrame.data.position(0)
                        val copied = proc.copyRaw(
                            index,
                            ringFrame.data,
                            ringFrame.width,
                            ringFrame.height,
                            ringFrame.rowStride,
                            ringFrame.pixelStride
                        )
                        if (!copied) throw IllegalStateException("A buffered RAW frame could not be copied.")
                        BurstFrameSpec(
                            slot = index,
                            black = meta.black,
                            whiteLevel = white.toFloat(),
                            exposureTimeNs = meta.exposureTimeNs
                        )
                    }
                    val referenceIndex = ZSL_FRAMES / 2
                    val spec = BurstProcessSpec(
                        width = snapshot[0].first.width,
                        height = snapshot[0].first.height,
                        arrangement = cfa,
                        frames = frames,
                        referenceIndex = referenceIndex,
                        gains = wbGains,
                        ccm = ccm,
                        rotationDegrees = rotation,
                        zoom = zoom
                    )
                    val jpeg = proc.processToJpeg(spec)
                    runBlocking {
                        MediaSaver.saveJpeg(context, jpeg, exif, ultraHdr = format == OutputFormat.ULTRA_HDR)
                    }
                }
            }
            val thumb = runBlocking { MediaSaver.loadThumbnail(context, savedUri) }
            captureInFlight = false
            publishState { it.copy(capturing = false) }
            mainHandler.post { listener.onCaptureSaved(savedUri.toString(), thumb) }
        } catch (e: Exception) {
            captureInFlight = false
            publishState { it.copy(capturing = false) }
            mainHandler.post { listener.onCaptureFailed("Saving the photo failed: ${e.message}") }
        }
    }

    // ----- Helpers -----

    private fun publishState(transform: (CameraState) -> CameraState) {
        val next = transform(state)
        state = next
        mainHandler.post { listener.onStateChanged(next) }
    }

    private fun choosePreviewSize(sizes: Array<Size>?): Size {
        if (sizes == null || sizes.isEmpty()) return Size(1920, 1440)
        val capped = sizes.filter { it.width <= 4096 && it.height <= 3072 }
        val pool = if (capped.isNotEmpty()) capped else sizes.toList()
        return pool.sortedWith(
            compareBy<Size> { abs(aspect(it) - 4f / 3f) }
                .thenByDescending { it.width.toLong() * it.height }
        ).first()
    }

    private fun aspect(size: Size): Float =
        maxOf(size.width, size.height).toFloat() / minOf(size.width, size.height).toFloat()

    private fun displayRotation(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation ?: Surface.ROTATION_0
            } else {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                @Suppress("DEPRECATION")
                wm.defaultDisplay.rotation
            }
        } catch (e: Exception) {
            Surface.ROTATION_0
        }
    }

    private fun jpegOrientation(): Int {
        val deviceDegrees = when (displayRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - deviceDegrees + 360) % 360
    }

    /** Approximate white balance gains (R, G, B) for a colour temperature in Kelvin. */
    private fun whiteBalanceGains(kelvin: Int): FloatArray {
        val t = (kelvin.coerceIn(2000, 9000) / 100f)
        var red: Float
        var green: Float
        var blue: Float
        if (t <= 66f) {
            red = 255f
            green = (99.4708025861f * kotlin.math.ln(t.toDouble()).toFloat() - 161.1195681661f)
            blue = if (t <= 19f) 0f else (138.5177312231f * kotlin.math.ln((t - 10f).toDouble()).toFloat() - 305.0447927307f)
        } else {
            red = 329.698727446f * (t - 60f).toDouble().pow(-0.1332047592).toFloat()
            green = 288.1221695283f * (t - 60f).toDouble().pow(-0.0755148492).toFloat()
            blue = 255f
        }
        red = red.coerceIn(1f, 255f)
        green = green.coerceIn(1f, 255f)
        blue = blue.coerceIn(1f, 255f)
        // Inverse of the colour temperature tint, normalised so green is 1.
        val invR = 255f / red
        val invG = 255f / green
        val invB = 255f / blue
        val norm = invG.coerceAtLeast(0.0001f)
        return floatArrayOf((invR / norm).coerceIn(0.25f, 4f), 1f, (invB / norm).coerceIn(0.25f, 4f))
    }

    companion object {
        private const val ZSL_RING_CAPACITY = 6
        private const val ZSL_FRAMES = 5
        private const val RAW_MAX_IMAGES = 8
        private const val META_CAPACITY = 32
        private const val METERING_SIZE = 0.15f
        private const val ZSL_WAIT_TIMEOUT_MS = 2500L
    }
}
