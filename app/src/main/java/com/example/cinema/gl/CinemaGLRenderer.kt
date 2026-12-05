package com.example.cinema.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.example.cinema.model.HistogramData
import com.example.cinema.model.RenderConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-pass OpenGL ES 3.0 Cinema Rendering Pipeline.
 *
 * Pass 1: Camera SurfaceTexture (OES) -> Log Gamma Transform FBO (logFboTex)
 * Pass 2 (Recording): logFboTex -> MediaCodec Input EGLSurface (clean Log by default,
 *                     or 3D LUT baked when bakeLutIntoRecording is toggled ON)
 * Pass 3 (Preview): logFboTex -> 3D LUT FBO -> Focus Peaking FBO -> False Color / Zebras
 *                   + Anamorphic De-squeeze onto Display EGLSurface
 * Pass 4 (Telemetry): Downsampled 64x36 FBO readback every ~5 frames for live RGB/Luma Histogram
 */
class CinemaGLRenderer(
    private val context: Context,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onHistogramUpdated: (HistogramData) -> Unit
) {

    companion object {
        private const val TAG = "CinemaGLRenderer"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val HIST_W = 64
        private const val HIST_H = 36

        private val FULLSCREEN_QUAD = floatArrayOf(
            // X, Y, U, V
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
    }

    private val renderConfigRef = AtomicReference(RenderConfig())
    private val pendingLutRef = AtomicReference<CubeLut3D?>(CubeLutParser.generateBuiltInLut("rec709_neutral"))

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var displaySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    @Volatile
    private var outputSurfaceRef: Surface? = null
    @Volatile
    private var encoderSurfaceRef: Surface? = null

    private var previewWidth = 1280
    private var previewHeight = 720
    private var cameraWidth = 1440
    private var cameraHeight = 1080
    @Volatile
    private var fboWidth = 1080
    @Volatile
    private var fboHeight = 1440
    private var encoderWidth = 1080
    private var encoderHeight = 1440

    private var sensorOrientationDeg = 90
    private var displayRotationDeg = 0
    private var pendingDisplayRotationDeg = 0
    private var isFrontCamera = false
    private var texHasBakedRotation = true
    private var extraRotationDeg = 0

    // Normalized 0-based monotonic timestamp tracking for MediaCodec encoder surface
    private var encoderBasePtsNs = -1L
    private var lastEncoderPtsNs = -1L

    private var cameraOesTexId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var lut3dTexId = 0
    private var lutSize = 0f
    private var lutDomainMin = floatArrayOf(0f, 0f, 0f)
    private var lutDomainMax = floatArrayOf(1f, 1f, 1f)

    // Multi-pass FBOs
    private var logFbo = 0
    private var logFboTex = 0
    private var lutFbo = 0
    private var lutFboTex = 0
    private var peakFbo = 0
    private var peakFboTex = 0
    private var histFbo = 0
    private var histFboTex = 0

    // Shader programs
    private var logProgram = 0
    private var lutProgram = 0
    private var peakProgram = 0
    private var falseColorProgram = 0

    private var quadVbo = 0
    private val texMatrix = FloatArray(16)
    private val rotMatrix = FloatArray(16)
    private val combinedTexMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var frameCounter = 0L
    private val startTimeNanos = System.nanoTime()
    private val histReadBuffer: ByteBuffer = ByteBuffer.allocateDirect(HIST_W * HIST_H * 4)
        .order(ByteOrder.nativeOrder())

    @Volatile
    private var isReleased = false

    fun updateRenderConfig(config: RenderConfig) {
        renderConfigRef.set(config)
    }

    fun loadLut(lut: CubeLut3D) {
        pendingLutRef.set(lut)
        glHandler?.post {
            if (!isReleased && makeDisplayCurrent()) {
                uploadPendingLutIfNeeded()
            }
        }
    }

    fun updateCameraBufferSize(width: Int, height: Int) {
        glHandler?.post {
            if (isReleased) return@post
            if (width > 0 && height > 0 && (width != cameraWidth || height != cameraHeight)) {
                cameraWidth = width
                cameraHeight = height
                cameraSurfaceTexture?.setDefaultBufferSize(width, height)
                recomputeOrientationFboSize()
                if (makeDisplayCurrent()) {
                    recreateIntermediateFbos(fboWidth, fboHeight)
                }
            }
        }
    }

    fun updateDisplayOrientation(
        sensorOrientation: Int,
        displayRotation: Int,
        frontFacing: Boolean
    ) {
        glHandler?.post {
            sensorOrientationDeg = sensorOrientation
            pendingDisplayRotationDeg = displayRotation
            isFrontCamera = frontFacing
            // Lock orientation during active video recording so mid-take tilt never distorts frames
            if (encoderSurface != EGL14.EGL_NO_SURFACE) return@post
            displayRotationDeg = displayRotation
            val prevW = fboWidth
            val prevH = fboHeight
            recomputeOrientationFboSize()
            if (!isReleased && (prevW != fboWidth || prevH != fboHeight) && makeDisplayCurrent()) {
                recreateIntermediateFbos(fboWidth, fboHeight)
            }
        }
    }

    fun getOutputVideoSize(): Pair<Int, Int> {
        return fboWidth.coerceAtLeast(320) to fboHeight.coerceAtLeast(240)
    }

    private fun recomputeOrientationFboSize() {
        extraRotationDeg = if (texHasBakedRotation) {
            // AOSP Camera2 SurfaceTexture.getTransformMatrix already includes SENSOR_ORIENTATION
            // so texMatrix alone is upright in ROTATION_0; only compensate display rotation.
            (360 - displayRotationDeg) % 360
        } else {
            if (isFrontCamera) {
                (sensorOrientationDeg + displayRotationDeg) % 360
            } else {
                (sensorOrientationDeg - displayRotationDeg + 360) % 360
            }
        }
        val bakedDeg = if (texHasBakedRotation) 90 else 0
        val totalRot = (bakedDeg + extraRotationDeg) % 360
        val swapped = (totalRot == 90 || totalRot == 270)
        fboWidth = if (swapped) cameraHeight else cameraWidth
        fboHeight = if (swapped) cameraWidth else cameraHeight
    }

    private fun updateCombinedTexMatrix() {
        val bakedRot = kotlin.math.abs(texMatrix[1]) > 0.5f || kotlin.math.abs(texMatrix[4]) > 0.5f
        if (bakedRot != texHasBakedRotation) {
            val prevW = fboWidth
            val prevH = fboHeight
            texHasBakedRotation = bakedRot
            recomputeOrientationFboSize()
            if (prevW != fboWidth || prevH != fboHeight) {
                recreateIntermediateFbos(fboWidth, fboHeight)
            }
        }

        if (extraRotationDeg == 0 && (texHasBakedRotation || !isFrontCamera)) {
            System.arraycopy(texMatrix, 0, combinedTexMatrix, 0, 16)
            return
        }

        Matrix.setIdentityM(rotMatrix, 0)
        Matrix.translateM(rotMatrix, 0, 0.5f, 0.5f, 0f)
        if (extraRotationDeg != 0) {
            Matrix.rotateM(rotMatrix, 0, extraRotationDeg.toFloat(), 0f, 0f, 1f)
        }
        if (!texHasBakedRotation && isFrontCamera) {
            Matrix.scaleM(rotMatrix, 0, -1f, 1f, 1f)
        }
        Matrix.translateM(rotMatrix, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(combinedTexMatrix, 0, texMatrix, 0, rotMatrix, 0)
    }

    fun start(outputSurface: Surface, viewWidth: Int, viewHeight: Int) {
        isReleased = false
        outputSurfaceRef = outputSurface
        previewWidth = viewWidth.coerceAtLeast(1)
        previewHeight = viewHeight.coerceAtLeast(1)

        val thread = HandlerThread("CineGate-GL-Thread").apply { start() }
        glThread = thread
        glHandler = Handler(thread.looper)

        glHandler?.post {
            if (isReleased || !outputSurface.isValid) return@post
            try {
                initEgl(outputSurface)
                initGlResources()
                val st = SurfaceTexture(cameraOesTexId).apply {
                    setDefaultBufferSize(cameraWidth, cameraHeight)
                    setOnFrameAvailableListener({ surfaceTex ->
                        if (!isReleased) {
                            glHandler?.post { onFrameAvailable(surfaceTex) }
                        }
                    }, glHandler)
                }
                // Clear any benign EGL_BAD_ATTRIBUTE left by GLConsumer's protected-content probe on emulators
                EGL14.eglGetError()
                cameraSurfaceTexture = st
                onSurfaceTextureReady(st)
            } catch (e: Exception) {
                Log.e(TAG, "GLES 3.0 initialization failed", e)
            }
        }
    }

    fun resizeViewport(width: Int, height: Int) {
        glHandler?.post {
            if (!isReleased) {
                previewWidth = width.coerceAtLeast(1)
                previewHeight = height.coerceAtLeast(1)
            }
        }
    }

    fun attachEncoderSurface(surface: Surface?, width: Int, height: Int) {
        encoderSurfaceRef = surface
        val handler = glHandler ?: return
        val thread = glThread
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                if (isReleased || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
                if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                    // Ensure encoder surface is not currently bound before destroying it
                    makeDisplayCurrent()
                    EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                    encoderSurface = EGL14.EGL_NO_SURFACE
                }
                encoderBasePtsNs = -1L
                lastEncoderPtsNs = -1L

                if (surface != null && surface.isValid && eglConfig != null) {
                    encoderWidth = width.coerceAtLeast(2)
                    encoderHeight = height.coerceAtLeast(2)
                    val attrs = intArrayOf(EGL14.EGL_NONE)
                    val created = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
                    if (created != null && created != EGL14.EGL_NO_SURFACE) {
                        encoderSurface = created
                    } else {
                        Log.e(TAG, "Failed to create encoder EGLSurface: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    }
                } else if (pendingDisplayRotationDeg != displayRotationDeg) {
                    // Apply any rotation that occurred while recording was active
                    displayRotationDeg = pendingDisplayRotationDeg
                    val prevW = fboWidth
                    val prevH = fboHeight
                    recomputeOrientationFboSize()
                    if ((prevW != fboWidth || prevH != fboHeight) && makeDisplayCurrent()) {
                        recreateIntermediateFbos(fboWidth, fboHeight)
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        if (posted && Thread.currentThread() !== thread) {
            try {
                latch.await(600L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
    }

    /**
     * Synchronously stops rendering and destroys our EGL surfaces/context BEFORE the caller
     * releases the underlying Android Surface, preventing EGL_BAD_SURFACE on swapBuffers.
     * Note: We intentionally do NOT call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY) because
     * EGL_DEFAULT_DISPLAY is shared across the process with Android HWUI / Compose RenderThread.
     */
    fun release() {
        isReleased = true
        outputSurfaceRef = null
        encoderSurfaceRef = null

        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null

        if (handler == null || thread == null) return

        handler.removeCallbacksAndMessages(null)
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                cleanupGlAndEglInternal()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing GL resources: ${e.message}")
            } finally {
                thread.quitSafely()
                latch.countDown()
            }
        }

        if (posted && Thread.currentThread() !== thread) {
            try {
                latch.await(1200L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun cleanupGlAndEglInternal() {
        cameraSurfaceTexture?.setOnFrameAvailableListener(null)
        cameraSurfaceTexture?.release()
        cameraSurfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT && displaySurface != EGL14.EGL_NO_SURFACE) {
                if (EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)) {
                    deleteGlObjects()
                }
            }
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                encoderSurface = EGL14.EGL_NO_SURFACE
            }
            if (displaySurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, displaySurface)
                displaySurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglReleaseThread()
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglConfig = null
    }

    private fun deleteGlObjects() {
        val fbos = intArrayOf(logFbo, lutFbo, peakFbo, histFbo).filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        logFbo = 0; lutFbo = 0; peakFbo = 0; histFbo = 0

        val texs = intArrayOf(logFboTex, lutFboTex, peakFboTex, histFboTex, cameraOesTexId, lut3dTexId)
            .filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        logFboTex = 0; lutFboTex = 0; peakFboTex = 0; histFboTex = 0; cameraOesTexId = 0; lut3dTexId = 0

        if (quadVbo != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            quadVbo = 0
        }
        listOf(logProgram, lutProgram, peakProgram, falseColorProgram)
            .filter { it != 0 }
            .forEach { GLES30.glDeleteProgram(it) }
        logProgram = 0; lutProgram = 0; peakProgram = 0; falseColorProgram = 0
    }

    private fun initEgl(outputSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        eglConfig = chooseEglConfig(eglDisplay)
        check(eglConfig != null) { "No compatible EGLConfig found" }

        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        check(outputSurface.isValid) { "Output Surface became invalid before eglCreateWindowSurface" }
        val surfAttrs = intArrayOf(EGL14.EGL_NONE)
        displaySurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, outputSurface, surfAttrs, 0)
        check(displaySurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

        check(EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)) {
            "eglMakeCurrent failed"
        }
    }

    private fun chooseEglConfig(display: EGLDisplay): EGLConfig? {
        val primaryAttrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val fallbackAttrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (EGL14.eglChooseConfig(display, primaryAttrs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0 && configs[0] != null
        ) {
            return configs[0]
        }
        if (EGL14.eglChooseConfig(display, fallbackAttrs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0 && configs[0] != null
        ) {
            return configs[0]
        }
        return null
    }

    private fun makeDisplayCurrent(): Boolean {
        if (isReleased ||
            eglDisplay == EGL14.EGL_NO_DISPLAY ||
            eglContext == EGL14.EGL_NO_CONTEXT ||
            displaySurface == EGL14.EGL_NO_SURFACE ||
            outputSurfaceRef?.isValid != true
        ) {
            return false
        }
        return EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
    }

    private fun initGlResources() {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)

        val vertSrc = loadAssetText("shaders/passthrough.vert")
        logProgram = try {
            buildProgram(vertSrc, loadAssetText("shaders/log_transform.frag"))
        } catch (e: Exception) {
            Log.w(TAG, "ESSL3 external OES shader unsupported on this GPU; using GLSL ES 1.00 OES fallback: ${e.message}")
            buildProgram(FALLBACK_OES_VERT, FALLBACK_OES_LOG_FRAG)
        }
        lutProgram = buildProgram(vertSrc, loadAssetText("shaders/lut_3d.frag"))
        peakProgram = buildProgram(vertSrc, loadAssetText("shaders/focus_peaking.frag"))
        falseColorProgram = buildProgram(vertSrc, loadAssetText("shaders/false_color.frag"))

        // Create VBO for fullscreen quad
        val vbos = IntArray(1)
        GLES30.glGenBuffers(1, vbos, 0)
        quadVbo = vbos[0]
        val fb: FloatBuffer = ByteBuffer.allocateDirect(FULLSCREEN_QUAD.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(FULLSCREEN_QUAD)
        fb.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            FULLSCREEN_QUAD.size * 4,
            fb,
            GLES30.GL_STATIC_DRAW
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        // Create External OES texture for Camera2 SurfaceTexture
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        cameraOesTexId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraOesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // Create 3D LUT texture object
        GLES30.glGenTextures(1, tex, 0)
        lut3dTexId = tex[0]
        uploadPendingLutIfNeeded()

        recomputeOrientationFboSize()
        recreateIntermediateFbos(fboWidth, fboHeight)
        val (hf, ht) = createFbo(HIST_W, HIST_H)
        histFbo = hf
        histFboTex = ht
    }

    private fun recreateIntermediateFbos(width: Int, height: Int) {
        val fbos = intArrayOf(logFbo, lutFbo, peakFbo).filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = intArrayOf(logFboTex, lutFboTex, peakFboTex).filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)

        val (f1, t1) = createFbo(width, height)
        logFbo = f1; logFboTex = t1

        val (f2, t2) = createFbo(width, height)
        lutFbo = f2; lutFboTex = t2

        val (f3, t3) = createFbo(width, height)
        peakFbo = f3; peakFboTex = t3
    }

    private fun createFbo(width: Int, height: Int): Pair<Int, Int> {
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        val texId = texIds[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fboIds = IntArray(1)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        val fboId = fboIds[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, texId, 0
        )
        val fbStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (fbStatus != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Incomplete FBO ($width x $height): status=0x${Integer.toHexString(fbStatus)}")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return fboId to texId
    }

    private fun uploadPendingLutIfNeeded() {
        val lut = pendingLutRef.getAndSet(null) ?: return
        if (lut3dTexId == 0) return

        val byteBuf = ByteBuffer.allocateDirect(lut.rgbData.size)
        for (i in lut.rgbData.indices) {
            byteBuf.put((lut.rgbData[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
        }
        byteBuf.position(0)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3dTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB8,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGB,
            GLES30.GL_UNSIGNED_BYTE,
            byteBuf
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)

        lutSize = lut.size.toFloat()
        lutDomainMin = lut.domainMin
        lutDomainMax = lut.domainMax
    }

    private fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        if (!makeDisplayCurrent()) return
        try {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(texMatrix)
            updateCombinedTexMatrix()
            val timestampNs = surfaceTexture.timestamp
            uploadPendingLutIfNeeded()

            val cfg = renderConfigRef.get()
            frameCounter++

            // PASS 1: Camera OES (rotated upright) -> Log Gamma Transform FBO
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, logFbo)
            GLES30.glViewport(0, 0, fboWidth, fboHeight)
            GLES30.glUseProgram(logProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraOesTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(logProgram, "uCameraTex"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(logProgram, "uApplyLog"), if (cfg.applyLogShader) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(logProgram, "uShadowLift"), cfg.logShadowLift)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(logProgram, "uHighlightRolloff"), cfg.logHighlightRolloff)
            drawQuad(logProgram, combinedTexMatrix, 1f, 1f)

            // PASS 2: Optional 3D LUT pass into lutFbo (used for Preview monitoring and optional Bake)
            val useLutPass = cfg.lutEnabled && lutSize > 1f
            val previewAfterLutTex = if (useLutPass) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lutFbo)
                GLES30.glViewport(0, 0, fboWidth, fboHeight)
                renderLutPass(logFboTex, enableLut = true, intensity = cfg.lutIntensity, scaleX = 1f, scaleY = 1f)
                lutFboTex
            } else {
                logFboTex
            }

            // PASS 2B: MediaCodec Recording Surface (clean Log unless "Bake LUT" is enabled)
            if (encoderSurface != EGL14.EGL_NO_SURFACE && encoderSurfaceRef?.isValid == true) {
                if (EGL14.eglMakeCurrent(eglDisplay, encoderSurface, encoderSurface, eglContext)) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glViewport(0, 0, encoderWidth, encoderHeight)
                    val recordTex = if (cfg.bakeLutIntoRecording && useLutPass) lutFboTex else logFboTex
                    renderLutPass(recordTex, enableLut = false, intensity = 0f, scaleX = 1f, scaleY = 1f)

                    val sourceNs = if (timestampNs > 0L) timestampNs else System.nanoTime()
                    if (encoderBasePtsNs < 0L) {
                        encoderBasePtsNs = sourceNs
                        lastEncoderPtsNs = -1L
                    }
                    var normalizedPtsNs = (sourceNs - encoderBasePtsNs).coerceAtLeast(0L)
                    if (lastEncoderPtsNs >= 0L && normalizedPtsNs <= lastEncoderPtsNs) {
                        normalizedPtsNs = lastEncoderPtsNs + 1_000_000L
                    }
                    lastEncoderPtsNs = normalizedPtsNs

                    EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, normalizedPtsNs)
                    if (!EGL14.eglSwapBuffers(eglDisplay, encoderSurface)) {
                        Log.w(TAG, "Encoder swapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    }
                }
                if (!makeDisplayCurrent()) return
            }

            // PASS 3: Focus Peaking FBO (monitoring only — never baked into recording)
            val afterPeakTex = if (cfg.focusPeakingEnabled) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, peakFbo)
                GLES30.glViewport(0, 0, fboWidth, fboHeight)
                GLES30.glUseProgram(peakProgram)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, previewAfterLutTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(peakProgram, "uInputTex"), 0)
                GLES30.glUniform2f(
                    GLES30.glGetUniformLocation(peakProgram, "uTexelSize"),
                    1f / fboWidth.toFloat(),
                    1f / fboHeight.toFloat()
                )
                GLES30.glUniform1i(GLES30.glGetUniformLocation(peakProgram, "uEnablePeaking"), 1)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(peakProgram, "uThreshold"), cfg.peakingThreshold)
                GLES30.glUniform3f(
                    GLES30.glGetUniformLocation(peakProgram, "uPeakingColor"),
                    cfg.peakingColor.r,
                    cfg.peakingColor.g,
                    cfg.peakingColor.b
                )
                drawQuad(peakProgram, identityMatrix, 1f, 1f)
                peakFboTex
            } else {
                previewAfterLutTex
            }

            // PASS 4: False Color / Zebras + Anamorphic De-squeeze -> Screen Display Surface
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, previewWidth, previewHeight)
            GLES30.glClearColor(0.039f, 0.039f, 0.047f, 1f) // #0A0A0C Obsidian base
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

            val (scaleX, scaleY) = computeFitScale(
                srcWidth = fboWidth.toFloat() * cfg.anamorphicFactor,
                srcHeight = fboHeight.toFloat(),
                dstWidth = previewWidth.toFloat(),
                dstHeight = previewHeight.toFloat()
            )

            GLES30.glUseProgram(falseColorProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, afterPeakTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(falseColorProgram, "uInputTex"), 0)
            GLES30.glUniform1i(
                GLES30.glGetUniformLocation(falseColorProgram, "uEnableFalseColor"),
                if (cfg.falseColorEnabled) 1 else 0
            )
            GLES30.glUniform1i(
                GLES30.glGetUniformLocation(falseColorProgram, "uEnableZebras"),
                if (cfg.zebrasEnabled) 1 else 0
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(falseColorProgram, "uZebraThreshold"),
                cfg.zebraThresholdIre / 100f
            )
            val elapsedSec = (System.nanoTime() - startTimeNanos) / 1_000_000_000.0f
            GLES30.glUniform1f(GLES30.glGetUniformLocation(falseColorProgram, "uTimeSec"), elapsedSec)
            drawQuad(falseColorProgram, identityMatrix, scaleX, scaleY)

            // PASS 5: Periodic GPU-downsampled Histogram Readback (every 5 frames)
            if (cfg.histogramEnabled && frameCounter % 5L == 0L) {
                computeLiveHistogram(previewAfterLutTex)
            }

            if (!isReleased && displaySurface != EGL14.EGL_NO_SURFACE && outputSurfaceRef?.isValid == true) {
                if (!EGL14.eglSwapBuffers(eglDisplay, displaySurface)) {
                    val err = EGL14.eglGetError()
                    if (err == EGL14.EGL_BAD_SURFACE) {
                        Log.w(TAG, "Display surface invalidated; pausing swaps until recreated")
                        outputSurfaceRef = null
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Frame render error: ${e.message}")
        }
    }

    private fun renderLutPass(
        inputTexId: Int,
        enableLut: Boolean,
        intensity: Float,
        scaleX: Float,
        scaleY: Float
    ) {
        GLES30.glUseProgram(lutProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(lutProgram, "uInputTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3dTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(lutProgram, "uLutTex"), 1)

        GLES30.glUniform1i(GLES30.glGetUniformLocation(lutProgram, "uEnableLut"), if (enableLut) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(lutProgram, "uLutSize"), lutSize)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(lutProgram, "uLutIntensity"), intensity)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(lutProgram, "uDomainMin"), 1, lutDomainMin, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(lutProgram, "uDomainMax"), 1, lutDomainMax, 0)
        drawQuad(lutProgram, identityMatrix, scaleX, scaleY)
    }

    private fun computeLiveHistogram(sourceTexId: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, histFbo)
        GLES30.glViewport(0, 0, HIST_W, HIST_H)
        renderLutPass(sourceTexId, enableLut = false, intensity = 0f, scaleX = 1f, scaleY = 1f)

        histReadBuffer.rewind()
        GLES30.glReadPixels(0, 0, HIST_W, HIST_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histReadBuffer)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        val rBins = FloatArray(64)
        val gBins = FloatArray(64)
        val bBins = FloatArray(64)
        val yBins = FloatArray(64)
        val pixelCount = HIST_W * HIST_H

        histReadBuffer.rewind()
        for (i in 0 until pixelCount) {
            val r = histReadBuffer.get().toInt() and 0xFF
            val g = histReadBuffer.get().toInt() and 0xFF
            val b = histReadBuffer.get().toInt() and 0xFF
            histReadBuffer.get() // alpha

            val y = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
            rBins[r ushr 2] += 1f
            gBins[g ushr 2] += 1f
            bBins[b ushr 2] += 1f
            yBins[y ushr 2] += 1f
        }

        val peak = maxOf(
            rBins.maxOrNull() ?: 1f,
            gBins.maxOrNull() ?: 1f,
            bBins.maxOrNull() ?: 1f,
            yBins.maxOrNull() ?: 1f,
            1f
        )
        for (i in 0 until 64) {
            rBins[i] = (rBins[i] / peak).coerceIn(0f, 1f)
            gBins[i] = (gBins[i] / peak).coerceIn(0f, 1f)
            bBins[i] = (bBins[i] / peak).coerceIn(0f, 1f)
            yBins[i] = (yBins[i] / peak).coerceIn(0f, 1f)
        }
        onHistogramUpdated(HistogramData(rBins, gBins, bBins, yBins))
    }

    private fun computeFitScale(
        srcWidth: Float,
        srcHeight: Float,
        dstWidth: Float,
        dstHeight: Float
    ): Pair<Float, Float> {
        val srcAspect = srcWidth / srcHeight.coerceAtLeast(1f)
        val dstAspect = dstWidth / dstHeight.coerceAtLeast(1f)
        return if (srcAspect > dstAspect) {
            1f to (dstAspect / srcAspect)
        } else {
            (srcAspect / dstAspect) to 1f
        }
    }

    private fun drawQuad(program: Int, matrix: FloatArray, scaleX: Float, scaleY: Float) {
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTexMatrix"), 1, false, matrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uViewportScale"), scaleX, scaleY)

        val posLoc = GLES30.glGetAttribLocation(program, "aPosition").let { if (it >= 0) it else 0 }
        val texLoc = GLES30.glGetAttribLocation(program, "aTexCoord").let { if (it >= 0) it else 1 }

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(texLoc)
        GLES30.glVertexAttribPointer(texLoc, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glDisableVertexAttribArray(texLoc)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun loadAssetText(assetPath: String): String =
        context.assets.open(assetPath).bufferedReader().use { it.readText() }

    private fun buildProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            error("GLSL link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("GLSL compile failed: $log")
        }
        return shader
    }

    private val FALLBACK_OES_VERT = """
        attribute vec2 aPosition;
        attribute vec2 aTexCoord;
        uniform mat4 uTexMatrix;
        uniform vec2 uViewportScale;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = vec4(aPosition * uViewportScale, 0.0, 1.0);
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val FALLBACK_OES_LOG_FRAG = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES uCameraTex;
        uniform int uApplyLog;
        uniform float uShadowLift;
        uniform float uHighlightRolloff;

        vec3 srgbToLinear(vec3 c) {
            vec3 low = c / 12.92;
            vec3 high = pow((c + 0.055) / 1.055, vec3(2.4));
            return mix(low, high, step(vec3(0.04045), c));
        }

        vec3 applyCineLog(vec3 linearRgb, float shadowLift, float rolloff) {
            float knee = mix(0.65, 1.60, clamp(rolloff, 0.0, 1.0));
            vec3 compressed = (linearRgb * (1.0 + linearRgb / (knee * knee))) / (1.0 + linearRgb);
            vec3 logEncoded = 0.247190 * log(max(5.555556 * compressed + 0.052272, vec3(0.0001))) / log(10.0) + 0.385537;
            float luma = dot(logEncoded, vec3(0.2126, 0.7152, 0.0722));
            vec3 desaturated = mix(vec3(luma), logEncoded, 0.78);
            return clamp(desaturated * (1.0 - shadowLift) + shadowLift, 0.0, 1.0);
        }

        void main() {
            vec3 rgb = texture2D(uCameraTex, vTexCoord).rgb;
            if (uApplyLog == 1) {
                rgb = applyCineLog(srgbToLinear(clamp(rgb, 0.0, 1.0)), uShadowLift, uHighlightRolloff);
            }
            gl_FragColor = vec4(rgb, 1.0);
        }
    """.trimIndent()
}
