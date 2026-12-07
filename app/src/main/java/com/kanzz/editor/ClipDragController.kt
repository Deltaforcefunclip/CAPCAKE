package com.kanzz.editor

/**
 * Mengubah koordinat sentuh menjadi waktu klip secara absolut.
 * Controller ini hanya mengurus posisi klip; scroll viewport ditangani
 * terpisah oleh TimelineEdgeAutoScroller.
 */
internal class ClipDragController {
    private var active = false
    private var originStartMs = 0L
    private var originFingerX = 0f
    private var originOffsetPx = 0f

    fun begin(startTimeMs: Long, fingerX: Float, offsetPx: Float) {
        originStartMs = startTimeMs.coerceAtLeast(0L)
        originFingerX = fingerX
        originOffsetPx = offsetPx
        active = true
    }

    fun proposedStartMs(fingerX: Float, offsetPx: Float, pixelsPerMs: Float): Long {
        if (!active || pixelsPerMs <= 0f) return originStartMs
        val deltaPx = (fingerX - originFingerX) + (offsetPx - originOffsetPx)
        return (originStartMs + (deltaPx / pixelsPerMs).toLong()).coerceAtLeast(0L)
    }

    fun reset() { active = false }
}
