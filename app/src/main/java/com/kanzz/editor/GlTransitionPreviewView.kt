package com.kanzz.editor

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.VideoSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max

/**
 * Two-input GL transition preview surface.
 *
 * Each source is decoded independently by an ExoPlayer connected to one of the
 * returned Surface instances. This view only owns the GL composition stage; it
 * does not create players, seek media, or alter the production export pipeline.
 *
 * Both inputs are fitted (never stretched) into the view and blended on the GPU.
 * Source surfaces are recreated when Android recreates the EGL context, so the
 * owner must reconnect its players from [setOnSurfacesReadyListener].
 */
class GlTransitionPreviewView(context: Context) : GLSurfaceView(context), GLSurfaceView.Renderer {

    data class SourceSurfaces(
        val outgoing: Surface,
        val incoming: Surface
    )

    /** Per-source display transform. Translation is expressed in preview pixels. */
    data class SourceTransform(
        val scale: Float = 1f,
        val rotationDegrees: Float = 0f,
        val translationXPx: Float = 0f,
        val translationYPx: Float = 0f
    )

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            ))
            position(0)
        }

    @Volatile private var progress = 0f
    @Volatile private var transitionType = 0
    @Volatile private var outgoingAspect = 16f / 9f
    @Volatile private var incomingAspect = 16f / 9f
    @Volatile private var outputAspect = 16f / 9f
    @Volatile private var outgoingTransform = SourceTransform()
    @Volatile private var incomingTransform = SourceTransform()
    @Volatile private var surfacesListener: ((SourceSurfaces) -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var program = 0
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var outgoingSampler = 0
    private var incomingSampler = 0
    private var progressHandle = 0
    private var transitionTypeHandle = 0
    private var outgoingAspectHandle = 0
    private var incomingAspectHandle = 0
    private var outputAspectHandle = 0
    private var outgoingTransformHandle = 0
    private var incomingTransformHandle = 0
    private var outgoingMatrixHandle = 0
    private var incomingMatrixHandle = 0
    private val outgoingMatrix = FloatArray(16)
    private val incomingMatrix = FloatArray(16)
    private var outgoingTexture = 0
    private var incomingTexture = 0
    private var outgoingTextureSurface: SurfaceTexture? = null
    private var incomingTextureSurface: SurfaceTexture? = null
    private var outgoingSurface: Surface? = null
    private var incomingSurface: Surface? = null

    init {
        setEGLContextClientVersion(2)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = false
    }

    fun setOnSurfacesReadyListener(listener: ((SourceSurfaces) -> Unit)?) {
        surfacesListener = listener
        queueEvent {
            val out = outgoingSurface
            val into = incomingSurface
            if (out != null && into != null) dispatchSurfacesReady(listener, SourceSurfaces(out, into))
        }
    }

    /** Selects a preview shader implemented by this renderer. Unknown catalog
     * entries deliberately use the safe crossfade fallback until ported. */
    fun setGlTransitionName(name: String?) {
        transitionType = GlTransitionPreviewMode.fromName(name)
        requestRender()
    }

    fun setTransitionProgress(value: Float) {
        progress = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        requestRender()
    }

    fun setSourceVideoSizes(outgoing: VideoSize, incoming: VideoSize) {
        outgoingAspect = aspectOf(outgoing)
        incomingAspect = aspectOf(incoming)
        requestRender()
    }

    /**
     * Applies independent transforms to the two decoded sources. The caller
     * supplies pixel translations in this view's coordinate space; conversion
     * to normalized GL coordinates happens on the render thread.
     */
    fun setSourceTransforms(outgoing: SourceTransform, incoming: SourceTransform) {
        outgoingTransform = outgoing.sanitized()
        incomingTransform = incoming.sanitized()
        requestRender()
    }

    private fun SourceTransform.sanitized() = SourceTransform(
        scale = scale.takeIf { it.isFinite() }?.coerceIn(0.05f, 10f) ?: 1f,
        rotationDegrees = rotationDegrees.takeIf { it.isFinite() } ?: 0f,
        translationXPx = translationXPx.takeIf { it.isFinite() } ?: 0f,
        translationYPx = translationYPx.takeIf { it.isFinite() } ?: 0f
    )

    private fun aspectOf(size: VideoSize): Float {
        val width = size.width.coerceAtLeast(1)
        val height = size.height.coerceAtLeast(1)
        val ratio = size.pixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
        return (width.toFloat() * ratio / height.toFloat()).coerceAtLeast(0.01f)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        releaseInputSurfaces()
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        outgoingSampler = GLES20.glGetUniformLocation(program, "sOutgoing")
        incomingSampler = GLES20.glGetUniformLocation(program, "sIncoming")
        progressHandle = GLES20.glGetUniformLocation(program, "uProgress")
        transitionTypeHandle = GLES20.glGetUniformLocation(program, "uTransitionType")
        outgoingAspectHandle = GLES20.glGetUniformLocation(program, "uOutgoingAspect")
        incomingAspectHandle = GLES20.glGetUniformLocation(program, "uIncomingAspect")
        outputAspectHandle = GLES20.glGetUniformLocation(program, "uOutputAspect")
        outgoingTransformHandle = GLES20.glGetUniformLocation(program, "uOutgoingTransform")
        incomingTransformHandle = GLES20.glGetUniformLocation(program, "uIncomingTransform")
        outgoingMatrixHandle = GLES20.glGetUniformLocation(program, "uOutgoingMatrix")
        incomingMatrixHandle = GLES20.glGetUniformLocation(program, "uIncomingMatrix")

        outgoingTexture = createExternalTexture()
        incomingTexture = createExternalTexture()
        outgoingTextureSurface = SurfaceTexture(outgoingTexture).apply {
            setOnFrameAvailableListener { requestRender() }
        }
        incomingTextureSurface = SurfaceTexture(incomingTexture).apply {
            setOnFrameAvailableListener { requestRender() }
        }
        outgoingSurface = Surface(outgoingTextureSurface)
        incomingSurface = Surface(incomingTextureSurface)
        dispatchSurfacesReady(
            surfacesListener,
            SourceSurfaces(outgoingSurface!!, incomingSurface!!)
        )
        GLES20.glClearColor(0f, 0f, 0f, 1f)
    }

    /**
     * ExoPlayer instances are owned by the Activity and must only be touched on
     * their application thread. SurfaceTexture callbacks originate on the GL
     * thread, therefore surface hand-off is always marshalled to the main thread.
     */
    private fun dispatchSurfacesReady(
        listener: ((SourceSurfaces) -> Unit)?,
        surfaces: SourceSurfaces
    ) {
        if (listener == null) return
        mainHandler.post {
            if (surfacesListener === listener &&
                outgoingSurface === surfaces.outgoing &&
                incomingSurface === surfaces.incoming
            ) {
                listener.invoke(surfaces)
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        outputAspect = width.toFloat() / max(1, height).toFloat()
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val outTexture = outgoingTextureSurface ?: return
        val inTexture = incomingTextureSurface ?: return
        try {
            outTexture.updateTexImage()
            outTexture.getTransformMatrix(outgoingMatrix)
        } catch (_: RuntimeException) {
            return
        }
        try {
            inTexture.updateTexImage()
            inTexture.getTransformMatrix(incomingMatrix)
        } catch (_: RuntimeException) {
            return
        }

        GLES20.glUseProgram(program)
        quad.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, outgoingTexture)
        GLES20.glUniform1i(outgoingSampler, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, incomingTexture)
        GLES20.glUniform1i(incomingSampler, 1)

        GLES20.glUniform1f(progressHandle, progress)
        GLES20.glUniform1i(transitionTypeHandle, transitionType)
        GLES20.glUniform1f(outgoingAspectHandle, outgoingAspect)
        GLES20.glUniform1f(incomingAspectHandle, incomingAspect)
        GLES20.glUniform1f(outputAspectHandle, outputAspect)
        val outTransform = outgoingTransform
        val inTransform = incomingTransform
        GLES20.glUniform4f(
            outgoingTransformHandle,
            outTransform.scale,
            Math.toRadians(outTransform.rotationDegrees.toDouble()).toFloat(),
            outTransform.translationXPx / width.coerceAtLeast(1).toFloat(),
            outTransform.translationYPx / height.coerceAtLeast(1).toFloat()
        )
        GLES20.glUniform4f(
            incomingTransformHandle,
            inTransform.scale,
            Math.toRadians(inTransform.rotationDegrees.toDouble()).toFloat(),
            inTransform.translationXPx / width.coerceAtLeast(1).toFloat(),
            inTransform.translationYPx / height.coerceAtLeast(1).toFloat()
        )
        GLES20.glUniformMatrix4fv(outgoingMatrixHandle, 1, false, outgoingMatrix, 0)
        GLES20.glUniformMatrix4fv(incomingMatrixHandle, 1, false, incomingMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
    }

    fun release() {
        queueEvent {
            releaseInputSurfaces()
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
        }
    }

    private fun releaseInputSurfaces() {
        runCatching { outgoingSurface?.release() }
        runCatching { incomingSurface?.release() }
        runCatching { outgoingTextureSurface?.release() }
        runCatching { incomingTextureSurface?.release() }
        outgoingSurface = null
        incomingSurface = null
        outgoingTextureSurface = null
        incomingTextureSurface = null
        if (outgoingTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(outgoingTexture), 0)
        if (incomingTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(incomingTexture), 0)
        outgoingTexture = 0
        incomingTexture = 0
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createProgram(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val error = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("GL transition shader compile failed: $error")
            }
            return shader
        }
        val vertexShader = compile(GLES20.GL_VERTEX_SHADER, vertex)
        val fragmentShader = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        val linked = GLES20.glCreateProgram()
        GLES20.glAttachShader(linked, vertexShader)
        GLES20.glAttachShader(linked, fragmentShader)
        GLES20.glLinkProgram(linked)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        val status = IntArray(1)
        GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val error = GLES20.glGetProgramInfoLog(linked)
            GLES20.glDeleteProgram(linked)
            throw IllegalStateException("GL transition program link failed: $error")
        }
        return linked
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sOutgoing;
            uniform samplerExternalOES sIncoming;
            uniform float uProgress;
            uniform int uTransitionType;
            uniform float uOutgoingAspect;
            uniform float uIncomingAspect;
            uniform float uOutputAspect;
            uniform mat4 uOutgoingMatrix;
            uniform mat4 uIncomingMatrix;
            uniform vec4 uOutgoingTransform;
            uniform vec4 uIncomingTransform;
            varying vec2 vTexCoord;

            vec2 applySourceTransform(vec2 uv, vec4 sourceTransform) {
                vec2 centered = uv - vec2(0.5);
                float c = cos(sourceTransform.y);
                float s = sin(sourceTransform.y);
                centered = mat2(c, -s, s, c) * centered;
                centered = centered / max(sourceTransform.x, 0.05);
                centered -= sourceTransform.zw;
                return centered + vec2(0.5);
            }

            vec4 fitSample(samplerExternalOES source, vec2 uv, float sourceAspect, mat4 transform, vec4 sourceTransform) {
                uv = applySourceTransform(uv, sourceTransform);
                // Fit the complete source inside the output viewport without stretching.
                // When the source is narrower than the output, constrain width;
                // when it is wider, constrain height.
                float widthScale = min(1.0, sourceAspect / uOutputAspect);
                float heightScale = min(1.0, uOutputAspect / sourceAspect);
                vec2 local = (uv - vec2(0.5)) / vec2(widthScale, heightScale) + vec2(0.5);
                if (local.x < 0.0 || local.x > 1.0 || local.y < 0.0 || local.y > 1.0) {
                    return vec4(0.0, 0.0, 0.0, 1.0);
                }
                vec2 transformed = (transform * vec4(local, 0.0, 1.0)).xy;
                return texture2D(source, transformed);
            }

            void main() {
                vec4 fromColor = fitSample(sOutgoing, vTexCoord, uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                vec4 toColor = fitSample(sIncoming, vTexCoord, uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                float p = clamp(uProgress, 0.0, 1.0);
                if (uTransitionType == 1) {
                    vec2 direction = normalize(vec2(1.0, -1.0));
                    float edge = dot(direction, vTexCoord - vec2(0.5));
                    float threshold = mix(-0.72, 0.72, p);
                    float mask = smoothstep(threshold - 0.035, threshold + 0.035, edge);
                    gl_FragColor = mix(fromColor, toColor, mask);
                } else if (uTransitionType == 2) {
                    float distanceToPeak = min(p, 1.0 - p);
                    float block = mix(1.0 / 240.0, 1.0 / 20.0, distanceToPeak * 2.0);
                    vec2 pixelUv = (floor(vTexCoord / block) + 0.5) * block;
                    vec4 pixelFrom = fitSample(sOutgoing, pixelUv, uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                    vec4 pixelTo = fitSample(sIncoming, pixelUv, uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                    gl_FragColor = mix(pixelFrom, pixelTo, p);
                } else if (uTransitionType == 3) {
                    float zoom = 1.0 + 0.22 * sin(3.14159265 * p);
                    vec2 zoomUv = (vTexCoord - vec2(0.5)) / zoom + vec2(0.5);
                    vec4 zoomFrom = fitSample(sOutgoing, zoomUv, uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                    vec4 zoomTo = fitSample(sIncoming, zoomUv, uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                    gl_FragColor = mix(zoomFrom, zoomTo, p);
                } else if (uTransitionType == 4) {
                    // Lightweight paper tear: one shifted outgoing sample, a
                    // procedural ragged edge, and a widening reveal gap.
                    float x = vTexCoord.x * uOutputAspect;
                    float edge = 0.5
                        + 0.045 * sin(x * 7.5 + 0.4)
                        + 0.018 * sin(x * 19.0 + 1.2)
                        + 0.007 * sin(x * 43.0 + 0.7);
                    float eased = p * p * (3.0 - 2.0 * p);
                    float travel = 0.78 * eased;
                    float signedDistance = vTexCoord.y - edge;
                    float direction = signedDistance >= 0.0 ? 1.0 : -1.0;
                    vec2 sourceUv = vec2(
                        vTexCoord.x,
                        clamp(vTexCoord.y + direction * travel, 0.0, 1.0)
                    );
                    vec4 tornSource = fitSample(
                        sOutgoing, sourceUv, uOutgoingAspect,
                        uOutgoingMatrix, uOutgoingTransform
                    );
                    float distanceFromTear = abs(signedDistance);
                    float gapHalfWidth = travel * 0.82;
                    float gap = (1.0 - smoothstep(
                        max(0.0, gapHalfWidth - 0.006),
                        gapHalfWidth + 0.006,
                        distanceFromTear
                    )) * smoothstep(0.01, 0.22, p);
                    float edgeDistance = abs(distanceFromTear - gapHalfWidth);
                    float paperEdge = (1.0 - smoothstep(0.002, 0.014, edgeDistance))
                        * smoothstep(0.02, 0.16, p);
                    float shadowEdge = (1.0 - smoothstep(
                        0.012, 0.055, abs(edgeDistance - 0.025)
                    )) * smoothstep(0.02, 0.16, p);
                    vec4 base = mix(tornSource, toColor, gap);
                    base.rgb = mix(base.rgb, vec3(0.0), shadowEdge * 0.24);
                    base.rgb = mix(base.rgb, vec3(1.0, 0.98, 0.94), paperEdge * 0.92);
                    gl_FragColor = mix(base, toColor, smoothstep(0.94, 1.0, p));
                } else if (uTransitionType == 5) {
                    if (p <= 0.001) {
                        gl_FragColor = fromColor;
                    } else if (p >= 0.999) {
                        gl_FragColor = toColor;
                    } else {
                    float lum = dot(toColor.rgb, vec3(0.299, 0.587, 0.114));
                    float band = floor(lum * 5.0) / 5.0;
                    float stagger = clamp(p * 1.55 - band * 0.72, 0.0, 1.0);
                    float lift = (1.0 - stagger) * (0.18 + 0.22 * band);
                    vec2 q = vec2(vTexCoord.x, clamp(vTexCoord.y - lift, 0.0, 1.0));
                    vec4 sheet = fitSample(sIncoming, q, uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                    vec3 paper = mix(vec3(0.22 + 0.78 * band), sheet.rgb, 0.68);
                    gl_FragColor = mix(fromColor, vec4(paper, sheet.a), smoothstep(band - 0.12, band + 0.12, p));
                    gl_FragColor = mix(gl_FragColor, toColor, smoothstep(0.72, 1.0, p));
                    }
                } else if (uTransitionType == 6) {
                    float h = 1.0 - abs(2.0 * p - 1.0);
                    float shift = p < 0.5 ? h * 0.48 : -h * 0.48;
                    float blur = 0.015 + 0.12 * h;
                    vec4 sum = vec4(0.0);
                    for (int i = 0; i < 12; i++) {
                        float offset = (float(i) / 11.0 - 0.5) * blur;
                        vec2 q = clamp(vTexCoord + vec2(shift + offset, 0.0), 0.0, 1.0);
                        vec4 a = fitSample(sOutgoing, q, uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                        vec4 b = fitSample(sIncoming, q, uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                        sum += mix(a, b, step(0.5, p));
                    }
                    gl_FragColor = sum / 12.0;
                } else if (uTransitionType == 7) {
                    float d = distance(fromColor.rgb, toColor.rgb);
                    if (p <= 0.001) {
                        gl_FragColor = fromColor;
                    } else if (p >= 0.999) {
                        gl_FragColor = toColor;
                    } else {
                        gl_FragColor = mix(mix(fromColor, toColor, step(d, p * 1.75)), toColor, pow(p, 5.0));
                    }
                } else if (uTransitionType == 8) {
                    float opening = smoothstep(0.0, 1.0, p);
                    float side = abs(vTexCoord.x - 0.5);
                    float visible = 1.0 - smoothstep(0.5 * (1.0 - opening) - 0.006, 0.5 * (1.0 - opening) + 0.006, side);
                    vec2 zoomUv = (vTexCoord - vec2(0.5)) * (1.0 + 0.7 * (1.0 - p)) + vec2(0.5);
                    vec4 incoming = fitSample(sIncoming, clamp(zoomUv, 0.0, 1.0), uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                    gl_FragColor = mix(incoming, fromColor, visible);
                } else if (uTransitionType == 9) {
                    float zf = smoothstep(0.0, 1.0, p * 2.0);
                    float zt = smoothstep(0.0, 1.0, (1.0 - p) * 2.0);
                    vec2 aUv = (vTexCoord - 0.5) * (1.0 - zf) + 0.5;
                    vec2 bUv = (vTexCoord - 0.5) * (1.0 - zt) + 0.5;
                    vec4 a = fitSample(sOutgoing, clamp(aUv, 0.0, 1.0), uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                    vec4 b = fitSample(sIncoming, clamp(bUv, 0.0, 1.0), uIncomingAspect, uIncomingMatrix, uIncomingTransform);
                    gl_FragColor = mix(a, b, smoothstep(0.4, 0.6, p));
                } else if (uTransitionType == 10) {
                    float zoom = smoothstep(0.0, 0.8, p);
                    vec2 q = (vTexCoord - 0.5) * (1.0 - zoom) + 0.5;
                    vec4 a = fitSample(sOutgoing, clamp(q, 0.0, 1.0), uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                    gl_FragColor = mix(a, toColor, smoothstep(0.6, 1.0, p));
                } else if (uTransitionType == 11) {
                    float lum = dot(fromColor.rgb, vec3(0.299, 0.587, 0.114));
                    float rise = 1.08 * p * p * (1.6 - 0.6 * p);
                    float sink = 1.08 * p * p * p * (2.0 - p);
                    vec4 light = fitSample(sOutgoing, vec2(vTexCoord.x, clamp(vTexCoord.y - rise, 0.0, 1.0)), uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                    vec4 dark = fitSample(sOutgoing, vec2(vTexCoord.x, clamp(vTexCoord.y + sink, 0.0, 1.0)), uOutgoingAspect, uOutgoingMatrix, uOutgoingTransform);
                    gl_FragColor = mix(toColor, mix(dark, light, smoothstep(0.45, 0.55, lum)), 1.0 - smoothstep(0.85, 1.0, p));
                } else {
                    gl_FragColor = mix(fromColor, toColor, p);
                }
            }
        """
    }
}
