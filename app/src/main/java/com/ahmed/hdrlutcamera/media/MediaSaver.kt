package com.ahmed.hdrlutcamera.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Gainmap
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Camera settings written into the EXIF block of a saved JPEG. */
data class ExifData(
    val focalLengthMm: Float,
    val aperture: Float,
    val iso: Int,
    val exposureTimeNs: Long,
    val lensLabel: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val software: String = "HDR LUT Camera 2.0"
)

/** One unpacked 16-bit Bayer frame, ready to be written as an uncompressed DNG. */
data class DngFrame(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val bytes: ByteArray,
    /** CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR. */
    val cfaArrangement: Int,
    val blackLevel: Float,
    val whiteLevel: Int,
    /** White balance gains: R, Gr, Gb, B. */
    val gains: FloatArray,
    /** Row-major 3x3 camera RGB to linear sRGB matrix. */
    val ccm: FloatArray,
    val exposureTimeNs: Long,
    val iso: Int,
    val orientationDegrees: Int,
    val lensLabel: String
)

/**
 * Writes photos to the gallery on a background dispatcher.
 *
 * - JPEG: camera or native pipeline bytes, EXIF added through android.media.ExifInterface.
 * - Ultra HDR (JPEG_R): API 34+ Bitmap with a Gainmap; Bitmap.compress writes the gain map.
 * - DNG: minimal valid uncompressed DNG (TIFF/EP) with CFA, levels, colour matrix and EXIF.
 */
object MediaSaver {

    private const val ALBUM = "HDR LUT Camera"
    private const val JPEG_QUALITY = 95

    /** Saves JPEG bytes. [ultraHdr] adds a gain map on Android 14+. */
    suspend fun saveJpeg(
        context: Context,
        jpegBytes: ByteArray,
        exif: ExifData,
        ultraHdr: Boolean
    ): Uri = withContext(Dispatchers.IO) {
        val name = "IMG_" + timestampName(exif.timestampMs) + ".jpg"
        if (ultraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hdrBytes = buildUltraHdrJpeg(jpegBytes)
            if (hdrBytes != null) {
                // Ultra HDR is written as one JPEG_R stream. Adding EXIF through ExifInterface
                // can strip the gain map, so the stream is stored without a rewrite.
                return@withContext writeToMediaStore(
                    context = context,
                    bytes = hdrBytes,
                    displayName = name,
                    mimeType = "image/jpeg",
                    relativeDir = Environment.DIRECTORY_PICTURES + "/" + ALBUM,
                    withExif = false,
                    exif = exif,
                    extension = "jpg"
                )
            }
        }
        writeToMediaStore(
            context = context,
            bytes = jpegBytes,
            displayName = name,
            mimeType = "image/jpeg",
            relativeDir = Environment.DIRECTORY_PICTURES + "/" + ALBUM,
            withExif = true,
            exif = exif,
            extension = "jpg"
        )
    }

    /** Saves one 16-bit Bayer frame as an uncompressed DNG in Pictures/HDR LUT Camera. */
    suspend fun saveDng(context: Context, frame: DngFrame): Uri = withContext(Dispatchers.IO) {
        val bytes = DngWriter.write(frame)
        val stamp = timestampName(System.currentTimeMillis())
        writeToMediaStore(
            context = context,
            bytes = bytes,
            displayName = "RAW_$stamp.dng",
            mimeType = "image/x-adobe-dng",
            relativeDir = Environment.DIRECTORY_PICTURES + "/" + ALBUM,
            withExif = false,
            exif = null,
            extension = "dng"
        )
    }

    /** Saves a recorded video file to Movies/HDR LUT Camera in MediaStore. */
    suspend fun saveVideo(
        context: Context,
        source: File,
        displayName: String,
        mimeType: String,
        dateTakenMs: Long,
        durationMs: Long,
        width: Int,
        height: Int
    ): Uri = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.DATE_TAKEN, dateTakenMs)
            put(MediaStore.Video.Media.DURATION, durationMs)
            if (width > 0) put(MediaStore.Video.Media.WIDTH, width)
            if (height > 0) put(MediaStore.Video.Media.HEIGHT, height)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + ALBUM)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("MediaStore did not return a new video entry")
        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("MediaStore did not open an output stream")
            out.use { output ->
                source.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            return@withContext uri
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: Exception) {
                // Report the original failure.
            }
            throw e
        }
    }

    /** Loads a small square thumbnail of a saved photo or video for the last-thumbnail button. */
    suspend fun loadThumbnail(context: Context, uri: Uri, size: Int = 256): Bitmap? =
        withContext(Dispatchers.IO) {
            try {
                val mime = context.contentResolver.getType(uri)
                if (mime?.startsWith("video/") == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    return@withContext try {
                        context.contentResolver.loadThumbnail(uri, android.util.Size(size, size), null)
                    } catch (e: Exception) {
                        null
                    }
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) {
                    sample *= 2
                }
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                }
            } catch (e: Exception) {
                null
            }
        }

    // ----- Ultra HDR -----

    /**
     * Builds a JPEG_R stream: the SDR base image plus a gain map. The gain map is derived
     * from the image luminance (brighter regions can be boosted more in HDR viewers).
     * Returns null when the platform rejects the gain map; the caller then saves SDR.
     */
    private fun buildUltraHdrJpeg(jpegBytes: ByteArray): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return try {
            val base = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                ?: return null
            val mapW = (base.width / 4).coerceAtLeast(16)
            val mapH = (base.height / 4).coerceAtLeast(16)
            val pixels = IntArray(base.width * base.height)
            base.getPixels(pixels, 0, base.width, 0, 0, base.width, base.height)
            val gainPixels = IntArray(mapW * mapH)
            val stepX = (base.width / mapW).coerceAtLeast(1)
            val stepY = (base.height / mapH).coerceAtLeast(1)
            for (y in 0 until mapH) {
                val sy = (y * stepY).coerceAtMost(base.height - 1)
                for (x in 0 until mapW) {
                    val sx = (x * stepX).coerceAtMost(base.width - 1)
                    val p = pixels[sy * base.width + sx]
                    val luma = (Color.red(p) * 77 + Color.green(p) * 150 + Color.blue(p) * 29) shr 8
                    val g = ((luma * 180) / 255).coerceIn(0, 255)
                    gainPixels[y * mapW + x] = Color.rgb(g, g, g)
                }
            }
            val gainBitmap = Bitmap.createBitmap(mapW, mapH, Bitmap.Config.ARGB_8888)
            gainBitmap.setPixels(gainPixels, 0, mapW, 0, 0, mapW, mapH)
            val gainmap = Gainmap(gainBitmap)
            gainmap.setRatioMin(1f, 1f, 1f)
            gainmap.setRatioMax(4f, 4f, 4f)
            gainmap.setGamma(1f, 1f, 1f)
            base.setGainmap(gainmap)
            val out = ByteArrayOutputStream(jpegBytes.size)
            val ok = base.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            base.recycle()
            gainBitmap.recycle()
            if (ok) out.toByteArray() else null
        } catch (e: Exception) {
            null
        }
    }

    // ----- MediaStore -----

    private fun writeToMediaStore(
        context: Context,
        bytes: ByteArray,
        displayName: String,
        mimeType: String,
        relativeDir: String,
        withExif: Boolean,
        exif: ExifData?,
        extension: String
    ): Uri {
        val payload = if (withExif && exif != null && extension == "jpg") {
            addExif(context, bytes, exif)
        } else {
            bytes
        }
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativeDir)
            put(MediaStore.Images.Media.IS_PENDING, 1)
            if (exif != null) {
                put(MediaStore.Images.Media.DATE_TAKEN, exif.timestampMs)
            }
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("MediaStore did not return a new image entry")
        try {
            resolver.openOutputStream(uri)?.use { it.write(payload) }
                ?: throw IOException("MediaStore did not open an output stream")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: Exception) {
                // Report the original failure.
            }
            throw e
        }
    }

    private fun addExif(context: Context, jpegBytes: ByteArray, exif: ExifData): ByteArray {
        val temp = File(context.cacheDir, "exif_" + System.nanoTime() + ".jpg")
        return try {
            temp.writeBytes(jpegBytes)
            val e = ExifInterface(temp.absolutePath)
            e.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER ?: "Google")
            e.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL ?: "Pixel")
            e.setAttribute(ExifInterface.TAG_SOFTWARE, exif.software)
            e.setAttribute(
                ExifInterface.TAG_DATETIME,
                SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(exif.timestampMs))
            )
            if (exif.focalLengthMm > 0f) {
                e.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, rational(exif.focalLengthMm * 100.0, 100.0))
            }
            if (exif.aperture > 0f) {
                e.setAttribute(ExifInterface.TAG_F_NUMBER, exif.aperture.toString())
            }
            if (exif.iso > 0) {
                e.setAttribute(ExifInterface.TAG_ISO, exif.iso.toString())
            }
            if (exif.exposureTimeNs > 0L) {
                val seconds = exif.exposureTimeNs / 1_000_000_000.0
                val expText = if (seconds >= 0.5) {
                    String.format(Locale.US, "%.2f", seconds)
                } else {
                    "${(1.0 / seconds).toInt().coerceAtLeast(1)}/${(1.0 / seconds).toInt()}"
                }
                // Rewrite as a clean rational: 1/N for short exposures, N/100 for long ones.
                val expValue = if (seconds >= 0.5) {
                    rational(seconds * 100.0, 100.0)
                } else {
                    val n = (1.0 / seconds).toInt().coerceAtLeast(1)
                    rational(1.0, n.toDouble())
                }
                e.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, expValue)
                e.setAttribute(ExifInterface.TAG_USER_COMMENT, "Exposure ${expText}s, lens ${exif.lensLabel}")
            } else {
                e.setAttribute(ExifInterface.TAG_USER_COMMENT, "Lens ${exif.lensLabel}")
            }
            e.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            e.saveAttributes()
            temp.readBytes()
        } catch (e: Exception) {
            jpegBytes
        } finally {
            temp.delete()
        }
    }

    private fun rational(numerator: Double, denominator: Double): String {
        return "${numerator.toLong()}/${denominator.toLong()}"
    }

    private fun timestampName(millis: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(millis))
}

/**
 * Writes a minimal uncompressed DNG (TIFF/EP) around one 16-bit Bayer frame.
 * Tags follow the DNG 1.4 specification needed for RAW editors to open the file.
 */
internal object DngWriter {

    private const val TYPE_BYTE = 1
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5
    private const val TYPE_SRATIONAL = 10

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    fun write(frame: DngFrame): ByteArray {
        val imageBytes = packSamples(frame)
        val entries = ArrayList<Entry>()

        fun ascii(tag: Int, text: String): Entry {
            val bytes = (text + "\u0000").toByteArray(Charsets.US_ASCII)
            return Entry(tag, TYPE_ASCII, bytes.size, bytes)
        }

        fun shortEntry(tag: Int, vararg values: Int): Entry =
            Entry(tag, TYPE_SHORT, values.size, leBytes(values.size * 2) { buffer ->
                values.forEach { buffer.putShort(it.toShort()) }
            })

        fun longEntry(tag: Int, vararg values: Int): Entry =
            Entry(tag, TYPE_LONG, values.size, leBytes(values.size * 4) { buffer ->
                values.forEach { buffer.putInt(it) }
            })

        fun rationalEntry(tag: Int, type: Int, values: DoubleArray): Entry =
            Entry(tag, type, values.size, leBytes(values.size * 8) { buffer ->
                for (v in values) {
                    buffer.putInt((v * 10000.0).toInt())
                    buffer.putInt(10000)
                }
            })

        val cfaPattern = cfaPatternFor(frame.cfaArrangement)
        val whiteBalance = normalizedNeutral(frame.gains)
        val colorMatrix = colorMatrix1(frame.ccm)
        val matrixModel = "${Build.MANUFACTURER ?: "Google"} ${Build.MODEL ?: "Pixel"}"

        entries += longEntry(254, 0) // NewSubfileType
        entries += longEntry(256, frame.width) // ImageWidth
        entries += longEntry(257, frame.height) // ImageLength
        entries += shortEntry(258, 16) // BitsPerSample
        entries += shortEntry(259, 1) // Compression: none
        entries += shortEntry(262, 32803) // PhotometricInterpretation: CFA
        entries += ascii(271, Build.MANUFACTURER ?: "Google") // Make
        entries += ascii(272, Build.MODEL ?: "Pixel") // Model
        entries += longEntry(273, 0) // StripOffsets, patched later
        entries += shortEntry(274, 1) // Orientation: normal (already upright)
        entries += shortEntry(277, 1) // SamplesPerPixel
        entries += longEntry(278, frame.height) // RowsPerStrip
        entries += longEntry(279, imageBytes.size) // StripByteCounts
        entries += shortEntry(284, 1) // PlanarConfiguration
        entries += ascii(305, "HDR LUT Camera 2.0") // Software
        entries += ascii(
            306,
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        ) // DateTime
        entries += shortEntry(33421, 2, 2) // CFARepeatPatternDim
        entries += Entry(33422, TYPE_BYTE, 4, cfaPattern) // CFAPattern
        entries += Entry(50706, TYPE_BYTE, 4, byteArrayOf(1, 4, 0, 0)) // DNGVersion
        entries += Entry(50707, TYPE_BYTE, 4, byteArrayOf(1, 1, 0, 0)) // DNGBackwardVersion
        entries += ascii(50708, matrixModel) // UniqueCameraModel
        entries += Entry(50710, TYPE_BYTE, 3, byteArrayOf(0, 1, 2)) // CFAPlaneColor RGB
        entries += shortEntry(50711, 1) // CFALayout: rectangular
        entries += shortEntry(50713, 1, 1) // BlackLevelRepeatDim
        entries += shortEntry(50714, frame.blackLevel.toInt().coerceIn(0, 65535)) // BlackLevel
        entries += longEntry(50717, frame.whiteLevel.coerceIn(1, 65535)) // WhiteLevel
        entries += rationalEntry(50721, TYPE_SRATIONAL, colorMatrix) // ColorMatrix1
        entries += rationalEntry(50728, TYPE_RATIONAL, whiteBalance) // AsShotNeutral
        entries += shortEntry(50778, 21) // CalibrationIlluminant1: D65
        entries += rationalEntry(50781, TYPE_RATIONAL, doubleArrayOf(0.0, 0.0, 0.0)) // RawDataUniqueID
        entries.sortBy { it.tag }

        return buildTiff(entries, imageBytes)
    }

    /** Repacks the Image plane into tightly packed little-endian 16-bit samples. */
    private fun packSamples(frame: DngFrame): ByteArray {
        val width = frame.width
        val height = frame.height
        val out = ByteArray(width * height * 2)
        val src = frame.bytes
        val rowBytes = width * 2
        for (y in 0 until height) {
            val srcRow = y * frame.rowStride
            val dstRow = y * rowBytes
            if (frame.pixelStride == 2) {
                val available = minOf(rowBytes, src.size - srcRow)
                if (available > 0) System.arraycopy(src, srcRow, out, dstRow, available)
            } else {
                for (x in 0 until width) {
                    val s = srcRow + x * frame.pixelStride
                    val d = dstRow + x * 2
                    if (s + 1 < src.size) {
                        out[d] = src[s]
                        out[d + 1] = src[s + 1]
                    }
                }
            }
        }
        return out
    }

    private fun cfaPatternFor(arrangement: Int): ByteArray = when (arrangement) {
        0 -> byteArrayOf(0, 1, 1, 2) // RGGB
        1 -> byteArrayOf(1, 0, 2, 1) // GRBG
        2 -> byteArrayOf(1, 2, 0, 1) // GBRG
        else -> byteArrayOf(2, 1, 1, 0) // BGGR
    }

    /** AsShotNeutral = inverse white balance gains, normalised so green is 1. */
    private fun normalizedNeutral(gains: FloatArray): DoubleArray {
        val g = gains.getOrElse(1) { 1f }.coerceAtLeast(0.0001f)
        val r = gains.getOrElse(0) { 1f }.coerceAtLeast(0.0001f)
        val b = gains.getOrElse(3) { gains.getOrElse(2) { 1f } }.coerceAtLeast(0.0001f)
        return doubleArrayOf((g / r).toDouble(), 1.0, (g / b).toDouble())
    }

    /** ColorMatrix1 maps camera RGB to XYZ (D65): sRGB->XYZ multiplied by the camera->sRGB CCM. */
    private fun colorMatrix1(ccm: FloatArray): DoubleArray {
        val srgbToXyz = doubleArrayOf(
            0.4124564, 0.3575761, 0.1804375,
            0.2126729, 0.7151522, 0.0721750,
            0.0193339, 0.1191920, 0.9503041
        )
        val m = DoubleArray(9)
        for (i in 0 until 9) m[i] = ccm.getOrElse(i) { if (i % 4 == 0) 1f else 0f }.toDouble()
        val out = DoubleArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                var sum = 0.0
                for (k in 0 until 3) {
                    sum += srgbToXyz[row * 3 + k] * m[k * 3 + col]
                }
                out[row * 3 + col] = sum
            }
        }
        return out
    }

    private fun leBytes(size: Int, fill: (java.nio.ByteBuffer) -> Unit): ByteArray {
        val buffer = java.nio.ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fill(buffer)
        return buffer.array()
    }

    private fun buildTiff(entries: List<Entry>, imageBytes: ByteArray): ByteArray {
        val ifdOffset = 8
        val ifdSize = 2 + entries.size * 12 + 4
        var dataOffset = ifdOffset + ifdSize
        if (dataOffset % 2 != 0) dataOffset++
        val dataOffsets = IntArray(entries.size)
        var cursor = dataOffset
        for ((i, entry) in entries.withIndex()) {
            if (entry.data.size > 4) {
                dataOffsets[i] = cursor
                cursor += entry.data.size
                if (cursor % 2 != 0) cursor++
            }
        }
        val imageOffset = cursor
        val total = imageOffset + imageBytes.size

        val buffer = java.nio.ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put('I'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.putShort(42)
        buffer.putInt(ifdOffset)
        buffer.putShort(entries.size.toShort())
        for ((i, entry) in entries.withIndex()) {
            buffer.putShort(entry.tag.toShort())
            buffer.putShort(entry.type.toShort())
            buffer.putInt(entry.count)
            if (entry.tag == 273) {
                // StripOffsets: starts right after the IFD data area.
                buffer.putInt(imageOffset)
            } else if (entry.data.size <= 4) {
                buffer.put(entry.data)
                repeat(4 - entry.data.size) { buffer.put(0) }
            } else {
                buffer.putInt(dataOffsets[i])
            }
        }
        buffer.putInt(0) // No next IFD.
        for ((i, entry) in entries.withIndex()) {
            if (entry.data.size > 4) {
                while (buffer.position() < dataOffsets[i]) buffer.put(0)
                buffer.put(entry.data)
            }
        }
        while (buffer.position() < imageOffset) buffer.put(0)
        buffer.put(imageBytes)
        return buffer.array()
    }
}
