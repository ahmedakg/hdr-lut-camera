package com.ahmed.hdrlutcamera

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Inputs for one RAW frame after reading the Camera2 result and characteristics. */
internal class RawProcessSpec(
    val width: Int,
    val height: Int,
    val arrangement: Int,
    val black: FloatArray,
    val whiteLevel: Float,
    val gains: FloatArray,
    val ccm: FloatArray,
    val rotationDegrees: Int
)

/**
 * Kotlin side of the C++17 RAW pipeline.
 *
 * The RAW plane is copied into native memory right after the Image is acquired, so the
 * Image can be closed at once. Processing runs on a worker thread and returns JPEG bytes:
 * black level -> white level -> white balance -> all-arrangement bilinear demosaic ->
 * CCM to linear sRGB -> sRGB encoding -> filmic roll-off -> 33x33x33 3D LUT.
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

    /** Copies the RAW plane from the Image into native memory. Call before Image.close(). */
    fun copyRaw(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        return try {
            native.copyRaw(buffer, width, height, rowStride, pixelStride)
        } catch (e: Throwable) {
            false
        }
    }

    fun close() {
        try {
            native.close()
        } catch (ignored: Throwable) {
            // Already closed.
        }
    }

    /** Runs the pipeline and JPEG encoding. Call from a worker thread, not the UI thread. */
    fun processToJpeg(spec: RawProcessSpec): ByteArray {
        val rotated = spec.rotationDegrees == 90 || spec.rotationDegrees == 270
        val outWidth = if (rotated) spec.height else spec.width
        val outHeight = if (rotated) spec.width else spec.height
        val pixels = ByteBuffer.allocateDirect(outWidth * outHeight * 4)
        pixels.position(0)
        val ok = native.process(
            spec.width, spec.height, spec.arrangement,
            spec.black[0], spec.black[1], spec.black[2], spec.black[3],
            spec.whiteLevel,
            spec.gains[0], spec.gains[1], spec.gains[2], spec.gains[3],
            spec.ccm, spec.rotationDegrees,
            outWidth, outHeight, pixels
        )
        if (!ok) throw IllegalStateException("The native RAW pipeline could not process this photo.")
        pixels.position(0)

        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(pixels)
            val stream = ByteArrayOutputStream(outWidth * outHeight / 4)
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) {
                throw IllegalStateException("The JPEG encoder rejected the processed photo.")
            }
            return stream.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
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
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        if (handle == 0L || !buffer.isDirect) return false
        return nativeCopyRaw(handle, buffer, width, height, rowStride, pixelStride)
    }

    @Synchronized
    fun process(
        width: Int,
        height: Int,
        arrangement: Int,
        blackR: Float,
        blackGr: Float,
        blackGb: Float,
        blackB: Float,
        whiteLevel: Float,
        gainR: Float,
        gainGr: Float,
        gainGb: Float,
        gainB: Float,
        ccm: FloatArray,
        rotationDegrees: Int,
        outWidth: Int,
        outHeight: Int,
        outBuffer: ByteBuffer
    ): Boolean {
        if (handle == 0L || !outBuffer.isDirect || ccm.size != 9) return false
        return nativeProcess(
            handle, width, height, arrangement,
            blackR, blackGr, blackGb, blackB, whiteLevel,
            gainR, gainGr, gainGb, gainB,
            ccm, rotationDegrees, outWidth, outHeight, outBuffer
        )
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
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean

    private external fun nativeProcess(
        handle: Long,
        width: Int,
        height: Int,
        arrangement: Int,
        blackR: Float,
        blackGr: Float,
        blackGb: Float,
        blackB: Float,
        whiteLevel: Float,
        gainR: Float,
        gainGr: Float,
        gainGb: Float,
        gainB: Float,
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
