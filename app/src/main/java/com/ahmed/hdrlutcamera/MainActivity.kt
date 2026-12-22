package com.ahmed.hdrlutcamera

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.Settings
import android.util.Size
import android.view.Surface
import android.app.AlertDialog
import android.content.SharedPreferences
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast

/**
 * Phase 3: live Camera2 viewfinder rendered with OpenGL ES 3.0 (filmic highlight roll-off +
 * 33x33x33 3D LUT), and a shutter button that takes a 5-frame RAW burst, merges it for HDR
 * in the C++17 pipeline (alignment, weighted merge, demosaic, white balance, CCM, same
 * roll-off + LUT) and saves a JPEG through MediaStore. Clear messages cover missing
 * permission, missing camera or missing RAW support.
 */
class MainActivity : Activity(), CameraController.Listener, PreviewRenderer.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: PreviewRenderer
    private lateinit var cameraController: CameraController
    private lateinit var messageView: TextView

    private var previewSurface: Surface? = null
    private var cameraReady = false
    private var permissionRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        messageView = findViewById(R.id.message_text)
        glView = findViewById(R.id.gl_surface)
        val lutLabel = findViewById<TextView>(R.id.lut_label)
        lutLabel.text = getString(R.string.lut_label_format, LUT_DISPLAY_NAME)

        // Keep the controls clear of the status bar and navigation bar (edge-to-edge on Android 15).
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }

        renderer = PreviewRenderer(this, LUT_ASSET_PATH, this)
        renderer.displayRotation = currentDisplayRotation()
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        cameraController = CameraController(this, LUT_ASSET_PATH, this)
        val shutterButton = findViewById<ImageButton>(R.id.shutter_button)
        shutterButton.setOnClickListener { onShutterClicked() }
        val settingsButton = findViewById<ImageButton>(R.id.settings_button)
        settingsButton.setOnClickListener { showSettings() }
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

    private fun showSettings() {
        val prefs = getSharedPreferences("hdr_lut_settings", MODE_PRIVATE)
        val lutEnabled = prefs.getBoolean("lut_enabled", true)
        val items = arrayOf(
            "LUT: ${if (lutEnabled) "On" else "Off"}",
            "Viewfinder: high resolution",
            "Capture: 5-frame HDR burst",
            "JPEG quality: 95",
            "About: HDR LUT Camera v1.0"
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        prefs.edit().putBoolean("lut_enabled", !lutEnabled).apply()
                        Toast.makeText(this, "LUT toggled. Restart app to apply.", Toast.LENGTH_SHORT).show()
                    }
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
    }
}
