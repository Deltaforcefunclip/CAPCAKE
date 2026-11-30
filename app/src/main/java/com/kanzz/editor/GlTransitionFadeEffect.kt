package com.kanzz.editor

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/**
 * First GL Transitions renderer adapter.
 *
 * Input contract: a side-by-side packed frame, outgoing clip in the left half
 * and incoming clip in the right half. A dedicated composition stage must
 * create this packed frame before attaching the effect.
 *
 * Not connected to the current single-clip pipeline yet.
 */
@UnstableApi
class GlTransitionFadeEffect(
    private val transitionStartUs: Long,
    private val transitionEndUs: Long,
    private val transitionName: String = "Fade"
) : GlEffect {

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
        transitionEndUs <= transitionStartUs ||
            inputWidth < 2 || inputWidth % 2 != 0 || inputHeight < 1

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        require(transitionEndUs > transitionStartUs) {
            "GL transition end must be after start"
        }
        return GlTransitionFadeShaderProgram(
            context, useHdr, transitionStartUs, transitionEndUs, transitionName
        )
    }
}

@UnstableApi
private class GlTransitionFadeShaderProgram(
    context: Context,
    useHdr: Boolean,
    private val transitionStartUs: Long,
    private val transitionEndUs: Long,
    private val transitionName: String
) : BaseGlShaderProgram(useHdr, 3) {

    private val program = GlProgram(
        context,
        "shaders/vertex_shader.glsl",
        shaderAssetFor(transitionName)
    )
    private var outputRatio = 1f

    init {
        program.setBufferAttribute(
            "aPosition",
            floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f),
            2
        )
        program.setBufferAttribute(
            "aTexSamplingCoord",
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
            2
        )
        program.setFloatsUniform("uTexTransformationMatrix", GlUtil.create4x4IdentityMatrix())
    }

    // Packed input is exactly 2x the intended output width. Reject malformed
    // frames rather than silently truncating an odd width and distorting UVs.
    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        if (inputWidth < 2 || inputWidth % 2 != 0 || inputHeight < 1) {
            throw VideoFrameProcessingException(
                IllegalArgumentException(
                    "Packed GL Fade input must have a positive height and an even width >= 2; " +
                        "received ${inputWidth}x${inputHeight}"
                )
            )
        }
        outputRatio = (inputWidth / 2f) / inputHeight.toFloat()
        return Size(inputWidth / 2, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val progress = (
                (presentationTimeUs - transitionStartUs).toDouble() /
                    (transitionEndUs - transitionStartUs).toDouble()
                ).toFloat().coerceIn(0f, 1f)

            program.use()
            program.setSamplerTexIdUniform("sTexture", inputTexId, 0)
            program.setFloatUniform("uProgress", progress)
            // Only these four shaders consume the ratio uniform. GLES removes
            // declared-but-unused uniforms during linking; setting an optimized-out
            // uniform throws and aborts Media3 frame processing at timestamp 0.
            if (transitionName in RATIO_DEPENDENT_TRANSITIONS) {
                program.setFloatUniform("ratio", outputRatio)
            }
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: VideoFrameProcessingException) {
            throw e
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        try {
            super.release()
            program.delete()
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }
}


private val RATIO_DEPENDENT_TRANSITIONS = setOf(
    "OutlineTear", "PaperLayers", "Doorway", "Stratify"
)

/** Selects only shaders with the shared packed-frame input/output contract. */
private fun shaderAssetFor(name: String): String = when (name) {
    "Fade" -> "transitions/gl_transition_fade.glsl"
    "DirectionalWipe" -> "transitions/gl_transition_directional_wipe.glsl"
    "Pixelize" -> "transitions/gl_transition_pixelize.glsl"
    "CrossZoom" -> "transitions/gl_transition_cross_zoom.glsl"
    "OutlineTear" -> "transitions/gl_transition_outline_tear.glsl"
    "PaperLayers" -> "transitions/gl_transition_paper_layers.glsl"
    "WhipPan" -> "transitions/gl_transition_whip_pan.glsl"
    "ColorDistance" -> "transitions/gl_transition_color_distance.glsl"
    "Doorway" -> "transitions/gl_transition_doorway.glsl"
    "ZoomInOut" -> "transitions/gl_transition_zoom_in_out.glsl"
    "SimpleZoom" -> "transitions/gl_transition_simple_zoom.glsl"
    "Stratify" -> "transitions/gl_transition_stratify.glsl"
    else -> throw IllegalArgumentException("Unsupported GL transition shader: $name")
}
