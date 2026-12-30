package com.kanzz.editor

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.AttributeSet
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Experimental single-source Overlay compositor.
 *
 * ExoPlayer/Media3 remains responsible for decoding and its video effects.
 * Its output is attached to [setOnInputSurfaceReadyListener]. This TextureView
 * owns only the final transparent composition pass, avoiding SurfaceView Z-order.
 *
 * This class is deliberately standalone: production Overlay sessions continue
 * using PlayerView until lifecycle, alpha and device rendering are verified.
 */
internal class OverlayGpuPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs), TextureView.SurfaceTextureListener {

    data class Input(val surface: Surface, val generation: Long)

    private val mainHandler = Handler(context.mainLooper)
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    @Volatile private var retiringThread: HandlerThread? = null
    private var outputSurfaceTexture: SurfaceTexture? = null
    private var inputTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: android.opengl.EGLConfig? = null
    private var eglWindow = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var oesTexture = 0
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var samplerHandle = 0
    private var matrixHandle = 0
    private var opacityHandle = 0
    private var transform0Handle = 0
    private var transform1Handle = 0
    private var cropHandle = 0
    private var inputMatrix = FloatArray(16).apply {
        this[0] = 1f
        this[5] = 1f
        this[10] = 1f
        this[15] = 1f
    }
    private val framePending = AtomicBoolean(false)
    private val drawScheduled = AtomicBoolean(false)
    @Volatile private var generation = 0L
    @Volatile private var sourceWidth = 16
    @Volatile private var sourceHeight = 9
    @Volatile private var opacity = 1f
    @Volatile private var scale = 1f
    @Volatile private var rotationDegrees = 0f
    @Volatile private var translateX = 0f
    @Volatile private var translateY = 0f
    @Volatile private var cropLeft = 0f
    @Volatile private var cropTop = 0f
    @Volatile private var cropRight = 0f
    @Volatile private var cropBottom = 0f
    @Volatile private var inputListener: ((Input?) -> Unit)? = null

    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 1f,
                 1f, -1f, 1f, 1f,
                -1f,  1f, 0f, 0f,
                 1f,  1f, 1f, 0f
            ))
            position(0)
        }

    init {
        isOpaque = false
        surfaceTextureListener = this
        setWillNotDraw(false)
    }

    /** Listener must detach any player output synchronously when it receives null. */
    fun setOnInputSurfaceReadyListener(listener: ((Input?) -> Unit)?) {
        inputListener = listener
        val current = inputSurface
        if (listener != null && current != null) {
            val token = generation
            mainHandler.post {
                if (inputListener === listener && inputSurface === current) {
                    listener(Input(current, token))
                }
            }
        }
    }

    fun setSourceSize(width: Int, height: Int) {
        sourceWidth = width.coerceAtLeast(1)
        sourceHeight = height.coerceAtLeast(1)
        requestFrame()
    }

    fun setLayerTransform(
        opacity: Float,
        scale: Float,
        rotationDegrees: Float,
        translationXPx: Float,
        translationYPx: Float,
        cropLeft: Float = 0f,
        cropTop: Float = 0f,
        cropRight: Float = 0f,
        cropBottom: Float = 0f
    ) {
        this.opacity = opacity.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        this.scale = scale.takeIf { it.isFinite() }?.coerceIn(0.05f, 8f) ?: 1f
        this.rotationDegrees = rotationDegrees.takeIf { it.isFinite() } ?: 0f
        translateX = translationXPx.takeIf { it.isFinite() } ?: 0f
        translateY = translationYPx.takeIf { it.isFinite() } ?: 0f
        val left = cropLeft.takeIf { it.isFinite() }?.coerceIn(0f, 0.97f) ?: 0f
        val top = cropTop.takeIf { it.isFinite() }?.coerceIn(0f, 0.97f) ?: 0f
        val right = cropRight.takeIf { it.isFinite() }?.coerceIn(0f, 0.97f) ?: 0f
        val bottom = cropBottom.takeIf { it.isFinite() }?.coerceIn(0f, 0.97f) ?: 0f
        this.cropLeft = left.coerceAtMost(0.97f - right)
        this.cropTop = top.coerceAtMost(0.97f - bottom)
        this.cropRight = right.coerceAtMost(0.97f - this.cropLeft)
        this.cropBottom = bottom.coerceAtMost(0.97f - this.cropTop)
        requestFrame()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        outputSurfaceTexture = surface
        startRenderer(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        renderHandler?.post {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglWindow != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, eglWindow, eglWindow, eglContext)
                GLES20.glViewport(0, 0, width, height)
                drawFrame()
            }
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        outputSurfaceTexture = null
        if (stopRenderer()) return true

        // TextureView must not release its SurfaceTexture while EGL still owns it.
        // Returning false transfers release responsibility to this view.
        val retiring = retiringThread
        Thread({
            runCatching { retiring?.join() }
            runCatching { surface.release() }
            if (retiringThread === retiring) retiringThread = null
        }, "OverlayGpuSurfaceRelease").start()
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun startRenderer(output: SurfaceTexture, width: Int, height: Int) {
        if (!stopRenderer()) {
            val retiring = retiringThread
            Thread({
                runCatching { retiring?.join() }
                mainHandler.post {
                    if (outputSurfaceTexture === output) startRenderer(output, width, height)
                }
            }, "OverlayGpuRendererRestart").start()
            return
        }
        val thread = HandlerThread("OverlayGpuPreviewGL").apply { start() }
        renderThread = thread
        val handler = Handler(thread.looper)
        renderHandler = handler
        handler.post {
            try {
                createEgl(output, width, height)
                createInput()
                drawFrame()
            } catch (_: Throwable) {
                // Initialization can fail before the first input Surface is published.
                // Release partial EGL state on its owner thread and stop the otherwise
                // idle HandlerThread; stopRenderer() can still join and clear its refs.
                runCatching { releaseGl() }
                thread.quitSafely()
            }
        }
    }

    private fun createEgl(output: SurfaceTexture, width: Int, height: Int) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Overlay EGL display unavailable" }
        val versions = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) { "Overlay EGL init failed" }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "Overlay EGL RGBA config unavailable"
        }
        val config = configs[0] ?: error("Overlay EGL config missing")
        eglConfig = config
        val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttributes, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Overlay EGL context creation failed" }
        eglWindow = EGL14.eglCreateWindowSurface(
            eglDisplay, config, output,
            intArrayOf(EGL14.EGL_NONE), 0
        )
        check(eglWindow != EGL14.EGL_NO_SURFACE) { "Overlay EGL window creation failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, eglWindow, eglWindow, eglContext)) {
            "Overlay EGL make-current failed"
        }
        GLES20.glViewport(0, 0, max(1, width), max(1, height))
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        samplerHandle = GLES20.glGetUniformLocation(program, "sTexture")
        matrixHandle = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        opacityHandle = GLES20.glGetUniformLocation(program, "uOpacity")
        transform0Handle = GLES20.glGetUniformLocation(program, "uTransform0")
        transform1Handle = GLES20.glGetUniformLocation(program, "uTransform1")
        cropHandle = GLES20.glGetUniformLocation(program, "uCrop")
    }

    private fun createInput() {
        framePending.set(false)
        drawScheduled.set(false)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        oesTexture = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val texture = SurfaceTexture(oesTexture)
        inputTexture = texture
        generation += 1L
        val token = generation
        texture.setOnFrameAvailableListener({
            // Ignore callbacks from a retired producer after a renderer restart.
            // Otherwise an old SurfaceTexture could schedule updateTexImage() on
            // the new GL context and consume the wrong input texture.
            if (generation == token && inputTexture === texture) {
                framePending.set(true)
                requestFrame()
            }
        }, renderHandler)
        val surface = Surface(texture)
        inputSurface = surface
        mainHandler.post {
            val listener = inputListener
            if (listener != null && generation == token && inputSurface === surface) {
                listener(Input(surface, token))
            }
        }
    }

    private fun requestFrame() {
        val handler = renderHandler ?: return
        // Coalesce rapid scrub/transform updates; only the newest state needs drawing.
        if (!drawScheduled.compareAndSet(false, true)) return
        val posted = handler.post {
            drawScheduled.set(false)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglWindow == EGL14.EGL_NO_SURFACE) return@post
            if (framePending.getAndSet(false)) {
                try {
                    inputTexture?.updateTexImage()
                    inputTexture?.getTransformMatrix(inputMatrix)
                } catch (_: RuntimeException) {
                    return@post
                }
            }
            drawFrame()
        }
        if (!posted) drawScheduled.set(false)
    }

    private fun drawFrame() {
        if (program == 0 || eglDisplay == EGL14.EGL_NO_DISPLAY) return
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        vertices.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 16, vertices)
        vertices.position(2)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 16, vertices)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniform1i(samplerHandle, 0)
        GLES20.glUniformMatrix4fv(matrixHandle, 1, false, inputMatrix, 0)
        GLES20.glUniform1f(opacityHandle, opacity)
        val viewW = width.coerceAtLeast(1).toFloat()
        val viewH = height.coerceAtLeast(1).toFloat()
        val radians = Math.toRadians(rotationDegrees.toDouble()).toFloat()
        val c = kotlin.math.cos(radians)
        val s = kotlin.math.sin(radians)
        val fitScaleX = minOf(1f, (sourceWidth.toFloat() / sourceHeight) / (viewW / viewH))
        val fitScaleY = minOf(1f, (viewW / viewH) / (sourceWidth.toFloat() / sourceHeight))
        val cropL = cropLeft
        val cropT = cropTop
        val cropR = cropRight
        val cropB = cropBottom
        // PlayerView rotates in pixel space around the fitted view center.
        // Convert that rotation to normalized canvas coordinates so non-square
        // preview canvases do not distort the angle or the rotated layer bounds.
        // The shader applies the inverse matrix to sample the source frame.
        val canvasAspect = viewW / viewH
        val a = scale * c * fitScaleX
        val b = -scale * s * fitScaleY / canvasAspect
        val transformedC = scale * s * fitScaleX * canvasAspect
        val d = scale * c * fitScaleY
        val tx = translateX * 2f / viewW
        val ty = translateY * -2f / viewH
        GLES20.glUniform4f(transform0Handle, a, b, tx, ty)
        GLES20.glUniform4f(transform1Handle, transformedC, d, 0f, 0f)
        GLES20.glUniform4f(cropHandle, cropL, cropT, 1f - cropR, 1f - cropB)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
        EGL14.eglSwapBuffers(eglDisplay, eglWindow)
    }

    /**
     * Stops the GL owner before releasing its input Surface/SurfaceTexture.
     * All GL objects and the producer Surface are released on the render thread,
     * preventing ExoPlayer or a late GL task from touching a half-destroyed input.
     */
    private fun stopRenderer(): Boolean {
        val handler = renderHandler
        val thread = renderThread
        val surface = inputSurface
        // Give the owner a synchronous chance to detach Media3 before its Surface is released.
        runCatching { inputListener?.invoke(null) }
        renderHandler = null
        renderThread = null
        generation += 1L
        framePending.set(false)
        drawScheduled.set(false)

        if (handler == null || thread == null) {
            val retiring = retiringThread
            if (retiring != null && retiring.isAlive) {
                val stopped = runCatching {
                    retiring.join(1_500L)
                    !retiring.isAlive
                }.getOrDefault(false)
                if (!stopped) return false
            }
            retiringThread = null
            runCatching { surface?.release() }
            inputSurface = null
            runCatching { inputTexture?.release() }
            inputTexture = null
            return true
        }

        retiringThread = thread
        val released = CountDownLatch(1)
        val posted = handler.post {
            try {
                releaseGl()
                if (inputSurface === surface) inputSurface = null
                released.countDown()
            } catch (_: Throwable) {
                runCatching { surface?.release() }
                runCatching { inputTexture?.release() }
                if (inputSurface === surface) inputSurface = null
                inputTexture = null
                released.countDown()
            }
        }
        thread.quitSafely()

        if (!posted) {
            // The looper has already stopped accepting work; do not race a live GL owner.
            val stopped = runCatching {
                thread.join(1_500L)
                !thread.isAlive
            }.getOrDefault(false)
            if (stopped) {
                retiringThread = null
                runCatching { surface?.release() }
                if (inputSurface === surface) inputSurface = null
                runCatching { inputTexture?.release() }
                inputTexture = null
            }
            return stopped
        }

        val completed = runCatching { released.await(1_500L, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!completed) {
            // Give EGL teardown a final short window; never release its input concurrently.
            runCatching { thread.join(500L) }
        }
        val stopped = completed || !thread.isAlive
        if (stopped) retiringThread = null
        return stopped
    }

    private fun releaseGl() {
        // Teardown is best-effort per resource: one failed GL/EGL call must not
        // prevent the remaining handles from being released on the owner thread.
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { inputTexture?.release() }
        inputTexture = null
        if (oesTexture != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexture), 0) }
            oesTexture = 0
        }
        if (program != 0) {
            runCatching { GLES20.glDeleteProgram(program) }
            program = 0
        }
        val display = eglDisplay
        if (display != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
            }
            if (eglWindow != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(display, eglWindow) }
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(display, eglContext) }
            }
            runCatching { EGL14.eglTerminate(display) }
        }
        eglWindow = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglConfig = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun createProgram(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            check(shader != 0) { "Overlay GL shader allocation failed" }
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val message = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                error(message.ifBlank { "Overlay GL shader compilation failed" })
            }
            return shader
        }

        var vertexShader = 0
        var fragmentShader = 0
        var linkedProgram = 0
        try {
            vertexShader = compile(GLES20.GL_VERTEX_SHADER, vertex)
            fragmentShader = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
            linkedProgram = GLES20.glCreateProgram()
            check(linkedProgram != 0) { "Overlay GL program allocation failed" }
            GLES20.glAttachShader(linkedProgram, vertexShader)
            GLES20.glAttachShader(linkedProgram, fragmentShader)
            GLES20.glLinkProgram(linkedProgram)
            val status = IntArray(1)
            GLES20.glGetProgramiv(linkedProgram, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) {
                GLES20.glGetProgramInfoLog(linkedProgram).ifBlank { "Overlay GL program link failed" }
            }
            return linkedProgram.also { linkedProgram = 0 }
        } finally {
            if (vertexShader != 0) GLES20.glDeleteShader(vertexShader)
            if (fragmentShader != 0) GLES20.glDeleteShader(fragmentShader)
            if (linkedProgram != 0) GLES20.glDeleteProgram(linkedProgram)
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() { gl_Position = vec4(aPosition, 0.0, 1.0); vTexCoord = aTexCoord; }
        """
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform mat4 uTextureMatrix;
            uniform float uOpacity;
            uniform vec4 uTransform0;
            uniform vec4 uTransform1;
            uniform vec4 uCrop;
            varying vec2 vTexCoord;
            void main() {
                vec2 outputPoint = vTexCoord * 2.0 - 1.0;
                vec2 delta = outputPoint - uTransform0.zw;
                float a = uTransform0.x;
                float b = uTransform0.y;
                float c = uTransform1.x;
                float d = uTransform1.y;
                float determinant = a * d - b * c;
                if (abs(determinant) < 0.00001) {
                    gl_FragColor = vec4(0.0);
                    return;
                }
                vec2 sourcePoint = vec2(
                    (d * delta.x - b * delta.y) / determinant,
                    (-c * delta.x + a * delta.y) / determinant
                );
                if (any(greaterThan(abs(sourcePoint), vec2(1.0)))) {
                    gl_FragColor = vec4(0.0);
                    return;
                }
                vec2 sourceUv = (sourcePoint + 1.0) * 0.5;
                // Match PlayerView.clipBounds: crop hides pixels outside the
                // selected rectangle without stretching the remaining image.
                if (sourceUv.x < uCrop.x || sourceUv.y < uCrop.y ||
                    sourceUv.x > uCrop.z || sourceUv.y > uCrop.w) {
                    gl_FragColor = vec4(0.0);
                    return;
                }
                vec4 color = texture2D(sTexture, (uTextureMatrix * vec4(sourceUv, 0.0, 1.0)).xy);
                float outAlpha = color.a * uOpacity;
                // Output uses premultiplied alpha for GL_ONE blending.
                gl_FragColor = vec4(color.rgb * uOpacity, outAlpha);
            }
        """
    }
}
