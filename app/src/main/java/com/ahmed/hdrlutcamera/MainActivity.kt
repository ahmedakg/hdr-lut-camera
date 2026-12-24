package com.ahmed.hdrlutcamera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.MaterialTheme
import androidx.compose.material.darkColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import com.ahmed.hdrlutcamera.camera.Camera2Controller
import com.ahmed.hdrlutcamera.camera.CameraState
import com.ahmed.hdrlutcamera.camera.CaptureMode
import com.ahmed.hdrlutcamera.camera.ManualControls
import com.ahmed.hdrlutcamera.camera.ShootingMode
import com.ahmed.hdrlutcamera.ui.CameraActions
import com.ahmed.hdrlutcamera.ui.CameraScreen
import kotlinx.coroutines.delay

/**
 * Hosts the Jetpack Compose camera UI and the GL viewfinder.
 *
 * Lifecycle:
 *  - onCreate: CPU-side setup, Compose content, camera permission request when missing.
 *  - onResume / onPause: resumes and pauses the GLSurfaceView; the GL surface callback
 *    re-attaches the preview to [Camera2Controller] on every resume.
 *  - OrientationEventListener: keeps the saved photo orientation correct when the user
 *    rotates the phone while the activity itself stays portrait.
 */
class MainActivity : ComponentActivity(), PreviewRenderer.Listener {

    private lateinit var renderer: PreviewRenderer
    private var glView: GLSurfaceView? = null
    private var lastSurface: Surface? = null
    private var orientationListener: OrientationEventListener? = null

    private val cameraState = mutableStateOf(CameraState())
    private val lastThumbnail = mutableStateOf<Bitmap?>(null)
    private val bannerMessage = mutableStateOf<String?>(null)
    private val bannerLong = mutableStateOf(false)
    private val bannerSeq = mutableStateOf(0)

    /** Shows a short message inside the app, above the controls. */
    private fun showBanner(message: String, long: Boolean = false) {
        bannerMessage.value = message
        bannerLong.value = long
        bannerSeq.value++
    }

    private val controller: Camera2Controller by lazy {
        Camera2Controller(this, controllerListener)
    }

    private val controllerListener = object : Camera2Controller.Listener {
        override fun onStateChanged(state: CameraState) {
            cameraState.value = state
        }

        override fun onPreviewStarted(previewSize: Size, sensorOrientation: Int) {
            renderer.setPreviewInfo(previewSize.width, previewSize.height, sensorOrientation)
            glView?.requestRender()
        }

        override fun onNotice(message: String) {
            showBanner(message)
        }

        override fun onError(message: String) {
            showBanner(message, long = true)
        }

        override fun onCaptureStarted() {
            // The Compose shutter button shows the capture animation.
        }

        override fun onCaptureSaved(uri: String, thumbnail: Bitmap?) {
            if (thumbnail != null) lastThumbnail.value = thumbnail
            showBanner("Saved to the gallery.")
        }

        override fun onCaptureFailed(message: String) {
            showBanner(message, long = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        renderer = PreviewRenderer(this, LUT_ASSET_PATH, this).apply {
            // Neutral, natural look in the viewfinder: filmic highlight roll-off only.
            lutEnabled = false
        }
        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
        }
        controller.setAudioEnabled(hasAudioPermission())
        setContent {
            MaterialTheme(
                colors = darkColors(
                    primary = ACCENT_COLOR,
                    background = Color.Black,
                    surface = Color(0xFF101010),
                    onSurface = Color.White
                )
            ) {
                CameraApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        glView?.onResume()
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when {
                    orientation >= 315 || orientation < 45 -> Surface.ROTATION_0
                    orientation >= 45 && orientation < 135 -> Surface.ROTATION_270
                    orientation >= 135 && orientation < 225 -> Surface.ROTATION_180
                    else -> Surface.ROTATION_90
                }
                if (renderer.displayRotation != rotation) {
                    renderer.displayRotation = rotation
                    glView?.requestRender()
                }
            }
        }.also { listener ->
            if (listener.canDetectOrientation()) listener.enable()
        }
    }

    override fun onPause() {
        orientationListener?.disable()
        orientationListener = null
        glView?.onPause()
        lastSurface = null
        controller.detachPreview()
        super.onPause()
    }

    override fun onDestroy() {
        controller.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO_PERMISSION) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            controller.setAudioEnabled(granted)
            if (!granted) {
                Toast.makeText(this, "Video will record without sound.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (requestCode != REQUEST_CAMERA_PERMISSION) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            val surface = lastSurface
            if (surface != null && surface.isValid) {
                controller.attachPreview(surface)
            }
        } else {
            Toast.makeText(
                this,
                "Camera permission is needed to show the viewfinder.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun hasAudioPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    // ----- PreviewRenderer.Listener (GL thread) -----

    override fun onPreviewSurfaceReady(surface: Surface) {
        runOnUiThread {
            lastSurface = surface
            if (hasCameraPermission()) {
                controller.attachPreview(surface)
            }
        }
    }

    override fun onRendererError(message: String) {
        runOnUiThread {
            showBanner(message, long = true)
        }
    }

    override fun onFrameAvailable() {
        glView?.requestRender()
    }

    override fun onHistogram(bins: IntArray) {
        controller.updateHistogram(bins)
    }

    // ----- Compose content -----

    @Composable
    private fun CameraApp() {
        val state = cameraState.value
        val banner = bannerMessage.value
        LaunchedEffect(bannerSeq.value) {
            if (banner != null) {
                delay(if (bannerLong.value) 4000L else 2000L)
                bannerMessage.value = null
            }
        }
        LaunchedEffect(state.zebra, state.peaking, state.histogramEnabled) {
            renderer.zebraEnabled = state.zebra
            renderer.peakingEnabled = state.peaking
            renderer.histogramEnabled = state.histogramEnabled
        }
        LaunchedEffect(state.style, state.videoLog, state.shootingMode) {
            renderer.style = state.style
            renderer.logPreview = state.videoLog && state.shootingMode == ShootingMode.VIDEO
            glView?.requestRender()
        }
        val actions = remember {
            object : CameraActions {
                override fun onShutter() {
                    if (cameraState.value.shootingMode == ShootingMode.VIDEO) {
                        controller.toggleRecording()
                    } else {
                        controller.takePhoto()
                    }
                }

                override fun onToggleFlash() {
                    controller.setFlash(!cameraState.value.flashOn)
                }

                override fun onCycleFormat() {
                    controller.cycleFormat()
                }

                override fun onCycleVideoQuality() {
                    controller.cycleVideoQuality()
                }

                override fun onToggleVideoHdr() {
                    controller.setVideoHdr(!cameraState.value.videoHdr)
                }

                override fun onToggleVideoLog() {
                    controller.setVideoLog(!cameraState.value.videoLog)
                }

                override fun onToggleActionMode() {
                    controller.setActionMode(!cameraState.value.actionMode)
                }

                override fun onToggleLock() {
                    controller.setLocked(!cameraState.value.locked)
                }

                override fun onPauseResumeRecording() {
                    controller.pauseResumeRecording()
                }

                override fun onSelectZoom(ratio: Float) {
                    controller.selectZoomPreset(ratio)
                }

                override fun onZoomBy(factor: Float) {
                    val current = cameraState.value
                    controller.setZoomRatio(current.zoomRatio * factor)
                }

                override fun onFocus(nx: Float, ny: Float) {
                    controller.focusAt(nx, ny)
                }

                override fun onExposureCompensation(index: Int) {
                    controller.setExposureCompensation(index)
                }

                override fun onSetManual(controls: ManualControls) {
                    controller.setManual(controls)
                }

                override fun onSetManualEnabled(enabled: Boolean) {
                    controller.setManualEnabled(enabled)
                }

                override fun onSetCaptureMode(mode: CaptureMode) {
                    controller.setMode(mode)
                }

                override fun onSetShootingMode(mode: ShootingMode) {
                    if (mode == ShootingMode.VIDEO && !hasAudioPermission()) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
                    }
                    controller.setShootingMode(mode)
                }

                override fun onSetStyle(settings: StyleSettings) {
                    controller.setStyle(settings)
                }

                override fun onToggleZebra() {
                    controller.setZebra(!cameraState.value.zebra)
                }

                override fun onTogglePeaking() {
                    controller.setPeaking(!cameraState.value.peaking)
                }

                override fun onToggleHistogram() {
                    controller.setHistogramEnabled(!cameraState.value.histogramEnabled)
                }
            }
        }
        CameraScreen(
            state = state,
            lastThumbnail = lastThumbnail.value,
            banner = banner,
            actions = actions,
            preview = { Viewfinder() }
        )
    }

    @Composable
    private fun Viewfinder() {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                GLSurfaceView(context).apply {
                    setEGLContextClientVersion(3)
                    setEGLConfigChooser(8, 8, 8, 0, 0, 0)
                    setRenderer(renderer)
                    renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    glView = this
                }
            }
        )
    }

    companion object {
        private const val REQUEST_CAMERA_PERMISSION = 100
        private const val REQUEST_AUDIO_PERMISSION = 101
        private const val LUT_ASSET_PATH = "luts/warm_natural_33.cube"
        private val ACCENT_COLOR = Color(0xFFFFD60A)
    }
}
