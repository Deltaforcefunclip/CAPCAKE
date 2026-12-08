package com.kanzz.editor

/**
 * Auto Caption must preserve Whisper's recognized words verbatim.
 *
 * In particular, do not normalize colloquial Indonesian, fillers, repetitions,
 * interjections, or forms of address. The mode parameter remains for call-site
 * compatibility; caption language modes no longer rewrite recognized text.
 */
internal object AutoCaptionTextMode {
    fun apply(text: String, mode: Int): String = text
}
