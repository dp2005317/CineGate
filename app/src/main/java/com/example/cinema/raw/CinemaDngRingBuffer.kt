package com.example.cinema.raw

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.example.cinema.camera.ColorMath
import com.example.cinema.model.RawBufferHealth
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Tier 1 CinemaDNG RAW Video Ring-Buffer Writer.
 *
 * Uses the compiled C++ NDK lock-free ring buffer (`libcinemaraw.so` / `raw_writer.cpp`)
 * whenever available for direct filesystem output. Automatically falls back to a multi-threaded
 * DirectByteBuffer Adobe DNG 1.4 writer in Kotlin when targeting Android SAF USB-C SSD document
 * trees or when running a build without NDK binaries.
 */
class CinemaDngRingBuffer(private val context: Context) {

    companion object {
        private const val TAG = "CinemaDngRingBuffer"
        private const val DEFAULT_RING_SLOTS = 16

        private val nativeLoaded: Boolean = try {
            System.loadLibrary("cinemaraw")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.i(TAG, "libcinemaraw.so not bundled; using Kotlin direct-buffer CinemaDNG writer.")
            false
        }
    }

    private external fun nativeInit(
        outputDir: String,
        slotCount: Int,
        maxFrameBytes: Int,
        workerThreads: Int
    ): Boolean

    private external fun nativeEnqueueFrame(
        directBuffer: ByteBuffer,
        byteLen: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        cfaPattern: Int,
        whiteLevel: Int,
        blackLevels: IntArray,
        colorMatrixNum: IntArray,
        colorMatrixDen: IntArray,
        asShotNeutral: FloatArray,
        fps: Int,
        timestampNs: Long,
        timecodeBcd: ByteArray,
        losslessCompress: Boolean,
        frameIndex: Long
    ): Boolean

    private external fun nativeStop()

    private external fun nativeGetStats(floatOut: FloatArray, longOut: LongArray)

    private data class QueuedRawFrame(
        val buffer: ByteBuffer,
        val byteLen: Int,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val cfaPattern: Int,
        val whiteLevel: Int,
        val blackLevels: IntArray,
        val colorMatrixNum: IntArray,
        val colorMatrixDen: IntArray,
        val asShotNeutral: FloatArray,
        val fps: Int,
        val timecodeBcd: ByteArray,
        val frameIndex: Long
    )

    private val running = AtomicBoolean(false)
    private var usingNative = false
    private var sessionDir: File? = null
    private var safSequenceDirUri: Uri? = null
    private var slotCount = DEFAULT_RING_SLOTS
    private var startTimestampMs = 0L
    private val frameCounter = AtomicLong(0L)
    private val framesWritten = AtomicLong(0L)
    private val framesDropped = AtomicLong(0L)
    private val windowBytes = AtomicLong(0L)
    private val lastRateSampleMs = AtomicLong(0L)
    @Volatile
    private var currentWriteMBps = 0f

    private var freePool: ArrayBlockingQueue<ByteBuffer>? = null
    private var workQueue: ArrayBlockingQueue<QueuedRawFrame>? = null
    private var workers: ExecutorService? = null

    fun startSession(
        sequenceName: String,
        maxFrameBytes: Int,
        externalTreeUri: Uri?,
        slots: Int = DEFAULT_RING_SLOTS,
        workerCount: Int = 3
    ): String {
        stopSession()
        slotCount = slots.coerceIn(6, 32)
        frameCounter.set(0L)
        framesWritten.set(0L)
        framesDropped.set(0L)
        windowBytes.set(0L)
        currentWriteMBps = 0f
        startTimestampMs = System.currentTimeMillis()
        lastRateSampleMs.set(startTimestampMs)

        // If external USB-C SSD via SAF is chosen, create a sequence folder inside the tree URI
        if (externalTreeUri != null) {
            try {
                val treeDocId = DocumentsContract.getTreeDocumentId(externalTreeUri)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(externalTreeUri, treeDocId)
                safSequenceDirUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    sequenceName
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed creating SAF CinemaDNG directory; falling back to internal", e)
                safSequenceDirUri = null
            }
        }

        val internalDir = File(context.getExternalFilesDir("CinemaDNG"), sequenceName).apply {
            mkdirs()
        }
        sessionDir = internalDir

        usingNative = nativeLoaded && safSequenceDirUri == null
        running.set(true)

        if (usingNative) {
            nativeInit(internalDir.absolutePath, slotCount, maxFrameBytes, workerCount)
            return internalDir.absolutePath
        }

        // Kotlin multi-threaded direct-memory ring buffer fallback
        val pool = ArrayBlockingQueue<ByteBuffer>(slotCount)
        repeat(slotCount) {
            pool.offer(ByteBuffer.allocateDirect(maxFrameBytes.coerceAtLeast(1024)))
        }
        val queue = ArrayBlockingQueue<QueuedRawFrame>(slotCount)
        freePool = pool
        workQueue = queue

        val executor = Executors.newFixedThreadPool(workerCount.coerceIn(1, 4))
        workers = executor
        repeat(workerCount.coerceIn(1, 4)) {
            executor.execute { kotlinWorkerLoop() }
        }

        return safSequenceDirUri?.toString() ?: internalDir.absolutePath
    }

    fun enqueueRawImage(
        image: Image,
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult?,
        fps: Int,
        losslessCompression: Boolean
    ): Boolean {
        if (!running.get()) return false

        val plane = image.planes.firstOrNull() ?: return false
        val srcBuffer = plane.buffer
        val byteLen = srcBuffer.remaining()
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride

        val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
        val whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023

        val blackLevels = extractBlackLevels(characteristics, captureResult)
        val (cmNum, cmDen) = extractColorMatrix1(characteristics)
        val asShotNeutral = extractAsShotNeutral(captureResult)

        val elapsedMs = (System.currentTimeMillis() - startTimestampMs).coerceAtLeast(0L)
        val timecodeBcd = ColorMath.encodeSmpteBcdTimecode(elapsedMs, fps)
        val frameIndex = frameCounter.incrementAndGet()

        if (usingNative) {
            return nativeEnqueueFrame(
                directBuffer = srcBuffer,
                byteLen = byteLen,
                width = width,
                height = height,
                rowStride = rowStride,
                cfaPattern = cfa,
                whiteLevel = whiteLevel,
                blackLevels = blackLevels,
                colorMatrixNum = cmNum,
                colorMatrixDen = cmDen,
                asShotNeutral = asShotNeutral,
                fps = fps,
                timestampNs = image.timestamp,
                timecodeBcd = timecodeBcd,
                losslessCompress = losslessCompression,
                frameIndex = frameIndex
            )
        }

        val pool = freePool ?: return false
        val queue = workQueue ?: return false
        var slotBuf = pool.poll()
        if (slotBuf == null) {
            framesDropped.incrementAndGet()
            return false
        }
        if (slotBuf.capacity() < byteLen) {
            slotBuf = ByteBuffer.allocateDirect(byteLen)
        }
        slotBuf.clear()
        val dup = srcBuffer.duplicate()
        slotBuf.put(dup)
        slotBuf.flip()

        val offered = queue.offer(
            QueuedRawFrame(
                buffer = slotBuf,
                byteLen = byteLen,
                width = width,
                height = height,
                rowStride = rowStride,
                cfaPattern = cfa,
                whiteLevel = whiteLevel,
                blackLevels = blackLevels,
                colorMatrixNum = cmNum,
                colorMatrixDen = cmDen,
                asShotNeutral = asShotNeutral,
                fps = fps,
                timecodeBcd = timecodeBcd,
                frameIndex = frameIndex
            )
        )
        if (!offered) {
            pool.offer(slotBuf)
            framesDropped.incrementAndGet()
        }
        return offered
    }

    fun getBufferHealth(): RawBufferHealth {
        if (!running.get()) {
            return RawBufferHealth(
                isActive = false,
                usingNativeNdk = nativeLoaded
            )
        }
        if (usingNative) {
            val fOut = FloatArray(2)
            val lOut = LongArray(2)
            nativeGetStats(fOut, lOut)
            return RawBufferHealth(
                isActive = true,
                fillPercent = fOut[0].coerceIn(0f, 100f),
                writeSpeedMBps = fOut[1].coerceAtLeast(0f),
                framesWritten = lOut[0],
                framesDropped = lOut[1],
                usingNativeNdk = true
            )
        }
        val queued = workQueue?.size ?: 0
        val fillPct = (queued.toFloat() / slotCount.toFloat() * 100f).coerceIn(0f, 100f)
        return RawBufferHealth(
            isActive = true,
            fillPercent = fillPct,
            writeSpeedMBps = currentWriteMBps,
            framesWritten = framesWritten.get(),
            framesDropped = framesDropped.get(),
            usingNativeNdk = false
        )
    }

    fun stopSession() {
        if (!running.getAndSet(false)) return
        if (usingNative) {
            nativeStop()
        } else {
            workers?.shutdown()
            try {
                workers?.awaitTermination(2500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            workers?.shutdownNow()
            workers = null
            workQueue?.clear()
            freePool?.clear()
            workQueue = null
            freePool = null
        }
        safSequenceDirUri = null
    }

    private fun kotlinWorkerLoop() {
        while (running.get() || (workQueue?.isNotEmpty() == true)) {
            val frame = try {
                workQueue?.poll(30, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue

            try {
                val written = writeDng14Kotlin(frame)
                if (written > 0) {
                    framesWritten.incrementAndGet()
                    updateThroughput(written)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error writing DNG frame ${frame.frameIndex}: ${e.message}")
            } finally {
                freePool?.offer(frame.buffer)
            }
        }
    }

    private fun updateThroughput(bytes: Long) {
        val accum = windowBytes.addAndGet(bytes)
        val now = System.currentTimeMillis()
        val prev = lastRateSampleMs.get()
        val delta = now - prev
        if (delta >= 400 && lastRateSampleMs.compareAndSet(prev, now)) {
            windowBytes.set(0L)
            currentWriteMBps = ((accum.toDouble() / (1024.0 * 1024.0)) / (delta.toDouble() / 1000.0)).toFloat()
        }
    }

    private fun writeDng14Kotlin(frame: QueuedRawFrame): Long {
        val fileName = String.format("frame_%06d.dng", frame.frameIndex)
        val outStream: OutputStream = openFrameOutputStream(fileName) ?: return 0L
        outStream.use { os ->
            val headerBytes = buildDng14Header(frame)
            os.write(headerBytes)

            val packedRowBytes = frame.width * 2
            val rowScratch = ByteArray(packedRowBytes)
            val src = frame.buffer
            src.rewind()
            for (y in 0 until frame.height) {
                val rowStart = y * frame.rowStride
                if (rowStart + packedRowBytes <= src.limit()) {
                    src.position(rowStart)
                    src.get(rowScratch, 0, packedRowBytes)
                    os.write(rowScratch)
                }
            }
            return headerBytes.size.toLong() + (packedRowBytes.toLong() * frame.height.toLong())
        }
    }

    private fun openFrameOutputStream(fileName: String): OutputStream? {
        val safDir = safSequenceDirUri
        if (safDir != null) {
            return try {
                val docUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    safDir,
                    "image/x-adobe-dng",
                    fileName
                )
                docUri?.let { context.contentResolver.openOutputStream(it) }
            } catch (e: Exception) {
                Log.e(TAG, "SAF DNG create failed: ${e.message}")
                null
            }
        }
        val dir = sessionDir ?: return null
        return FileOutputStream(File(dir, fileName))
    }

    private fun buildDng14Header(frame: QueuedRawFrame): ByteArray {
        val entryCount = 25
        val ifdOffset = 8
        val extraBase = ifdOffset + 2 + entryCount * 12 + 4
        val extra = ByteArrayOutputStream()

        fun pushExtra(bytes: ByteArray): Int {
            val offset = extraBase + extra.size()
            extra.write(bytes)
            while (extra.size() % 4 != 0) extra.write(0)
            return offset
        }

        val makeBytes = "CineGate\u0000".toByteArray(Charsets.US_ASCII)
        val makeOff = pushExtra(makeBytes)

        val modelBytes = "Android RAW\u0000".toByteArray(Charsets.US_ASCII)
        val modelOff = pushExtra(modelBytes)

        val blackBuf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) {
            blackBuf.putInt(frame.blackLevels[i])
            blackBuf.putInt(1)
        }
        val blackOff = pushExtra(blackBuf.array())

        val cm1Buf = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 9) {
            cm1Buf.putInt(frame.colorMatrixNum[i])
            cm1Buf.putInt(if (frame.colorMatrixDen[i] == 0) 1000 else frame.colorMatrixDen[i])
        }
        val cm1Off = pushExtra(cm1Buf.array())

        val neutralBuf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 3) {
            neutralBuf.putInt((frame.asShotNeutral[i].coerceAtLeast(0.01f) * 10000f).toInt())
            neutralBuf.putInt(10000)
        }
        val neutralOff = pushExtra(neutralBuf.array())

        val timecodeOff = pushExtra(frame.timecodeBcd)

        val fpsBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        fpsBuf.putInt(frame.fps * 1000)
        fpsBuf.putInt(1000)
        val fpsOff = pushExtra(fpsBuf.array())

        val stripOffset = extraBase + extra.size()
        val pixelBytes = frame.width * frame.height * 2

        val cfaPacked = when (frame.cfaPattern) {
            1 -> 0x01020001
            2 -> 0x01000201
            3 -> 0x00010102
            else -> 0x02010100
        }
        val cfaDimPacked = (2 shl 16) or 2
        val dngVerPacked = 0x00000401 // 1.4.0.0

        val out = ByteBuffer.allocate(stripOffset).order(ByteOrder.LITTLE_ENDIAN)
        out.put('I'.code.toByte())
        out.put('I'.code.toByte())
        out.putShort(42)
        out.putInt(ifdOffset)
        out.putShort(entryCount.toShort())

        fun putTag(tag: Int, type: Int, count: Int, valueOrOffset: Int) {
            out.putShort(tag.toShort())
            out.putShort(type.toShort())
            out.putInt(count)
            out.putInt(valueOrOffset)
        }

        putTag(254, 4, 1, 0)
        putTag(256, 4, 1, frame.width)
        putTag(257, 4, 1, frame.height)
        putTag(258, 3, 1, 16)
        putTag(259, 3, 1, 1)
        putTag(262, 3, 1, 32803)
        putTag(271, 2, makeBytes.size, makeOff)
        putTag(272, 2, modelBytes.size, modelOff)
        putTag(273, 4, 1, stripOffset)
        putTag(274, 3, 1, 1)
        putTag(277, 3, 1, 1)
        putTag(278, 4, 1, frame.height)
        putTag(279, 4, 1, pixelBytes)
        putTag(284, 3, 1, 1)
        putTag(33421, 3, 2, cfaDimPacked)
        putTag(33422, 1, 4, cfaPacked)
        putTag(50706, 1, 4, dngVerPacked)
        putTag(50707, 1, 4, dngVerPacked)
        putTag(50713, 3, 2, cfaDimPacked)
        putTag(50714, 5, 4, blackOff)
        putTag(50717, 4, 1, frame.whiteLevel)
        putTag(50721, 10, 9, cm1Off)
        putTag(50728, 5, 3, neutralOff)
        putTag(51043, 1, 8, timecodeOff)
        putTag(51044, 10, 1, fpsOff)
        out.putInt(0) // Next IFD = 0
        out.put(extra.toByteArray())
        return out.array()
    }

    private fun extractBlackLevels(
        chars: CameraCharacteristics,
        result: TotalCaptureResult?
    ): IntArray {
        val dynamicBlack = result?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        if (dynamicBlack != null && dynamicBlack.size >= 4) {
            return IntArray(4) { dynamicBlack[it].toInt() }
        }
        val staticPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (staticPattern != null) {
            val out = IntArray(4)
            staticPattern.copyTo(out, 0)
            return out
        }
        return intArrayOf(64, 64, 64, 64)
    }

    private fun extractColorMatrix1(chars: CameraCharacteristics): Pair<IntArray, IntArray> {
        val cm = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val nums = IntArray(9) { if (it % 4 == 0) 1000 else 0 }
        val dens = IntArray(9) { 1000 }
        if (cm != null) {
            var idx = 0
            for (r in 0 until 3) {
                for (c in 0 until 3) {
                    val rat = cm.getElement(c, r)
                    nums[idx] = rat.numerator
                    dens[idx] = rat.denominator
                    idx++
                }
            }
        }
        return nums to dens
    }

    private fun extractAsShotNeutral(result: TotalCaptureResult?): FloatArray {
        val neutral = result?.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        if (neutral != null && neutral.size >= 3) {
            return FloatArray(3) { neutral[it].toFloat().coerceIn(0.05f, 4.0f) }
        }
        return floatArrayOf(0.52f, 1.0f, 0.58f)
    }
}
