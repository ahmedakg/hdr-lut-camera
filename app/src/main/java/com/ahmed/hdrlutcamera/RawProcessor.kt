package com.ahmed.hdrlutcamera

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** One RAW frame of the burst after reading its CaptureResult. */
internal class BurstFrameSpec(
    val slot: Int,
    val black: FloatArray,
    val whiteLevel: Float,
    val exposureTimeNs: Long
)

/**
 * Inputs for the 5-frame burst. [frames] are in capture order (EV -2.0, -1.0, 0.0, 0.0,
 * -1.0); frame [referenceIndex] (the first 0.0 EV frame) is the alignment and colour
 * reference, so [gains] and [ccm] come from it.
 */
internal class BurstProcessSpec(
    val width: Int,
    val height: Int,
    val arrangement: Int,
    val frames: Array<BurstFrameSpec>,
    val referenceIndex: Int,
    val gains: FloatArray,
    val ccm: FloatArray,
    val rotationDegrees: Int,
    val zoom: Float
)

/**
 * Kotlin side of the C++17 RAW burst pipeline.
 *
 * Each RAW plane is copied into its own native slot right after the Image is acquired,
 * so the Image can be closed at once. Processing runs on a worker thread and returns
 * JPEG bytes: 2x2 Bayer tile block-match alignment to the 0.0 EV reference ->
 * exposure-normalised weighted merge -> bilinear demosaic -> WB gains -> CCM to linear
 * sRGB -> sRGB encoding -> filmic roll-off -> 33x33x33 3D LUT.
 */
internal class RawProcessor {

    private val native = NativeRawProcessor()

    /** Loads the parsed 33x33x33 LUT into native memory. */
    fun loadLut(lut: CubeLut) {
        val ok = try {
            native.setLut(lut.data, lut.size)
        } catch (e: Throwable) {
            false
        }
        if (!ok) throw IllegalStateException("The 3D LUT could not be loaded into the RAW pipeline.")
    }

    /** Copies the RAW plane from the Image into native slot [slot]. Call before Image.close(). */
    fun copyRaw(
        slot: Int,
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        return try {
            native.copyRaw(slot, buffer, width, height, rowStride, pixelStride)
        } catch (e: Throwable) {
            false
        }
    }

    /** Frees the native RAW frame buffers. */
    fun clearRaw() {
        try {
            native.clearRaw()
        } catch (ignored: Throwable) {
            // Nothing to free.
        }
    }

    fun close() {
        try {
            native.close()
        } catch (ignored: Throwable) {
            // Already closed.
        }
    }

    /** Runs the burst pipeline and JPEG encoding. Call from a worker thread, not the UI thread. */
    fun processToJpeg(spec: BurstProcessSpec): ByteArray {
        if (spec.frames.size != BURST_FRAMES) {
            throw IllegalStateException("The RAW burst must have exactly $BURST_FRAMES frames.")
        }
        val rotated = spec.rotationDegrees == 90 || spec.rotationDegrees == 270
        val outWidth = if (rotated) spec.height else spec.width
        val outHeight = if (rotated) spec.width else spec.height

        val slots = IntArray(BURST_FRAMES) { spec.frames[it].slot }
        val black = FloatArray(BURST_FRAMES * 4)
        val white = FloatArray(BURST_FRAMES)
        val exposure = LongArray(BURST_FRAMES)
        for (k in 0 until BURST_FRAMES) {
            val frame = spec.frames[k]
            for (role in 0 until 4) {
                black[k * 4 + role] = frame.black[role]
            }
            white[k] = frame.whiteLevel
            exposure[k] = frame.exposureTimeNs
        }

        val pixels = ByteBuffer.allocateDirect(outWidth * outHeight * 4)
        pixels.position(0)
        val ok = native.processBurst(
            spec.width, spec.height, spec.arrangement,
            slots, black, white, exposure, spec.referenceIndex,
            spec.gains, spec.ccm, spec.rotationDegrees,
            outWidth, outHeight, pixels
        )
        // The RAW frames are no longer needed; free the native buffers before JPEG encoding.
        native.clearRaw()
        if (!ok) throw IllegalStateException("The native RAW pipeline could not process this burst.")
        pixels.position(0)

        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(pixels)
            val zoom = spec.zoom.coerceAtLeast(1f)
            val result = if (zoom > 1.01f) {
                val cropWidth = (outWidth / zoom).toInt().coerceAtLeast(2)
                val cropHeight = (outHeight / zoom).toInt().coerceAtLeast(2)
                val left = (outWidth - cropWidth) / 2
                val top = (outHeight - cropHeight) / 2
                val cropped = Bitmap.createBitmap(bitmap, left, top, cropWidth, cropHeight)
                Bitmap.createScaledBitmap(cropped, outWidth, outHeight, true).also { cropped.recycle() }
            } else {
                bitmap
            }
            try {
                val stream = ByteArrayOutputStream(outWidth * outHeight / 4)
                if (!result.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) {
                    throw IllegalStateException("The JPEG encoder rejected the processed photo.")
                }
                return stream.toByteArray()
            } finally {
                if (result !== bitmap) result.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        const val BURST_FRAMES = 5
        const val JPEG_QUALITY = 95
    }
}

/** JNI wrapper around the C++17 RawPipeline class (libhdr_lut_camera.so). */
private class NativeRawProcessor : AutoCloseable {

    private var handle: Long = nativeCreate()

    init {
        if (handle == 0L) throw IllegalStateException("Could not create the native RAW pipeline.")
    }

    @Synchronized
    fun setLut(data: FloatArray, size: Int): Boolean {
        if (handle == 0L) return false
        return nativeSetLut(handle, data, size)
    }

    @Synchronized
    fun copyRaw(
        slot: Int,
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        if (handle == 0L || !buffer.isDirect) return false
        return nativeCopyRaw(handle, slot, buffer, width, height, rowStride, pixelStride)
    }

    @Synchronized
    fun processBurst(
        width: Int,
        height: Int,
        arrangement: Int,
        slots: IntArray,
        black: FloatArray,
        white: FloatArray,
        exposure: LongArray,
        referenceIndex: Int,
        gains: FloatArray,
        ccm: FloatArray,
        rotationDegrees: Int,
        outWidth: Int,
        outHeight: Int,
        outBuffer: ByteBuffer
    ): Boolean {
        if (handle == 0L || !outBuffer.isDirect) return false
        return nativeProcessBurst(
            handle, width, height, arrangement,
            slots, black, white, exposure, referenceIndex,
            gains, ccm, rotationDegrees, outWidth, outHeight, outBuffer
        )
    }

    @Synchronized
    fun clearRaw() {
        if (handle != 0L) nativeClearRaw(handle)
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetLut(handle: Long, data: FloatArray, size: Int): Boolean
    private external fun nativeCopyRaw(
        handle: Long,
        slot: Int,
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean

    private external fun nativeClearRaw(handle: Long)

    private external fun nativeProcessBurst(
        handle: Long,
        width: Int,
        height: Int,
        arrangement: Int,
        slots: IntArray,
        black: FloatArray,
        white: FloatArray,
        exposure: LongArray,
        referenceIndex: Int,
        gains: FloatArray,
        ccm: FloatArray,
        rotationDegrees: Int,
        outWidth: Int,
        outHeight: Int,
        outBuffer: ByteBuffer
    ): Boolean

    companion object {
        init {
            System.loadLibrary("hdr_lut_camera")
        }
    }
}
