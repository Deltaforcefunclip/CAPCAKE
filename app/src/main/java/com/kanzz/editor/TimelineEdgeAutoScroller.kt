package com.kanzz.editor

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.util.Log
import kotlin.math.abs
import kotlin.math.max

/**
 * Auto-scroll timeline saat handle trim ditahan dekat tepi viewport.
 * offset controller tetap menjadi satu-satunya sumber koordinat untuk semua layer.
 */
internal class TimelineEdgeAutoScroller(
    private val view: View,
    private val controller: SharedTimelineController,
    private val onScrolled: (Float) -> Unit
) {
    private var fingerX = 0f
    private var fingerY = 0f
    private var gestureDownTime = 0L
    private var lastFrameMs = 0L
    private var running = false
    private var lastDiagnosticMs = 0L
    private val edgeSize get() = 44f * view.resources.displayMetrics.density
    private val maxSpeed get() = 1500f * view.resources.displayMetrics.density

    private val frame = object : Runnable {
        override fun run() {
            if (!running || view.width <= 0) return
            val now = SystemClock.uptimeMillis()
            val dt = if (lastFrameMs == 0L) 0f else
                ((now - lastFrameMs).coerceIn(0L, 40L) / 1000f)
            lastFrameMs = now
            val edge = edgeSize
            val w = view.width.toFloat()
            val penetration = when {
                fingerX >= w - edge -> ((fingerX - (w - edge)) / edge).coerceIn(0f, 1f)
                fingerX <= edge -> -((edge - fingerX) / edge).coerceIn(0f, 1f)
                else -> 0f
            }
            if (penetration != 0f && dt > 0f) {
                // Kanan memajukan timeline, kiri memundurkan timeline.
                val direction = if (penetration > 0f) 1f else -1f
                val speed = maxSpeed * penetration * penetration
                val before = controller.offsetPx
                val requestedOffset = controller.offsetPx + direction * speed * dt

                // Tambahkan ruang scroll sementara di kanan viewport.
                // Durasi proyek tidak disentuh agar callback layer tidak menghapus
                // ruang ini ketika menyinkronkan durasi proyek.
                if (direction > 0f) {
                    controller.trimAutoScrollExtraPx =
                        max(controller.trimAutoScrollExtraPx, controller.viewportWidthPx * 2f)
                }

                controller.offsetPx = requestedOffset
                controller.clampOffset()
                if (now - lastDiagnosticMs >= 200L) {
                    lastDiagnosticMs = now
                    val maximumOffset = controller.durationMs * controller.pixelsPerMs -
                        controller.viewportWidthPx / 2f + controller.trimAutoScrollExtraPx
                    Log.d(
                        "TimelineTrimAutoScroll",
                        "EDGE fingerX=" + fingerX + " width=" + w +
                            " penetration=" + penetration + " direction=" + direction +
                            " before=" + before + " requested=" + requestedOffset +
                            " after=" + controller.offsetPx + " max=" + maximumOffset +
                            " duration=" + controller.durationMs +
                            " extra=" + controller.trimAutoScrollExtraPx +
                            " pps=" + controller.pixelsPerMs
                    )
                }
                if (abs(controller.offsetPx - before) > 0.01f) {
                    // Perbarui nilai trim langsung dari koordinat jari yang tetap,
                    // bukan dengan menyuntikkan ACTION_MOVE sintetis.
                    onScrolled(fingerX)
                    // Layer track masih memakai handler ACTION_MOVE yang sama dengan
                    // gesture normal; kirim ulang setelah offset berubah.
                    val synthetic = MotionEvent.obtain(
                        gestureDownTime.coerceAtMost(now), now,
                        MotionEvent.ACTION_MOVE, fingerX, fingerY, 0
                    )
                    try {
                        // Panggil handler view secara langsung. dispatchTouchEvent()
                        // menjalankan ulang rantai parent/OnTouchListener dan dapat
                        // berkompetisi dengan gesture asli sehingga offset bergetar.
                        view.onTouchEvent(synthetic)
                    } finally {
                        synthetic.recycle()
                    }
                    view.rootView.postInvalidateOnAnimation()
                }
            }
            if (running) view.postOnAnimation(this)
        }
    }

    fun update(x: Float, y: Float = 0f, downTime: Long = 0L) {
        fingerX = x.coerceIn(0f, view.width.toFloat())
        fingerY = y
        if (downTime > 0L) gestureDownTime = downTime
        if (!running) {
            Log.d("TimelineTrimAutoScroll", "START fingerX=" + fingerX + " width=" + view.width + " offset=" + controller.offsetPx)
            running = true
            lastFrameMs = 0L
            view.postOnAnimation(frame)
        }
    }

    fun stop() {
        Log.d("TimelineTrimAutoScroll", "STOP fingerX=" + fingerX + " offset=" + controller.offsetPx)
        running = false
        view.removeCallbacks(frame)
        lastFrameMs = 0L

        // Stop dipanggil sebelum trim di-commit pada ACTION_UP. Bersihkan
        // ruang tambahan setelah callback commit selesai memperbarui durasi proyek.
        view.post {
            controller.trimAutoScrollExtraPx = 0f
            controller.clampOffset()
            view.rootView.postInvalidateOnAnimation()
        }
    }
}
