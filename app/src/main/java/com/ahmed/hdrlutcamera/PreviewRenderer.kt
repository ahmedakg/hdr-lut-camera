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

        /** Called on the GL thread about twice a second with a 32-bin luminance histogram. */
        fun onHistogram(bins: IntArray) {}
    }

    /** Display rotation as a Surface.ROTATION_* constant. Updated by the Activity. */
    @Volatile
    var displayRotation: Int = Surface.ROTATION_0

    /** Natural mode turns the 3D LUT off and keeps only the filmic highlight roll-off. */
    @Volatile
    var lutEnabled: Boolean = true

    /** Draws animated warning stripes over clipped highlights (luminance above 0.96). */
    @Volatile
    var zebraEnabled: Boolean = false

    /** Highlights sharp edges in colour (focus peaking) to help manual focus. */
    @Volatile
    var peakingEnabled: Boolean = false

    /** Reads back a small luminance sample about twice a second for the histogram overlay. */
    @Volatile
    var histogramEnabled: Boolean = false

    /** Live Photographic Style: applied to the preview frames by the GL shader. */
    @Volatile
    var style: StyleSettings = StyleSettings()

    /** Fine organic film grain layer (shader). */
    @Volatile
    var grainEnabled: Boolean = true

    /** Flat / Log-Style preview: low contrast look, used while recording with videoLog. */
    @Volatile
    var logPreview: Boolean = false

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
    private var locZebra = -1
    private var locPeaking = -1
    private var locTexelSize = -1
    private var locStyle = -1
    private var locTone = -1
    private var locWarmth = -1
    private var locGrain = -1
    private var locLog = -1
    private var locSeed = -1
    private var frameSeed = 0f

    private var lastHistogramTimeMs = 0L
    private var histogramBins = IntArray(HISTOGRAM_BINS)
    private var histogramPixels = ByteArray(1)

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
            program = GlUtils.createProgram(StyleShader.VERTEX_SHADER, StyleShader.FRAGMENT_SHADER)
            locTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
            locDisplayMatrix = GLES30.glGetUniformLocation(program, "uDisplayMatrix")
            locTexture = GLES30.glGetUniformLocation(program, "uTexture")
            locLut = GLES30.glGetUniformLocation(program, "uLut")
            locLutSize = GLES30.glGetUniformLocation(program, "uLutSize")
            locLutEnabled = GLES30.glGetUniformLocation(program, "uLutEnabled")
            locRolloffKnee = GLES30.glGetUniformLocation(program, "uRolloffKnee")
            locZebra = GLES30.glGetUniformLocation(program, "uZebra")
            locPeaking = GLES30.glGetUniformLocation(program, "uPeaking")
            locTexelSize = GLES30.glGetUniformLocation(program, "uTexelSize")
            locStyle = GLES30.glGetUniformLocation(program, "uStyle")
            locTone = GLES30.glGetUniformLocation(program, "uStyleTone")
            locWarmth = GLES30.glGetUniformLocation(program, "uStyleWarmth")
            locGrain = GLES30.glGetUniformLocation(program, "uGrain")
            locLog = GLES30.glGetUniformLocation(program, "uLog")
            locSeed = GLES30.glGetUniformLocation(program, "uFrameSeed")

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
        GLES30.glUniform1f(locLutEnabled, if (lutLoaded && lutEnabled) 1f else 0f)
        GLES30.glUniform1f(locRolloffKnee, ROLLOFF_KNEE)
        GLES30.glUniform1f(locZebra, if (zebraEnabled) 1f else 0f)
        GLES30.glUniform1f(locPeaking, if (peakingEnabled) 1f else 0f)
        val currentStyle = style
        GLES30.glUniform1i(locStyle, currentStyle.style.ordinal)
        GLES30.glUniform1f(locTone, currentStyle.tone.coerceIn(-1f, 1f))
        GLES30.glUniform1f(locWarmth, currentStyle.warmth.coerceIn(-1f, 1f))
        GLES30.glUniform1f(locGrain, if (grainEnabled) StyleShader.GRAIN_STRENGTH else 0f)
        GLES30.glUniform1f(locLog, if (logPreview) 1f else 0f)
        frameSeed += 1f
        if (frameSeed > 1000f) frameSeed = 0f
        GLES30.glUniform1f(locSeed, frameSeed)
        val texW = if (previewWidth > 0) previewWidth.toFloat() else 1920f
        val texH = if (previewHeight > 0) previewHeight.toFloat() else 1080f
        GLES30.glUniform2f(locTexelSize, 1f / texW, 1f / texH)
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

        if (histogramEnabled) {
            readHistogram()
        }
    }

    /** Reads the drawn frame back about twice a second and sends 32 luminance bins. */
    private fun readHistogram() {
        val now = System.currentTimeMillis()
        if (now - lastHistogramTimeMs < HISTOGRAM_INTERVAL_MS) return
        lastHistogramTimeMs = now
        val w = viewWidth
        val h = viewHeight
        if (w <= 0 || h <= 0) return
        val needed = w * h * 4
        if (histogramPixels.size != needed) {
            histogramPixels = ByteArray(needed)
        }
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, ByteBuffer.wrap(histogramPixels))
        histogramBins.fill(0)
        val step = 4 * HISTOGRAM_SAMPLE_STRIDE
        var i = 0
        while (i + 2 < needed) {
            val r = histogramPixels[i].toInt() and 0xFF
            val g = histogramPixels[i + 1].toInt() and 0xFF
            val b = histogramPixels[i + 2].toInt() and 0xFF
            val luma = (r * 77 + g * 150 + b * 29) shr 8
            val bin = (luma * HISTOGRAM_BINS) shr 8
            if (bin in 0 until HISTOGRAM_BINS) histogramBins[bin]++
            i += step
        }
        listener.onHistogram(histogramBins.copyOf())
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

        private const val HISTOGRAM_BINS = 32
        private const val HISTOGRAM_INTERVAL_MS = 500L
        private const val HISTOGRAM_SAMPLE_STRIDE = 37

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
uniform float uZebra;
uniform float uPeaking;
uniform vec2 uTexelSize;
in vec2 vTexCoord;
out vec4 fragColor;

// Filmic highlight roll-off: identity below the knee, smooth exponential shoulder above it.
// Phase 2 uses the same curve in the C++ pipeline.
vec3 filmicRollOff(vec3 color) {
    vec3 over = max(color - uRolloffKnee, 0.0);
    vec3 shoulder = uRolloffKnee + (1.0 - uRolloffKnee) * (1.0 - exp(-over / (1.0 - uRolloffKnee)));
    return mix(color, shoulder, step(vec3(uRolloffKnee), color));
}

float lumaOf(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

void main() {
    vec3 color = texture(uTexture, vTexCoord).rgb;
    vec3 original = color;
    color = clamp(filmicRollOff(color), 0.0, 1.0);
    if (uLutEnabled > 0.5) {
        // Exact texel-centre scaling for the 33x33x33 3D LUT.
        vec3 lutCoord = (color * (uLutSize - 1.0) + 0.5) / uLutSize;
        color = texture(uLut, lutCoord).rgb;
    }
    color = clamp(color, 0.0, 1.0);

    // Zebra stripes over clipped highlights (signal white, like a pro camera).
    if (uZebra > 0.5) {
        float sourceLuma = lumaOf(clamp(original, 0.0, 1.0));
        if (sourceLuma > 0.96) {
            float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / 14.0));
            color = mix(color, vec3(0.05, 0.05, 0.05), stripe * 0.65);
        }
    }

    // Focus peaking: a Laplacian-like luma gradient, drawn in yellow-green.
    if (uPeaking > 0.5) {
        float c = lumaOf(texture(uTexture, vTexCoord).rgb);
        float l = lumaOf(texture(uTexture, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb);
        float r = lumaOf(texture(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb);
        float t = lumaOf(texture(uTexture, vTexCoord - vec2(0.0, uTexelSize.y)).rgb);
        float b = lumaOf(texture(uTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb);
        float edge = abs(l + r + t + b - 4.0 * c);
        float peak = smoothstep(0.04, 0.10, edge);
        color = mix(color, vec3(0.85, 1.0, 0.15), peak * 0.85);
    }

    fragColor = vec4(color, 1.0);
}
"""
    }
}
