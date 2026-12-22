package com.ahmed.hdrlutcamera

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Renders the Camera2 preview (SurfaceTexture -> OES texture) with:
 *  1. a filmic highlight roll-off curve,
 *  2. a 33x33x33 .cube 3D LUT sampled with texel-centre coordinates,
 *  3. the SurfaceTexture transform matrix plus the display orientation matrix.
 */
class PreviewRenderer(
    context: Context,
    private val lutAssetPath: String,
    private val listener: Listener
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        /** Called on the GL thread when a new preview Surface is ready for Camera2. */
        fun onPreviewSurfaceReady(surface: Surface)

        /** Called on the GL thread when the viewfinder cannot be set up. */
        fun onRendererError(message: String)

        /** Called when a new camera frame is available. Safe to call from any thread. */
        fun onFrameAvailable()
    }

    /** Display rotation as a Surface.ROTATION_* constant. Updated by the Activity. */
    @Volatile
    var displayRotation: Int = Surface.ROTATION_0

    private val appContext = context.applicationContext
    private val newFrame = AtomicBoolean(false)

    @Volatile
    private var previewWidth = 0

    @Volatile
    private var previewHeight = 0

    @Volatile
    private var sensorOrientation = 90

    // The fields below are used on the GL thread only.
    private var viewWidth = 0
    private var viewHeight = 0
    private var program = 0
    private var vboId = 0
    private var oesTextureId = 0
    private var lutTextureId = 0
    private var lutLoaded = false
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null

    private var locTexMatrix = -1
    private var locDisplayMatrix = -1
    private var locTexture = -1
    private var locLut = -1
    private var locLutSize = -1
    private var locLutEnabled = -1
    private var locRolloffKnee = -1

    private val stMatrix = FloatArray(16)
    private val displayMatrix = FloatArray(16)

    /** Sets the chosen preview buffer size and sensor orientation (from Camera2). */
    fun setPreviewInfo(width: Int, height: Int, sensorOrientationDegrees: Int) {
        previewWidth = width
        previewHeight = height
        sensorOrientation = sensorOrientationDegrees
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        cameraSurface?.release()
        cameraSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
        newFrame.set(false)

        program = 0
        vboId = 0
        oesTextureId = 0
        lutTextureId = 0
        lutLoaded = false

        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        try {
            program = GlUtils.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            locTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
            locDisplayMatrix = GLES30.glGetUniformLocation(program, "uDisplayMatrix")
            locTexture = GLES30.glGetUniformLocation(program, "uTexture")
            locLut = GLES30.glGetUniformLocation(program, "uLut")
            locLutSize = GLES30.glGetUniformLocation(program, "uLutSize")
            locLutEnabled = GLES30.glGetUniformLocation(program, "uLutEnabled")
            locRolloffKnee = GLES30.glGetUniformLocation(program, "uRolloffKnee")

            vboId = createVertexBuffer()
            oesTextureId = GlUtils.createExternalTexture()
            loadLut()

            val texture = SurfaceTexture(oesTextureId)
            texture.setOnFrameAvailableListener(this)
            surfaceTexture = texture
            val surface = Surface(texture)
            cameraSurface = surface
            listener.onPreviewSurfaceReady(surface)
        } catch (e: Exception) {
            program = 0
            listener.onRendererError("The viewfinder could not start: ${e.message}")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        GLES30.glViewport(0, 0, width, height)
        listener.onFrameAvailable()
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        newFrame.set(true)
        listener.onFrameAvailable()
    }

    override fun onDrawFrame(gl: GL10?) {
        val texture = surfaceTexture
        if (program == 0 || texture == null || viewWidth <= 0 || viewHeight <= 0) {
            GLES30.glViewport(0, 0, maxOf(viewWidth, 1), maxOf(viewHeight, 1))
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        if (!newFrame.getAndSet(false)) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        try {
            texture.updateTexImage()
        } catch (e: Exception) {
            return
        }
        texture.getTransformMatrix(stMatrix)
        updateDisplayMatrix()

        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(locTexture, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(locLut, 1)

        GLES30.glUniform1f(locLutSize, CubeLut.EXPECTED_SIZE.toFloat())
        GLES30.glUniform1f(locLutEnabled, if (lutLoaded) 1f else 0f)
        GLES30.glUniform1f(locRolloffKnee, ROLLOFF_KNEE)
        GLES30.glUniformMatrix4fv(locTexMatrix, 1, false, stMatrix, 0)
        GLES30.glUniformMatrix4fv(locDisplayMatrix, 1, false, displayMatrix, 0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 0)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 8)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES30.glUseProgram(0)
    }

    /**
     * Builds the vertex transform: rotate the SurfaceTexture output (upright in the
     * device's native orientation) into the app's current orientation, then letterbox
     * it to keep the preview aspect ratio.
     */
    private fun updateDisplayMatrix() {
        Matrix.setIdentityM(displayMatrix, 0)
        if (previewWidth <= 0 || previewHeight <= 0) return

        val rotationDegrees = 90 * displayRotation
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val sensorRotatesOutput = sensorOrientation % 180 == 90
        val sensorAspect = previewWidth.toFloat() / previewHeight.toFloat()
        val nativeAspect = if (sensorRotatesOutput) 1f / sensorAspect else sensorAspect
        val contentAspect = if (rotated) 1f / nativeAspect else nativeAspect
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()

        var scaleX = 1f
        var scaleY = 1f
        if (contentAspect > viewAspect) {
            scaleY = viewAspect / contentAspect
        } else {
            scaleX = contentAspect / viewAspect
        }

        Matrix.rotateM(displayMatrix, 0, rotationDegrees.toFloat(), 0f, 0f, 1f)
        Matrix.scaleM(displayMatrix, 0, scaleX, scaleY, 1f)
    }

    private fun createVertexBuffer(): Int {
        val data = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        val buffer = ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(data)
        buffer.position(0)

        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        if (ids[0] == 0) throw IllegalStateException("glGenBuffers returned 0")
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, buffer, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        return ids[0]
    }

    private fun loadLut() {
        try {
            val lut = appContext.assets.open(lutAssetPath).bufferedReader().use { CubeLut.load(it) }
            lutTextureId = uploadLut(lut)
            lutLoaded = true
        } catch (e: Exception) {
            lutLoaded = false
            lutTextureId = 0
            listener.onRendererError(
                "The 3D LUT could not be loaded: ${e.message}. The viewfinder runs without the LUT."
            )
        }
    }

    private fun uploadLut(lut: CubeLut): Int {
        val n = lut.size
        val bytes = ByteBuffer.allocateDirect(n * n * n * 3)
        for (value in lut.data) {
            val byte = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            bytes.put(byte)
        }
        bytes.position(0)

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        if (ids[0] == 0) throw IllegalStateException("glGenTextures returned 0")
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, ids[0])
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB8,
            n,
            n,
            n,
            0,
            GLES30.GL_RGB,
            GLES30.GL_UNSIGNED_BYTE,
            bytes
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)

        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            throw IllegalStateException("3D LUT upload failed with GL error 0x${Integer.toHexString(error)}")
        }
        return ids[0]
    }

    companion object {
        private const val VERTEX_STRIDE_BYTES = 16

        /** Highlights above this level roll off smoothly instead of clipping. */
        const val ROLLOFF_KNEE = 0.85f

        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec4 aTexCoord;
uniform mat4 uTexMatrix;
uniform mat4 uDisplayMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = uDisplayMatrix * vec4(aPosition.xy, 0.0, 1.0);
    vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform highp samplerExternalOES uTexture;
uniform highp sampler3D uLut;
uniform float uLutSize;
uniform float uLutEnabled;
uniform float uRolloffKnee;
in vec2 vTexCoord;
out vec4 fragColor;

// Filmic highlight roll-off: identity below the knee, smooth exponential shoulder above it.
// Phase 2 uses the same curve in the C++ pipeline.
vec3 filmicRollOff(vec3 color) {
    vec3 over = max(color - uRolloffKnee, 0.0);
    vec3 shoulder = uRolloffKnee + (1.0 - uRolloffKnee) * (1.0 - exp(-over / (1.0 - uRolloffKnee)));
    return mix(color, shoulder, step(vec3(uRolloffKnee), color));
}

void main() {
    vec3 color = texture(uTexture, vTexCoord).rgb;
    color = clamp(filmicRollOff(color), 0.0, 1.0);
    if (uLutEnabled > 0.5) {
        // Exact texel-centre scaling for the 33x33x33 3D LUT.
        vec3 lutCoord = (color * (uLutSize - 1.0) + 0.5) / uLutSize;
        color = texture(uLut, lutCoord).rgb;
    }
    fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
}
"""
    }
}
