package com.kanzz.editor

/**
 * Conservative text treatment for Auto Caption.
 *
 * Natural and Exact Audio intentionally keep Whisper's recognized wording.
 * Formal mode only expands a small set of high-confidence Indonesian
 * colloquial spellings; it never inserts/deletes words or changes timestamps.
 */
internal object AutoCaptionTextMode {
    private val formalWords = mapOf(
        "nggak" to "tidak",
        "enggak" to "tidak",
        "gak" to "tidak",
        "ga" to "tidak",
        "udah" to "sudah",
        "aja" to "saja",
        "kayak" to "seperti",
        "gimana" to "bagaimana",
        "gitu" to "begitu",
        "emang" to "memang",
        "kalo" to "kalau",
        "trus" to "terus",
        "karna" to "karena"
    )

    fun apply(text: String, mode: Int): String {
        if (mode != 1 || text.isBlank()) return text
        val match = Regex("""^([^\\p{L}\\p{N}]*)([\\p{L}\\p{N}]+)([^\\p{L}\\p{N}]*)$""").matchEntire(text)
            ?: return text
        val prefix = match.groupValues[1]
        val word = match.groupValues[2]
        val suffix = match.groupValues[3]
        val replacement = formalWords[word.lowercase()] ?: return text
        val adjusted = when {
            word.all { !it.isLetter() || !it.isLowerCase() } -> replacement.uppercase()
            word.firstOrNull()?.isUpperCase() == true -> replacement.replaceFirstChar { it.uppercase() }
            else -> replacement
        }
        return prefix + adjusted + suffix
    }
}
