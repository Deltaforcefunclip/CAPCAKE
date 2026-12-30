package com.kanzz.editor

import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Isolated multi-input EGL compositor prototype.
 *
 * Owns one EGL context and one GL thread. Each video input receives its own
 * external-OES texture/SurfaceTexture/Surface; inputs are drawn one at a time
 * in registry layer order using the same shader program.
 *
 * This class is not wired to MainActivity or production PlayerViews. Callers
 * must detach a decoder from an input Surface before removeInput()/close().
 * Transform matrices are supplied by the caller; this class deliberately does
 * not reproduce CUPCAKE's production transform, crop, or export calculations.
 */
internal class OverlayMultiInputEglRenderer(
    private val registry: OverlayGpuInputRegistry,
    private val onFrameAvailable: (OverlayGpuInputRegistry.Token) -> Unit = {}
) {
    data class InputHandle(
        val token: OverlayGpuInputRegistry.Token,
        val surface: Surface
    )

    data class LayerTransform(
        /** Column-major output-normalized -> source-normalized transform. */
        val outputToSource: FloatArray = IDENTITY_MATRIX.copyOf(),
        /** Source-normalized visible bounds: left, top, right, bottom. */
        val crop: FloatArray = floatArrayOf(0f, 0f, 1f, 1f),
        val opacity: Float = 1f
    ) {
        init {
            require(outputToSource.size == 9 && outputToSource.all { it.isFinite() })
            require(crop.size == 4 && crop.all { it.isFinite() })
            require(crop[0] in 0f..1f && crop[1] in 0f..1f)
            require(crop[2] in 0f..1f && crop[3] in 0f..1f)
            require(crop[0] <= crop[2] && crop[1] <= crop[3])
            require(opacity.isFinite())
        }
    }

    private data class Input(
        val token: OverlayGpuInputRegistry.Token,
        val slot: OverlayGpuInputSlot,
        var textureMatrix: FloatArray = IDENTITY_TEXTURE_MATRIX.copyOf(),
        var transform: LayerTransform = LayerTransform(),
        var hasFrame: Boolean = false
    )

    private val thread = HandlerThread("Cupcake-Overlay-EGL").apply { start() }
    private val handler = Handler(thread.looper)
    private val inputs = LinkedHashMap<OverlayGpuInputRegistry.Token, Input>()
    private val closed = AtomicBoolean(false)

    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var config: android.opengl.EGLConfig? = null
    private var window = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var positionHandle = -1
    private var texCoordHandle = -1
    private var samplerHandle = -1
    private var textureMatrixHandle = -1
    private var outputToSourceHandle = -1
    private var cropHandle = -1
    private var opacityHandle = -1
    private var outputWidth = 1
    private var outputHeight = 1
    private var swapFailureCount = 0L
    private var renderExceptionCount = 0L
    private var frameCallbackExceptionCount = 0L
    @Volatile private var contextLost = false

    /**
     * Creates the EGL window output. Surface ownership remains with the caller;
     * this renderer destroys only its EGLSurface during close/reconfigure.
     */
    fun start(outputSurface: Surface, width: Int, height: Int): Boolean =
        callOnGlThread {
            check(!closed.get()) { "Renderer is closed" }
            check(!contextLost) {
                "EGL context was lost; detach decoder outputs, close this renderer, and create a new instance"
            }
            require(outputSurface.isValid) { "Output Surface is invalid" }
            require(width > 0 && height > 0)
            destroyWindow()
            ensureContext()
            val nativeWindow = EGL14.eglCreateWindowSurface(
                display, config, outputSurface, intArrayOf(EGL14.EGL_NONE), 0
            )
            check(nativeWindow != EGL14.EGL_NO_SURFACE) {
                "EGL window surface creation failed (0x${EGL14.eglGetError().toString(16)})"
            }
            window = nativeWindow
            try {
                outputWidth = width
                outputHeight = height
                makeCurrent()
                if (program == 0) createProgram()
                GLES20.glViewport(0, 0, width, height)
                true
            } catch (failure: Throwable) {
                // Keep the context available for a later start(), but never
                // publish a half-started EGL window as a usable output.
                destroyWindow()
                throw failure
            }
        } ?: false

    /** Must be called after registry.reserve(); returns a decoder-facing Surface. */
    fun createInput(token: OverlayGpuInputRegistry.Token): InputHandle? =
        callOnGlThread {
            if (closed.get() || window == EGL14.EGL_NO_SURFACE ||
                !registry.isCurrent(token) || inputs.containsKey(token)
            ) {
                return@callOnGlThread null
            }
            makeCurrent()
            val generatedTextureIds = IntArray(1)
            var textureId = 0
            var slot: OverlayGpuInputSlot? = null
            try {
                GLES20.glGenTextures(1, generatedTextureIds, 0)
                textureId = generatedTextureIds[0]
                check(textureId != 0) { "OES texture allocation failed" }

                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                GLES20.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
                )
                GLES20.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
                )
                GLES20.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
                )
                GLES20.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
                )

                val createdSlot = OverlayGpuInputSlot(
                    token = token,
                    ownerHandler = handler,
                    oesTextureId = textureId,
                    isCurrent = registry::isCurrent,
                    onFrameAvailable = { currentToken ->
                        val input = inputs[currentToken]
                        if (input != null && registry.isCurrent(currentToken)) {
                            val updatedMatrix = runCatching {
                                input.slot.updateTexImage()
                            }.getOrNull()
                            if (updatedMatrix != null) {
                                input.textureMatrix = updatedMatrix
                                input.hasFrame = true
                                renderSafely()
                                runCatching { onFrameAvailable(currentToken) }
                                    .onSuccess { frameCallbackExceptionCount = 0L }
                                    .onFailure { failure ->
                                        frameCallbackExceptionCount++
                                        if (frameCallbackExceptionCount == 1L ||
                                            frameCallbackExceptionCount % SWAP_FAILURE_LOG_INTERVAL == 0L
                                        ) {
                                            Log.e(
                                                TAG,
                                                "External frame callback failed (consecutive=$frameCallbackExceptionCount)",
                                                failure
                                            )
                                        }
                                    }
                            }
                        }
                    }
                )

                slot = createdSlot
                check(registry.isCurrent(token)) {
                    "Overlay GPU input token became stale during allocation"
                }

                // Publish only after every resource has been created successfully.
                textureIds[token] = textureId
                inputs[token] = Input(token, createdSlot)
                InputHandle(token, createdSlot.decoderSurface)
            } catch (failure: Throwable) {
                inputs.remove(token)
                textureIds.remove(token)
                slot?.let { runCatching { it.release() } }
                if (textureId != 0) {
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
                }
                throw failure
            }
        }

    /** Set a precomputed transform; no CUPCAKE geometry is calculated here. */
    fun updateLayer(token: OverlayGpuInputRegistry.Token, transform: LayerTransform): Boolean =
        callOnGlThread {
            val input = inputs[token] ?: return@callOnGlThread false
            if (!registry.isCurrent(token)) return@callOnGlThread false
            input.transform = transform.copy(
                outputToSource = transform.outputToSource.copyOf(),
                crop = transform.crop.copyOf(),
                opacity = transform.opacity.coerceIn(0f, 1f)
            )
            renderNow()
        } ?: false

    fun updateLayerOrder(token: OverlayGpuInputRegistry.Token, trackIndex: Int, stableOrder: Long): Boolean {
        val updated = registry.updateOrder(token, trackIndex, stableOrder)
        if (updated) postRender()
        return updated
    }

    fun setLayerVisible(token: OverlayGpuInputRegistry.Token, visible: Boolean): Boolean {
        val updated = registry.setVisible(token, visible)
        if (updated) postRender()
        return updated
    }

    /**
     * Call only after Media3/player has detached from the returned Surface.
     * GL texture and SurfaceTexture teardown happen on the owner thread.
     */
    fun removeInput(token: OverlayGpuInputRegistry.Token): Boolean =
        callOnGlThread {
            val input = inputs[token] ?: return@callOnGlThread false
            // Retire the slot even if one release operation reports failure.
            if (registry.isCurrent(token)) registry.retire(token)
            var releaseFailure: Throwable? = null
            try {
                input.slot.release()
            } catch (failure: Throwable) {
                releaseFailure = failure
            } finally {
                val textureId = inputTextureId(input)
                // SurfaceTexture/Surface teardown is still required after context
                // loss, but GLES calls against a lost or non-current context are
                // unsafe. The EGL context destruction path reclaims any texture
                // that cannot be explicitly deleted here.
                val glContextUsable = textureId != 0 && makeCurrentIfPossible()
                if (glContextUsable) {
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
                        .onFailure { if (releaseFailure == null) releaseFailure = it }
                } else if (textureId != 0) {
                    Log.w(
                        TAG,
                        "Skipping OES texture deletion because EGL context is unavailable: ${token.clipId}"
                    )
                }
                inputs.remove(token)
                textureIds.remove(token)
            }
            if (releaseFailure != null) {
                Log.e(TAG, "Overlay input teardown failed after retirement: " + token.clipId, releaseFailure)
                false
            } else {
                renderSafely()
                true
            }
        } ?: false

    fun render(): Boolean = callOnGlThread {
        if (closed.get()) false else renderSafely()
    } ?: false

    /**
     * Caller must detach all decoders first. A timeout leaves the GL thread
     * alive rather than releasing resources concurrently with a running owner.
     */
    fun close(timeoutMs: Long = 2_000L): Boolean {
        if (Looper.myLooper() === thread.looper) {
            check(closed.compareAndSet(false, true)) { "Renderer is already closing" }
            releaseOnOwnerThread()
            thread.quitSafely()
            return true
        }
        if (!closed.compareAndSet(false, true)) return !thread.isAlive
        val completed = CountDownLatch(1)
        val posted = handler.post {
            try {
                releaseOnOwnerThread()
            } finally {
                completed.countDown()
                thread.quitSafely()
            }
        }
        if (!posted) return false
        val done = runCatching { completed.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (done) thread.join(250L)
        return done && !thread.isAlive
    }

    private fun releaseOnOwnerThread() {
        // Once EGL_CONTEXT_LOST is reported, do not issue further GLES deletes
        // against the invalid context. Destroying the EGL context/display below
        // reclaims its GL objects; Android SurfaceTexture/Surface still need
        // their owner-thread release attempts.
        val glContextUsable = !contextLost && makeCurrentIfPossible()
        inputs.values.toList().forEach { input ->
            runCatching { input.slot.release() }
            val id = inputTextureId(input)
            if (glContextUsable && id != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(id), 0) }
            }
        }
        inputs.clear()
        textureIds.clear()
        registry.clear()
        if (glContextUsable && program != 0) runCatching { GLES20.glDeleteProgram(program) }
        program = 0
        destroyWindow()
        if (display != EGL14.EGL_NO_DISPLAY) {
            val unbound = runCatching {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
            }.getOrElse { failure ->
                Log.w(TAG, "EGL unbind threw during renderer teardown", failure)
                false
            }
            if (!unbound) {
                val error = EGL14.eglGetError()
                Log.w(TAG, "EGL unbind failed during renderer teardown: 0x${error.toString(16)}")
            }

            if (context != EGL14.EGL_NO_CONTEXT) {
                val contextDestroyed = runCatching {
                    EGL14.eglDestroyContext(display, context)
                }.getOrElse { failure ->
                    Log.w(TAG, "eglDestroyContext threw during renderer teardown", failure)
                    false
                }
                if (!contextDestroyed) {
                    val error = EGL14.eglGetError()
                    Log.w(TAG, "eglDestroyContext failed during renderer teardown: 0x${error.toString(16)}")
                }
            }

            val displayTerminated = runCatching {
                EGL14.eglTerminate(display)
            }.getOrElse { failure ->
                Log.w(TAG, "eglTerminate threw during renderer teardown", failure)
                false
            }
            if (!displayTerminated) {
                val error = EGL14.eglGetError()
                Log.w(TAG, "eglTerminate failed during renderer teardown: 0x${error.toString(16)}")
            }
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        config = null
    }

    private fun ensureContext() {
        if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT && config != null) {
            return
        }

        // Build EGL state in locals. A failed initialize/config/context step
        // must not leave a half-initialized display that blocks the next start().
        val candidateDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(candidateDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display acquisition failed" }
        var initialized = false
        var candidateContext = EGL14.EGL_NO_CONTEXT
        try {
            val versions = IntArray(2)
            check(EGL14.eglInitialize(candidateDisplay, versions, 0, versions, 1)) {
                "EGL initialization failed (0x${EGL14.eglGetError().toString(16)})"
            }
            initialized = true
            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(candidateDisplay, attributes, 0, configs, 0, 1, count, 0)) {
                "EGL config selection failed"
            }
            val candidateConfig = configs[0]
            check(count[0] > 0 && candidateConfig != null) { "No compatible EGLConfig" }
            candidateContext = EGL14.eglCreateContext(
                candidateDisplay, candidateConfig, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            check(candidateContext != EGL14.EGL_NO_CONTEXT) {
                "EGL context creation failed (0x${EGL14.eglGetError().toString(16)})"
            }

            display = candidateDisplay
            config = candidateConfig
            context = candidateContext
        } catch (failure: Throwable) {
            if (candidateContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(candidateDisplay, candidateContext) }
            }
            if (initialized) runCatching { EGL14.eglTerminate(candidateDisplay) }
            throw failure
        }
    }

    private fun makeCurrent() {
        if (contextLost) {
            error("EGL context is already marked lost")
        }
        if (!EGL14.eglMakeCurrent(display, window, window, context)) {
            val error = EGL14.eglGetError()
            if (error == EGL14.EGL_CONTEXT_LOST) {
                contextLost = true
                Log.e(TAG, "EGL context lost; renderer requires coordinated shutdown")
            }
            error("eglMakeCurrent failed (0x${error.toString(16)})")
        }
    }

    private fun makeCurrentIfPossible(): Boolean {
        if (contextLost || display == EGL14.EGL_NO_DISPLAY ||
            context == EGL14.EGL_NO_CONTEXT || window == EGL14.EGL_NO_SURFACE
        ) return false
        return runCatching { makeCurrent(); true }.getOrElse { false }
    }

    /**
     * Destroys only the EGL window wrapper. The Android Surface remains owned
     * by its caller. Cleanup is best-effort because this method is also used
     * while recovering from an already-lost EGL surface/context.
     */
    private fun destroyWindow() {
        if (display == EGL14.EGL_NO_DISPLAY || window == EGL14.EGL_NO_SURFACE) {
            window = EGL14.EGL_NO_SURFACE
            return
        }

        val oldWindow = window
        val unbound = runCatching {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
        }.getOrElse { failure ->
            Log.w(TAG, "Unable to unbind EGL before window destruction", failure)
            false
        }
        if (!unbound) {
            val error = EGL14.eglGetError()
            Log.w(TAG, "eglMakeCurrent(unbind) failed: 0x${error.toString(16)}")
        }

        val destroyed = runCatching {
            EGL14.eglDestroySurface(display, oldWindow)
        }.getOrElse { failure ->
            Log.w(TAG, "eglDestroySurface threw during window cleanup", failure)
            false
        }
        if (!destroyed) {
            val error = EGL14.eglGetError()
            // EGL_BAD_SURFACE / EGL_CONTEXT_LOST can occur during teardown.
            // The handle is still retired locally; a later start() creates a
            // fresh window surface instead of reusing a potentially stale one.
            Log.w(TAG, "eglDestroySurface failed: 0x${error.toString(16)}")
        }
        window = EGL14.EGL_NO_SURFACE
    }

    private fun createProgram() {
        val vertex = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """.trimIndent()
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform mat4 uTextureMatrix;
            uniform mat3 uOutputToSource;
            uniform vec4 uCrop;
            uniform float uOpacity;
            varying vec2 vTexCoord;
            void main() {
                vec3 mapped = uOutputToSource * vec3(vTexCoord, 1.0);
                vec2 uv = mapped.xy / max(abs(mapped.z), 0.00001);
                if (uv.x < uCrop.x || uv.y < uCrop.y ||
                    uv.x > uCrop.z || uv.y > uCrop.w ||
                    uv.x < 0.0 || uv.y < 0.0 || uv.x > 1.0 || uv.y > 1.0) {
                    gl_FragColor = vec4(0.0);
                    return;
                }
                vec2 texUv = (uTextureMatrix * vec4(uv, 0.0, 1.0)).xy;
                vec4 color = texture2D(sTexture, texUv);
                float alpha = color.a * uOpacity;
                // GL_ONE / GL_ONE_MINUS_SRC_ALPHA requires premultiplied RGB.
                // Include source alpha so Chroma Key transparency blends correctly.
                gl_FragColor = vec4(color.rgb * alpha, alpha);
            }
        """.trimIndent()

        var vertexShader = 0
        var fragmentShader = 0
        var candidateProgram = 0
        try {
            vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertex)
            fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragment)
            candidateProgram = GLES20.glCreateProgram()
            check(candidateProgram != 0) { "Overlay compositor program allocation failed" }
            GLES20.glAttachShader(candidateProgram, vertexShader)
            GLES20.glAttachShader(candidateProgram, fragmentShader)
            GLES20.glLinkProgram(candidateProgram)
            val status = IntArray(1)
            GLES20.glGetProgramiv(candidateProgram, GLES20.GL_LINK_STATUS, status, 0)
            val log = GLES20.glGetProgramInfoLog(candidateProgram)
            check(status[0] != 0) { "Overlay compositor shader link failed: $log" }

            // Publish only a fully linked program.
            program = candidateProgram
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
            samplerHandle = GLES20.glGetUniformLocation(program, "sTexture")
            textureMatrixHandle = GLES20.glGetUniformLocation(program, "uTextureMatrix")
            outputToSourceHandle = GLES20.glGetUniformLocation(program, "uOutputToSource")
            cropHandle = GLES20.glGetUniformLocation(program, "uCrop")
            opacityHandle = GLES20.glGetUniformLocation(program, "uOpacity")
            check(positionHandle >= 0 && texCoordHandle >= 0 && samplerHandle >= 0 &&
                textureMatrixHandle >= 0 && outputToSourceHandle >= 0 &&
                cropHandle >= 0 && opacityHandle >= 0
            ) { "Overlay compositor shader handles are incomplete" }
        } catch (failure: Throwable) {
            if (candidateProgram != 0) runCatching { GLES20.glDeleteProgram(candidateProgram) }
            program = 0
            positionHandle = -1
            texCoordHandle = -1
            samplerHandle = -1
            textureMatrixHandle = -1
            outputToSourceHandle = -1
            cropHandle = -1
            opacityHandle = -1
            throw failure
        } finally {
            if (vertexShader != 0) runCatching { GLES20.glDeleteShader(vertexShader) }
            if (fragmentShader != 0) runCatching { GLES20.glDeleteShader(fragmentShader) }
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "Shader allocation failed" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Overlay compositor shader compile failed: $log")
        }
        return shader
    }

    private fun renderNow(): Boolean {
        if (window == EGL14.EGL_NO_SURFACE || program == 0) return false
        makeCurrent()
        GLES20.glViewport(0, 0, max(1, outputWidth), max(1, outputHeight))
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(program)

        val vertices = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )
        val buffer = java.nio.ByteBuffer.allocateDirect(vertices.size * 4)
            .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        buffer.put(vertices).position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 16, buffer)
        buffer.position(2)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 16, buffer)

        registry.orderedSnapshot().forEach { layer ->
            val input = inputs[layer.token] ?: return@forEach
            if (!registry.isCurrent(input.token) || !input.hasFrame) return@forEach
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.slotTextureId())
            GLES20.glUniform1i(samplerHandle, 0)
            GLES20.glUniformMatrix4fv(textureMatrixHandle, 1, false, input.textureMatrix, 0)
            GLES20.glUniformMatrix3fv(outputToSourceHandle, 1, false, input.transform.outputToSource, 0)
            val crop = input.transform.crop
            GLES20.glUniform4f(cropHandle, crop[0], crop[1], crop[2], crop[3])
            GLES20.glUniform1f(opacityHandle, input.transform.opacity)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
        val swapped = EGL14.eglSwapBuffers(display, window)
        if (!swapped) {
            // Surface loss/context errors must be observable. Do not silently
            // treat a failed presentation as a successful rendered frame, and
            // do not attempt unsafe automatic EGL teardown from this draw path.
            swapFailureCount++
            if (swapFailureCount == 1L || swapFailureCount % SWAP_FAILURE_LOG_INTERVAL == 0L) {
                val error = EGL14.eglGetError()
                Log.e(
                    TAG,
                    "eglSwapBuffers failed (consecutive=$swapFailureCount, eglError=0x${error.toString(16)})"
                )
            }
        } else {
            swapFailureCount = 0L
            renderExceptionCount = 0L
        }
        return swapped
    }

    /**
     * Frame callbacks are asynchronous and must never be allowed to terminate
     * the EGL owner thread. A transient/bad output surface is reported and the
     * next frame may retry; this is containment, not context-loss recovery.
     */
    private fun renderSafely(): Boolean {
        if (window == EGL14.EGL_NO_SURFACE || program == 0) return false
        return try {
            renderNow()
        } catch (failure: Throwable) {
            renderExceptionCount++
            if (renderExceptionCount == 1L || renderExceptionCount % SWAP_FAILURE_LOG_INTERVAL == 0L) {
                Log.e(TAG, "EGL render failed (consecutive=$renderExceptionCount)", failure)
            }
            false
        }
    }

    private fun postRender() {
        handler.post { if (!closed.get()) renderSafely() }
    }

    private fun <T> callOnGlThread(block: () -> T): T? {
        if (Looper.myLooper() === thread.looper) return block()
        if (closed.get()) return null
        val task = java.util.concurrent.FutureTask(block)
        if (!handler.post(task)) return null
        // Do not time out after posting a resource operation: the GL task may
        // still execute and allocate/release resources after the caller has
        // already treated the operation as failed. Wait for its actual result.
        return task.get()
    }

    // SurfaceTexture does not expose its GL texture name. Keep it alongside each slot.
    private fun inputTextureId(input: Input): Int = textureIds[input.token] ?: 0
    private val textureIds = HashMap<OverlayGpuInputRegistry.Token, Int>()

    private fun Input.slotTextureId(): Int = textureIds[token] ?: 0

    companion object {
        private const val TAG = "OverlayMultiInputEgl"
        private const val SWAP_FAILURE_LOG_INTERVAL = 60L

        private val IDENTITY_MATRIX = floatArrayOf(
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f
        )
        private val IDENTITY_TEXTURE_MATRIX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
    }
}
