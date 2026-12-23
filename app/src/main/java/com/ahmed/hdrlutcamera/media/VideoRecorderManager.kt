package com.ahmed.hdrlutcamera.media

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.view.Surface
import kotlinx.coroutines.runBlocking
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Supported video capture profiles. */
enum class VideoQuality(
    val pill: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitRate: Int
) {
    UHD_30("4K30", 3840, 2160, 30, 48_000_000),
    UHD_60("4K60", 3840, 2160, 60, 84_000_000),
    FHD_30("1080P", 1920, 1080, 30, 24_000_000);

    /** Bit rate used for the flat/Log profile: more bits keep the flat grades clean. */
    val logBitRate: Int get() = bitRate + bitRate / 4

    fun next(): VideoQuality = entries[(ordinal + 1) % entries.size]
}

/**
 * Video recording pipeline built on [MediaRecorder].
 *
 *  - Video source is a [Surface] that Camera2 renders into (TEMPLATE_RECORD request).
 *  - HDR: HEVC 10-bit Main10 HDR10 profile; the Camera2 side requests HLG10 on the
 *    recorder output (DynamicRangeProfiles.HLG10). Falls back to SDR H.264 when the
 *    device has no 10-bit HEVC encoder ([supportsHevc10BitHdr]).
 *  - Audio: stereo AAC, 48 kHz, 256 kbps, source CAMCORDER (the platform's wind-noise
 *    reduction profile on Pixel).
 *  - Segments are written to a temp file in the cache directory, then moved into
 *    MediaStore (Movies/HDR LUT Camera) on a background thread.
 */
class VideoRecorderManager(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var preparedQuality = VideoQuality.UHD_30
    private var startedAtMs = 0L
    private var recording = false
    private var outputHdr = false

    val isRecording: Boolean get() = recording

    /**
     * Configures MediaRecorder and returns the Surface Camera2 must render into.
     * [fps] is the capture frame rate (quality.fps), [orientationHint] the clockwise
     * rotation applied on playback, [withAudio] false when RECORD_AUDIO is denied.
     */
    fun prepare(
        quality: VideoQuality,
        hdr: Boolean,
        log: Boolean,
        orientationHint: Int,
        withAudio: Boolean
    ): Surface {
        release()
        val useHdr = hdr && supportsHevc10BitHdr()
        val file = File(context.cacheDir, "capture_" + System.currentTimeMillis() + ".mp4")
        val rec = newRecorder(context)
        try {
            if (withAudio) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (useHdr) {
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                rec.setVideoEncodingProfileLevel(
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                    MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                )
            } else {
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (quality == VideoQuality.UHD_60) {
                    rec.setVideoEncodingProfileLevel(
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                        MediaCodecInfo.CodecProfileLevel.AVCLevel51
                    )
                }
            }
            rec.setVideoFrameRate(quality.fps)
            rec.setVideoSize(quality.width, quality.height)
            rec.setVideoEncodingBitRate(if (log) quality.logBitRate else quality.bitRate)
            if (withAudio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioSamplingRate(AUDIO_SAMPLE_RATE)
                rec.setAudioChannels(AUDIO_CHANNELS)
                rec.setAudioEncodingBitRate(AUDIO_BIT_RATE)
            }
            rec.setOrientationHint(orientationHint)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            recorder = rec
            outputFile = file
            preparedQuality = quality
            outputHdr = useHdr
            recording = false
            return rec.surface
        } catch (e: Exception) {
            runCatching { rec.release() }
            runCatching { file.delete() }
            throw e
        }
    }

    fun start() {
        val rec = recorder ?: throw IllegalStateException("The video recorder is not ready.")
        rec.start()
        recording = true
        startedAtMs = System.currentTimeMillis()
    }

    fun pause() {
        val rec = recorder ?: return
        if (recording) rec.pause()
    }

    fun resume() {
        val rec = recorder ?: return
        if (recording) rec.resume()
    }

    /**
     * Stops the recorder, moves the clip into MediaStore and releases the recorder.
     * Blocks while the file is copied: call from a background thread.
     */
    fun stopAndSave(): Uri {
        val rec = recorder ?: throw IllegalStateException("No video is being recorded.")
        val file = outputFile ?: throw IllegalStateException("The video file is missing.")
        val quality = preparedQuality
        val startMs = startedAtMs
        var stopError: Throwable? = null
        try {
            rec.stop()
        } catch (e: Throwable) {
            stopError = e
        } finally {
            runCatching { rec.reset() }
            runCatching { rec.release() }
            recorder = null
            outputFile = null
            recording = false
        }
        if (stopError != null) {
            runCatching { file.delete() }
            throw stopError
        }
        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startMs))
        val name = "VID_" + stamp + ".mp4"
        val uri = runBlocking {
            MediaSaver.saveVideo(
                context = context,
                source = file,
                displayName = name,
                mimeType = "video/mp4",
                dateTakenMs = startMs,
                durationMs = durationMs,
                width = quality.width,
                height = quality.height
            )
        }
        runCatching { file.delete() }
        return uri
    }

    /** Stops and releases without saving (for example when the user leaves video mode). */
    fun cancel() {
        val rec = recorder
        if (rec != null && recording) {
            runCatching { rec.stop() }
        }
        release()
    }

    /** Releases the recorder without stopping: safe before start or after a failure. */
    fun release() {
        val rec = recorder
        recorder = null
        recording = false
        if (rec != null) {
            runCatching { rec.reset() }
            runCatching { rec.release() }
        }
        outputFile?.let { runCatching { it.delete() } }
        outputFile = null
    }

    /** True when the finished clip of the last prepare used HLG/HDR encoding. */
    val isHdrOutput: Boolean get() = outputHdr

    companion object {
        const val AUDIO_SAMPLE_RATE = 48_000
        const val AUDIO_CHANNELS = 2
        const val AUDIO_BIT_RATE = 256_000

        private fun newRecorder(context: Context): MediaRecorder {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        }

        /** True when some hardware HEVC encoder supports 10-bit (Main10 / Main10 HDR10). */
        fun supportsHevc10BitHdr(): Boolean {
            return try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                list.codecInfos.any { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) } &&
                        info.getCapabilitiesForType("video/hevc").profileLevels.any { level ->
                            level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                                level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        }
                }
            } catch (e: Exception) {
                false
            }
        }
    }
}
