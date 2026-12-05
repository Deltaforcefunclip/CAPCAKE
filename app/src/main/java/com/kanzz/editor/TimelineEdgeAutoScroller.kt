package com.kanzz.editor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.max

/**
 * Auto-scroll timeline saat handle trim ditahan dekat tepi viewport.
 * offset controller tetap menjadi satu-satunya sumber koordinat untuk semua layer.
 */
internal class TimelineEdgeAutoScroller(
    private val view: View,
    private val controller: SharedTimelineController,
    private val onScrolled: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var fingerX = 0f
    private var fingerY = 0f
    private var gestureDownTime = 0L
    private var lastFrameMs = 0L
    private var running = false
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

                // Saat trim memanjang ke kanan, controller biasanya masih dibatasi
                // durasi proyek sebelum trim disimpan. Tambahkan ruang scroll sementara
                // agar viewport dapat terus bergerak mengikuti jari.
                if (direction > 0f && controller.pixelsPerMs > 0f) {
                    val requiredDuration = (
                        (requestedOffset + controller.viewportWidthPx) /
                            controller.pixelsPerMs
                        ).toLong().coerceAtLeast(0L) + 1_000L
                    if (requiredDuration > controller.durationMs) {
                        controller.durationMs = requiredDuration
                    }
                }

                controller.offsetPx = requestedOffset
                controller.clampOffset()
                if (abs(controller.offsetPx - before) > 0.01f) {
                    onScrolled()
                    // Re-dispatch the held trim pointer after viewport movement so
                    // the clip edge continues following a stationary finger.
                    val synthetic = MotionEvent.obtain(
                        gestureDownTime.coerceAtMost(now), now,
                        MotionEvent.ACTION_MOVE, fingerX, fingerY, 0
                    )
                    view.dispatchTouchEvent(synthetic)
                    synthetic.recycle()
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
            running = true
            lastFrameMs = 0L
            view.postOnAnimation(frame)
        }
    }

    fun stop() {
        running = false
        view.removeCallbacks(frame)
        lastFrameMs = 0L
    }
}
