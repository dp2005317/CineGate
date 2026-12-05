package com.example.cinema.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.example.cinema.model.VideoCodec
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class VideoRecordingConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateMbps: Int,
    val codec: VideoCodec,
    val tenBitProfile: Boolean,
    val externalTreeUri: Uri?
)

data class RecordingStartResult(
    val inputSurface: Surface,
    val width: Int,
    val height: Int,
    val destinationLabel: String
)

/**
 * Re-bases raw presentation timestamps (e.g. sensor CLOCK_BOOTTIME or MediaCodec PTS)
 * to a clean 0-based strictly monotonic timeline so MP4 containers have accurate durations
 * and remain fully compatible with Android / Samsung Gallery video editors.
 */
internal class PtsNormalizer {
    private var basePtsUs: Long = -1L
    private var lastPtsUs: Long = -1L

    val hasStarted: Boolean
        get() = basePtsUs >= 0L

    val lastNormalizedPtsUs: Long
        get() = lastPtsUs.coerceAtLeast(0L)

    fun normalize(rawPtsUs: Long, minStepUs: Long = 1_000L): Long {
        if (basePtsUs < 0L) {
            basePtsUs = rawPtsUs
            lastPtsUs = 0L
            return 0L
        }
        var rebased = (rawPtsUs - basePtsUs).coerceAtLeast(0L)
        if (rebased <= lastPtsUs) {
            rebased = lastPtsUs + minStepUs
        }
        lastPtsUs = rebased
        return rebased
    }

    fun reset() {
        basePtsUs = -1L
        lastPtsUs = -1L
    }
}

/**
 * Hardware-accelerated MediaCodec + MediaMuxer Cinema Recorder.
 * Supports H.265/HEVC (8-bit SDR Main & 10-bit HLG Main10 with automatic fallback) and H.264/AVC
 * with hardware-clamped bitrates, 0-based synchronized A/V timestamps starting on an IDR keyframe,
 * and complete MediaStore timestamp/duration metadata for full Gallery & editor compatibility.
 */
class CinemaVideoRecorder(private val context: Context) {

    companion object {
        private const val TAG = "CinemaVideoRecorder"
        private const val AUDIO_CHANNELS = 2
        private const val BYTES_PER_STEREO_FRAME = 4 // 16-bit PCM * 2 channels
        private const val PREFERRED_AUDIO_BITRATE = 256_000
    }

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var mediaMuxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var pendingMediaStoreUri: Uri? = null
    private var fallbackOutputFile: File? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private val muxerStarted = AtomicBoolean(false)
    private val recordingActive = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val firstVideoKeyframeWritten = AtomicBoolean(false)

    private val muxerLock = Object()
    private val audioFeedLock = Any()

    private var videoDrainThread: Thread? = null
    private var audioDrainThread: Thread? = null

    private val videoPtsNormalizer = PtsNormalizer()
    private val audioPtsNormalizer = PtsNormalizer()
    private var totalAudioFramesQueued = 0L
    @Volatile
    private var videoFramesWritten = 0L
    private var recordingStartEpochMs = 0L
    private var recordedWidth = 0
    private var recordedHeight = 0

    fun start(
        config: VideoRecordingConfig,
        audioMonitor: AudioMonitor
    ): RecordingStartResult {
        stop()

        recordingStartEpochMs = System.currentTimeMillis()
        val (vCodec, actualW, actualH) = configureVideoEncoder(config)
        recordedWidth = actualW
        recordedHeight = actualH
        videoEncoder = vCodec

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(recordingStartEpochMs))
        val fileName = "CINEGATE_${timestamp}_${config.codec.label}_${config.bitrateMbps}M.mp4"

        val (muxer, destinationDesc) = createMuxer(
            fileName = fileName,
            width = actualW,
            height = actualH,
            startEpochMs = recordingStartEpochMs,
            externalTreeUri = config.externalTreeUri
        )
        // GL renderer already bakes upright pixels into the encoder surface
        try {
            muxer.setOrientationHint(0)
        } catch (_: Exception) {
        }
        mediaMuxer = muxer

        val surf = vCodec.createInputSurface()
        inputSurface = surf
        vCodec.start()

        // Only attach an audio track if AudioRecord is actively capturing PCM;
        // otherwise the muxer would stall waiting for an audio output format.
        val aCodec = if (audioMonitor.isRunning) configureAudioEncoder() else null
        audioEncoder = aCodec
        aCodec?.start()

        videoTrackIndex = -1
        audioTrackIndex = -1
        totalAudioFramesQueued = 0L
        videoFramesWritten = 0L
        videoPtsNormalizer.reset()
        audioPtsNormalizer.reset()
        firstVideoKeyframeWritten.set(false)
        muxerStarted.set(false)
        stopRequested.set(false)
        recordingActive.set(true)

        videoDrainThread = Thread({ drainVideoLoop(vCodec) }, "CineGate-VidDrain").apply { start() }
        if (aCodec != null) {
            audioDrainThread = Thread({ drainAudioLoop(aCodec) }, "CineGate-AudDrain").apply { start() }
            audioMonitor.setPcmConsumer { pcmBytes, len, _ ->
                feedAudioPcm(aCodec, pcmBytes, len)
            }
        }

        return RecordingStartResult(
            inputSurface = surf,
            width = actualW,
            height = actualH,
            destinationLabel = destinationDesc
        )
    }

    fun stop(audioMonitor: AudioMonitor? = null) {
        audioMonitor?.setPcmConsumer(null)
        if (!recordingActive.getAndSet(false)) {
            releaseResources()
            return
        }
        stopRequested.set(true)
        synchronized(muxerLock) {
            muxerLock.notifyAll()
        }

        try {
            videoEncoder?.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "signalEndOfInputStream failed: ${e.message}")
        }

        // Send a clean End-of-Stream signal to the AAC audio encoder
        audioEncoder?.let { aCodec ->
            synchronized(audioFeedLock) {
                try {
                    val idx = aCodec.dequeueInputBuffer(50_000)
                    if (idx >= 0) {
                        val eosPtsUs = (totalAudioFramesQueued * 1_000_000L) / AudioMonitor.SAMPLE_RATE
                        aCodec.queueInputBuffer(idx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Audio EOS queue failed: ${e.message}")
                }
            }
        }

        try {
            videoDrainThread?.join(2500)
        } catch (_: InterruptedException) {
        }
        try {
            audioDrainThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        videoDrainThread = null
        audioDrainThread = null

        releaseResources()
    }

    private fun configureVideoEncoder(config: VideoRecordingConfig): Triple<MediaCodec, Int, Int> {
        val requestedMime = config.codec.mimeType
        val requestedBitrateBps = config.bitrateMbps.coerceIn(15, 220) * 1_000_000

        fun tryConfigure(mime: String, use10Bit: Boolean): Triple<MediaCodec, Int, Int> {
            val codec = MediaCodec.createEncoderByType(mime)
            try {
                val videoCaps = runCatching {
                    codec.codecInfo.getCapabilitiesForType(mime).videoCapabilities
                }.getOrNull()

                val wAlign = (videoCaps?.widthAlignment ?: 2).coerceAtLeast(2)
                val hAlign = (videoCaps?.heightAlignment ?: 2).coerceAtLeast(2)

                var safeW = alignDown(config.width, wAlign, 320)
                var safeH = alignDown(config.height, hAlign, 240)
                if (videoCaps != null) {
                    safeW = safeW.coerceIn(videoCaps.supportedWidths.lower, videoCaps.supportedWidths.upper)
                    safeH = safeH.coerceIn(videoCaps.supportedHeights.lower, videoCaps.supportedHeights.upper)
                    safeW = alignDown(safeW, wAlign, videoCaps.supportedWidths.lower)
                    safeH = alignDown(safeH, hAlign, videoCaps.supportedHeights.lower)
                }

                // Clamp bitrate to the encoder's supported hardware ceiling so OEM Gallery
                // editors (e.g. Samsung Exynos / MediaTek) always accept the bitstream.
                val safeBitrate = if (videoCaps != null) {
                    requestedBitrateBps.coerceIn(videoCaps.bitrateRange.lower, videoCaps.bitrateRange.upper)
                } else {
                    requestedBitrateBps.coerceAtMost(80_000_000)
                }

                val format = MediaFormat.createVideoFormat(mime, safeW, safeH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

                    if (use10Bit && mime == MediaFormat.MIMETYPE_VIDEO_HEVC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        // Explicit SDR BT.709 color tags ensure Gallery players & editors decode
                        // and re-encode 8-bit streams accurately without color/edit errors.
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    }
                }

                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(
                    TAG,
                    "Configured $mime ${safeW}x${safeH}@${config.fps}fps " +
                        "${safeBitrate / 1_000_000}Mbps (10bit=$use10Bit)"
                )
                return Triple(codec, safeW, safeH)
            } catch (e: Exception) {
                runCatching { codec.release() }
                throw e
            }
        }

        // 1. Try 10-bit HEVC Main10 if requested
        if (config.tenBitProfile && requestedMime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            try {
                return tryConfigure(MediaFormat.MIMETYPE_VIDEO_HEVC, use10Bit = true)
            } catch (e: Exception) {
                Log.w(TAG, "10-bit HEVC Main10 rejected by encoder; falling back to 8-bit: ${e.message}")
            }
        }

        // 2. Try requested codec in 8-bit SDR
        try {
            return tryConfigure(requestedMime, use10Bit = false)
        } catch (e: Exception) {
            if (requestedMime != MediaFormat.MIMETYPE_VIDEO_AVC) {
                Log.w(TAG, "$requestedMime rejected; falling back to H.264/AVC: ${e.message}")
                return tryConfigure(MediaFormat.MIMETYPE_VIDEO_AVC, use10Bit = false)
            }
            throw e
        }
    }

    private fun alignDown(value: Int, alignment: Int, minVal: Int): Int {
        val aligned = (value / alignment) * alignment
        return aligned.coerceAtLeast(minVal)
    }

    private fun configureAudioEncoder(): MediaCodec? {
        return try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val audioCaps = runCatching {
                codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_AUDIO_AAC).audioCapabilities
            }.getOrNull()
            val safeBitrate = if (audioCaps != null) {
                PREFERRED_AUDIO_BITRATE.coerceIn(audioCaps.bitrateRange.lower, audioCaps.bitrateRange.upper)
            } else {
                PREFERRED_AUDIO_BITRATE
            }
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AudioMonitor.SAMPLE_RATE,
                AUDIO_CHANNELS
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec
        } catch (e: Exception) {
            Log.w(TAG, "Audio encoder unavailable; recording video-only: ${e.message}")
            null
        }
    }

    private fun createMuxer(
        fileName: String,
        width: Int,
        height: Int,
        startEpochMs: Long,
        externalTreeUri: Uri?
    ): Pair<MediaMuxer, String> {
        fallbackOutputFile = null
        pendingMediaStoreUri = null

        // 1. External USB-C SSD via SAF DocumentTree
        if (externalTreeUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val treeDocId = DocumentsContract.getTreeDocumentId(externalTreeUri)
                val parentDoc = DocumentsContract.buildDocumentUriUsingTree(externalTreeUri, treeDocId)
                val fileUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDoc,
                    "video/mp4",
                    fileName
                )
                if (fileUri != null) {
                    val pfd = context.contentResolver.openFileDescriptor(fileUri, "rw")
                    if (pfd != null) {
                        outputPfd = pfd
                        return MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) to
                            "USB-C SSD/$fileName"
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "External USB-C SSD creation failed; falling back to MediaStore: ${e.message}")
            }
        }

        // 2. Internal Scoped Storage via MediaStore (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val startEpochSec = startEpochMs / 1000L
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.TITLE, fileName.removeSuffix(".mp4"))
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/CineGate")
                put(MediaStore.Video.Media.DATE_TAKEN, startEpochMs)
                put(MediaStore.Video.Media.DATE_ADDED, startEpochSec)
                put(MediaStore.Video.Media.DATE_MODIFIED, startEpochSec)
                put(MediaStore.Video.Media.WIDTH, width)
                put(MediaStore.Video.Media.HEIGHT, height)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                if (pfd != null) {
                    pendingMediaStoreUri = uri
                    outputPfd = pfd
                    return MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) to
                        "DCIM/CineGate/$fileName"
                } else {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                }
            }
        }

        // 3. Fallback to app-private external movies directory
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val outFile = File(dir, fileName)
        fallbackOutputFile = outFile
        return MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) to
            outFile.name
    }

    private fun feedAudioPcm(codec: MediaCodec, data: ByteArray, len: Int) {
        if (!recordingActive.get() || stopRequested.get()) return
        synchronized(audioFeedLock) {
            if (!recordingActive.get() || stopRequested.get()) return
            try {
                var offset = 0
                while (offset < len && recordingActive.get() && !stopRequested.get()) {
                    val inputIdx = codec.dequeueInputBuffer(5_000)
                    if (inputIdx < 0) break
                    val inputBuf = codec.getInputBuffer(inputIdx) ?: break
                    inputBuf.clear()
                    val chunkBytes = ((len - offset).coerceAtMost(inputBuf.remaining()) / BYTES_PER_STEREO_FRAME) *
                        BYTES_PER_STEREO_FRAME
                    if (chunkBytes <= 0) {
                        codec.queueInputBuffer(inputIdx, 0, 0, 0L, 0)
                        break
                    }
                    inputBuf.put(data, offset, chunkBytes)
                    val ptsUs = (totalAudioFramesQueued * 1_000_000L) / AudioMonitor.SAMPLE_RATE
                    codec.queueInputBuffer(inputIdx, 0, chunkBytes, ptsUs, 0)
                    totalAudioFramesQueued += (chunkBytes / BYTES_PER_STEREO_FRAME)
                    offset += chunkBytes
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun drainVideoLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val writeInfo = MediaCodec.BufferInfo()
        var stopDeadlineMs = -1L

        while (true) {
            val idx = try {
                codec.dequeueOutputBuffer(info, 15_000)
            } catch (_: Exception) {
                break
            }

            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (videoTrackIndex < 0) {
                        videoTrackIndex = mediaMuxer?.addTrack(codec.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (idx >= 0) {
                val buf = codec.getOutputBuffer(idx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                if (buf != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        // Briefly hold the opening IDR keyframe until audio format arrives and muxer starts
                        if (!muxerStarted.get() && isKeyFrame && !stopRequested.get()) {
                            val waitEnd = System.currentTimeMillis() + 500L
                            while (!muxerStarted.get() && !stopRequested.get()) {
                                val remaining = waitEnd - System.currentTimeMillis()
                                if (remaining <= 0L) break
                                try {
                                    muxerLock.wait(remaining.coerceAtMost(50L))
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        }
                        if (muxerStarted.get() && videoTrackIndex >= 0) {
                            // Always start the MP4 video track on a clean IDR keyframe at PTS = 0
                            if (firstVideoKeyframeWritten.get() || isKeyFrame) {
                                val normalizedPtsUs = videoPtsNormalizer.normalize(info.presentationTimeUs)
                                val cleanFlags = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                                writeInfo.set(info.offset, info.size, normalizedPtsUs, cleanFlags)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                mediaMuxer?.writeSampleData(videoTrackIndex, buf, writeInfo)
                                videoFramesWritten++
                                if (isKeyFrame) {
                                    firstVideoKeyframeWritten.set(true)
                                }
                            }
                        }
                    }
                }
                codec.releaseOutputBuffer(idx, false)
                if (isEos) break
            } else if (stopRequested.get()) {
                val now = System.currentTimeMillis()
                if (stopDeadlineMs < 0L) {
                    stopDeadlineMs = now + 1500L
                } else if (now >= stopDeadlineMs) {
                    break
                }
            }
        }
    }

    private fun drainAudioLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val writeInfo = MediaCodec.BufferInfo()
        var stopDeadlineMs = -1L

        while (true) {
            val idx = try {
                codec.dequeueOutputBuffer(info, 15_000)
            } catch (_: Exception) {
                break
            }

            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (audioTrackIndex < 0) {
                        audioTrackIndex = mediaMuxer?.addTrack(codec.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (idx >= 0) {
                val buf = codec.getOutputBuffer(idx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                if (buf != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        // Align audio start at t=0 with the first written video keyframe
                        if (muxerStarted.get() && audioTrackIndex >= 0 && firstVideoKeyframeWritten.get()) {
                            val normalizedPtsUs = audioPtsNormalizer.normalize(info.presentationTimeUs)
                            val cleanFlags = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                            writeInfo.set(info.offset, info.size, normalizedPtsUs, cleanFlags)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            mediaMuxer?.writeSampleData(audioTrackIndex, buf, writeInfo)
                        }
                    }
                }
                codec.releaseOutputBuffer(idx, false)
                if (isEos) break
            } else if (stopRequested.get()) {
                val now = System.currentTimeMillis()
                if (stopDeadlineMs < 0L) {
                    stopDeadlineMs = now + 1000L
                } else if (now >= stopDeadlineMs) {
                    break
                }
            }
        }
    }

    private fun tryStartMuxerLocked() {
        val audioReady = audioEncoder == null || audioTrackIndex >= 0
        if (!muxerStarted.get() && videoTrackIndex >= 0 && audioReady) {
            mediaMuxer?.start()
            muxerStarted.set(true)
            muxerLock.notifyAll()
        }
    }

    private fun releaseResources() {
        try {
            videoEncoder?.stop()
        } catch (_: Exception) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Exception) {
        }
        videoEncoder = null

        try {
            audioEncoder?.stop()
        } catch (_: Exception) {
        }
        try {
            audioEncoder?.release()
        } catch (_: Exception) {
        }
        audioEncoder = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null

        var muxerStoppedCleanly = false
        synchronized(muxerLock) {
            if (muxerStarted.getAndSet(false)) {
                try {
                    mediaMuxer?.stop()
                    muxerStoppedCleanly = true
                } catch (e: Exception) {
                    Log.w(TAG, "MediaMuxer stop failed: ${e.message}")
                }
            }
            try {
                mediaMuxer?.release()
            } catch (_: Exception) {
            }
            mediaMuxer = null
        }

        try {
            outputPfd?.close()
        } catch (_: Exception) {
        }
        outputPfd = null

        val hasValidVideo = muxerStoppedCleanly && videoFramesWritten > 0L
        val actualDurationMs = (videoPtsNormalizer.lastNormalizedPtsUs / 1000L).coerceAtLeast(100L)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pendingMediaStoreUri?.let { uri ->
                try {
                    if (hasValidVideo) {
                        val done = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                            put(MediaStore.Video.Media.DATE_TAKEN, recordingStartEpochMs)
                            put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                            put(MediaStore.Video.Media.DURATION, actualDurationMs)
                            put(MediaStore.Video.Media.WIDTH, recordedWidth)
                            put(MediaStore.Video.Media.HEIGHT, recordedHeight)
                        }
                        context.contentResolver.update(uri, done, null, null)
                    } else {
                        context.contentResolver.delete(uri, null, null)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "MediaStore finalize failed: ${e.message}")
                }
            }
        }
        pendingMediaStoreUri = null

        fallbackOutputFile?.let { file ->
            if (hasValidVideo) {
                runCatching {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(file.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                }
            } else {
                runCatching { file.delete() }
            }
        }
        fallbackOutputFile = null
    }
}
