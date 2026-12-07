package com.kanzz.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.View

/** Detached finger-following clip visual; timeline data stays in its source lane until drop. */
internal class TimelineFloatingClip(
    anchor: View,
    private val clipWidth: Float,
    private val clipHeight: Float,
    private val grabOffsetX: Float,
    color: Int,
    label: String
) {
    private val root = anchor.rootView
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = Color.WHITE
        textSize = 10f * anchor.resources.displayMetrics.density
        isFakeBoldText = true
    }
    private val drawable = object : Drawable() {
        override fun draw(canvas: Canvas) {
            val rect = RectF(bounds)
            canvas.drawRoundRect(rect, 5f, 5f, fill)
            val available = (rect.width() - 16f).coerceAtLeast(0f)
            var shown = label
            while (shown.isNotEmpty() && text.measureText(shown) > available) shown = shown.dropLast(1)
            if (shown.length < label.length && shown.isNotEmpty()) {
                while (shown.isNotEmpty() && text.measureText(shown + "…") > available) shown = shown.dropLast(1)
                shown += "…"
            }
            if (shown.isNotEmpty()) canvas.drawText(shown, rect.left + 8f, rect.centerY() + text.textSize * 0.35f, text)
        }
        override fun setAlpha(alpha: Int) { fill.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { fill.colorFilter = filter; invalidateSelf() }
        @Deprecated("Deprecated in Android")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }
    private var attached = false
    fun update(rawX: Float, rawY: Float) {
        val location = IntArray(2)
        root.getLocationOnScreen(location)
        val left = (rawX - location[0] - grabOffsetX).toInt()
        val top = (rawY - location[1] - clipHeight / 2f).toInt()
        drawable.setBounds(left, top, left + clipWidth.toInt().coerceAtLeast(8), top + clipHeight.toInt().coerceAtLeast(12))
        if (!attached) { root.overlay.add(drawable); attached = true } else drawable.invalidateSelf()
    }
    /** Place the floating clip at the timeline's snapped X while keeping the finger-following Y. */
    fun updateAtTimelineX(anchor: View, leftInAnchor: Float, rawY: Float) {
        val anchorLocation = IntArray(2)
        val rootLocation = IntArray(2)
        anchor.getLocationOnScreen(anchorLocation)
        root.getLocationOnScreen(rootLocation)
        val left = (anchorLocation[0] + leftInAnchor - rootLocation[0]).toInt()
        val top = (rawY - rootLocation[1] - clipHeight / 2f).toInt()
        drawable.setBounds(left, top, left + clipWidth.toInt().coerceAtLeast(8), top + clipHeight.toInt().coerceAtLeast(12))
        if (!attached) { root.overlay.add(drawable); attached = true } else drawable.invalidateSelf()
    }
    fun remove() { if (attached) root.overlay.remove(drawable); attached = false }
}
