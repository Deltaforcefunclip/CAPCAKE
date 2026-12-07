package com.kanzz.editor

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * Auto-scroll dipicu oleh area tombol tak terlihat di tepi viewport.
 * Selama jari/handle berada di area tersebut, seluruh timeline bergerak
 * di bawah jari. Keluar dari area langsung menghentikan auto-scroll.
 */
internal class TimelineEdgeAutoScroller(
    private val view: View,
    private val controller: SharedTimelineController,
    private val replayTouchMoves: Boolean = true,
    private val onScrolled: (Float) -> Unit
) {
    private var fingerX = 0f
    private var fingerY = 0f
    private var gestureDownTime = 0L
    private var lastFrameMs = 0L
    private var running = false
    private var lastDiagnosticMs = 0L

    private val triggerSize get() = 44f * view.resources.displayMetrics.density
    private val scrollSpeed get() = 720f * view.resources.displayMetrics.density

    private fun diagnostic(message: String) {
        controller.onDiagnostic?.invoke("TRIM_AUTO_SCROLL $message")
    }

    private fun edgeDirection(): Float {
        val width = view.width.toFloat()
        if (width <= 0f) return 0f
        return when {
            fingerX <= triggerSize -> -1f
            fingerX >= width - triggerSize -> 1f
            else -> 0f
        }
    }

    private val frame = object : Runnable {
        override fun run() {
            if (!running) return
            val direction = edgeDirection()
            if (direction == 0f || view.width <= 0) {
                pauseAtEdge()
                return
            }

            val now = SystemClock.uptimeMillis()
            val dt = if (lastFrameMs == 0L) 0f else
                ((now - lastFrameMs).coerceIn(0L, 40L) / 1000f)
            lastFrameMs = now

            if (dt > 0f) {
                val before = controller.offsetPx
                val requested = before + direction * scrollSpeed * dt
                if (direction > 0f) {
                    controller.trimAutoScrollExtraPx =
                        max(controller.trimAutoScrollExtraPx, controller.viewportWidthPx * 2f)
                }
                controller.offsetPx = requested
                controller.clampOffset()

                if (now - lastDiagnosticMs >= 250L) {
                    lastDiagnosticMs = now
                    diagnostic(
                        "EDGE_TRIGGER direction=$direction fingerX=$fingerX width=${view.width} " +
                            "before=$before after=${controller.offsetPx} speed=$scrollSpeed"
                    )
                }

                if (abs(controller.offsetPx - before) > 0.01f) {
                    // Trim masih memakai replay gerakan lama. Drag klip tidak
                    // mengirim MotionEvent buatan; callback menghitung ulang posisi
                    // klip dari koordinat jari dan offset timeline terbaru.
                    if (replayTouchMoves) {
                        val move = MotionEvent.obtain(
                            if (gestureDownTime > 0L) gestureDownTime else now,
                            now,
                            MotionEvent.ACTION_MOVE,
                            fingerX,
                            fingerY,
                            0
                        )
                        try { view.onTouchEvent(move) } finally { move.recycle() }
                    }
                    onScrolled(fingerX)
                    controller.onViewportChanged?.invoke()
                    view.rootView.postInvalidateOnAnimation()
                }
            }

            if (running && edgeDirection() != 0f) view.postOnAnimation(this)
            else pauseAtEdge()
        }
    }

    fun update(x: Float, y: Float = 0f, downTime: Long = 0L) {
        fingerX = x.coerceIn(0f, view.width.toFloat())
        fingerY = y
        if (downTime > 0L) gestureDownTime = downTime
        if (edgeDirection() == 0f) {
            if (running) {
                diagnostic("LEAVE_TRIGGER fingerX=$fingerX offset=${controller.offsetPx}")
                pauseAtEdge()
            }
            return
        }

        if (!running) {
            controller.trimAutoScrollActive = true
            running = true
            lastFrameMs = 0L
            diagnostic("ENTER_TRIGGER fingerX=$fingerX width=${view.width} offset=${controller.offsetPx}")
            view.postOnAnimation(frame)
        }
    }

    private fun pauseAtEdge() {
        running = false
        view.removeCallbacks(frame)
        lastFrameMs = 0L
        controller.trimAutoScrollActive = false
        view.postInvalidateOnAnimation()
    }

    fun stop(preserveScrollPosition: Boolean = false) {
        diagnostic("STOP fingerX=$fingerX offset=${controller.offsetPx} preserve=$preserveScrollPosition")
        pauseAtEdge()
        view.post {
            if (preserveScrollPosition) {
                // Drag klip dapat membawa viewport melewati batas durasi proyek.
                // Pertahankan hanya ekstensi minimum yang diperlukan agar offset
                // terakhir tetap valid setelah jari dilepas.
                val baseMaximum = controller.durationMs * controller.pixelsPerMs -
                    controller.viewportWidthPx / 2f
                controller.trimAutoScrollExtraPx =
                    (controller.offsetPx - baseMaximum).coerceAtLeast(0f)
            } else {
                controller.trimAutoScrollExtraPx = 0f
            }
            controller.clampOffset()
            controller.onViewportChanged?.invoke()
            view.rootView.postInvalidateOnAnimation()
        }
    }
}
