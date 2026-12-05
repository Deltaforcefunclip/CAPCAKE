package com.kanzz.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.VelocityTracker
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.animation.AnimatorListenerAdapter
import kotlin.math.abs

class AudioTrackView(
    context: Context,
    private val controller: SharedTimelineController,
    private val lane: AudioLane,
    private val onClipSelected: (AudioClip?) -> Unit,
    private val onClipMoved: () -> Unit,
    private val onClipTrimStart: (AudioClip) -> Unit,
    private val onClipTrimFinish: (AudioClip) -> Unit,
    private val onTimelineScrolled: (Long) -> Unit,
    private val onClipDropped: (AudioClip, Float) -> Unit,
    private val onClipTapped: (AudioClip) -> Unit = {},
    private val mainVideoSnapTargets: () -> List<Long> = { emptyList() }
) : View(context) {
    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF202020.toInt() }
    private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF168B65.toInt() }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val textStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 10f * density
        isFakeBoldText = true
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF101010.toInt()
        textSize = 10f * density
        isFakeBoldText = true
        style = Paint.Style.FILL
    }
    private val snapGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt(); strokeWidth = 1.5f * density
    }

    private var selectedClipId: String? = null
    private var touchedClip: AudioClip? = null
    private var gestureMode = 0 // 1 move, 2 trim start, 3 trim end
    private var originStartMs = 0L
    private var originDurationMs = 0L
    private var originSourceStartMs = 0L
    private var trimUndoStarted = false
    private var trimOriginOffsetPx = 0f
    private val trimAutoScroller = TimelineEdgeAutoScroller(this, controller, onScrolled = { _ -> invalidate() })
    private val clipDragController = ClipDragController()
    private val dragAutoScroller = TimelineEdgeAutoScroller(this, controller, replayTouchMoves = false, onScrolled = { fingerX ->
        val clip = touchedClip
        if (longPressTriggered && clip != null && controller.pixelsPerMs > 0f && !verticalFloatingActive) {
            val rawStart = clipDragController.proposedStartMs(fingerX, controller.offsetPx, controller.pixelsPerMs)
            val snap = snapTime(clip, rawStart)
            val candidate = if (snap.snapped && !hasCollision(clip, snap.timeMs)) snap.timeMs else rawStart
            if (!hasCollision(clip, candidate)) {
                clip.startTimeMs = candidate
                snapGuideTimeMs = if (snap.snapped && candidate == snap.timeMs) snap.targetTimeMs else null
                lastAppliedStartMs = candidate
                onClipMoved()
            }
        }
        invalidate()
    })
    private var dragOriginOffsetPx = 0f
    private var lastTouchX = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragOriginX = 0f
    private var dragOriginTimeMs = 0L
    private var longPressTriggered = false
    private var verticalFloatingActive = false
    private var floatingClip: TimelineFloatingClip? = null
    private var isScrollingTimeline = false
    private var snapGuideTimeMs: Long? = null
    private var panVelocityTracker: VelocityTracker? = null
    private var panFlingAnimator: ValueAnimator? = null

    private fun applyTimelinePan(deltaX: Float) {
        if (deltaX == 0f) return
        controller.offsetPx -= deltaX
        controller.clampOffset()
        val position = controller.xToTime(width / 2f)
        controller.positionMs = position
        onTimelineScrolled(position)
        invalidate()
    }

    private fun startTimelineFling(velocityX: Float) {
        val velocity = velocityX.coerceIn(-5000f, 5000f)
        if (abs(velocity) < 350f) return
        val duration = (abs(velocity) * 0.16f).toInt().coerceIn(220, 850)
        val distance = velocity * duration / 2000f
        var previous = 0f
        panFlingAnimator?.cancel()
        panFlingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration.toLong()
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                val fraction = it.animatedValue as Float
                applyTimelinePan(distance * (fraction - previous))
                previous = fraction
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (panFlingAnimator === this@apply) panFlingAnimator = null
                }
            })
            start()
        }
    }
    private var lastAppliedStartMs = Long.MIN_VALUE
    private val waveforms = mutableMapOf<String, FloatArray>()

    private val longPressRunnable = Runnable {
        touchedClip?.let { clip ->
            longPressTriggered = true
            controller.beginLayerClipDrag()
            dragOriginX = downX
            dragOriginTimeMs = clip.startTimeMs
            dragOriginOffsetPx = controller.offsetPx
            clipDragController.begin(clip.startTimeMs, downX, controller.offsetPx)
            lastAppliedStartMs = clip.startTimeMs
            parent?.requestDisallowInterceptTouchEvent(true)
            invalidate()
        }
    }

    fun setWaveform(clipId: String, values: FloatArray) {
        waveforms[clipId] = values
        invalidate()
    }

    fun selectClip(clipId: String?) {
        selectedClipId = clipId
        invalidate()
    }

    private fun clipAt(x: Float): AudioClip? =
        lane.clips.lastOrNull {
            x >= controller.timeToX(it.startTimeMs) && x <= controller.timeToX(it.endTimeMs)
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)

        lane.clips.forEach { clip ->
            val startX = controller.timeToX(clip.startTimeMs)
            val endX = controller.timeToX(clip.endTimeMs)
            if (endX < 0f || startX > width.toFloat()) return@forEach
            val rect = RectF(startX, 3f * density, endX.coerceAtLeast(startX + 4f), height - 3f * density)
            if (verticalFloatingActive && touchedClip?.id == clip.id) return@forEach
            canvas.drawRoundRect(rect, 4f * density, 4f * density, clipPaint)

            val waveform = waveforms[clip.id]
            if (waveform != null && waveform.isNotEmpty()) {
                // Render one continuous filled envelope (CapCut-style), not
                // individual rounded bars whose thickness changes with clip width.
                // The fixed sample array is mapped proportionally across the clip,
                // so short and long clips keep the same waveform visual language.
                val baselineY = rect.bottom - 3f * density
                val maxWaveHeight = (rect.height() * 0.52f).coerceAtLeast(2f * density)
                // Waveform disimpan untuk seluruh sumber audio. Trim hanya mengubah
                // rentang sumber yang terlihat, bukan merentangkan ulang bentuk gelombang.
                val sourceDuration = clip.sourceDurationMs.coerceAtLeast(1L)
                val speed = clip.speed.coerceIn(0.25f, 4f)
                val sourceStart = clip.sourceStartMs.coerceIn(0L, sourceDuration)
                val sourceEnd = (sourceStart + (clip.durationMs * speed).toLong())
                    .coerceIn(sourceStart, sourceDuration)
                val lastSample = waveform.lastIndex.coerceAtLeast(1)
                val firstIndex = ((sourceStart.toDouble() / sourceDuration) * lastSample)
                    .toInt().coerceIn(0, waveform.lastIndex)
                val lastIndex = kotlin.math.ceil(
                    (sourceEnd.toDouble() / sourceDuration) * lastSample
                ).toInt().coerceIn(firstIndex, waveform.lastIndex)
                val waveformPath = android.graphics.Path().apply {
                    moveTo(rect.left, baselineY)
                    if (lastIndex >= firstIndex) {
                        for (index in firstIndex..lastIndex) {
                            val fraction = if (lastIndex == firstIndex) 0f else
                                (index - firstIndex).toFloat() / (lastIndex - firstIndex).toFloat()
                            val x = rect.left + rect.width() * fraction
                            val normalized = waveform[index].coerceIn(0f, 1f)
                            val y = baselineY - normalized * maxWaveHeight
                            lineTo(x, y)
                        }
                    }
                    lineTo(rect.right, baselineY)
                    close()
                }
                val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    style = Paint.Style.FILL
                }
                canvas.drawPath(waveformPath, wavePaint)
            }

            // Visual fade handles: shaded wedges show the exact fade duration on the clip.
            val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val fadeInWidth = (rect.width() * clip.fadeInMs.toFloat() /
                clip.durationMs.coerceAtLeast(1L)).coerceIn(0f, rect.width())
            val fadeOutWidth = (rect.width() * clip.fadeOutMs.toFloat() /
                clip.durationMs.coerceAtLeast(1L)).coerceIn(0f, rect.width())
            if (fadeInWidth > 0f) {
                fadePaint.shader = android.graphics.LinearGradient(
                    rect.left, 0f, rect.left + fadeInWidth, 0f,
                    0xE6000806.toInt(), 0x00002018,
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawRect(rect.left, rect.top, rect.left + fadeInWidth, rect.bottom, fadePaint)
                fadePaint.shader = null
            }
            if (fadeOutWidth > 0f) {
                fadePaint.shader = android.graphics.LinearGradient(
                    rect.right - fadeOutWidth, 0f, rect.right, 0f,
                    0x00002018, 0xE6000806.toInt(),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawRect(rect.right - fadeOutWidth, rect.top, rect.right, rect.bottom, fadePaint)
                fadePaint.shader = null
            }

            if (clip.id == selectedClipId) {
                canvas.drawRoundRect(rect, 4f * density, 4f * density, selectedPaint)
                val handleWidth = 10f * density
                val handleTop = rect.top + 4f * density
                val handleBottom = rect.bottom - 4f * density
                canvas.drawRoundRect(
                    RectF(rect.left + 2f * density, handleTop, rect.left + handleWidth, handleBottom),
                    2f * density, 2f * density, handlePaint
                )
                canvas.drawRoundRect(
                    RectF(rect.right - handleWidth, handleTop, rect.right - 2f * density, handleBottom),
                    2f * density, 2f * density, handlePaint
                )
            }
            canvas.save()
            canvas.clipRect(rect)
            val availableWidth = (rect.width() - 16f * density).coerceAtLeast(0f)
            var label = clip.name
            while (label.isNotEmpty() && textPaint.measureText(label) > availableWidth) {
                label = label.dropLast(1)
            }
            if (label.length < clip.name.length && label.isNotEmpty()) {
                while (label.isNotEmpty() && textPaint.measureText(label + "…") > availableWidth) {
                    label = label.dropLast(1)
                }
                label += "…"
            }
            if (label.isNotEmpty()) {
                val textX = startX + 8f * density
                val textY = height / 2f + 3.5f * density
                canvas.drawText(label, textX, textY, textStrokePaint)
                canvas.drawText(label, textX, textY, textPaint)
            }
            canvas.restore()
        }

        // Garis magnetik muncul saat awal/ujung audio tepat sejajar dengan target.
        if (!verticalFloatingActive) snapGuideTimeMs?.let { timeMs ->
            val x = controller.timeToX(timeMs)
            if (x in 0f..width.toFloat()) {
                canvas.drawLine(x, 0f, x, height.toFloat(), snapGuidePaint)
            }
        }
    }

    private fun hasCollision(clip: AudioClip, proposedStartMs: Long): Boolean {
        val proposedEndMs = proposedStartMs + clip.durationMs
        return lane.clips.any { other ->
            other.id != clip.id &&
                proposedStartMs < other.endTimeMs &&
                proposedEndMs > other.startTimeMs
        }
    }

    private fun snapTime(clip: AudioClip, proposedStartMs: Long): SnapResult {
        val snapState = TimelineState(
            clips = lane.clips.map { item ->
                EditorClip(
                    id = item.id,
                    mediaUri = "",
                    trackIndex = 0,
                    startTime = item.startTimeMs,
                    duration = item.durationMs,
                    sourceDuration = item.durationMs
                )
            },
            playheadMs = controller.positionMs
        )
        return TimelineSnapEngine.snap(
            proposedTimeMs = proposedStartMs,
            movingClipId = clip.id,
            state = snapState,
            pixelsPerMs = controller.pixelsPerMs,
            tolerancePx = 10f * density,
            extraMarkers = mainVideoSnapTargets().map { TimelineMarker(it, "MAIN_VIDEO") }
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                panFlingAnimator?.cancel()
                panFlingAnimator = null
                panVelocityTracker?.recycle()
                panVelocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                downX = event.x
                downY = event.rawY
                lastTouchX = event.x
                longPressTriggered = false
                isScrollingTimeline = false
                snapGuideTimeMs = null
                touchedClip = clipAt(event.x)
                selectedClipId = touchedClip?.id
                gestureMode = 0
                trimUndoStarted = false
                touchedClip?.let { clip ->
                    originStartMs = clip.startTimeMs
                    originDurationMs = clip.durationMs
                    originSourceStartMs = clip.sourceStartMs
                    trimOriginOffsetPx = controller.offsetPx
                    val left = controller.timeToX(clip.startTimeMs)
                    val right = controller.timeToX(clip.endTimeMs)
                    val edge = 26f * density
                    gestureMode = when {
                        event.x - left <= edge -> 2
                        right - event.x <= edge -> 3
                        else -> 1
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (gestureMode == 1) handler.postDelayed(longPressRunnable, 500L)
                }
                onClipSelected(touchedClip)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                panVelocityTracker?.addMovement(event)
                val trimClip = touchedClip
                if (trimClip != null && (gestureMode == 2 || gestureMode == 3)) {
                    if (controller.pixelsPerMs <= 0f) return true
                    trimAutoScroller.update(event.x, event.y, event.downTime)
                    val deltaMs = ((event.x - downX + controller.offsetPx - trimOriginOffsetPx) / controller.pixelsPerMs).toLong()
                    if (deltaMs != 0L && !trimUndoStarted) {
                        trimUndoStarted = true
                        onClipTrimStart(trimClip)
                    }
                    if (gestureMode == 2) {
                        val speed = trimClip.speed.coerceIn(0.25f, 4f)
                        val minStart = (originStartMs -
                            (originSourceStartMs / speed).toLong()).coerceAtLeast(0L)
                        val previousBoundary = lane.clips.asSequence()
                            .filter { it.id != trimClip.id && it.endTimeMs <= originStartMs }
                            .maxOfOrNull { it.endTimeMs } ?: 0L
                        val lowerBound = maxOf(minStart, previousBoundary)
                        val rawStart = (originStartMs + deltaMs)
                            .coerceIn(lowerBound, originStartMs + originDurationMs - 100L)
                        val snap = TrimSnapEngine.snap(rawStart, controller.positionMs, mainVideoSnapTargets(), controller.pixelsPerMs, 10f * density)
                        val proposedStart = snap.timeMs.coerceIn(lowerBound, originStartMs + originDurationMs - 100L)
                        snapGuideTimeMs = snap.targetTimeMs
                        val proposedSourceStart = (originSourceStartMs +
                            ((proposedStart - originStartMs) * speed).toLong()).coerceAtLeast(0L)
                        val proposedDuration = originStartMs + originDurationMs - proposedStart
                        val overlaps = lane.clips.any { other ->
                            other.id != trimClip.id &&
                                proposedStart < other.endTimeMs &&
                                proposedStart + proposedDuration > other.startTimeMs
                        }
                        if (!overlaps) {
                            trimClip.startTimeMs = proposedStart
                            trimClip.sourceStartMs = proposedSourceStart
                            trimClip.durationMs = proposedDuration
                        }
                    } else {
                        val speed = trimClip.speed.coerceIn(0.25f, 4f)
                        val maxDuration = ((trimClip.sourceDurationMs - originSourceStartMs)
                            .coerceAtLeast(0L) / speed).toLong().coerceAtLeast(100L)
                        val nextBoundary = lane.clips.asSequence()
                            .filter { it.id != trimClip.id && it.startTimeMs >= originStartMs + originDurationMs }
                            .minOfOrNull { it.startTimeMs } ?: Long.MAX_VALUE
                        val maxEnd = minOf(originStartMs + maxDuration, nextBoundary)
                        val rawEnd = (originStartMs + originDurationMs + deltaMs)
                        val snap = TrimSnapEngine.snap(rawEnd, controller.positionMs, mainVideoSnapTargets(), controller.pixelsPerMs, 10f * density)
                        val proposedEnd = snap.timeMs.coerceIn(originStartMs + 100L, maxEnd.coerceAtLeast(originStartMs + 100L))
                        snapGuideTimeMs = snap.targetTimeMs
                        val proposedDuration = proposedEnd - originStartMs
                        val overlaps = lane.clips.any { other ->
                            other.id != trimClip.id &&
                                originStartMs < other.endTimeMs &&
                                proposedEnd > other.startTimeMs
                        }
                        if (!overlaps) trimClip.durationMs = proposedDuration
                    }
                    invalidate()
                    return true
                }
                if (!longPressTriggered) {
                    val dxFromDown = event.x - downX
                    if (abs(dxFromDown) > 8f * density) {
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (!isScrollingTimeline && abs(dxFromDown) > 8f * density) {
                        isScrollingTimeline = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (isScrollingTimeline) {
                        val dx = event.x - lastTouchX
                        applyTimelinePan(dx)
                        lastTouchX = event.x
                    }
                    return true
                }

                val clip = touchedClip ?: return true
                if (controller.pixelsPerMs <= 0f) return true
                dragAutoScroller.update(event.x, event.y, event.downTime)

                // Posisi dihitung dari titik awal gesture, bukan akumulasi delta.
                // Ini mencegah gerakan tersendat setelah jari tertahan collision.
                val horizontalEdgeZone = event.x <= 44f * density || event.x >= width - 44f * density
                if (horizontalEdgeZone && verticalFloatingActive) {
                    floatingClip?.remove()
                    floatingClip = null
                    verticalFloatingActive = false
                }
                val verticalDelta = event.rawY - downY
                val horizontalDelta = event.x - downX
                if (!horizontalEdgeZone && !verticalFloatingActive && abs(verticalDelta) >= 14f * density &&
                    abs(verticalDelta) > abs(horizontalDelta) * 0.65f
                ) {
                    verticalFloatingActive = true
                    floatingClip = TimelineFloatingClip(
                        this,
                        (clip.durationMs * controller.pixelsPerMs).coerceAtLeast(24f * density),
                        (height - 6f * density).coerceAtLeast(18f * density),
                        (downX - controller.timeToX(clip.startTimeMs)).coerceAtLeast(0f),
                        0xFF168B65.toInt(), clip.name
                    )
                }
                val rawProposed = clipDragController.proposedStartMs(event.x, controller.offsetPx, controller.pixelsPerMs)
                val snapped = snapTime(clip, rawProposed)
                val snappedStart = snapped.timeMs.coerceAtLeast(0L)

                val useSnap = snapped.snapped && (verticalFloatingActive || !hasCollision(clip, snappedStart))
                val finalStart = if (useSnap) snappedStart else rawProposed
                val finalStartSafe = if (verticalFloatingActive || !hasCollision(clip, finalStart)) {
                    finalStart
                } else {
                    // Drag horizontal biasa tetap berhenti di posisi valid terakhir.
                    clip.startTimeMs
                }

                snapGuideTimeMs = if (useSnap && finalStartSafe == snappedStart) {
                    snapped.targetTimeMs
                } else null

                if (finalStartSafe != clip.startTimeMs && (verticalFloatingActive || !hasCollision(clip, finalStartSafe))) {
                    clip.startTimeMs = finalStartSafe
                    lastAppliedStartMs = finalStartSafe
                    onClipMoved()
                }
                if (verticalFloatingActive) floatingClip?.updateAtTimelineX(this, controller.timeToX(clip.startTimeMs), event.rawY)
                lastTouchX = event.x
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                val preserveDragViewport = longPressTriggered
                trimAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                dragAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                panVelocityTracker?.addMovement(event)
                handler.removeCallbacks(longPressRunnable)
                if (isScrollingTimeline) {
                    panVelocityTracker?.computeCurrentVelocity(1000)
                    startTimelineFling(panVelocityTracker?.xVelocity ?: 0f)
                }
                panVelocityTracker?.recycle()
                panVelocityTracker = null
                parent?.requestDisallowInterceptTouchEvent(false)
                if (longPressTriggered) {
                    floatingClip?.remove(); floatingClip = null
                    touchedClip?.let { onClipDropped(it, event.rawY) }
                    controller.endLayerClipDrag()
                }
                if (trimUndoStarted) {
                    touchedClip?.let { clip ->
                        val target = if (gestureMode == 2) clip.startTimeMs else clip.endTimeMs
                        controller.positionMs = target
                        controller.centerPlayhead()
                        onTimelineScrolled(target)
                        onClipTrimFinish(clip)
                    }
                }
                val tappedClip = touchedClip
                val isCleanTap = tappedClip != null && !isScrollingTimeline &&
                    !longPressTriggered && !trimUndoStarted &&
                    abs(event.x - downX) <= 8f * density
                if (isCleanTap) tappedClip?.let { onClipTapped(it) }
                isScrollingTimeline = false
                if (longPressTriggered) controller.endLayerClipDrag()
                longPressTriggered = false
                clipDragController.reset()
                verticalFloatingActive = false
                floatingClip?.remove(); floatingClip = null
                touchedClip = null
                gestureMode = 0
                trimUndoStarted = false
                snapGuideTimeMs = null
                invalidate()
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                val preserveDragViewport = longPressTriggered
                trimAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                dragAutoScroller.stop(preserveScrollPosition = preserveDragViewport)
                panFlingAnimator?.cancel()
                panFlingAnimator = null
                panVelocityTracker?.recycle()
                panVelocityTracker = null
                handler.removeCallbacks(longPressRunnable)
                isScrollingTimeline = false
                if (longPressTriggered) controller.endLayerClipDrag()
                longPressTriggered = false
                clipDragController.reset()
                verticalFloatingActive = false
                floatingClip?.remove(); floatingClip = null
                parent?.requestDisallowInterceptTouchEvent(false)
                touchedClip = null
                gestureMode = 0
                trimUndoStarted = false
                snapGuideTimeMs = null
                invalidate()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
