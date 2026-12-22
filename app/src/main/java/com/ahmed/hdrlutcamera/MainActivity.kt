package com.ahmed.hdrlutcamera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.Settings
import android.util.Size
import android.view.Surface
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast

/**
 * Live Camera2 viewfinder rendered with OpenGL ES 3.0 (filmic highlight roll-off +
 * 33x33x33 3D LUT), and a shutter button that takes a 5-frame RAW burst, merges it for HDR
 * in the C++17 pipeline (alignment, weighted merge, demosaic, white balance, CCM, same
 * roll-off + LUT) and saves a JPEG through MediaStore.
 *
 * Phone camera controls: lens switch, torch, digital zoom (1x/2x/5x), rule-of-thirds grid
 * and a settings dialog. Clear messages cover missing permission, missing camera or
 * missing RAW support.
 */
class MainActivity : Activity(), CameraController.Listener, PreviewRenderer.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: PreviewRenderer
    private lateinit var cameraController: CameraController
    private lateinit var messageView: TextView
    private lateinit var gridView: GridOverlayView
    private lateinit var flashButton: TextView
    private lateinit var gridButton: TextView
    private lateinit var flipButton: TextView
    private lateinit var zoom1x: TextView
    private lateinit var zoom2x: TextView
    private lateinit var zoom5x: TextView

    private var previewSurface: Surface? = null
    private var cameraReady = false
    private var permissionRequested = false
    private var flashOn = false
    private var hasFlash = false
    private var gridOn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        messageView = findViewById(R.id.message_text)
        gridView = findViewById(R.id.grid_overlay)
        glView = findViewById(R.id.gl_surface)
        val lutLabel = findViewById<TextView>(R.id.lut_label)
        lutLabel.text = getString(R.string.lut_label_format, LUT_DISPLAY_NAME)

        // Keep the controls clear of the status bar and navigation bar (edge-to-edge on Android 15).
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }

        val prefs = getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE)
        gridOn = prefs.getBoolean("grid_enabled", false)
        gridView.visibility = if (gridOn) View.VISIBLE else View.GONE

        renderer = PreviewRenderer(this, LUT_ASSET_PATH, this)
        renderer.displayRotation = currentDisplayRotation()
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        cameraController = CameraController(this, LUT_ASSET_PATH, this)
        val shutterButton = findViewById<ImageButton>(R.id.shutter_button)
        shutterButton.setOnClickListener { onShutterClicked() }

        flashButton = findViewById(R.id.flash_button)
        gridButton = findViewById(R.id.grid_button)
        flipButton = findViewById(R.id.flip_button)
        zoom1x = findViewById(R.id.zoom_1x)
        zoom2x = findViewById(R.id.zoom_2x)
        zoom5x = findViewById(R.id.zoom_5x)

        flashButton.setOnClickListener { toggleTorch() }
        gridButton.setOnClickListener { setGrid(!gridOn) }
        flipButton.setOnClickListener { cameraController.switchCamera() }
        findViewById<TextView>(R.id.settings_button).setOnClickListener { showSettings() }

        zoom1x.setOnClickListener { selectZoom(1f) }
        zoom2x.setOnClickListener { selectZoom(2f) }
        zoom5x.setOnClickListener { selectZoom(5f) }

        updateFlashUi()
        updateGridUi()
        updateZoomUi(1f)
    }

    override fun onResume() {
        super.onResume()
        renderer.displayRotation = currentDisplayRotation()
        glView.onResume()
        if (!hasCameraPermission()) {
            if (!permissionRequested) {
                requestCameraPermissionOrOpenSettings()
            } else {
                showMessage(
                    if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                        getString(R.string.permission_needed)
                    } else {
                        getString(R.string.permission_blocked)
                    }
                )
            }
        }
    }

    override fun onPause() {
        cameraReady = false
        previewSurface = null
        flashOn = false
        updateFlashUi()
        cameraController.close()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        cameraController.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA_PERMISSION) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            hideMessage()
            val surface = previewSurface
            if (surface != null && surface.isValid) {
                cameraController.open(surface)
            }
            // If the GL surface is not ready yet, onPreviewSurfaceReady() opens the camera.
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            showMessage(getString(R.string.permission_blocked))
        } else {
            showMessage(getString(R.string.permission_needed))
        }
    }

    private fun onShutterClicked() {
        if (!hasCameraPermission()) {
            requestCameraPermissionOrOpenSettings()
        } else if (!cameraReady) {
            Toast.makeText(this, R.string.camera_not_ready, Toast.LENGTH_SHORT).show()
        } else {
            cameraController.takePicture()
        }
    }

    private fun toggleTorch() {
        if (!hasFlash) {
            Toast.makeText(this, R.string.flash_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        flashOn = !flashOn
        cameraController.setTorch(flashOn)
        updateFlashUi()
    }

    private fun updateFlashUi() {
        flashButton.isEnabled = hasFlash
        flashButton.alpha = if (hasFlash) 1f else 0.35f
        flashButton.setTextColor(if (flashOn) ACCENT_COLOR else Color.WHITE)
    }

    private fun setGrid(enabled: Boolean) {
        gridOn = enabled
        gridView.visibility = if (gridOn) View.VISIBLE else View.GONE
        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit()
            .putBoolean("grid_enabled", gridOn).apply()
        updateGridUi()
    }

    private fun updateGridUi() {
        gridButton.setTextColor(if (gridOn) ACCENT_COLOR else Color.WHITE)
    }

    private fun selectZoom(ratio: Float) {
        cameraController.setZoom(ratio)
        updateZoomUi(ratio)
    }

    private fun updateZoomUi(selected: Float) {
        zoom1x.setTextColor(if (selected <= 1.1f) ACCENT_COLOR else Color.WHITE)
        zoom2x.setTextColor(if (selected > 1.1f && selected < 3.5f) ACCENT_COLOR else Color.WHITE)
        zoom5x.setTextColor(if (selected >= 3.5f) ACCENT_COLOR else Color.WHITE)
    }

    private fun requestCameraPermissionOrOpenSettings() {
        if (permissionRequested && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            showMessage(getString(R.string.permission_blocked))
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            } catch (e: Exception) {
                // The on-screen message still tells the user what to do.
            }
        } else {
            permissionRequested = true
            showMessage(getString(R.string.permission_needed))
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
        }
    }

    private fun showMessage(text: String) {
        messageView.text = text
        messageView.visibility = View.VISIBLE
    }

    private fun hideMessage() {
        messageView.visibility = View.GONE
    }

    // ----- PreviewRenderer.Listener (called from the GL thread) -----

    override fun onPreviewSurfaceReady(surface: Surface) {
        runOnUiThread {
            previewSurface = surface
            if (hasCameraPermission()) {
                cameraController.open(surface)
            } else {
                showMessage(getString(R.string.permission_needed))
                if (!permissionRequested) requestCameraPermissionOrOpenSettings()
            }
        }
    }

    override fun onRendererError(message: String) {
        runOnUiThread { showMessage(message) }
    }

    override fun onFrameAvailable() {
        glView.requestRender()
    }

    // ----- CameraController.Listener (called from camera/capture threads) -----

    override fun onPreviewStarted(previewSize: Size, sensorOrientation: Int) {
        runOnUiThread {
            cameraReady = true
            renderer.setPreviewInfo(previewSize.width, previewSize.height, sensorOrientation)
            hideMessage()
            glView.requestRender()
        }
    }

    override fun onCameraError(message: String) {
        runOnUiThread {
            cameraReady = false
            showMessage(message)
        }
    }

    override fun onStillStarted() {
        runOnUiThread {
            Toast.makeText(this, R.string.still_saving, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStillSaved(uri: String) {
        runOnUiThread {
            Toast.makeText(this, R.string.still_saved, Toast.LENGTH_LONG).show()
        }
    }

    override fun onStillError(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCameraActive(cameraLabel: String, lensFacing: Int, hasFlash: Boolean) {
        runOnUiThread {
            this.hasFlash = hasFlash
            flashOn = false
            updateFlashUi()
            Toast.makeText(this, cameraLabel, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCameraNotice(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSettings() {
        val prefs = getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE)
        val lutEnabled = prefs.getBoolean("lut_enabled", true)
        val items = arrayOf(
            "LUT: ${if (lutEnabled) "On" else "Off"}",
            "Grid lines: ${if (gridOn) "On" else "Off"}",
            "Viewfinder: high resolution",
            "Capture: 5-frame HDR burst",
            "JPEG quality: 95",
            "About: HDR LUT Camera v1.1"
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        prefs.edit().putBoolean("lut_enabled", !lutEnabled).apply()
                        Toast.makeText(this, "LUT toggled. Restart app to apply.", Toast.LENGTH_SHORT).show()
                    }
                    1 -> setGrid(!gridOn)
                    else -> Toast.makeText(this, "Option not yet wired.", Toast.LENGTH_SHORT).show()
                }
            }
            .setPositiveButton("Close", null)
            .show()
    }

    companion object {
        private const val REQUEST_CAMERA_PERMISSION = 100
        private const val LUT_ASSET_PATH = "luts/warm_natural_33.cube"
        private const val LUT_DISPLAY_NAME = "Warm Natural 33"
        private const val SETTINGS_PREFS = "hdr_lut_settings"
        private val ACCENT_COLOR = Color.rgb(255, 214, 10)
    }
}
