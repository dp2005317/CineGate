package com.example.cinema.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.example.cinema.model.AudioMeterState
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Real-time 48kHz Stereo 16-bit PCM Audio Monitor & Capture Feeder.
 * Computes live L/R dBFS RMS + Peak levels for the cinema VU meter and applies
 * user-configurable software preamp gain (-12 dB to +24 dB).
 */
class AudioMonitor(
    private val onMeterUpdated: (AudioMeterState) -> Unit
) {

    companion object {
        private const val TAG = "AudioMonitor"
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_STEREO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    private val running = AtomicBoolean(false)
    val isRunning: Boolean
        get() = running.get()

    private var workerThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    @Volatile
    var gainDb: Float = 0f

    @Volatile
    private var pcmConsumer: ((ByteArray, Int, Long) -> Unit)? = null

    fun setPcmConsumer(consumer: ((ByteArray, Int, Long) -> Unit)?) {
        pcmConsumer = consumer
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running.getAndSet(true)) return

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
            .coerceAtLeast(4096)
        val bufferSize = minBuf * 2

        try {
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord failed to initialize")
                recorder.release()
                running.set(false)
                return
            }
            audioRecord = recorder
            recorder.startRecording()

            workerThread = Thread({ readLoop(recorder, minBuf) }, "CineGate-AudioPCM").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "AudioMonitor start failed: ${e.message}")
            running.set(false)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        pcmConsumer = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        try {
            workerThread?.join(500)
        } catch (_: InterruptedException) {
        }
        workerThread = null
    }

    private fun readLoop(recorder: AudioRecord, chunkBytes: Int) {
        val readSize = chunkBytes.coerceAtMost(4096)
        val byteBuf = ByteArray(readSize)
        var leftPeakHold = -60f
        var rightPeakHold = -60f
        var lastUiUpdateMs = 0L

        while (running.get()) {
            val read = try {
                recorder.read(byteBuf, 0, byteBuf.size)
            } catch (_: Exception) {
                -1
            }
            if (read <= 0) continue

            val linearGain = 10.0.pow(gainDb.toDouble() / 20.0).toFloat()
            var sumL = 0.0
            var sumR = 0.0
            var maxL = 0
            var maxR = 0
            var samplesPerChan = 0
            var clipped = false

            var i = 0
            while (i + 3 < read) {
                val rawL = ((byteBuf[i + 1].toInt() shl 8) or (byteBuf[i].toInt() and 0xFF)).toShort().toInt()
                val rawR = ((byteBuf[i + 3].toInt() shl 8) or (byteBuf[i + 2].toInt() and 0xFF)).toShort().toInt()

                val gainedL = (rawL * linearGain).toInt()
                val gainedR = (rawR * linearGain).toInt()

                val clampedL = gainedL.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val clampedR = gainedR.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

                if (abs(gainedL) >= 32500 || abs(gainedR) >= 32500) clipped = true

                // Write gained PCM back into byteBuf for encoder consumption
                byteBuf[i] = (clampedL and 0xFF).toByte()
                byteBuf[i + 1] = ((clampedL shr 8) and 0xFF).toByte()
                byteBuf[i + 2] = (clampedR and 0xFF).toByte()
                byteBuf[i + 3] = ((clampedR shr 8) and 0xFF).toByte()

                sumL += clampedL.toDouble() * clampedL.toDouble()
                sumR += clampedR.toDouble() * clampedR.toDouble()
                if (abs(clampedL) > maxL) maxL = abs(clampedL)
                if (abs(clampedR) > maxR) maxR = abs(clampedR)
                samplesPerChan++
                i += 4
            }

            pcmConsumer?.invoke(byteBuf, read, System.nanoTime() / 1000L)

            val now = System.currentTimeMillis()
            if (samplesPerChan > 0 && now - lastUiUpdateMs >= 45L) {
                lastUiUpdateMs = now
                val rmsL = sqrt(sumL / samplesPerChan) / 32768.0
                val rmsR = sqrt(sumR / samplesPerChan) / 32768.0
                val dbL = if (rmsL > 0.0001) (20.0 * log10(rmsL)).toFloat().coerceIn(-60f, 0f) else -60f
                val dbR = if (rmsR > 0.0001) (20.0 * log10(rmsR)).toFloat().coerceIn(-60f, 0f) else -60f

                leftPeakHold = if (dbL >= leftPeakHold) dbL else (leftPeakHold - 1.2f).coerceAtLeast(dbL)
                rightPeakHold = if (dbR >= rightPeakHold) dbR else (rightPeakHold - 1.2f).coerceAtLeast(dbR)

                onMeterUpdated(
                    AudioMeterState(
                        leftDb = dbL,
                        rightDb = dbR,
                        leftPeakDb = leftPeakHold,
                        rightPeakDb = rightPeakHold,
                        isClipping = clipped
                    )
                )
            }
        }
    }
}
