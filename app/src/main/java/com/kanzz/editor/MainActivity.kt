
package com.kanzz.editor

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.metrics.LogSessionId
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.audio.ChannelMixingMatrix
import com.cupcake.scrubengine.ScrubMode

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import androidx.media3.transformer.Composition
import androidx.media3.common.Format
import androidx.media3.transformer.Codec
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoFrameAggregationParameters
import androidx.media3.transformer.VideoEncoderSettings
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ProgressHolder
import androidx.media3.effect.Presentation
import androidx.media3.effect.DefaultGlFrameProcessor
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.CanvasOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.RgbMatrix
import androidx.media3.transformer.Effects
import com.kanzz.editor.gs.GsFrameSequenceWorker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.roundToLong
import kotlin.math.roundToInt
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.atan2
import kotlin.math.sqrt


private data class ExportSourceProfile(
    val uri: String,
    val width: Int,
    val height: Int,
    val frameRate: Float
) {
    val resolutionLabel: String get() = "${width}×${height}"
    val fpsLabel: String get() = if (frameRate > 0f) {
        String.format(Locale.US, "%.2f FPS", frameRate)
    } else {
        "FPS tidak diketahui"
    }
}

private data class ActionCutReference(
    val id: String, val name: String, val bitmap: Bitmap, val sourceTimeMs: Long?,
    val roiLeft: Float = 0f, val roiTop: Float = 0f,
    val roiRight: Float = 1f, val roiBottom: Float = 1f
)

private data class ExportTextSnapshot(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val text: String,
    val typeface: Typeface,
    val color: Int,
    val opacity: Float,
    val scale: Float,
    val positionX: Float,
    val positionY: Float,
    val rotation: Float,
    val zoomInDurationMs: Long,
    val zoomOutDurationMs: Long,
    val zoomInMode: Int,
    val zoomOutMode: Int,
    val autoCaptionSegment: Boolean
)

data class VideoProject(
    var id: String,
    var name: String,
    var uri: String,
    var position: Long = 0L,
    var muted: Boolean = false
)

@OptIn(UnstableApi::class, ExperimentalApi::class)
class MainActivity : AppCompatActivity() {

    private val bg = Color.rgb(16, 16, 16)
    private val panel = Color.rgb(34, 34, 34)
    private val green = Color.rgb(24, 213, 138)

    private lateinit var player: ExoPlayer
    // Decoder terpisah khusus scrub; tidak mengambil alih audio/player utama.
    private var dedicatedScrubPlayer: ExoPlayer? = null
    private var dedicatedScrubProxyActive = false
    private var dedicatedScrubProxyClipId: String? = null
    private var dedicatedScrubProxyUri: String? = null
    private var dedicatedScrubVisualPipelineSignature: String? = null
    private lateinit var playerView: PlayerView
    private var scrubEngineTextureHost: CupcakeScrubEngineTextureHost? = null
    private var scrubEngineAdapter: CupcakeScrubEngineAdapter? = null
    private var scrubRendererBridge: CupcakePreviewRendererLifecycleBridge? = null
    private var scrubRequestCoordinator: CupcakeScrubRequestCoordinator? = null
    private var activityIsResumed = false
    private var nativePreviewRetained = false
    private var keepNativePreviewUntilExoFirstFrame = false
    // Preview gambar timeline memakai ImageView mandiri, bukan ImageRenderer Media3.
    private var mainStillImageView: ImageView? = null
    // Frame cache khusus scrubbing; terpisah dari thumbnail timeline dan still-image cache.
    private var scrubPreviewImageView: ImageView? = null
    private var scrubPreviewCacheIfCreated: ScrubPreviewCache? = null
    private val scrubPreviewCache by lazy {
        ScrubPreviewCache(this).also { scrubPreviewCacheIfCreated = it }
    }
    private var scrubPreviewRequestId = 0
    private var lastScrubPreviewRequestKey: String? = null
    private var lastScrubPreviewClipId: String? = null
    private val mainStillImageExecutor = Executors.newSingleThreadExecutor()
    private val mainStillImageCache = object : android.util.LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private var requestedMainStillImageUri: String? = null
    private var mainStillImageRequestId = 0
    // GL preview is isolated; the main player remains master clock/audio.
    private var glTransitionPreviewView: GlTransitionPreviewView? = null
    private var glTransitionPreviewSession: GlTransitionPreviewPlaybackSession? = null
    private var glTransitionPreviewShowing = false
    private data class OverlayPreviewSession(
        val player: ExoPlayer,
        val view: PlayerView,
        var preparedClipId: String? = null,
        var preparedSourceUri: String? = null,
        var lastClockSyncAtMs: Long = 0L,
        var lastHardSeekAtMs: Long = 0L,
        var lastMasterSpeed: Float = 1f,
        var effectSignature: String? = null,
        var chromaKeyEffect: ChromaKeyGlEffect? = null,
        val dreamyPreviewState: DreamyPreviewState = DreamyPreviewState(),
        var lastChromaRefreshAtMs: Long = 0L,
        var previewCropSignature: String? = null,
        // Keep only the newest target while the overlay decoder is busy.
        var pendingScrubLocalPositionMs: Long = -1L,
        var scrubSeekRunnable: Runnable? = null,
        var lastScrubSeekDispatchAtMs: Long = 0L,
        var scrubSeekInFlight: Boolean = false,
        var expectedScrubFramePositionUs: Long = C.TIME_UNSET,
        @Volatile var scrubSeekDispatchNanoTime: Long = 0L,
        var wasScrubbing: Boolean = false,
        var scrubDiagnosticStartedNs: Long = 0L,
        var scrubFrameCallbackCount: Int = 0,
        var scrubFrameIntervalTotalNs: Long = 0L,
        var scrubFrameIntervalSamples: Int = 0,
        var scrubLastFrameCallbackNs: Long = 0L,
        var scrubRequestCount: Int = 0,
        var scrubMatchedFrameCount: Int = 0,
        var scrubRequestLatencyTotalNs: Long = 0L,
        var scrubRequestLatencyMaxNs: Long = 0L,
        var scrubGateTimeoutCount: Int = 0,
        var failed: Boolean = false
    )
    private val overlayPreviewSessions = linkedMapOf<String, OverlayPreviewSession>()
    private var overlayPreviewSuspendedForExport = false
    private var mainPreviewSuspendedForExport = false
    private var mainPreviewExportPositionMs = 0L

    private fun suspendMainPreviewForExport() {
        overlayPreviewSuspendedForExport = true
        if (mainPreviewSuspendedForExport) {
            clearOverlayPreviewSessions()
            return
        }
        mainPreviewExportPositionMs = runCatching {
            if (::timelineController.isInitialized) timelineController.positionMs
            else currentTimelinePosition()
        }.getOrDefault(0L).coerceAtLeast(0L)
        if (::player.isInitialized) player.pause()
        hideScrubPreviewFrame()
        clearOverlayPreviewSessions()
        if (::playerView.isInitialized) playerView.player = null
        mainStillImageRequestId++
        requestedMainStillImageUri = null
        mainStillImageView?.apply {
            setImageDrawable(null)
            tag = null
            visibility = View.GONE
        }
        mainStillImageCache.evictAll()
        mainPreviewSuspendedForExport = true
        recordPlaybackDiagnostic(
            "EXPORT_PREVIEW_SUSPENDED position=${mainPreviewExportPositionMs}ms " +
                "playerState=${if (::player.isInitialized) player.playbackState else -1} " +
                "bitmapCacheBytes=${mainStillImageCache.size()}"
        )
    }

    private fun restoreMainPreviewAfterExport() {
        overlayPreviewSuspendedForExport = false
        if (!mainPreviewSuspendedForExport) {
            handler.post { syncOverlayVideoPreview() }
            return
        }
        mainPreviewSuspendedForExport = false
        if (::playerView.isInitialized && ::player.isInitialized) {
            playerView.setKeepContentOnPlayerReset(true)
            playerView.player = player
        }
        val restorePosition = mainPreviewExportPositionMs
        recordPlaybackDiagnostic(
            "EXPORT_PREVIEW_RESTORED position=${restorePosition}ms " +
                "playerState=${if (::player.isInitialized) player.playbackState else -1}"
        )
        handler.post {
            if (isFinishing || isDestroyed) return@post
            if (::timelineController.isInitialized) syncMainTimelineImagePreview(restorePosition)
            syncOverlayVideoPreview()
        }
    }


    // Urutan kelompok visual disimpan terpisah dari data clip/timeline.
    // Nilai awal: Effect di bawah Overlay, Text paling depan.
    private val visualLayerOrder = mutableListOf("EFFECT", "OVERLAY", "TEXT")
    private var overlayCropModeEnabled = false
    private lateinit var timeline: TimelineView
    private lateinit var timelineController: SharedTimelineController
    private lateinit var audioTracksContainer: LinearLayout
    private lateinit var audioTracksScroll: ScrollView
    private lateinit var textTracksScroll: ScrollView
    private lateinit var overlayVideoTracksScroll: ScrollView
    private lateinit var overlayVideoTracksContainer: LinearLayout
    private val overlayVideoClips = mutableListOf<OverlayVideoClip>()
    private var selectedOverlayVideoClipId: String? = null
    private var overlaySelectionOverlay: OverlayVideoSelectionView? = null
    private lateinit var audioTimelineFrame: FrameLayout
    private lateinit var previewTextOverlay: TextView
    private lateinit var textSelectionOverlay: View
    private lateinit var videoSelectionOverlay: View
    private val additionalTextPreviewViews = mutableMapOf<String, TextView>()
    private lateinit var thisTextTracksContainer: LinearLayout
    private lateinit var genericLayerPlaceholder: TextView
    private lateinit var fontPickerPanel: LinearLayout
    private lateinit var presetTextPanel: LinearLayout
    private lateinit var fontPickerAnchorView: View
    private lateinit var previewFrameContainer: FrameLayout
    private lateinit var editorOverlayRoot: FrameLayout
    private var fontPickerOriginalFont: String? = null
    private var fontPickerClipId: String? = null
    private val textClipManager = TextClipManager()
    private val effectClipManager = EffectClipManager()
    private var selectedEffectClipId: String? = null
    private var effectDragUndoSaved = false
    private lateinit var effectTracksScroll: ScrollView
    private lateinit var thisEffectTracksContainer: LinearLayout
    private var selectedTextClipId: String? = null
    private var textDragUndoSaved = false
    private var activeLayerGroup = "AUDIO"
    private val audioTrackViews = mutableMapOf<String, AudioTrackView>()
    private val lockedTimelineLayers = linkedSetOf<String>()
    private val timelineLayerLockButtons = mutableMapOf<String, View>()
    private var mainAudioToggleButton: View? = null

    private fun updateTimelineLayerLockPositions() {
        if (!::timelineController.isInitialized) return
        // Ikon mengikuti koordinat waktu nol pada seluruh track, sama seperti isi klip.
        val x = -timelineController.offsetPx -
            timelineController.viewportWidthPx / 2f - dp(38)
        timelineLayerLockButtons.values.forEach { button ->
            button.translationX = x
        }
        mainAudioToggleButton?.translationX = x
    }

    private fun createMainAudioToggleButton(): View {
        return object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val cx = width / 2f
                val cy = height / 2f
                paint.color = if (muteAudio) Color.rgb(255, 65, 75) else Color.WHITE
                paint.style = Paint.Style.FILL
                val speaker = Path().apply {
                    moveTo(cx - dp(9), cy - dp(4))
                    lineTo(cx - dp(4), cy - dp(4))
                    lineTo(cx + dp(3), cy - dp(10))
                    lineTo(cx + dp(3), cy + dp(10))
                    lineTo(cx - dp(4), cy + dp(4))
                    lineTo(cx - dp(9), cy + dp(4))
                    close()
                }
                canvas.drawPath(speaker, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(2).toFloat()
                paint.strokeCap = Paint.Cap.ROUND
                if (muteAudio) {
                    canvas.drawLine(cx + dp(5), cy - dp(7), cx + dp(12), cy + dp(7), paint)
                    canvas.drawLine(cx + dp(12), cy - dp(7), cx + dp(5), cy + dp(7), paint)
                } else {
                    canvas.drawArc(RectF(cx, cy - dp(7), cx + dp(11), cy + dp(7)), -65f, 130f, false, paint)
                    canvas.drawArc(RectF(cx - dp(1), cy - dp(11), cx + dp(17), cy + dp(11)), -65f, 130f, false, paint)
                }
            }
        }.apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(30, 32, 34))
                setStroke(dp(1), Color.rgb(72, 75, 77))
                cornerRadius = dp(7).toFloat()
            }
            elevation = dp(8).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = if (muteAudio) "Aktifkan audio video utama" else "Matikan audio video utama"
            setOnClickListener {
                muteAudio = !muteAudio
                player.volume = if (muteAudio) 0f else 1f
                currentProject?.muted = muteAudio
                contentDescription = if (muteAudio) "Aktifkan audio video utama" else "Matikan audio video utama"
                invalidate()
                saveCurrentProject()
            }
        }.also { mainAudioToggleButton = it }
    }
    private fun layerLockKey(type: String, lane: String) = "$type#$lane"
    private fun isTimelineLayerLocked(type: String, lane: String) = layerLockKey(type, lane) in lockedTimelineLayers

    private fun createLayerLockRow(content: View, lockKey: String, heightPx: Int = -1): FrameLayout {
        val row = FrameLayout(this)
        row.addView(content, FrameLayout.LayoutParams(-1, heightPx))
        val button = object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val locked = lockKey in lockedTimelineLayers
                paint.color = if (locked) Color.rgb(255, 65, 75) else Color.WHITE
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(2).toFloat()
                paint.strokeCap = Paint.Cap.ROUND
                val cx = width / 2f
                val cy = height / 2f
                canvas.drawRoundRect(RectF(cx-dp(7), cy-dp(1), cx+dp(7), cy+dp(10)), dp(2).toFloat(), dp(2).toFloat(), paint)
                val shackle = Path().apply {
                    moveTo(cx-dp(5), cy-dp(1))
                    lineTo(cx-dp(5), cy-dp(5))
                    quadTo(cx-dp(5), cy-dp(11), cx, cy-dp(11))
                    if (locked) {
                        quadTo(cx+dp(5), cy-dp(11), cx+dp(5), cy-dp(5))
                        lineTo(cx+dp(5), cy-dp(1))
                    } else {
                        quadTo(cx+dp(5), cy-dp(11), cx+dp(5), cy-dp(6))
                    }
                }
                canvas.drawPath(shackle, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy+dp(4), dp(2).toFloat(), paint)
            }
        }.apply {
            isClickable = true; isFocusable = true
            contentDescription = if (lockKey in lockedTimelineLayers) "Buka kunci layer" else "Kunci layer"
            setOnClickListener {
                if (!lockedTimelineLayers.add(lockKey)) lockedTimelineLayers.remove(lockKey)
                contentDescription = if (lockKey in lockedTimelineLayers) "Buka kunci layer" else "Kunci layer"
                invalidate(); saveCurrentProject()
            }
        }
        row.addView(button, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        timelineLayerLockButtons[lockKey] = button
        updateTimelineLayerLockPositions()
        return row
    }
    private val audioPlayers = mutableMapOf<String, ExoPlayer>()
    private val audioGainProcessors = mutableMapOf<String, GainAudioProcessor>()
    private var volumePreviewPlayer: ExoPlayer? = null
    private var volumePreviewGain: GainAudioProcessor? = null
    private var videoGainProcessor: GainAudioProcessor? = null
    private var exportTransformer: Transformer? = null
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private var glTransitionRenderQueue: GlTransitionProductionRenderQueue? = null
    private var glTransitionReadyAssets: Map<String, File>? = null
    private var glTransitionRenderDialog: androidx.appcompat.app.AlertDialog? = null
    // Penyalinan file dan pembacaan metadata hasil export tidak boleh membebani UI thread.
    private val exportFinalizeExecutor = Executors.newSingleThreadExecutor()
    private val gsProcessingExecutor = Executors.newSingleThreadExecutor()
    private var exportDialog: androidx.appcompat.app.AlertDialog? = null
    private var exportProgressBar: ProgressBar? = null
    private var exportProgressText: TextView? = null
    private val exportProgressHolder = ProgressHolder()
    private val exportProgressRunnable = object : Runnable {
        override fun run() {
            val activeTransformer = exportTransformer ?: return
            val state = activeTransformer.getProgress(exportProgressHolder)
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                exportProgressBar?.progress = exportProgressHolder.progress
                exportProgressText?.text = "Mengekspor ${exportProgressHolder.progress}%"
            }
            if (state != Transformer.PROGRESS_STATE_NOT_STARTED &&
                state != Transformer.PROGRESS_STATE_UNAVAILABLE) {
                handler.postDelayed(this, 350L)
            }
        }
    }

    private lateinit var timeLabel: TextView
    private lateinit var toolsContainer: LinearLayout
    private lateinit var playButton: TextView

    private val actionCutReferences = mutableListOf(
        ActionCutReference(
            "builtin_skull", "TENGKORAK BAWAAN", ActionCutSkullTemplate.create(), null
        )
    )
    private val actionCutDetections = mutableListOf<ActionCutMatch>()
    private val actionCutSelectedMatchKeys = linkedSetOf<String>()
    private var actionCutBeforeMs = 2000
    private var actionCutAfterMs = 1500
    private var actionCutSensitivity = 85
    private var actionCutScanIntervalMs = 500
    private var actionCutUsePointOcr = false
    private var actionCutUsePlayerNameOcr = false
    private var actionCutPlayerName = ""
    private var actionCutMinimumPoints = 200
    private var actionCutPointsRoi = RectF(0f, 0f, 1f, 1f)
    private var actionCutNameRoi = RectF(0f, 0f, 1f, 1f)
    private var actionCutPointsRoiConfigured = false
    private var actionCutNameRoiConfigured = false
    private var actionCutRunning = false
    private var actionCutCancelFlag: java.util.concurrent.atomic.AtomicBoolean? = null

    private val projects = mutableListOf<VideoProject>()

    // AUDIO CLIPS
    private val audioClipManager = AudioClipManager()
    private val audioLibraryExecutor = Executors.newSingleThreadExecutor()
    private val videoClipManager = VideoClipManager()

    /** Durasi kerja timeline mencakup video utama dan seluruh jenis layer. */
    private fun projectDurationMs(): Long = maxOf(
        videoClipManager.durationMs,
        overlayVideoClips.maxOfOrNull { it.endTimeMs } ?: 0L,
        textClipManager.clips.maxOfOrNull { it.endTimeMs } ?: 0L,
        effectClipManager.clips.maxOfOrNull { it.endTimeMs } ?: 0L,
        audioClipManager.clips.maxOfOrNull { it.endTimeMs } ?: 0L
    )

    // Playlist preview dapat menggabungkan klip berurutan dari sumber yang sama.
    // Klip timeline tetap terpisah agar editing dan penyimpanan project tidak berubah.
    private data class PlaybackGroup(
        val clips: List<VideoClip>,
        val mediaUri: String,
        val sourceStartMs: Long,
        val sourceEndMs: Long,
        val usesProxy: Boolean
    )
    private var playbackGroups: List<PlaybackGroup> = emptyList()

    // Posisi tail tetap aktif saat dijeda agar scrub manual tidak kembali ke posisi ExoPlayer.
    private var isLayerTailPositionActive = false
    private var isLayerTailPlaying = false
    private var layerTailPositionMs = 0L
    private var layerTailStartedAtElapsedMs = 0L

    private fun setLayerTailPreview(active: Boolean) {
        if (::previewFrameContainer.isInitialized) {
            // Background hitam menjadi dasar preview ketika playhead sudah melewati
            // akhir video utama. Layer overlay tetap berada di atas background ini.
            previewFrameContainer.setBackgroundColor(Color.BLACK)
        }
        if (::playerView.isInitialized) {
            // Gunakan visibility, bukan alpha: SurfaceView milik ExoPlayer dapat
            // tetap menampilkan buffer frame terakhir meskipun alpha dibuat 0.
            // INVISIBLE mempertahankan ukuran/layout PlayerView tanpa membiarkan
            // frame terakhir muncul atau berkedip selama scrubbing di area tail.
            playerView.visibility = if (active) View.INVISIBLE else View.VISIBLE
            playerView.alpha = 1f
        }
    }

    private fun startLayerTailPlayback() {
        val mainEnd = videoClipManager.durationMs
        val projectEnd = projectDurationMs()
        if (projectEnd <= mainEnd) return
        player.pause()
        player.playWhenReady = false
        isLayerTailPositionActive = true
        isLayerTailPlaying = true
        layerTailPositionMs = layerTailPositionMs.coerceIn(mainEnd, projectEnd)
        layerTailStartedAtElapsedMs = SystemClock.elapsedRealtime()
        setLayerTailPreview(true)
        handler.removeCallbacks(layerTailPlaybackRunnable)
        handler.post(layerTailPlaybackRunnable)
        updatePlayButton()
    }

    private fun pauseLayerTailPlayback() {
        if (!isLayerTailPlaying) return
        updateLayerTailPosition()
        isLayerTailPlaying = false
        handler.removeCallbacks(layerTailPlaybackRunnable)
        updatePlayButton()
    }

    private fun updateLayerTailPosition() {
        if (!isLayerTailPlaying) return
        val elapsed = (SystemClock.elapsedRealtime() - layerTailStartedAtElapsedMs).coerceAtLeast(0L)
        layerTailPositionMs = (layerTailPositionMs + elapsed).coerceAtMost(projectDurationMs())
        layerTailStartedAtElapsedMs = SystemClock.elapsedRealtime()
        if (layerTailPositionMs >= projectDurationMs()) {
            isLayerTailPlaying = false
            handler.removeCallbacks(layerTailPlaybackRunnable)
            updatePlayButton()
        }
    }

    private val layerTailPlaybackRunnable = object : Runnable {
        override fun run() {
            if (!isLayerTailPlaying) return
            updateLayerTailPosition()
            // Durasi controller harus selalu mengikuti ujung layer terjauh.
            // Tanpa sinkronisasi ini setPosition/xToTime terjepit di akhir video utama.
            timelineController.setDuration(projectDurationMs())
            timelineController.setPosition(layerTailPositionMs)
            updateTime()
            syncAudioPlayback()
            if (isLayerTailPlaying) handler.postDelayed(this, 33L)
        }
    }

    private var selectedVideoClipId: String? = null

    private var currentProject: VideoProject? = null
    private var videoUri: Uri? = null

    private var muteAudio = false
    private var mainVideoMasterVolume = 1f
    private var videoSelected = false
    private var selectedAudioClipId: String? = null
    private var isCreatingProject = false
    private var editorOpen = false
    private val undoStack = ArrayDeque<Triple<String, String, String>>()
    private val redoStack = ArrayDeque<Triple<String, String, String>>()

    private val handler = Handler(Looper.getMainLooper())
    private val autoCutExecutor = Executors.newSingleThreadExecutor()
    private var autoCutRunning = false
    private var autoCutLastSelectedTab = 0
    private var mainToolMenuScrollX = 0
    // Hindari membongkar menu jika jenis menu yang tampil tidak berubah.
    private var renderedToolMenuSignature: String? = null
    private var autoCutCancelFlag: java.util.concurrent.atomic.AtomicBoolean? = null
    @Volatile private var autoCutWorker: java.util.concurrent.Future<*>? = null

    private var playbackListener: Player.Listener? = null

    // Diagnostik sementara untuk mengukur jeda antar-klip tanpa mengubah jalur playback.
    private val playbackDiagnosticEntries = ArrayDeque<String>()
    private var lastTransitionElapsedMs = 0L
    private var lastTransitionItemIndex = C.INDEX_UNSET

    private fun recordPlaybackDiagnostic(message: String) {
        val line = "${SystemClock.elapsedRealtime()}ms | $message"
        synchronized(playbackDiagnosticEntries) {
            playbackDiagnosticEntries.addLast(line)
            while (playbackDiagnosticEntries.size > 160) {
                playbackDiagnosticEntries.removeFirst()
            }
        }
        Log.d("CAPCAKE_RENDER", line)
    }

    private fun recordScrubEngineDiagnostic(message: String) { recordPlaybackDiagnostic("SCRUB_ENGINE $message") }

    private fun resetPlaybackDiagnostics() {
        synchronized(playbackDiagnosticEntries) { playbackDiagnosticEntries.clear() }
        CapcakeGlDiagnostics.reset()
        overlayPreviewSessions.values.forEach { session ->
            session.scrubDiagnosticStartedNs = 0L
            session.scrubFrameCallbackCount = 0
            session.scrubFrameIntervalTotalNs = 0L
            session.scrubFrameIntervalSamples = 0
            session.scrubLastFrameCallbackNs = 0L
            session.scrubRequestCount = 0
            session.scrubMatchedFrameCount = 0
            session.scrubRequestLatencyTotalNs = 0L
            session.scrubRequestLatencyMaxNs = 0L
            session.scrubGateTimeoutCount = 0
        }
        recordPlaybackDiagnostic("DIAGNOSTICS_RESET")
    }

    private fun buildPlaybackDiagnosticReport(): String {
        val playbackReport = synchronized(playbackDiagnosticEntries) {
            playbackDiagnosticEntries.joinToString("\n")
        }
        return listOf(playbackReport, CapcakeGlDiagnostics.snapshot())
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    private fun installScrubEngineLifecycleBridge(previewFrame: FrameLayout) {
        releaseScrubEngineLifecycleBridge()
        val host = CupcakeScrubEngineTextureHost(this).apply { visibility = View.VISIBLE; alpha = 0f; isClickable = false; isFocusable = false }
        val contentFrame = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        if (contentFrame != null) {
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncScrubEngineHostGeometry() }
            contentFrame.addOnLayoutChangeListener(listener); playerView.addOnLayoutChangeListener(listener); previewFrame.addOnLayoutChangeListener(listener)
        }
        val adapter = CupcakeScrubEngineAdapter(this, videoClipManager)
        val bridge = CupcakePreviewRendererLifecycleBridge(host = host, adapter = adapter,
            visibility = object : CupcakePreviewRendererLifecycleBridge.RendererVisibility {
                override fun showExoPlayer() { playerView.visibility = View.VISIBLE; recordScrubEngineDiagnostic("EXOPLAYER_VISIBLE") }
                override fun hideExoPlayer() { playerView.visibility = View.INVISIBLE; recordScrubEngineDiagnostic("EXOPLAYER_HIDDEN") }
                override fun showScrubEngine() { host.visibility = View.VISIBLE; host.alpha = 1f; recordScrubEngineDiagnostic("NATIVE_RENDERER_VISIBLE") }
                override fun hideScrubEngine() {
                    host.visibility = View.VISIBLE
                    host.alpha = if (keepNativePreviewUntilExoFirstFrame) 1f else 0f
                    recordScrubEngineDiagnostic(if (keepNativePreviewUntilExoFirstFrame) "NATIVE_RENDERER_RETAINED_FOR_EXO_FIRST_FRAME" else "NATIVE_RENDERER_HIDDEN")
                }
            },
            onDiagnostic = { recordScrubEngineDiagnostic("BRIDGE $it") })
        previewFrame.addView(host, 1, FrameLayout.LayoutParams(-1, -1))
        scrubEngineTextureHost = host; scrubEngineAdapter = adapter; scrubRendererBridge = bridge
        scrubRequestCoordinator = CupcakeScrubRequestCoordinator(adapter = adapter, bridge = bridge,
            onExoPlayerFallback = { positionMs ->
                nativePreviewRetained = false; player.setSeekParameters(SeekParameters.EXACT); seekTimelinePosition(positionMs)
                handler.postDelayed({ isTimelineScrubbing = false; updateTime() }, 150L)
            },
            onDiagnostic = { recordScrubEngineDiagnostic(it) },
            onNativeSessionSettled = { positionMs ->
                pendingScrubPositionMs = positionMs; timelineController.positionMs = positionMs
                isTimelineScrubbing = false; nativePreviewRetained = true
                recordScrubEngineDiagnostic("NATIVE_PREVIEW_RETAINED positionMs=$positionMs")
                updateTime(); if (::timeline.isInitialized) timeline.postInvalidateOnAnimation()
            })
        bridge.setFeatureEnabled(true); bridge.setEditorVisible(true); bridge.setActivityResumed(activityIsResumed); bridge.setPlaybackActive(player.isPlaying)
        host.post { syncScrubEngineHostGeometry() }
        recordScrubEngineDiagnostic("NATIVE_RENDERER_ENABLED renderer=EXOPLAYER_UNTIL_FIRST_NATIVE_FRAME")
    }

    private fun syncScrubEngineHostGeometry() {
        val host = scrubEngineTextureHost ?: return
        if (!::playerView.isInitialized || !::previewFrameContainer.isInitialized) return
        val content = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        if (content.width <= 0 || content.height <= 0) return
        var left = 0; var top = 0; var node: View = content
        while (node !== previewFrameContainer) { val parent = node.parent as? View ?: return; left += node.left - parent.scrollX; top += node.top - parent.scrollY; node = parent }
        val lp = host.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != content.width || lp.height != content.height || lp.leftMargin != left || lp.topMargin != top) {
            host.layoutParams = FrameLayout.LayoutParams(content.width, content.height).apply { gravity = Gravity.TOP or Gravity.LEFT; leftMargin = left; topMargin = top }
        }
        host.pivotX = content.pivotX; host.pivotY = content.pivotY; host.scaleX = content.scaleX; host.scaleY = content.scaleY
        host.rotation = content.rotation; host.translationX = content.translationX; host.translationY = content.translationY
    }

    private fun releaseScrubEngineLifecycleBridge() {
        val bridge = scrubRendererBridge; val adapter = scrubEngineAdapter
        scrubRequestCoordinator?.close(); scrubRequestCoordinator = null; scrubRendererBridge = null; scrubEngineTextureHost = null; scrubEngineAdapter = null
        nativePreviewRetained = false; keepNativePreviewUntilExoFirstFrame = false
        if (bridge != null && adapter != null) { bridge.setEditorVisible(false); bridge.close { adapter.release() } } else adapter?.release()
    }

    private fun requestNativeFrameStep(direction: Int, onComplete: ((Boolean, Long) -> Unit)? = null) {
        val adapter = scrubEngineAdapter; val coordinator = scrubRequestCoordinator
        if (adapter == null || coordinator == null) { onComplete?.invoke(false, 17L); return }
        if (player.isPlaying) player.pause()
        val position = if (nativePreviewRetained) pendingScrubPositionMs else currentTimelinePosition()
        val sourcePosition = adapter.resolveTimelinePosition(position)?.sourcePositionMs
        coordinator.stepFrame(positionMs = position, direction = direction,
            onResult = { result ->
                if (!result.success || result.renderedPtsMs < 0L) { onComplete?.invoke(false, 17L); return@stepFrame }
                val frameMs = sourcePosition?.let { kotlin.math.abs(result.renderedPtsMs - it).coerceAtLeast(1L) } ?: 17L
                val stepped = adapter.timelinePositionForSource(position, result.renderedPtsMs, direction) ?: position
                pendingScrubPositionMs = stepped; timelineController.positionMs = stepped
                nativePreviewRetained = true; isTimelineScrubbing = false
                recordScrubEngineDiagnostic("NATIVE_STEP_TIMELINE positionMs=$stepped ptsMs=${result.renderedPtsMs} direction=$direction")
                if (::timeline.isInitialized) timeline.postInvalidateOnAnimation()
                if (::timeLabel.isInitialized) updateTime()
                onComplete?.invoke(true, frameMs)
            }, onFailure = { onComplete?.invoke(false, 17L) })
    }

    private fun diagnosticClipLabel(index: Int): String {
        val group = playbackGroups.getOrNull(index)
        val clip = group?.clips?.firstOrNull() ?: return "item#$index"
        val uriTail = runCatching { Uri.parse(clip.sourceUri).lastPathSegment }.getOrNull()
        val range = if (group.clips.size > 1) " merged=${group.clips.size}" else ""
        return "group#$index clip=${clip.id.take(8)}$range source=${uriTail ?: "unknown"}"
    }

    private fun scrubbingModeParameterSummary(): String {
        val params = player.scrubbingModeParameters
        return "skipCodecFlush=${params.allowSkippingMediaCodecFlush} " +
            "skipKeyFrameReset=${params.allowSkippingKeyFrameReset} " +
            "dynamicScheduling=${params.shouldEnableDynamicScheduling} " +
            "increaseCodecRate=${params.shouldIncreaseCodecOperatingRate} " +
            "decodeOnlyFlag=${params.useDecodeOnlyFlag} " +
            "disabledTracks=${params.disabledTrackTypes} " +
            "fractionalToleranceBefore=${params.fractionalSeekToleranceBefore} " +
            "fractionalToleranceAfter=${params.fractionalSeekToleranceAfter}"
    }

    private val playbackAnalyticsListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            val eventIndex = eventTime.windowIndex
            val activeIndex = if (::player.isInitialized) player.currentMediaItemIndex else eventIndex
            recordPlaybackDiagnostic(
                "DECODER_INIT item=$eventIndex active=$activeIndex " +
                    "name=$decoderName duration=${initializationDurationMs}ms " +
                    "scrubbingMode=${if (::player.isInitialized) player.isScrubbingModeEnabled else false} " +
                    "timelineScrubbing=$isTimelineScrubbing finishing=$scrubFinishing " +
                    "target=${pendingScrubPositionMs}ms " +
                    "eventGroup={${diagnosticClipLabel(eventIndex)}} activeGroup={${diagnosticClipLabel(activeIndex)}}"
            )
            // Jangan sembunyikan exo_image saat decoder baru diinisialisasi.
            // ImageRenderer masih dapat menjadi satu-satunya output visual sampai
            // frame video benar-benar diterima oleh PlayerView.
        }

        override fun onVideoDecoderReleased(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String
        ) {
            val activeIndex = if (::player.isInitialized) player.currentMediaItemIndex else eventTime.windowIndex
            recordPlaybackDiagnostic(
                "DECODER_RELEASE eventItem=${eventTime.windowIndex} activeItem=$activeIndex " +
                    "name=$decoderName eventPosition=${eventTime.eventPlaybackPositionMs}ms " +
                    "playerPosition=${if (::player.isInitialized) player.currentPosition else -1L}ms " +
                    "state=${if (::player.isInitialized) player.playbackState else -1} " +
                    "scrubbingMode=${if (::player.isInitialized) player.isScrubbingModeEnabled else false} " +
                    "timelineScrubbing=$isTimelineScrubbing finishing=$scrubFinishing " +
                    "inFlight=$scrubSeekInFlight target=${pendingScrubPositionMs}ms"
            )
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
        ) {
            recordPlaybackDiagnostic(
                "FORMAT item=${eventTime.windowIndex} mime=${format.sampleMimeType} " +
                    "size=${format.width}x${format.height} fps=${format.frameRate} " +
                    "scrubbingMode=${if (::player.isInitialized) player.isScrubbingModeEnabled else false} " +
                    "timelineScrubbing=$isTimelineScrubbing " +
                    "decoderReuse=${decoderReuseEvaluation ?: "unknown"}"
            )
        }

        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            if (keepNativePreviewUntilExoFirstFrame) {
                keepNativePreviewUntilExoFirstFrame = false; nativePreviewRetained = false
                scrubEngineTextureHost?.alpha = 0f; playerView.visibility = View.VISIBLE
                recordScrubEngineDiagnostic("EXO_FIRST_FRAME_REVEALED renderTimeMs=$renderTimeMs")
            }
            val index = eventTime.windowIndex
            val transitionDelay = if (index == lastTransitionItemIndex && lastTransitionElapsedMs > 0L) {
                (SystemClock.elapsedRealtime() - lastTransitionElapsedMs).toString() + "ms after transition"
            } else {
                "no matching transition timestamp"
            }
            if (groupIsVideo(index) && isTimelineScrubbing &&
                kotlin.math.abs(player.currentPosition - pendingScrubPositionMs) <= 250L
            ) {
                handoffScrubPreviewFrame()
                recordPlaybackDiagnostic("SCRUB_CACHE_HANDOFF item=$index position=${player.currentPosition}ms")
            }
            val frameStepHandoffDeltaMs = kotlin.math.abs(player.currentPosition - pendingScrubPositionMs)
            if (frameStepAwaitingMainFrame &&
                groupIsVideo(index) &&
                frameStepHandoffDeltaMs <= 50L
            ) {
                frameStepAwaitingMainFrame = false
                scrubPreviewImageView?.apply {
                    setImageDrawable(null)
                    visibility = View.GONE
                }
                recordPlaybackDiagnostic(
                    "FRAME_STEP_HANDOFF mainPosition=${player.currentPosition}ms target=${pendingScrubPositionMs}ms " +
                        "delta=${frameStepHandoffDeltaMs}ms"
                )
            }
            if (groupIsVideo(index) && ::playerView.isInitialized) {
                // Media3 PlayerView menampilkan still image pada exo_image di atas TextureView.
                // Pada sebagian transisi ImageRenderer -> video, ImageView itu tidak tersembunyi
                // otomatis sehingga frame video berjalan di belakang gambar yang lama.
                hidePreviewStillImage("first-video-frame", index)
                playerView.setKeepContentOnPlayerReset(true)
            }
            recordPlaybackDiagnostic(
                "FIRST_FRAME item=$index (${diagnosticClipLabel(index)}) $transitionDelay"
            )
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            recordPlaybackDiagnostic(
                "DROPPED_FRAMES item=${eventTime.windowIndex} count=$droppedFrames interval=${elapsedMs}ms"
            )
        }

        override fun onVideoFrameProcessingOffset(
            eventTime: AnalyticsListener.EventTime,
            totalProcessingOffsetUs: Long,
            frameCount: Int
        ) {
            if (frameCount > 0) {
                val averageMs = totalProcessingOffsetUs / frameCount / 1000.0
                recordPlaybackDiagnostic(
                    "FRAME_PROCESSING item=${eventTime.windowIndex} avgOffset=${"%.2f".format(Locale.US, averageMs)}ms frames=$frameCount"
                )
            }
        }

        override fun onIsLoadingChanged(
            eventTime: AnalyticsListener.EventTime,
            isLoading: Boolean
        ) {
            recordPlaybackDiagnostic(
                "LOADING item=${eventTime.windowIndex} loading=$isLoading"
            )
        }

        override fun onVideoCodecError(
            eventTime: AnalyticsListener.EventTime,
            videoCodecError: Exception
        ) {
            recordPlaybackDiagnostic(
                "VIDEO_CODEC_ERROR item=${eventTime.windowIndex} error=${videoCodecError.javaClass.simpleName}: ${videoCodecError.message}"
            )
        }
    }
    // Mencegah callback refresh preview lama menimpa hasil edit yang lebih baru.
    private var previewRefreshGeneration = 0
    // Tahan sinkronisasi posisi dari callback player selama playlist hasil edit dibangun ulang.
    private var isRefreshingEditedPreview = false
    private var selectedPreviewRatio = ""
    // Cache rasio sumber utama agar bingkai seleksi tidak bergantung pada ukuran jendela PlayerView.
    private var cachedMainVideoAspectSourceUri: String? = null
    private var cachedMainVideoAspectRatio: Float? = null
    // Rasio sumber utama khusus untuk konversi ukuran overlay saat export.
    private var cachedOverlayScaleReferenceUri: String? = null
    private var cachedOverlayScaleReferenceAspect: Float? = null
    private var previewRatioOverlay: View? = null
    private var previewScale = 1f
    private var previewRotation = 0f
    private var previewTranslateX = 0f
    private var previewTranslateY = 0f
    private var previewMagnetVertical = false
    private var previewMagnetHorizontal = false
    private var textGestureMode = 0
    private var textGestureDownX = 0f
    private var textGestureDownY = 0f
    private var textGestureStartX = 0f
    private var textGestureStartY = 0f
    private var textGestureStartScale = 1f
    private var textGestureStartRotation = 0f
    private var textGestureStartDistance = 1f
    private var textGestureStartAngle = 0f

    // Proxy preview cache dan proses transcode berurutan.
    private var proxyTransformer: Transformer? = null
    private var proxyDialog: androidx.appcompat.app.AlertDialog? = null
    private var proxyProgressBar: ProgressBar? = null
    private var proxyProgressText: TextView? = null
    private val proxyProgressHolder = ProgressHolder()
    private val proxyQueue = ArrayDeque<VideoClip>()
    private var proxyTargetQuality = 720
    private var proxyTargetFps = 30
    private var proxyGeneratingScrubPass = false
    private var proxyGenerationIsAutomatic = false
    private var pendingAutomaticScrubProxy = false
    private var dreamyIntensity = 0f
    private val dreamyPreviewState = DreamyPreviewState()
    private var liveColorGradingPreview: ColorGrading? = null
    private var dreamyPreviewOverlay: View? = null
    private var proxyCompletedCount = 0
    private var proxyFailedCount = 0
    private var proxyGenerationId = 0
    private var proxyAutoResumeReason = "idle"
    private var proxyAutoResumeRunnable: Runnable? = null
    private var proxyAutoPaused = false
    private val proxyAutoIdleDelayMs = 600L
    // FPS sumber dibaca sekali per URI; frame-step tidak boleh menebak 30 FPS untuk semua video.
    private val frameStepFpsCache = HashMap<String, Double>()
    // Learn actual source cadence from successfully presented PTS values.
    private val frameStepLastSourcePtsUs = HashMap<String, Long>()
    private val frameStepObservedIntervalsUs = HashMap<String, MutableList<Long>>()

    private fun scheduleAutomaticScrubProxyResume(reason: String) {
        if (!proxyGenerationIsAutomatic && !proxyAutoPaused) return
        proxyAutoResumeReason = reason
        proxyAutoResumeRunnable?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                if (!proxyGenerationIsAutomatic && !proxyAutoPaused) return
                if (!::player.isInitialized || player.isPlaying || player.playWhenReady || isTimelineScrubbing) {
                    handler.postDelayed(this, proxyAutoIdleDelayMs)
                    return
                }
                if (proxyTransformer != null) return
                proxyAutoPaused = false
                recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_RESUME reason=$proxyAutoResumeReason idleMs=$proxyAutoIdleDelayMs")
                ensureScrubProxiesInBackground("idle-resume")
            }
        }
        proxyAutoResumeRunnable = task
        handler.postDelayed(task, proxyAutoIdleDelayMs)
        recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_RESUME_SCHEDULED reason=$reason delayMs=$proxyAutoIdleDelayMs")
    }

    private fun pauseAutomaticScrubProxy(reason: String) {
        proxyAutoResumeRunnable?.let { handler.removeCallbacks(it) }
        proxyAutoResumeRunnable = null
        if (!proxyGenerationIsAutomatic) return
        val activeTransformer = proxyTransformer
        if (activeTransformer != null) {
            val oldGeneration = proxyGenerationId
            val activeClip = proxyQueue.firstOrNull()
            val temp = activeClip?.let {
                val target = previewProxyFile(it, proxyTargetQuality, proxyTargetFps)
                File(target.parentFile, "${target.nameWithoutExtension}_tmp_${oldGeneration}.mp4")
            }
            proxyGenerationId++
            handler.removeCallbacks(proxyProgressRunnable)
            proxyTransformer = null
            try { activeTransformer.cancel() } catch (_: Exception) {}
            temp?.delete()
            proxyAutoPaused = true
            recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_PAUSED reason=$reason clip=${activeClip?.id ?: "none"} remaining=${proxyQueue.size}")
        } else if (proxyAutoPaused) {
            recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_STILL_PAUSED reason=$reason")
        }
    }

    private val proxyProgressRunnable = object : Runnable {
        override fun run() {
            val active = proxyTransformer ?: return
            val state = active.getProgress(proxyProgressHolder)
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                proxyProgressBar?.progress = proxyProgressHolder.progress
                proxyProgressText?.text = "Membuat proxy ${proxyCompletedCount + 1} • ${proxyProgressHolder.progress}%"
            }
            if (proxyTransformer != null) handler.postDelayed(this, 400L)
        }
    }

    // Scrubbing adaptif: gerakan pelan mendapat preview lebih rapat,
    // gerakan cepat mengurangi frekuensi seek. Selalu gunakan posisi terbaru.
    private var pendingScrubPositionMs = 0L
    private var isTimelineScrubbing = false
    private var scrubSeekScheduled = false
    // Menandai apakah frame untuk target seek terbaru sudah diterima.
    // Tidak lagi menjadi kunci antrean: seek terbaru boleh menggantikan target sebelumnya.
    private var scrubSeekInFlight = false
    // Identitas dispatch seek agar callback tertunda dari request lama tidak
    // menyelesaikan request baru setelah watchdog membuka antrean.
    private var scrubSeekRequestSerial = 0L
    private var scrubConsecutiveSeekTimeouts = 0
    private var scrubDecoderRecoveryAttempted = false
    private var scrubFinishing = false
    private var lastScrubSeekElapsedMs = 0L
    private var lastScrubInputPositionMs = 0L
    private var lastScrubInputElapsedMs = 0L
    private var scrubFrameIntervalMs = 16L
    private var lastScrubVelocity = 0f
    private var scrubForceExactNextSeek = false
    private var lastScrubDispatchedTargetMs = -1L
    private var scrubPreviousPlayerVolume = 1f
    private var scrubVolumeTemporarilyMuted = false
    private var scrubWasPlayingBeforeGesture = false
    private var scrubResumeAfterSettle = false
    private var scrubResumeTargetMs = 0L
    // Precision hanya diaktifkan oleh tekan-tahan + geser pada area kosong bawah timeline.
    // Gesture di atas track tetap memakai klasifikasi NORMAL/FLICK yang stabil.
    private var scrubGestureForcedPrecision = false
    // Setelah Fast Swipe terdeteksi, pertahankan jalur preview cepat sampai landing exact.
    private var scrubFastSwipeModeLatched = false
    private var lastScrubFastDispatchTargetMs = -1L
    private var scrubSlowMode = false
    private var scrubSettleStartedAtMs = 0L
    // Ukur frame video yang benar-benar masuk ke jalur render selama gesture scrub.
    private var scrubFpsWindowStartMs = 0L
    private var scrubFpsWindowFrameCount = 0
    private var scrubLastFramePresentationTimeUs = 0L
    // Frame metadata terakhir dari player utama, dipakai untuk menghindari exact seek
    // bila renderer baru saja mengirim frame yang sudah cocok dengan target.
    @Volatile private var lastScrubRenderedFramePositionMs = -1L
    @Volatile private var lastScrubRenderedFrameElapsedMs = 0L
    // Pengukuran terpisah untuk frame yang dikirim decoder proxy ke renderer.
    private var dedicatedScrubFpsWindowStartMs = 0L
    private var dedicatedScrubFpsWindowFrameCount = 0
    private var dedicatedScrubLastFramePresentationTimeUs = 0L
    private var dedicatedScrubExpectedFramePositionMs = -1L
    // PTS yang diharapkan dari decoder player utama (koordinat lokal MediaItem).
    private var normalScrubExpectedFramePositionMs = -1L
    // Finalisasi hanya selesai setelah metadata frame yang cocok dengan target akhir
    // benar-benar mencapai renderer. Retry dibatasi satu kali agar tidak mengunci UI.
    private var scrubFinalTargetMs = -1L
    private var scrubFinalFrameConfirmed = false
    private var scrubFinalSeekRetryCount = 0
    // Frame-step memakai decoder proxy khusus agar seek sumber asli tidak menghambat scrubbing.
    private var frameStepPreviewActive = false
    // Identitas sesi hold; callback decode lama tidak boleh muncul setelah dilepas.
    private var frameStepSessionId = 0L
    private var frameStepPositionMs = 0L
    private var frameStepDirection = 1
    // Deadline presentasi berurutan: decode berikutnya berjalan saat frame saat ini menunggu.
    private var frameStepNextPresentationAtMs = 0L
    // Bound reverse/forward decode-ahead to two not-yet-presented frames.
    // All state is touched on the main thread (FrameStepReader posts callbacks there).
    private var frameStepPendingPresentations = 0
    private var frameStepDecodeInFlight = false
    // Target sudah dipesan agar dua pemicu advance tidak meminta frame yang sama.
    private var frameStepLastRequestedPositionMs = -1L
    private var frameStepLastPresentedAtMs = 0L
    // Tahan bitmap frame-step sampai player utama merender frame pada posisi akhir.
    private var frameStepAwaitingMainFrame = false
    private var frameStepPrewarmSerial = 0L
    private val frameStepPrewarmRunnable = Runnable {
        prewarmFrameStepAtPlayhead(frameStepPrewarmSerial)
    }
    // Decoder maju dan mundur dipisah agar seek/flush GOP reverse tidak mengganggu
    // state decoder sequential untuk step maju.
    private var frameStepReader: FrameStepReader? = null
    private var reverseFrameStepReader: FrameStepReader? = null

    // Jika decoder tidak mengirim frame (mis. seek tersangkut), buka antrean agar scrub pulih.
    private val scrubResumeRunnable: Runnable = Runnable {
        scrubResumeAfterSettle = false
    }

    private val scrubExactHoverRunnable: Runnable = Runnable { }

    private val scrubSeekWatchdogRunnable: Runnable = Runnable {
        scrubSeekScheduled = false
        scrubSeekInFlight = false
    }

    private val scrubVideoFrameMetadataListener = object : VideoFrameMetadataListener {
        override fun onVideoFrameAboutToBeRendered(
            presentationTimeUs: Long,
            releaseTimeNs: Long,
            format: Format,
            mediaFormat: MediaFormat?
        ) {
            if (!isTimelineScrubbing || dedicatedScrubProxyActive) return

            // Metadata callback menandakan decoder benar-benar mengirim frame.
            // Jangan mensyaratkan PTS absolut sama: sebagian proxy/sumber memiliki offset
            // timestamp berbeda walau frame baru sudah sampai ke renderer.
            if (scrubSeekInFlight) {
                val callbackSeekSerial = scrubSeekRequestSerial
                val expectedMs = normalScrubExpectedFramePositionMs
                val frameMs = presentationTimeUs / 1000L
                handler.post {
                    if (isTimelineScrubbing && !dedicatedScrubProxyActive && scrubSeekInFlight &&
                        callbackSeekSerial == scrubSeekRequestSerial
                    ) {
                        // Selama finalisasi, frame antara dari seek lama tidak boleh
                        // dianggap sebagai landing. Tunggu PTS yang sesuai target akhir.
                        val finalFrameMatches = !scrubFinishing || expectedMs < 0L ||
                            kotlin.math.abs(frameMs - expectedMs) <= 80L
                        if (!finalFrameMatches) {
                            recordPlaybackDiagnostic(
                                "SCRUB_FINAL_FRAME_WAIT target=${scrubFinalTargetMs}ms " +
                                    "pts=${frameMs}ms expected=${expectedMs}ms"
                            )
                            return@post
                        }
                        if (scrubFinishing) scrubFinalFrameConfirmed = true
                        scrubSeekInFlight = false
                        scrubConsecutiveSeekTimeouts = 0
                        handler.removeCallbacks(scrubSeekWatchdogRunnable)
                        recordPlaybackDiagnostic(
                            "SCRUB_SEEK_FRAME_RECEIVED pts=${frameMs}ms expected=${expectedMs}ms " +
                                "timelineTarget=${pendingScrubPositionMs}ms finishing=${scrubFinishing}"
                        )
                        if (scrubFinishing) {
                            handler.removeCallbacks(scrubSettleRunnable)
                            scrubSettleStartedAtMs = SystemClock.elapsedRealtime()
                            handler.postDelayed(scrubSettleRunnable, 120L)
                        } else if (!scrubSeekScheduled) {
                            scrubSeekScheduled = true
                            handler.postDelayed(scrubSeekRunnable, 24L)
                        }
                    }
                }
            }

            val framePositionMs = presentationTimeUs / 1000L
            lastScrubRenderedFramePositionMs = framePositionMs
            lastScrubRenderedFrameElapsedMs = SystemClock.elapsedRealtime()
            val now = lastScrubRenderedFrameElapsedMs
            if (scrubFpsWindowStartMs == 0L) {
                scrubFpsWindowStartMs = now
                scrubFpsWindowFrameCount = 0
            }
            scrubFpsWindowFrameCount++
            scrubLastFramePresentationTimeUs = presentationTimeUs

            val elapsed = now - scrubFpsWindowStartMs
            if (elapsed >= 500L) {
                val fps = scrubFpsWindowFrameCount * 1000f / elapsed.coerceAtLeast(1L)
                recordPlaybackDiagnostic(
                    "SCRUB_FRAME_RATE fps=${"%.1f".format(Locale.US, fps)} " +
                        "frames=$scrubFpsWindowFrameCount window=${elapsed}ms " +
                        "target=${pendingScrubPositionMs}ms pts=${scrubLastFramePresentationTimeUs}us " +
                        "size=${format.width}x${format.height}"
                )
                scrubFpsWindowStartMs = now
                scrubFpsWindowFrameCount = 0
            }
        }
    }

    // Callback ini dipasang khusus pada decoder proxy. Tidak mengubah alur seek,
    // hanya menghitung frame yang diserahkan ke renderer selama gesture scrub.
    private val dedicatedScrubVideoFrameMetadataListener = object : VideoFrameMetadataListener {
        override fun onVideoFrameAboutToBeRendered(
            presentationTimeUs: Long,
            releaseTimeNs: Long,
            format: Format,
            mediaFormat: MediaFormat?
        ) {
            if (!isTimelineScrubbing || !dedicatedScrubProxyActive) return

            // Posisi player yang berubah belum berarti frame baru sudah siap.
            // Lepaskan antrean hanya ketika decoder benar-benar menyerahkan frame
            // yang waktunya mendekati target scrub terbaru.
            if (scrubSeekInFlight) {
                val callbackSeekSerial = scrubSeekRequestSerial
                val expectedMs = dedicatedScrubExpectedFramePositionMs
                val frameMs = presentationTimeUs / 1000L
                // PTS proxy pada beberapa perangkat dapat memiliki offset terhadap
                // currentPosition MediaItem. Callback ini sendiri menandakan frame
                // baru sudah dikirim renderer; jangan blokir mode lambat karena beda domain PTS.
                if (expectedMs >= 0L) {
                    handler.post {
                        if (isTimelineScrubbing && dedicatedScrubProxyActive && scrubSeekInFlight &&
                            callbackSeekSerial == scrubSeekRequestSerial
                        ) {
                            scrubSeekInFlight = false
                            scrubConsecutiveSeekTimeouts = 0
                            handler.removeCallbacks(scrubSeekWatchdogRunnable)
                            recordPlaybackDiagnostic(
                                "SCRUB_PROXY_SEEK_FRAME pts=${presentationTimeUs}us " +
                                    "target=${expectedMs}ms"
                            )
                            if (scrubFinishing) {
                                // Callback proxy menandakan frame akhir sudah masuk renderer.
                                scrubFinalFrameConfirmed = true
                                handler.removeCallbacks(scrubSettleRunnable)
                                scrubSettleStartedAtMs = SystemClock.elapsedRealtime()
                                handler.postDelayed(scrubSettleRunnable, 150L)
                            } else if (!scrubSeekScheduled) {
                                scrubSeekScheduled = true
                                // Proxy 30 FPS: setelah frame target tiba, lanjutkan
                                // lebih cepat agar gerakan jari pelan tidak terasa tertinggal.
                                handler.postDelayed(
                                    scrubSeekRunnable,
                                    if (scrubSlowMode) 8L else if (dedicatedScrubProxyActive) 12L else 24L
                                )
                            }
                        }
                    }
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (dedicatedScrubFpsWindowStartMs == 0L) {
                dedicatedScrubFpsWindowStartMs = now
                dedicatedScrubFpsWindowFrameCount = 0
            }
            dedicatedScrubFpsWindowFrameCount++
            dedicatedScrubLastFramePresentationTimeUs = presentationTimeUs

            val elapsed = now - dedicatedScrubFpsWindowStartMs
            if (elapsed >= 500L) {
                val fps = dedicatedScrubFpsWindowFrameCount * 1000f / elapsed.coerceAtLeast(1L)
                recordPlaybackDiagnostic(
                    "SCRUB_PROXY_FRAME_RATE fps=${"%.1f".format(Locale.US, fps)} " +
                        "frames=$dedicatedScrubFpsWindowFrameCount window=${elapsed}ms " +
                        "target=${pendingScrubPositionMs}ms pts=${dedicatedScrubLastFramePresentationTimeUs}us " +
                        "size=${format.width}x${format.height}"
                )
                dedicatedScrubFpsWindowStartMs = now
                dedicatedScrubFpsWindowFrameCount = 0
            }
        }
    }

    // Satu percobaan pemulihan untuk kegagalan AudioTrack per sesi editor.
    private var audioInitRecoveryAttempted = false

    // Jangan lepaskan kunci posisi hanya berdasarkan jeda waktu tetap.
    // Seek Media3 bisa selesai lebih lambat saat auto-scroll/drag berlangsung lama;
    // jika kunci dilepas terlalu cepat, posisi player lama menarik playhead mundur.
    private val scrubSettleRunnable: Runnable = Runnable {
        scrubSeekScheduled = false
        scrubSeekInFlight = false
    }

    private val scrubSeekRunnable: Runnable = Runnable {
        // Legacy ExoPlayer seek loop intentionally disabled: native coordinator owns scrub preview.
        scrubSeekScheduled = false
    }

    private val scrubFinishRunnable: Runnable = Runnable {
        if (isTimelineScrubbing) {
            val target = pendingScrubPositionMs.coerceIn(0L, projectDurationMs())
            val coordinator = scrubRequestCoordinator
            if (coordinator != null) { coordinator.request(target, ScrubMode.SETTLE_EXACT, 0); coordinator.finish(target) }
            else { seekTimelinePosition(target); isTimelineScrubbing = false; updateTime() }
            handler.postDelayed({
                if (!isFinishing && !isDestroyed && !isTimelineScrubbing) syncOverlayVideoPreview()
            }, 140L)
        }
    }

    private val prefs by lazy {
        getSharedPreferences("CAPCAKE_PROJECTS", MODE_PRIVATE)
    }

    // =====================================
    // PLAYBACK UPDATER
    // =====================================

    // Sinkronisasi posisi visual timeline mengikuti frame playback.
    // Dipisah dari sinkronisasi audio/properti agar pekerjaan berat tetap 10 kali/detik.
    private val timelineFrameUpdater = object : Runnable {
        override fun run() {
            if (::timeLabel.isInitialized && (player.isPlaying || player.playWhenReady || isLayerTailPlaying)) updateTime()
            viewInvalidateOverlayTracks()
            overlaySelectionOverlay?.postInvalidateOnAnimation()
            // Overlay harus mengikuti seluruh fase scrub, termasuk momentum Fast Swipe.
            // Decoder Overlay tetap melakukan coalescing satu-seek-in-flight dan hanya
            // menerima target terbaru, sehingga update timeline 33ms tidak menumpuk seek.
            if (isTimelineScrubbing) {
                syncOverlayVideoPreview()
            }
            updateGlTransitionPreview()
            handler.postDelayed(this, 33L)
        }
    }

    private val playbackUpdater = object : Runnable {
        override fun run() {
            if (::timeLabel.isInitialized) {
                // Fallback polling: beberapa jalur playlist/decoder dapat mencapai ENDED
                // tanpa callback state yang tertangkap oleh listener utama.
                val mainEnd = videoClipManager.durationMs
                val projectEnd = projectDurationMs()
                val reachedMainEnd =
                    (player.playbackState == Player.STATE_ENDED && player.playWhenReady) ||
                    (player.isPlaying && mainEnd > 0L &&
                        currentTimelinePosition() >= mainEnd)
                if (reachedMainEnd && projectEnd > mainEnd && !isLayerTailPlaying &&
                    (!isLayerTailPositionActive || layerTailPositionMs < projectEnd)) {
                    layerTailPositionMs = mainEnd
                    recordPlaybackDiagnostic(
                        "LAYER_TAIL_START source=playbackUpdater mainEnd=${mainEnd}ms " +
                            "projectEnd=${projectEnd}ms state=${player.playbackState}"
                    )
                    startLayerTailPlayback()
                }
                if (!player.isPlaying || isLayerTailPlaying) updateTime()
                syncVideoClipProperties()
                syncAudioPlayback()
                updateTextPreview(force = false)
            }
            handler.postDelayed(this, 100L)
        }
    }

    private var pendingVideoDiagnosticFull = false

    private val pickDiagnosticVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
                VideoDiagnostics.run(this, uri, pendingVideoDiagnosticFull)
            }
        }

    // =====================================
    // VIDEO PICKER
    // =====================================

    private val importAudioEffectReference =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
                autoCutExecutor.execute {
                    try {
                        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "Audio effect.m4a"
                        AudioEffectReferenceLibrary.addFromUri(this, uri, name)
                        handler.post {
                            if (!isFinishing && !isDestroyed) showAutoCutPopup()
                        }
                    } catch (error: Exception) {
                        handler.post { showMessage("Impor audio effect gagal: ${error.localizedMessage}") }
                    }
                }
            }
        }

    private val importAutoCaptionModel =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                autoCutExecutor.execute {
                    try {
                        AutoCaptionEngine.importBackup(this, uri)
                        handler.post { showMessage("Model Whisper berhasil diimpor. AUTO CAPTION siap offline.") }
                    } catch (error: Exception) {
                        handler.post { showMessage("Impor model gagal: ${error.message}") }
                    }
                }
            }
        }

    private val exportAutoCaptionModel =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) {
                autoCutExecutor.execute {
                    try {
                        AutoCaptionEngine.exportBackup(this, uri)
                        handler.post { showMessage("Cadangan model Whisper berhasil disimpan.") }
                    } catch (error: Exception) {
                        handler.post { showMessage("Cadangan model gagal: ${error.message}") }
                    }
                }
            }
        }

    private val pickVideo =
        registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->

            if (uri != null) {

                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}

                videoUri = uri
                videoSelected = false

                if (isCreatingProject) {

                    // Project baru harus terisolasi dari seluruh layer project sebelumnya.
                    audioClipManager.clear()
                    textClipManager.clips.clear()
                    effectClipManager.clips.clear()
                    overlayVideoClips.clear()
                    OverlayGopIndexCache.retainSources(emptySet())
                    clearOverlayVideoSelection()
                    clearOverlayPreviewSessions()
                    undoStack.clear()
                    redoStack.clear()
                    if (::overlayVideoTracksContainer.isInitialized) refreshOverlayVideoTracks()
                    overlaySelectionOverlay?.invalidate()
                    selectedEffectClipId = null
                    selectedTextClipId = null
                    activeLayerGroup = "AUDIO"
                    videoClipManager.clips.clear()
                    videoClipManager.transitions.clear()
                    selectedVideoClipId = null
                    selectedAudioClipId = null
                    audioPlayers.values.forEach { it.release() }
                    audioPlayers.clear()

                    val project = VideoProject(
                        id = System.currentTimeMillis().toString(),
                        name = "Project ${projects.size + 1}",
                        uri = uri.toString()
                    )

                    projects.add(0, project)
                    currentProject = project

                    muteAudio = false
                    isCreatingProject = false

                } else {

                    currentProject?.let {
                        it.uri = uri.toString()
                    }
                }

                saveProjects()
                openEditor()
                if (isOverlayImageUri(uri)) addVideoClip(uri) else loadVideo(uri)
            }
        }

    // Picker khusus untuk menambahkan klip video atau gambar baru ke main timeline.
    // Log dan notifikasi sementara memastikan callback hasil picker benar-benar terpanggil.
    private val pickOverlayVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) addOverlayVideoClip(uri)
    }

    // Hasil unduhan Picsart kembali sebagai klip overlay melalui Activity Result.
    private val picsartBackgroundResult =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = result.data?.data
            if (result.resultCode == RESULT_OK && uri != null) {
                // Impor hasil Picsart sebagai overlay biasa. Chroma Key tetap
                // sepenuhnya manual melalui menu Chroma Key, sesuai pilihan pengguna.
                addOverlayVideoClip(uri)
                saveCurrentProject()
                syncOverlayVideoPreview()
                showPreviewNotice("sukses di terapkan")
            }
        }

    private var previewNoticeView: TextView? = null
    private var previewNoticeRunnable: Runnable? = null

    private fun showPreviewNotice(message: String, durationMs: Long = 2200L) {
        if (!::previewFrameContainer.isInitialized) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            return
        }
        runOnUiThread {
            previewNoticeRunnable?.let { handler.removeCallbacks(it) }
            val notice = previewNoticeView ?: TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                this.gravity = Gravity.CENTER
                setPadding(dp(18), dp(11), dp(18), dp(11))
                elevation = dp(12).toFloat()
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(28, 31, 32))
                    setStroke(dp(1), Color.rgb(24, 213, 138))
                    cornerRadius = dp(22).toFloat()
                }
                alpha = 0f
                translationY = -dp(8).toFloat()
                previewFrameContainer.addView(
                    this,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    ).apply {
                        topMargin = dp(22)
                        marginStart = dp(16)
                        marginEnd = dp(16)
                    }
                )
                previewNoticeView = this
            }
            notice.text = message
            notice.animate().cancel()
            notice.visibility = View.VISIBLE
            notice.animate().alpha(1f).translationY(0f).setDuration(180L).start()
            if (durationMs > 0L) {
                val dismiss = Runnable { hidePreviewNotice() }
                previewNoticeRunnable = dismiss
                handler.postDelayed(dismiss, durationMs)
            }
        }
    }

    private fun hidePreviewNotice() {
        if (!::previewFrameContainer.isInitialized) return
        runOnUiThread {
            previewNoticeRunnable?.let { handler.removeCallbacks(it) }
            previewNoticeRunnable = null
            previewNoticeView?.animate()?.alpha(0f)?.translationY(-dp(8).toFloat())
                ?.setDuration(150L)?.withEndAction {
                    previewNoticeView?.visibility = View.GONE
                }?.start()
        }
    }

    private fun openPicsartBackgroundRemover() {
        val selectedId = selectedOverlayVideoClipId
        if (selectedId == null) {
            showMessage("Pilih klip overlay terlebih dahulu.")
            return
        }
        val selectedClip = overlayVideoClips.firstOrNull { it.id == selectedId }
        if (selectedClip == null) {
            showMessage("Klip overlay yang dipilih tidak ditemukan.")
            return
        }
        if (selectedClip.isImage) {
            showMessage("GS hanya mendukung klip video, bukan gambar.")
            return
        }

        // Render dari snapshot agar perubahan timeline saat proses berjalan tidak
        // mengubah sumber/durasi yang sedang disiapkan untuk Picsart.
        val clipSnapshot = selectedClip.copy()
        showPreviewNotice("Merender klip overlay…", durationMs = 0L)
        PicsartOverlayClipRenderer.render(
            context = this,
            clip = clipSnapshot,
            onCompleted = { renderedUri ->
                if (isFinishing || isDestroyed) return@render
                hidePreviewNotice()
                val intent = android.content.Intent(this, PicsartBackgroundActivity::class.java).apply {
                    putExtra(PicsartBackgroundActivity.EXTRA_PRESELECTED_VIDEO_URI, renderedUri.toString())
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                picsartBackgroundResult.launch(intent)
            },
            onError = { message ->
                if (isFinishing || isDestroyed) return@render
                hidePreviewNotice()
                showPreviewNotice("Gagal merender klip: $message")
            }
        )
    }

    private val pickAdditionalVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            android.util.Log.i("CAPCAKE_IMPORT", "Picker result diterima: $uri")
            if (uri == null) {
                Toast.makeText(this, "Pemilih video ditutup tanpa mengirim file.", Toast.LENGTH_LONG).show()
            } else {
                try {
                    addVideoClip(uri)
                } catch (error: Exception) {
                    android.util.Log.e("CAPCAKE_IMPORT", "Callback impor gagal", error)
                    Toast.makeText(
                        this,
                        "Impor gagal: ${error.localizedMessage ?: error.javaClass.simpleName}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

    // =====================================
    // AUDIO PICKER
    // =====================================

    private val pickActionCutImage =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val bitmap = BitmapFactory.decodeStream(stream)
                        if (bitmap != null) showActionCutCropDialog(bitmap, null, useSelectionAsRoi = false)
                        else showMessage("Gambar tidak dapat dibaca.")
                    } ?: showMessage("Tidak dapat membuka gambar referensi.")
                } catch (error: Exception) {
                    showMessage("Gagal membuka gambar: ${error.localizedMessage ?: error.javaClass.simpleName}")
                }
            }
        }

    private var pendingLibraryCategory: String? = null

    private val pickFonts = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) importFontFiles(uris) }

    private val pickAudio =
        registerForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            val category = pendingLibraryCategory
            pendingLibraryCategory = null
            if (uris.isNotEmpty() && category != null) {
                // Semua file disalin berurutan di background; tidak ada yang masuk ke timeline.
                saveAudioFilesToLibrary(uris, category)
            }
        }

    // =====================================
    // CREATE
    // =====================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = bg
        window.navigationBarColor = bg

        // Nonaktifkan experimental decoder prewarming untuk mencegah codec video
        // dilepas/dibuat ulang berulang saat berpindah antar-MediaItem dari sumber berbeda.
        // Klip dari sumber sama tetap digabung menjadi satu MediaItem di buildEditedVideoItems().
        videoGainProcessor = GainAudioProcessor()
        val renderersFactory = createGainRenderersFactory(videoGainProcessor!!)

        player = ExoPlayer.Builder(this, renderersFactory).build().apply {
            // Kunci dua optimasi inti Media3: pertahankan decoder saat seek kompatibel
            // dalam GOP yang sama dan hindari flush codec bila jalur decoder mendukungnya.
            // buildUpon() mempertahankan default lain (audio/metadata nonaktif,
            // dynamic scheduling, operating rate, dan decode-only flag).
            setScrubbingModeParameters(
                ScrubbingModeParameters.DEFAULT.buildUpon()
                    .setAllowSkippingMediaCodecFlush(true)
                    .setAllowSkippingKeyFrameReset(true)
                    .build()
            )
            // Semua efek visual preview dimulai dalam keadaan OFF.
            // updatePreviewVisualPipeline() hanya memasang shader saat diperlukan.
            setVideoEffects(emptyList())
            // Siapkan hingga 5 detik media berikutnya agar perpindahan klip lebih siap.
            preloadConfiguration = ExoPlayer.PreloadConfiguration(5_000_000L)
            addAnalyticsListener(playbackAnalyticsListener)
            setVideoFrameMetadataListener(scrubVideoFrameMetadataListener)
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    recordPlaybackDiagnostic(
                        "PLAYER_STATE state=$state playWhenReady=$playWhenReady isPlaying=$isPlaying " +
                            "item=$currentMediaItemIndex position=${currentPosition}ms"
                    )
                    if (state == Player.STATE_READY && isTimelineScrubbing &&
                        !scrubFinishing && !scrubSeekScheduled && !scrubSeekInFlight
                    ) {
                        val latestTarget = pendingScrubPositionMs.coerceIn(0L, projectDurationMs())
                        if (scrubForceExactNextSeek || lastScrubDispatchedTargetMs < 0L ||
                            kotlin.math.abs(latestTarget - lastScrubDispatchedTargetMs) > 16L
                        ) {
                            scrubSeekScheduled = true
                            handler.post(scrubSeekRunnable)
                        }
                    }
                    if (state == Player.STATE_READY && previewVisualPipelineUpdatePending &&
                        !isTimelineScrubbing) {
                        handler.post { updatePreviewVisualPipeline() }
                    }
                    if (state == Player.STATE_ENDED && playWhenReady &&
                        projectDurationMs() > videoClipManager.durationMs && !isLayerTailPlaying &&
                        (!isLayerTailPositionActive || layerTailPositionMs < projectDurationMs())) {
                        layerTailPositionMs = videoClipManager.durationMs
                        recordPlaybackDiagnostic(
                            "LAYER_TAIL_START source=stateCallback mainEnd=${videoClipManager.durationMs}ms " +
                                "projectEnd=${projectDurationMs()}ms"
                        )
                        startLayerTailPlayback()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    // FrameStepReader memakai decoder terpisah; perubahan status player
                    // membuat posisi/cache GOP sebelumnya tidak lagi dapat dipercaya.
                    frameStepReader?.markNeedsResync("exo-is-playing-changed:${isPlaying}")
                    reverseFrameStepReader?.markNeedsResync("exo-is-playing-changed:${isPlaying}")
                    recordPlaybackDiagnostic(
                        "IS_PLAYING value=$isPlaying playWhenReady=$playWhenReady state=$playbackState " +
                            "item=$currentMediaItemIndex position=${currentPosition}ms"
                    )
                    // Terapkan perubahan pipeline yang tertunda hanya setelah
                    // playback benar-benar berhenti dan decoder kembali READY.
                    if (!isPlaying && !playWhenReady && playbackState == Player.STATE_READY &&
                        previewVisualPipelineUpdatePending && !isTimelineScrubbing) {
                        handler.post { updatePreviewVisualPipeline() }
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    frameStepReader?.markNeedsResync("exo-position-discontinuity:${reason}")
                    reverseFrameStepReader?.markNeedsResync("exo-position-discontinuity:${reason}")
                    recordPlaybackDiagnostic(
                        "POSITION_JUMP reason=$reason fromItem=${oldPosition.mediaItemIndex} " +
                            "from=${oldPosition.positionMs}ms toItem=${newPosition.mediaItemIndex} " +
                            "to=${newPosition.positionMs}ms playWhenReady=$playWhenReady state=$playbackState"
                    )
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    recordPlaybackDiagnostic(
                        "PLAYER_ERROR code=${error.errorCodeName} message=${error.message}"
                    )
                    if (error.errorCode ==
                        androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED &&
                        !audioInitRecoveryAttempted
                    ) {
                        audioInitRecoveryAttempted = true
                        val resumeIndex = player.currentMediaItemIndex
                        val resumePosition = player.currentPosition.coerceAtLeast(0L)
                        val resumePlayback = player.playWhenReady
                        recordPlaybackDiagnostic(
                            "AUDIO_INIT_RECOVERY_START item=$resumeIndex position=${resumePosition}ms " +
                                "resume=$resumePlayback"
                        )
                        player.pause()
                        player.playWhenReady = false
                        val recoveryListener = object : Player.Listener {
                            override fun onPlaybackStateChanged(state: Int) {
                                if (state != Player.STATE_READY) return
                                player.removeListener(this)
                                if (resumeIndex in 0 until player.mediaItemCount) {
                                    player.seekTo(resumeIndex, resumePosition)
                                }
                                player.playWhenReady = resumePlayback
                                recordPlaybackDiagnostic(
                                    "AUDIO_INIT_RECOVERY_READY item=${player.currentMediaItemIndex} " +
                                        "position=${player.currentPosition}ms resume=$resumePlayback"
                                )
                            }

                            override fun onPlayerError(retryError: androidx.media3.common.PlaybackException) {
                                player.removeListener(this)
                                recordPlaybackDiagnostic(
                                    "AUDIO_INIT_RECOVERY_FAILED code=${retryError.errorCodeName} " +
                                        "message=${retryError.message}"
                                )
                            }
                        }
                        player.addListener(recoveryListener)
                        handler.postDelayed({
                            if (!isFinishing && !isDestroyed &&
                                player.playbackState == Player.STATE_IDLE
                            ) {
                                recordPlaybackDiagnostic("AUDIO_INIT_RECOVERY_PREPARE")
                                player.prepare()
                            } else {
                                player.removeListener(recoveryListener)
                                recordPlaybackDiagnostic(
                                    "AUDIO_INIT_RECOVERY_SKIPPED state=${player.playbackState}"
                                )
                            }
                        }, 350L)
                    }
                }
            })
        }
        // Log setelah assignment selesai: scrubbingModeParameterSummary()
        // membaca properti player milik Activity.
        recordPlaybackDiagnostic(
            "SCRUB_PARAMS_CONFIGURED ${scrubbingModeParameterSummary()}"
        )

        selectedPreviewRatio = prefs.getString("preview_ratio_${currentProject?.id ?: "default"}", "") ?: ""

        handler.post(playbackUpdater)
        handler.post(timelineFrameUpdater)

        loadProjects()
        showHome()
    }

    // =====================================
    // HOME
    // =====================================

    private fun showHome() {
        resetScrubSessionForProjectSwitch("leave-editor")
        editorOpen = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(25), dp(20), dp(15))
            setBackgroundColor(bg)
        }

        val title = TextView(this).apply {
            text = "CAPCAKE"
            textSize = 36f
            setTextColor(green)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        root.addView(title, LinearLayout.LayoutParams(-1, dp(85)))

        val subtitle = TextView(this).apply {
            text = "VIDEO PROJECTS"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(20), 0, dp(15))
        }

        root.addView(subtitle)

        val diagnosticsButton = TextView(this).apply {
            text = "⌕  DIAGNOSTIK VIDEO  •  ANALISIS SEBELUM IMPOR"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(green)
            setBackgroundColor(panel)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener {
                VideoDiagnostics.showMenu(this@MainActivity) { fullScan ->
                    pendingVideoDiagnosticFull = fullScan
                    pickDiagnosticVideo.launch(arrayOf("video/*"))
                }
            }
        }
        root.addView(
            diagnosticsButton,
            LinearLayout.LayoutParams(-1, dp(50)).apply {
                bottomMargin = dp(12)
            }
        )

        val scroll = ScrollView(this)

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (projects.isEmpty()) {

            val empty = TextView(this).apply {
                text = "Belum ada project.\n\nBuat project pertamamu!"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(Color.GRAY)
                setPadding(0, dp(50), 0, dp(50))
            }

            list.addView(empty)

        } else {

            projects.forEach { project ->

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(8), dp(8), dp(8))
                    setBackgroundColor(panel)
                }

                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                }

                val name = TextView(this).apply {
                    text = project.name
                    textSize = 16f
                    setTextColor(Color.WHITE)
                }

                val detail = TextView(this).apply {
                    text = "Project CAPCAKE"
                    textSize = 11f
                    setTextColor(Color.GRAY)
                }

                info.addView(name)
                info.addView(detail)

                info.setOnClickListener {
                    openProject(project)
                }

                val menu = TextView(this).apply {
                    text = "⋮"
                    textSize = 26f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                }

                menu.setOnClickListener {
                    showProjectMenu(project)
                }

                row.addView(
                    info,
                    LinearLayout.LayoutParams(0, dp(58), 1f)
                )

                row.addView(
                    menu,
                    LinearLayout.LayoutParams(dp(45), dp(58))
                )

                val outer = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, 0, 0, dp(10))
                }

                outer.addView(row, LinearLayout.LayoutParams(-1, dp(75)))
                list.addView(outer)
            }
        }

        scroll.addView(list)

        root.addView(
            scroll,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        val newButton = TextView(this).apply {
            text = "＋  PROJECT BARU"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setBackgroundColor(green)
        }

        newButton.setOnClickListener {
            isCreatingProject = true
            // Project baru boleh dimulai dari video maupun gambar diam.
            pickVideo.launch(arrayOf("video/*", "image/*"))
        }

        root.addView(newButton, LinearLayout.LayoutParams(-1, dp(52)))

        setContentView(root)
    }

    // =====================================
    // PROJECT MENU
    // =====================================

    private fun showProjectMenu(project: VideoProject) {

        val options = arrayOf("Duplikat", "Ganti nama", "Hapus")

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setItems(options) { _, which ->

                when (which) {
                    0 -> duplicateProject(project)
                    1 -> renameProject(project)
                    2 -> deleteProject(project)
                }
            }
            .show()
    }

    private fun duplicateProject(project: VideoProject) {

        val copy = project.copy(
            id = System.currentTimeMillis().toString(),
            name = project.name + " Copy"
        )

        projects.add(0, copy)
        saveProjects()
        showHome()
    }

    private fun renameProject(project: VideoProject) {

        val input = EditText(this).apply {
            setText(project.name)
            setSingleLine()
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Ganti nama project")
            .setView(input)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan") { _, _ ->

                val newName = input.text.toString().trim()

                if (newName.isNotEmpty()) {
                    project.name = newName
                    saveProjects()
                    showHome()
                }
            }
            .show()
    }

    private fun deleteProject(project: VideoProject) {

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Hapus project?")
            .setMessage("Project ${project.name} akan dihapus.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Hapus") { _, _ ->

                projects.remove(project)

                // Hapus cache proxy milik project ini saja. Folder dipisah
                // berdasarkan ID project agar duplikat/project lain aman.
                File(cacheDir, "preview_proxies/${project.id}").deleteRecursively()
                File(filesDir, "timeline_thumbnails/${project.id}").deleteRecursively()
                scrubPreviewCache.deleteProjectCache(project.id)

                // Hapus data timeline tersimpan agar project yang dihapus
                // tidak meninggalkan data yatim di SharedPreferences.
                prefs.edit()
                    .remove("video_timeline_${project.id}")
                    .remove("audio_timeline_${project.id}")
                    .remove("text_timeline_${project.id}")
                    .remove("effect_timeline_${project.id}")
                    .remove("overlay_video_timeline_${project.id}")
                    .remove("timeline_layer_locks_${project.id}")
                    .apply()

                saveProjects()
                showHome()
            }
            .show()
    }

    // =====================================
    // SAVE PROJECTS
    // =====================================

    private fun saveProjects() {

        val array = JSONArray()

        projects.forEach { project ->

            val obj = JSONObject()

            obj.put("id", project.id)
            obj.put("name", project.name)
            obj.put("uri", project.uri)
            obj.put("position", project.position)
            obj.put("muted", project.muted)

            array.put(obj)
        }

        prefs.edit()
            .putString("projects", array.toString())
            .apply()
    }

    private fun loadProjects() {

        projects.clear()

        val data = prefs.getString("projects", null) ?: return

        try {

            val array = JSONArray(data)

            for (i in 0 until array.length()) {

                val obj = array.getJSONObject(i)

                projects.add(
                    VideoProject(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        uri = obj.getString("uri"),
                        position = obj.optLong("position", 0L),
                        muted = obj.optBoolean("muted", false)
                    )
                )
            }

        } catch (_: Exception) {}
    }

    // =====================================
    // OPEN PROJECT
    // =====================================

    /**
     * Akhiri sesi Proxy Ekstrem sebelum editor ditutup atau project lain dibuka.
     * Player proxy boleh dipakai ulang, tetapi tidak boleh tetap menguasai PlayerView
     * atau meninggalkan status scrub/Media3 Scrubbing Mode dari project sebelumnya.
     * File proxy dan cache di disk sengaja tidak disentuh.
     */
    private fun resetScrubSessionForProjectSwitch(reason: String) {
        releaseScrubEngineLifecycleBridge()
        handler.removeCallbacks(scrubSeekRunnable)
        handler.removeCallbacks(scrubFinishRunnable)
        handler.removeCallbacks(scrubSettleRunnable)
        handler.removeCallbacks(scrubSeekWatchdogRunnable)
        handler.removeCallbacks(scrubExactHoverRunnable)
        handler.removeCallbacks(scrubResumeRunnable)
        scrubResumeAfterSettle = false
        if (::player.isInitialized && scrubVolumeTemporarilyMuted) {
            player.volume = scrubPreviousPlayerVolume
            scrubVolumeTemporarilyMuted = false
        }
        scrubWasPlayingBeforeGesture = false

        scrubSeekScheduled = false
        scrubSeekInFlight = false
        scrubConsecutiveSeekTimeouts = 0
        scrubDecoderRecoveryAttempted = false
        scrubFinishing = false
        isTimelineScrubbing = false
        scrubSettleStartedAtMs = 0L
        dedicatedScrubExpectedFramePositionMs = -1L
        pendingScrubPositionMs = 0L

        hideScrubPreviewFrame()

        if (::player.isInitialized) {
            player.pause()
            if (player.isScrubbingModeEnabled) {
                player.setScrubbingModeEnabled(false)
            }
        }

        // Kembalikan output video ke player utama sebelum melepas item Proxy.
        if (::playerView.isInitialized && ::player.isInitialized) {
            playerView.player = player
        }

        dedicatedScrubPlayer?.let { proxy ->
            proxy.pause()
            proxy.clearMediaItems()
        }
        dedicatedScrubProxyActive = false
        dedicatedScrubProxyClipId = null
        dedicatedScrubProxyUri = null

        recordPlaybackDiagnostic(
            "SCRUB_SESSION_RESET reason=$reason mainPlayerRestored=true proxyCachePreserved=true"
        )
    }

    private fun openProject(project: VideoProject) {

        resetScrubSessionForProjectSwitch("open-project")

        currentProject = project
        mainVideoMasterVolume = prefs.getFloat("main_video_volume_${project.id}", 1f).coerceIn(0f, 2f)
        lockedTimelineLayers.clear()
        prefs.getString("timeline_layer_locks_${project.id}", null)?.split(",")
            ?.filter { it.isNotBlank() }?.let { lockedTimelineLayers.addAll(it) }

        // Audio clip belum disimpan ke data project.
        audioClipManager.clear()
        textClipManager.clips.clear()
        effectClipManager.clips.clear()
        overlayVideoClips.clear()
                    OverlayGopIndexCache.retainSources(emptySet())
        clearOverlayVideoSelection()
        overlayCropModeEnabled = false
        overlaySelectionOverlay?.setCropMode(false)
        clearOverlayPreviewSessions()
        selectedEffectClipId = null
        selectedTextClipId = null
        activeLayerGroup = "AUDIO"
        videoClipManager.clips.clear()
        videoClipManager.transitions.clear()
        selectedVideoClipId = null
        selectedAudioClipId = null
        audioPlayers.values.forEach { it.release() }
        audioPlayers.clear()
        audioGainProcessors.clear()
        volumePreviewPlayer?.release()
        volumePreviewPlayer = null
        volumePreviewGain = null

        TimelineStateCodec.restoreVideo(
            prefs.getString("video_timeline_${project.id}", null),
            videoClipManager
        )
        TimelineStateCodec.restoreAudio(
            prefs.getString("audio_timeline_${project.id}", null),
            audioClipManager
        )
        restoreTextClips(prefs.getString("text_timeline_${project.id}", null))
        restoreEffectClips(prefs.getString("effect_timeline_${project.id}", null))
        restoreOverlayVideoClips(prefs.getString("overlay_video_timeline_${project.id}", null))
        if (::overlayVideoTracksContainer.isInitialized) refreshOverlayVideoTracks()

        try {

            val uri = Uri.parse(project.uri)

            contentResolver.openFileDescriptor(uri, "r")?.close()

            videoUri = uri
            muteAudio = project.muted
            videoSelected = false

            openEditor()
            if (isOverlayImageUri(uri)) {
                // Project gambar tidak memiliki metadata durasi video.
                if (videoClipManager.clips.isEmpty()) {
                    addVideoClip(uri)
                } else {
                    timeline.setDuration(projectDurationMs(), project.position.coerceIn(0L, projectDurationMs()))
                    videoClipManager.clips.asSequence().filter { it.isImage }
                        .map { it.sourceUri }.distinct()
                        .forEach { imageUri -> timeline.loadImageThumbnail(Uri.parse(imageUri)) }
                    player.setMediaItems(buildEditedVideoItems())
                    player.prepare()
                    player.seekTo(0, project.position.coerceIn(0L, projectDurationMs()))
                }
            } else {
                loadVideo(uri)
            }

        } catch (_: Exception) {

            showMessage(
                "File video tidak dapat ditemukan.\nSilakan pilih video kembali."
            )

            isCreatingProject = false
            pickVideo.launch(arrayOf("video/*"))
        }
    }

    // =====================================
    // IMPORT AUDIO
    // =====================================


    // =====================================
    // PERPUSTAKAAN AUDIO INTERNAL CAPCAKE
    // =====================================

    private fun audioLibraryDirectory(category: String): File {
        val folder = File(filesDir, "audio_library/$category")
        if (!folder.exists()) folder.mkdirs()
        return folder
    }

    private fun showAudioLibraryMenu() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(Color.rgb(15, 15, 15))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(TextView(this).apply {
                text = "Audio"
                textSize = 20f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(20), dp(16), dp(20), dp(8))
            })
            .setView(root)
            .setNegativeButton("Batal", null)
            .create()

        fun addCategoryCard(label: String, category: String) {
            val card = TextView(this).apply {
                text = label
                textSize = 16f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(16), 0)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(29, 29, 29))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(8).toFloat()
                }
                setOnClickListener {
                    dialog.dismiss()
                    showAudioLibrary(category)
                }
            }
            val params = LinearLayout.LayoutParams(-1, dp(52))
            params.bottomMargin = dp(10)
            root.addView(card, params)
        }

        addCategoryCard("Sound Effect", "sound_effect")
        addCategoryCard("Music", "music")

        dialog.setOnShowListener {
            val popupBackground = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(15, 15, 15))
                setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(12).toFloat()
            }
            dialog.window?.setBackgroundDrawable(popupBackground)
        }
        dialog.show()
    }

    private fun saveAudioFilesToLibrary(uris: List<Uri>, category: String) {
        audioLibraryExecutor.execute {
            var savedCount = 0
            val failures = mutableListOf<String>()
            val directory = audioLibraryDirectory(category)
            if (!directory.exists() && !directory.mkdirs()) {
                failures.add("Folder koleksi tidak dapat dibuat.")
            } else {
                uris.forEachIndexed { index, uri ->
                    try {
                        val displayName = contentResolver.query(
                            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        } ?: "Audio_${System.currentTimeMillis()}_${index + 1}"

                        val safeName = displayName.filterNot { ch ->
                            ch == 92.toChar() || ch == '/' || ch == ':' || ch == '*' ||
                                ch == '?' || ch == 34.toChar() || ch == '<' || ch == '>' || ch == '|'
                        }.ifBlank { "Audio_${System.currentTimeMillis()}_${index + 1}" }
                        val dot = safeName.lastIndexOf('.')
                        val base = if (dot > 0) safeName.substring(0, dot) else safeName
                        val ext = if (dot > 0) safeName.substring(dot) else ""
                        var destination = File(directory, safeName)
                        var suffix = 1
                        while (destination.exists()) {
                            destination = File(directory, "${base}_${suffix++}${ext}")
                        }

                        contentResolver.openInputStream(uri)?.use { input ->
                            destination.outputStream().use { output -> input.copyTo(output) }
                        } ?: throw IllegalStateException("File tidak dapat dibaca.")
                        savedCount++
                    } catch (e: Exception) {
                        failures.add(e.message ?: "file ke-${index + 1} gagal disalin")
                    }
                }
            }

            runOnUiThread {
                if (savedCount > 0) {
                    showAudioLibrary(category)
                    val categoryName = if (category == "sound_effect") "Sound Effect" else "Music"
                    val message = if (failures.isEmpty()) {
                        "$savedCount file berhasil ditambahkan ke $categoryName."
                    } else {
                        "$savedCount file berhasil ditambahkan, ${failures.size} gagal."
                    }
                    showMessage(message)
                } else {
                    showMessage("Tidak ada file yang berhasil ditambahkan" +
                        (failures.firstOrNull()?.let { ": $it" } ?: "."))
                    showAudioLibrary(category)
                }
            }
        }
    }

    private fun showAudioLibrary(category: String) {
        val title = if (category == "sound_effect") "Sound Effect" else "Music"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(Color.BLACK)
        }
        val addButton = TextView(this).apply {
            text = "＋  Tambah Audio"
            textSize = 16f
            setTextColor(green)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.rgb(43, 43, 43))
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(list, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(addButton, LinearLayout.LayoutParams(-1, dp(48)))
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(300)))

        val titleView = TextView(this).apply {
            text = title
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(titleView)
            .setView(root)
            .setNegativeButton("Tutup", null)
            .create()

        // Paksa seluruh permukaan popup memakai hitam dengan garis tepi abu-abu gelap.
        dialog.setOnShowListener {
            val popupBackground = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(15, 15, 15))
                setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(12).toFloat()
            }
            dialog.window?.setBackgroundDrawable(popupBackground)
        }

        var previewPlayer: android.media.MediaPlayer? = null
        var previewFile: File? = null
        var previewButton: TextView? = null

        fun stopPreview() {
            try {
                previewPlayer?.stop()
            } catch (_: Exception) {
            }
            previewPlayer?.release()
            previewPlayer = null
            previewFile = null
            previewButton?.text = "▶"
            previewButton = null
        }

        dialog.setOnDismissListener { stopPreview() }

        fun refreshList() {
            list.removeAllViews()
            val files = audioLibraryDirectory(category).listFiles()
                ?.filter { it.isFile }
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                ?: emptyList()
            if (files.isEmpty()) {
                list.addView(TextView(this).apply {
                    text = "Belum ada audio. Tekan + Tambah Audio untuk memilih satu atau banyak file."
                    textSize = 13f
                    setTextColor(Color.LTGRAY)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(28), dp(12), dp(28))
                })
            }
            files.forEach { file ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(2), dp(2), dp(2))
                    setBackgroundColor(Color.rgb(29, 29, 29))
                }
                val name = TextView(this).apply {
                    text = file.name
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        importAudio(Uri.fromFile(file))
                        dialog.dismiss()
                    }
                }
                val playButton = TextView(this).apply {
                    text = "▶"
                    textSize = 16f
                    setTextColor(green)
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        if (previewFile == file) {
                            stopPreview()
                        } else {
                            stopPreview()
                            try {
                                val player = android.media.MediaPlayer()
                                previewPlayer = player
                                previewFile = file
                                previewButton = this
                                text = "■"
                                player.setDataSource(file.absolutePath)
                                player.setOnPreparedListener { mediaPlayer ->
                                    if (previewPlayer === mediaPlayer) mediaPlayer.start()
                                }
                                player.setOnCompletionListener {
                                    if (previewPlayer === it) stopPreview()
                                }
                                player.setOnErrorListener { _, _, _ ->
                                    stopPreview()
                                    showMessage("Audio tidak dapat diputar.")
                                    true
                                }
                                player.prepareAsync()
                            } catch (e: Exception) {
                                stopPreview()
                                showMessage("Gagal memutar audio: ${e.message ?: "file tidak terbaca"}")
                            }
                        }
                    }
                }
                val menu = TextView(this).apply {
                    text = "⋮"
                    textSize = 22f
                    setTextColor(Color.LTGRAY)
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                            .setItems(arrayOf("Ubah nama file", "Hapus file")) { _, which ->
                                if (which == 0) {
                                    val input = EditText(this@MainActivity).apply {
                                        setText(file.name)
                                        setSingleLine(true)
                                    }
                                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                        .setTitle("Ubah nama file")
                                        .setView(input)
                                        .setNegativeButton("Batal", null)
                                        .setPositiveButton("Simpan") { _, _ ->
                                            val newName = input.text.toString().trim().filterNot { ch -> ch == 92.toChar() || ch == '/' || ch == ':' || ch == '*' || ch == '?' || ch == 34.toChar() || ch == '<' || ch == '>' || ch == '|' }
                                            if (newName.isBlank()) showMessage("Nama file tidak boleh kosong.")
                                            else {
                                                val target = File(file.parentFile, newName)
                                                if (target.exists()) showMessage("Nama file sudah digunakan.")
                                                else if (file.renameTo(target)) refreshList()
                                                else showMessage("Gagal mengubah nama file.")
                                            }
                                        }.show()
                                } else {
                                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                        .setMessage("Hapus ${file.name} dari perpustakaan audio?")
                                        .setNegativeButton("Batal", null)
                                        .setPositiveButton("Hapus") { _, _ ->
                                            if (file.delete()) refreshList()
                                            else showMessage("Gagal menghapus file.")
                                        }.show()
                                }
                            }.show()
                    }
                }
                row.addView(name, LinearLayout.LayoutParams(0, dp(38), 1f))
                row.addView(playButton, LinearLayout.LayoutParams(dp(38), dp(38)))
                row.addView(menu, LinearLayout.LayoutParams(dp(34), dp(38)))
                val params = LinearLayout.LayoutParams(-1, dp(38))
                params.bottomMargin = dp(3)
                list.addView(row, params)
            }
        }

        addButton.setOnClickListener {
            pendingLibraryCategory = category
            // Tutup dialog lama sebelum membuka pemilih file agar tidak ada dialog
            // bertumpuk setelah proses impor selesai.
            dialog.dismiss()
            pickAudio.launch(arrayOf("audio/*"))
        }
        refreshList()
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), -2)
    }

    private fun openAudioPicker() {

        pickAudio.launch(arrayOf("audio/*"))
    }

    private fun importAudio(uri: Uri) {

        try {

            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )

        } catch (_: Exception) {}

        val retriever = MediaMetadataRetriever()

        val durationMs = try {

            retriever.setDataSource(this, uri)

            retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L

        } catch (_: Exception) {

            0L

        } finally {

            try {
                retriever.release()
            } catch (_: Exception) {}
        }

        if (durationMs <= 0L) {

            showMessage("File audio tidak dapat dibaca.")
            return
        }

        if (!::timelineController.isInitialized ||
            !::audioTracksContainer.isInitialized
        ) {
            showMessage("Timeline belum siap.")
            return
        }

        val displayName = if (uri.scheme == "file") {
            File(uri.path ?: "").name.takeIf { it.isNotBlank() }
        } else {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } ?: "Audio"

        val clip = AudioClip(
            startTimeMs = layerInsertionPositionMs(),
            durationMs = durationMs,
            filePath = uri.toString(),
            sourceStartMs = 0L,
            name = displayName,
            sourceDurationMs = durationMs
        )

        audioClipManager.addClip(clip)
        saveCurrentProject()
        selectedAudioClipId = clip.id
        videoSelected = false
        if (::timeline.isInitialized) timeline.updateSelection(false)
        if (::playerView.isInitialized) playerView.foreground = null
        refreshAudioTracks()
        selectAudioClip(clip.id)
        updateToolMenu()

        Toast.makeText(
            this,
            "Audio berhasil ditambahkan ke timeline.",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Membaca durasi dari metadata file dan track video.
     * Beberapa container melaporkan durasi berbeda melalui ExoPlayer dan retriever;
     * gunakan nilai valid terpanjang agar klip tidak terpotong menjadi sangat pendek.
     */
    private fun readVideoDurationMs(uri: Uri): Long {
        var metadataDurationMs = 0L
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, uri)
            metadataDurationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        var videoTrackDurationMs = 0L
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(this, uri, null)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                    if (durationUs > 0L) {
                        videoTrackDurationMs = max(videoTrackDurationMs, durationUs / 1000L)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
        return max(metadataDurationMs, videoTrackDurationMs)
    }

    private fun addVideoClip(uri: Uri) {
        // Simpan akses URI terlebih dahulu. Beberapa provider galeri tidak mendukung
        // persistable permission, jadi kegagalannya tidak boleh menghentikan impor.
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {}

        val isImage = isOverlayImageUri(uri)
        val durationMs = if (isImage) 5_000L else try {
            readVideoDurationMs(uri)
        } catch (error: Exception) {
            android.util.Log.e("CAPCAKE_IMPORT", "Gagal membaca durasi video", error)
            0L
        }

        if (durationMs <= 0L) {
            showMessage("Video terpilih, tetapi durasinya tidak bisa dibaca. Coba pilih file video lokal.")
            return
        }
        if (!::timeline.isInitialized || !::timelineController.isInitialized) {
            showMessage("Timeline belum siap. Buka project lalu coba impor lagi.")
            return
        }

        val oldPosition = timelineController.positionMs
        val clip = VideoClip(
            sourceUri = uri.toString(),
            sourceStartMs = 0L,
            durationMs = durationMs,
            sourceDurationMs = durationMs,
            isImage = isImage
        )

        try {
            pushUndoSnapshot()
            videoClipManager.clips.add(clip)
            videoClipManager.recalculateTimeline()
            selectedVideoClipId = clip.id
            selectedAudioClipId = null
            videoSelected = true

            // Simpan perubahan data lebih awal agar klip tidak hilang jika
            // salah satu proses penyegaran preview/thumbnail gagal.
            saveCurrentProject()

            try {
                timeline.selectClip(clip.id)
                timeline.setDuration(projectDurationMs(), oldPosition)
                timeline.updateSelection(true)
            } catch (error: Exception) {
                android.util.Log.e("CAPCAKE_IMPORT", "Gagal memperbarui tampilan timeline", error)
            }

            try {
                if (::videoSelectionOverlay.isInitialized) videoSelectionOverlay.invalidate()
                if (::playerView.isInitialized) playerView.foreground = null
                refreshEditedPreview(oldPosition.coerceAtMost(projectDurationMs()))
            } catch (error: Exception) {
                android.util.Log.e("CAPCAKE_IMPORT", "Gagal memperbarui preview setelah impor", error)
            }

            try {
                if (isImage) timeline.loadImageThumbnail(uri)
                else timeline.loadThumbnails(uri, durationMs)
            } catch (error: Exception) {
                android.util.Log.e("CAPCAKE_IMPORT", "Gagal memuat thumbnail media", error)
            }

            updateToolMenu()
            showMessage(if (isImage) "Gambar ditambahkan ke timeline utama (5 detik)." else "Video ditambahkan ke timeline utama.")
            if (!isImage) {
                handler.post { ensureScrubProxiesInBackground("video-import") }
            }
        } catch (error: Exception) {
            android.util.Log.e("CAPCAKE_IMPORT", "Impor video gagal", error)
            showMessage("Impor gagal: ${error.localizedMessage ?: error.javaClass.simpleName}")
        }
    }

    // =====================================
    // EDITOR
    // =====================================

    private fun openEditor() {
        editorOpen = true
        val ratioProjectKey = currentProject?.id ?: "default"
        dreamyIntensity = prefs.getFloat("dreamy_intensity_$ratioProjectKey", 0f)
        selectedPreviewRatio = prefs.getString("preview_ratio_$ratioProjectKey", "") ?: ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(27), 0, dp(5))
            setBackgroundColor(bg)
        }

        // TOP BAR

        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }

        val back = button("‹")

        back.setOnClickListener {

            saveCurrentProject()
            player.pause()
            showHome()
        }

        val title = TextView(this).apply {
            text = currentProject?.name ?: "CAPCAKE"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val export = button("EXPORT").apply {
            textSize = 13f
            setTextColor(green)
        }

        export.setOnClickListener {
            exportVideo()
        }

        top.addView(back)

        top.addView(
            title,
            LinearLayout.LayoutParams(0, dp(48), 1f)
        )

        top.addView(export)

        root.addView(top)

        // PREVIEW

        val previewFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        fontPickerAnchorView = previewFrame
        previewFrameContainer = previewFrame

        // TextureView diperlukan agar rotasi dan transformasi parent benar-benar
        // diterapkan pada frame video, bukan hanya pada bingkai seleksi.
        playerView = (android.view.LayoutInflater.from(this)
            .inflate(R.layout.preview_player_view, previewFrameContainer, false) as PlayerView).apply {
            useController = false
            setBackgroundColor(Color.BLACK)
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            setKeepContentOnPlayerReset(true)
        }

        previewFrame.addView(
            playerView,
            FrameLayout.LayoutParams(-1, -1)
        )
        installScrubEngineLifecycleBridge(previewFrame)
        // Cache frame scrubbing berada di atas video, tetapi di bawah still image/GL/editor overlay.
        scrubPreviewImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        previewFrame.addView(scrubPreviewImageView, FrameLayout.LayoutParams(-1, -1))
        // Layer gambar mandiri: di atas PlayerView, di bawah GL dan overlay editor.
        mainStillImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        previewFrame.addView(mainStillImageView, FrameLayout.LayoutParams(-1, -1))
        // Dedicated GL surface above the main video; editor overlays are added later.
        glTransitionPreviewView = GlTransitionPreviewView(this).apply {
            setZOrderMediaOverlay(true)
            visibility = View.GONE
        }
        previewFrame.addView(glTransitionPreviewView, FrameLayout.LayoutParams(-1, -1))
        glTransitionPreviewSession = glTransitionPreviewView?.let {
            GlTransitionPreviewPlaybackSession(this, it)
        }
        dreamyPreviewOverlay = View(this).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        previewFrame.addView(dreamyPreviewOverlay, FrameLayout.LayoutParams(-1, -1))
        updateDreamyPreviewOverlay()

        playerView.player = player
        // Rasio menjadi batas kanvas, bukan mengubah ukuran PlayerView.
        // Dengan begitu video tetap memenuhi area preview dan bisa digeser/di-zoom.
        previewScale = prefs.getFloat("preview_scale_${ratioProjectKey}", 1f)
        previewRotation = prefs.getFloat("preview_rotation_${ratioProjectKey}", 0f)
        previewTranslateX = prefs.getFloat("preview_tx_${ratioProjectKey}", 0f)
        previewTranslateY = prefs.getFloat("preview_ty_${ratioProjectKey}", 0f)
        val ratioOverlay = object : View(this) {
            private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = green
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
            }
            private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                alpha = 220
                strokeWidth = dp(1).toFloat()
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                // Tanpa pilihan rasio, preview memakai ukuran asli dan tidak diberi mask.
                if (selectedPreviewRatio.isBlank()) return
                val parts = selectedPreviewRatio.split(":")
                val ratio = parts[0].toFloat() / parts[1].toFloat()
                val viewRatio = width.toFloat() / height.coerceAtLeast(1)
                val boxW: Float
                val boxH: Float
                if (ratio >= viewRatio) {
                    boxW = width.toFloat()
                    boxH = boxW / ratio
                } else {
                    boxH = height.toFloat()
                    boxW = boxH * ratio
                }
                val left = (width - boxW) / 2f
                val top = (height - boxH) / 2f
                val right = left + boxW
                val bottom = top + boxH
                canvas.drawRect(0f, 0f, width.toFloat(), top, shadePaint)
                canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), shadePaint)
                canvas.drawRect(0f, top, left, bottom, shadePaint)
                canvas.drawRect(right, top, width.toFloat(), bottom, shadePaint)
                canvas.drawRect(left, top, right, bottom, borderPaint)
                if (previewMagnetVertical) {
                    canvas.drawLine(width / 2f, top, width / 2f, bottom, guidePaint)
                }
                if (previewMagnetHorizontal) {
                    canvas.drawLine(left, height / 2f, right, height / 2f, guidePaint)
                }
                if (previewMagnetVertical && previewMagnetHorizontal) {
                    canvas.drawCircle(width / 2f, height / 2f, dp(5).toFloat(), guidePaint)
                }
            }
        }.apply {
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        previewRatioOverlay = ratioOverlay
        ratioOverlay.isEnabled = selectedPreviewRatio.isNotBlank()
        previewFrame.addView(ratioOverlay, FrameLayout.LayoutParams(-1, -1))

        // Bingkai seleksi video mengikuti kanvas dan transformasi preview.
        // Overlay ini hanya visual; gesture tetap ditangani ratioOverlay.
        videoSelectionOverlay = object : View(this) {
            private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = green
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
            }
            private val handles = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.FILL
            }
            private val rotationStem = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = green
                strokeWidth = dp(2).toFloat()
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val selected = videoClipManager.find(selectedVideoClipId) ?: return
                if (!videoSelected || selected.id != selectedVideoClipId) return
                val viewW = width.toFloat()
                val viewH = height.toFloat()
                if (viewW <= 0f || viewH <= 0f) return
                // Bingkai seleksi mengikuti area gambar video yang benar-benar tampil,
                // bukan seluruh content frame/kanvas rasio yang bisa berbentuk persegi.
                val contentRect = getMainVideoContentRectInSelectionOverlay()
                val boxW = contentRect.width()
                val boxH = contentRect.height()
                val baseCx = contentRect.centerX()
                val baseCy = contentRect.centerY()
                val halfW = boxW / 2f
                val halfH = boxH / 2f
                canvas.save()
                canvas.translate(
                    baseCx + if (selectedPreviewRatio.isNotBlank()) previewTranslateX + selected.transformX else selected.transformX,
                    baseCy + if (selectedPreviewRatio.isNotBlank()) previewTranslateY + selected.transformY else selected.transformY
                )
                canvas.rotate(previewRotation + selected.rotationDegrees)
                canvas.scale(selected.transformScale * if (selectedPreviewRatio.isNotBlank()) previewScale else 1f, selected.transformScale * if (selectedPreviewRatio.isNotBlank()) previewScale else 1f)
                canvas.drawRect(-halfW, -halfH, halfW, halfH, outline)
                val handleRadius = dp(4).toFloat()
                arrayOf(
                    -halfW to -halfH, halfW to -halfH,
                    -halfW to halfH, halfW to halfH
                ).forEach { (x, y) ->
                    canvas.drawCircle(x, y, handleRadius, handles)
                    canvas.drawCircle(x, y, handleRadius, outline)
                }
                canvas.drawLine(0f, -halfH, 0f, -halfH - dp(24), rotationStem)
                canvas.drawCircle(0f, -halfH - dp(24), dp(5).toFloat(), handles)
                canvas.drawCircle(0f, -halfH - dp(24), dp(5).toFloat(), outline)
                canvas.restore()
            }
        }.apply {
            // Jangan konsumsi sentuhan di seluruh area preview.
            // Hanya pegangan rotasi yang mengambil gesture; sentuhan lain
            // diteruskan ke ratioOverlay untuk drag dan pinch zoom.
            isClickable = false
            isFocusable = false
            var rotatingClipId: String? = null
            var resizingClipId: String? = null
            var rotationStart = 0f
            var rotationStartAngle = 0f
            var resizeStartScale = 1f
            var resizeStartDistance = 1f
            setOnTouchListener { _, event ->
                val clip = videoClipManager.find(selectedVideoClipId)
                if (!videoSelected || clip == null) return@setOnTouchListener false
                val contentRect = getMainVideoContentRectInSelectionOverlay()
                val boxW = contentRect.width()
                val boxH = contentRect.height()
                val cx = contentRect.centerX() +
                    (if (selectedPreviewRatio.isNotBlank()) previewTranslateX else 0f) + clip.transformX
                val cy = contentRect.centerY() +
                    (if (selectedPreviewRatio.isNotBlank()) previewTranslateY else 0f) + clip.transformY
                val factor = clip.transformScale * if (selectedPreviewRatio.isNotBlank()) previewScale else 1f
                val totalAngle = Math.toRadians((previewRotation + clip.rotationDegrees).toDouble())
                val cosA = kotlin.math.cos(totalAngle).toFloat()
                val sinA = kotlin.math.sin(totalAngle).toFloat()
                fun transformedPoint(x: Float, y: Float): Pair<Float, Float> {
                    val sx = x * factor
                    val sy = y * factor
                    return Pair(cx + sx * cosA - sy * sinA, cy + sx * sinA + sy * cosA)
                }
                val rotationPoint = transformedPoint(0f, -boxH / 2f - dp(24).toFloat())
                val handleX = rotationPoint.first
                val handleY = rotationPoint.second
                val corners = listOf(
                    transformedPoint(-boxW / 2f, -boxH / 2f),
                    transformedPoint(boxW / 2f, -boxH / 2f),
                    transformedPoint(-boxW / 2f, boxH / 2f),
                    transformedPoint(boxW / 2f, boxH / 2f)
                )
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val dx = event.x - handleX
                        val dy = event.y - handleY
                        if (kotlin.math.sqrt(dx * dx + dy * dy) <= dp(24)) {
                            rotatingClipId = clip.id
                            rotationStart = clip.rotationDegrees
                            rotationStartAngle = Math.toDegrees(
                                kotlin.math.atan2((event.y - cy).toDouble(), (event.x - cx).toDouble())
                            ).toFloat()
                            pushUndoSnapshot()
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return@setOnTouchListener true
                        }
                        // Keempat sudut menjadi pegangan resize satu jari.
                        val nearestCorner = corners.minByOrNull { (x, y) ->
                            val ddx = event.x - x; val ddy = event.y - y
                            ddx * ddx + ddy * ddy
                        }
                        if (nearestCorner != null) {
                            val ddx = event.x - nearestCorner.first
                            val ddy = event.y - nearestCorner.second
                            if (kotlin.math.sqrt(ddx * ddx + ddy * ddy) <= dp(26)) {
                                resizingClipId = clip.id
                                resizeStartScale = clip.transformScale
                                resizeStartDistance = kotlin.math.sqrt(
                                    (event.x - cx) * (event.x - cx) + (event.y - cy) * (event.y - cy)
                                ).coerceAtLeast(1f)
                                pushUndoSnapshot()
                                parent?.requestDisallowInterceptTouchEvent(true)
                                return@setOnTouchListener true
                            }
                        }
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (resizingClipId == clip.id) {
                            val distance = kotlin.math.sqrt(
                                (event.x - cx) * (event.x - cx) + (event.y - cy) * (event.y - cy)
                            )
                            clip.transformScale = (resizeStartScale * distance / resizeStartDistance).coerceIn(0.35f, 5f)
                            applyPreviewTransform()
                            return@setOnTouchListener true
                        }
                        if (rotatingClipId != clip.id) return@setOnTouchListener false
                        val angle = Math.toDegrees(
                            kotlin.math.atan2((event.y - cy).toDouble(), (event.x - cx).toDouble())
                        ).toFloat()
                        var value = rotationStart + angle - rotationStartAngle
                        val nearest = kotlin.math.round(value / 90f) * 90f
                        if (abs(value - nearest) < 2.5f) value = nearest
                        clip.rotationDegrees = value
                        applyPreviewTransform()
                        invalidate()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (rotatingClipId != clip.id && resizingClipId != clip.id) return@setOnTouchListener false
                        rotatingClipId = null
                        resizingClipId = null
                        parent?.requestDisallowInterceptTouchEvent(false)
                        val key = currentProject?.id ?: "default"
                        prefs.edit().putFloat("preview_scale_$key", previewScale).apply()
                        saveCurrentProject()
                        true
                    }
                    else -> rotatingClipId == clip.id || resizingClipId == clip.id
                }
            }
        }
        previewFrame.addView(videoSelectionOverlay, FrameLayout.LayoutParams(-1, -1))
        previewTextOverlay = TextView(this).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTextColor(Color.WHITE)
            textSize = 32f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(dp(3).toFloat(), dp(1).toFloat(), dp(2).toFloat(), Color.BLACK)
            visibility = View.GONE
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        previewFrame.addView(
            previewTextOverlay,
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
        )
        textSelectionOverlay = object : View(this) {
            private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = green; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
            }
            private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
            private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green; strokeWidth = dp(1).toFloat() }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val clip = textClipManager.find(selectedTextClipId) ?: return
                if (previewTextOverlay.visibility != View.VISIBLE) return
                val cx = width / 2f + clip.positionX
                val cy = height / 2f + clip.positionY
                val halfW = previewTextOverlay.width * clip.scale / 2f + dp(5).toFloat()
                val halfH = previewTextOverlay.height * clip.scale / 2f + dp(5).toFloat()
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(clip.rotation)
                canvas.drawRect(-halfW, -halfH, halfW, halfH, border)
                val points = arrayOf(
                    -halfW to -halfH, halfW to -halfH,
                    -halfW to halfH, halfW to halfH
                )
                points.forEach { (x, y) -> canvas.drawCircle(x, y, dp(4).toFloat(), handle) }
                canvas.drawLine(0f, -halfH, 0f, -halfH - dp(25).toFloat(), guide)
                canvas.drawCircle(0f, -halfH - dp(25).toFloat(), dp(5).toFloat(), handle)
                canvas.restore()
                if (abs(clip.positionX) < dp(1)) canvas.drawLine(width / 2f, 0f, width / 2f, height.toFloat(), guide)
                if (abs(clip.positionY) < dp(1)) canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, guide)
            }
        }.apply {
            isClickable = true
            setOnTouchListener { view, event ->
                val clip = textClipManager.find(selectedTextClipId) ?: return@setOnTouchListener false
                val cx = width / 2f + clip.positionX
                val cy = height / 2f + clip.positionY
                val halfW = previewTextOverlay.width * clip.scale / 2f + dp(5).toFloat()
                val halfH = previewTextOverlay.height * clip.scale / 2f + dp(5).toFloat()
                fun local(x: Float, y: Float): Pair<Float, Float> {
                    val dx = x - cx; val dy = y - cy
                    val a = Math.toRadians((-clip.rotation).toDouble())
                    return Pair(
                        ((dx * kotlin.math.cos(a) - dy * kotlin.math.sin(a)) / clip.scale).toFloat(),
                        ((dx * kotlin.math.sin(a) + dy * kotlin.math.cos(a)) / clip.scale).toFloat()
                    )
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val p = local(event.x, event.y)
                        val hw = halfW / clip.scale; val hh = halfH / clip.scale
                        val rotateHit = abs(p.first) < dp(24) && p.second < -hh - dp(10) && p.second > -hh - dp(45)
                        val scaleHit = abs(p.first) > hw - dp(20) && abs(p.second) > hh - dp(20)
                        textGestureMode = when { rotateHit -> 3; scaleHit -> 2; abs(p.first) <= hw && abs(p.second) <= hh -> 1; else -> 0 }
                        if (textGestureMode != 0) pushUndoSnapshot()
                        textGestureDownX = event.x; textGestureDownY = event.y
                        textGestureStartX = clip.positionX; textGestureStartY = clip.positionY
                        textGestureStartScale = clip.scale; textGestureStartRotation = clip.rotation
                        textGestureStartDistance = kotlin.math.sqrt((event.x-cx)*(event.x-cx)+(event.y-cy)*(event.y-cy)).coerceAtLeast(1f)
                        textGestureStartAngle = Math.toDegrees(kotlin.math.atan2((event.y-cy).toDouble(),(event.x-cx).toDouble())).toFloat()
                        if (textGestureMode != 0) parent?.requestDisallowInterceptTouchEvent(true)
                        textGestureMode != 0
                    }
                    MotionEvent.ACTION_MOVE -> {
                        when (textGestureMode) {
                            1 -> {
                                clip.positionX = textGestureStartX + event.x - textGestureDownX
                                clip.positionY = textGestureStartY + event.y - textGestureDownY
                                val snap = dp(7).toFloat()
                                if (abs(clip.positionX) < snap) clip.positionX = 0f
                                if (abs(clip.positionY) < snap) clip.positionY = 0f
                            }
                            2 -> {
                                val dist = kotlin.math.sqrt((event.x-cx)*(event.x-cx)+(event.y-cy)*(event.y-cy))
                                clip.scale = (textGestureStartScale * dist / textGestureStartDistance).coerceIn(0.2f, 6f)
                            }
                            3 -> {
                                val angle = Math.toDegrees(kotlin.math.atan2((event.y-cy).toDouble(),(event.x-cx).toDouble())).toFloat()
                                var rotation = textGestureStartRotation + angle - textGestureStartAngle
                                val nearest = kotlin.math.round(rotation / 90f) * 90f
                                if (abs(rotation-nearest) < 2.5f) rotation = nearest
                                clip.rotation = rotation
                            }
                        }
                        updateTextPreview()
                        textSelectionOverlay.invalidate()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (textGestureMode != 0) {
                            textGestureMode = 0
                            parent?.requestDisallowInterceptTouchEvent(false)
                            saveCurrentProject()
                            true
                        } else false
                    }
                    else -> textGestureMode != 0
                }
            }
        }
        previewFrame.addView(textSelectionOverlay, FrameLayout.LayoutParams(-1, -1))
        overlaySelectionOverlay = OverlayVideoSelectionView(
            this,
            clipProvider = { overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } },
            previewVisible = { clip -> overlayPreviewSessions[clip.id]?.view?.visibility == View.VISIBLE },
            previewViewProvider = { clip -> overlayPreviewSessions[clip.id]?.view },
            onGestureStart = { pushUndoSnapshot() },
            onTransformChanged = { clip ->
                if (overlayCropModeEnabled) {
                    // Saat menggeser handle, hanya kotak merah yang bergerak.
                    // Frame video tidak ditransformasi sampai konfirmasi crop.
                    overlaySelectionOverlay?.postInvalidateOnAnimation()
                } else {
                    applyOverlayPreviewTransform(clip)
                    syncOverlayVideoPreview()
                }
            },
            onGestureEnd = { saveCurrentProject() }
        ).apply {
            elevation = dp(24).toFloat()
            isClickable = true
            isFocusable = true
        }
        previewFrame.addView(overlaySelectionOverlay, FrameLayout.LayoutParams(-1, -1))
        setupPreviewTransformGesture(ratioOverlay)
        applyPreviewTransform()

        val screenWidth =
            resources.displayMetrics.widthPixels

        val previewSize =
            screenWidth.coerceAtMost(dp(500))

        root.addView(
            previewFrame,
            LinearLayout.LayoutParams(-1, previewSize)
        )

        // Floating timeline panel: controls + time + all layer tracks move as one unit.
        val floatingTimelinePanel = FrameLayout(this).apply {
            setBackgroundColor(bg)
            elevation = dp(28).toFloat()
        }
        val floatingTimelineContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        floatingTimelinePanel.addView(
            floatingTimelineContent,
            FrameLayout.LayoutParams(-1, -1)
        )

        // PLAYBACK CONTROLS

        val controls = FrameLayout(this)
        val centeredControlsRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
        }
        controls.addView(
            centeredControlsRow,
            FrameLayout.LayoutParams(-1, -1)
        )

        val undoButton = button("↶").apply {
            textSize = 27f
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }

        undoButton.setOnClickListener { undoTimelineEdit() }

        val moveTimelineButton = button("↕").apply {
            textSize = 20f
            setPadding(dp(4), dp(5), dp(4), dp(5))
            contentDescription = "Geser panel timeline ke atas"
        }

        var panelDragStartY = 0f
        var panelStartTranslationY = 0f
        var panelDragMoved = false
        moveTimelineButton.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    panelDragStartY = event.rawY
                    panelStartTranslationY = floatingTimelinePanel.translationY
                    panelDragMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = event.rawY - panelDragStartY
                    if (kotlin.math.abs(deltaY) > dp(3)) panelDragMoved = true
                    if (panelDragMoved) {
                        // Panel berhenti tepat di bawah top bar; area preview tetap menjadi batas atas.
                        val previewTop = dp(27 + 48)
                        val topLimit = (floatingTimelinePanel.top - previewTop).coerceAtLeast(0)
                        floatingTimelinePanel.translationY =
                            (panelStartTranslationY + deltaY).coerceIn(-topLimit.toFloat(), 0f)

                        // Pertahankan sisi bawah panel pada batas menu utama.
                        // Ruang hitam yang terbuka menjadi area kosong timeline:
                        // playhead memanjang dan gesture tap/pan tetap ditangani audioTimelineFrame.
                        val expandedBy = (-floatingTimelinePanel.translationY).toInt().coerceAtLeast(0)
                        floatingTimelinePanel.layoutParams = floatingTimelinePanel.layoutParams.apply {
                            height = dp(321) + expandedBy
                        }
                        audioTimelineFrame.layoutParams = audioTimelineFrame.layoutParams.apply {
                            height = dp(136) + expandedBy
                        }
                        floatingTimelinePanel.requestLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!panelDragMoved) moveTimelineButton.performClick()
                    true
                }
                else -> true
            }
        }

        val backButton = button("−1m").apply {
            textSize = 17f
            setPadding(dp(15), dp(8), dp(15), dp(8))
        }

        backButton.setOnClickListener {

            val target = (currentTimelinePosition() - 60000L).coerceAtLeast(0L)
            seekTimelinePosition(target)
            updateTime()
        }

        playButton = button("▶").apply {
            textSize = 30f
            setPadding(dp(22), dp(5), dp(22), dp(5))
        }

        playButton.setOnClickListener {
            recordPlaybackDiagnostic("PLAY_BUTTON_TAP isPlaying=${player.isPlaying} state=${player.playbackState} position=${player.currentPosition}ms")
            // Tombol play selalu melepas seleksi clip dari semua jenis layer.
            selectedVideoClipId = null
            selectedAudioClipId = null
            selectedTextClipId = null
            videoSelected = false
            timeline.selectClip(null)
            timeline.updateSelection(false)
            clearAudioTrackSelection()
            if (::thisTextTracksContainer.isInitialized) {
                for (i in 0 until thisTextTracksContainer.childCount) {
                    ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                }
            }
            playerView.foreground = null
            updateTextPreview()
            updateToolMenu()

            if (player.isPlaying) {
                // Saat playback dijeda, PlayerView tetap terhubung ke main player.
                player.pause()
                playerView.player = player
                val pausedAt = currentTimelinePosition().coerceIn(0L, projectDurationMs())
                timelineController.setPosition(pausedAt)
                pendingScrubPositionMs = pausedAt
                updateTime()
            } else if (isLayerTailPlaying) {
                pauseLayerTailPlayback()
            } else if (nativePreviewRetained || isTimelineScrubbing) {
                val resumeAt = pendingScrubPositionMs.coerceIn(0L, projectDurationMs())
                keepNativePreviewUntilExoFirstFrame = true
                val resumePlayback = {
                    nativePreviewRetained = false; isTimelineScrubbing = false
                    player.setSeekParameters(SeekParameters.EXACT)
                    recordPlaybackDiagnostic("SCRUB_PLAY_HANDOFF_REQUEST positionMs=$resumeAt")
                    seekTimelinePosition(resumeAt); player.play()
                }
                scrubRendererBridge?.fallbackToExoPlayer { resumePlayback() } ?: resumePlayback()
            } else {
                // Prioritaskan playback normal: hentikan transcoding latar belakang
                // sebelum decoder utama mulai memutar video.
                pauseAutomaticScrubProxy("playback-start")
                val wasProxyPreview = dedicatedScrubProxyActive
                val hadPendingScrubSession = isTimelineScrubbing || scrubFinishing ||
                    scrubSeekScheduled || scrubSeekInFlight
                // Ambil target terakhir dari sesi scrub, bukan posisi player utama
                // yang mungkin masih tertinggal ketika Proxy/fallback belum settle.
                val resumeAt = when {
                    hadPendingScrubSession ->
                        pendingScrubPositionMs.coerceIn(0L, projectDurationMs())
                    wasProxyPreview ->
                        timelineController.positionMs.coerceIn(0L, projectDurationMs())
                    else ->
                        currentTimelinePosition().coerceIn(0L, projectDurationMs())
                }
                if (hadPendingScrubSession) {
                    cancelPendingScrubSessionForPlayback(resumeAt)
                }
                if (resumeAt >= videoClipManager.durationMs && resumeAt < projectDurationMs()) {
                    if (wasProxyPreview) stopDedicatedScrubProxy()
                    startLayerTailPlayback()
                    updatePlayButton()
                    return@setOnClickListener
                }
                // Siapkan player utama pada posisi akhir scrub SELAGI frame Proxy
                // terakhir masih menutupi preview. Jangan tukar PlayerView lebih dulu:
                // player utama masih menyimpan frame sebelum scrub (mis. detik 10),
                // sehingga frame lama sempat berkedip sebelum seek ke target (mis. detik 5).
                if (wasProxyPreview) {
                    recordPlaybackDiagnostic(
                        "SCRUB_PROXY_HANDOFF_BEGIN target=${resumeAt}ms " +
                            "mainBefore=${player.currentPosition}ms"
                    )
                    dedicatedScrubProxyActive = false
                    seekTimelinePosition(resumeAt)
                    dedicatedScrubPlayer?.pause()
                    if (::playerView.isInitialized) playerView.player = player
                    recordPlaybackDiagnostic(
                        "SCRUB_PROXY_HANDOFF_MAIN_ATTACHED target=${resumeAt}ms " +
                            "mainAfter=${player.currentPosition}ms"
                    )
                }
                // Bila player utama sudah ENDED, lanjutkan dari posisi Proxy terakhir;
                // hanya sesi tanpa Proxy yang memakai perilaku restart dari awal.
                if (player.playbackState == Player.STATE_ENDED) {
                    recordPlaybackDiagnostic("PLAY_RESTART_FROM_ENDED")
                    handler.removeCallbacks(scrubSeekRunnable)
                    handler.removeCallbacks(scrubFinishRunnable)
                    handler.removeCallbacks(scrubSettleRunnable)
                    isTimelineScrubbing = false
                    scrubSeekScheduled = false
                    seekTimelinePosition(if (wasProxyPreview) resumeAt else 0L)
                }
                if (player.isScrubbingModeEnabled) {
                    player.setScrubbingModeEnabled(false)
                    recordPlaybackDiagnostic("SCRUB_SEEK_MODE mode=MEDIA3 enabled=false reason=play")
                }
                player.play()
            }
            updatePlayButton()
        }

        val forwardButton = button("+1m").apply {
            textSize = 17f
            setPadding(dp(15), dp(8), dp(15), dp(8))
        }

        forwardButton.setOnClickListener {

            val duration = projectDurationMs()
            val target = (currentTimelinePosition() + 60000L).coerceAtMost(duration)
            seekTimelinePosition(target)
            updateTime()
        }

        // Ketuk mempertahankan fungsi seek ±1 menit; tekan-tahan melakukan frame-step.
        bindMinuteFrameStepButton(backButton, -1)
        bindMinuteFrameStepButton(forwardButton, 1)

        val redoButton = button("↷").apply {
            textSize = 27f
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }

        redoButton.setOnClickListener { redoTimelineEdit() }

        // Lebar setiap tombol dibuat tetap. Simbol Play/Pause memiliki lebar glyph
        // berbeda, tetapi tidak boleh menggeser tombol lain saat status berubah.
        fun addFixedControl(view: View, widthDp: Int) {
            centeredControlsRow.addView(
                view,
                LinearLayout.LayoutParams(dp(widthDp), dp(52)).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            )
        }
        addFixedControl(undoButton, 48)
        addFixedControl(backButton, 58)
        addFixedControl(playButton, 64)
        addFixedControl(forwardButton, 58)
        addFixedControl(redoButton, 48)
        controls.addView(
            moveTimelineButton,
            FrameLayout.LayoutParams(dp(40), dp(52), Gravity.CENTER_VERTICAL or Gravity.END).apply {
                marginEnd = dp(8)
            }
        )

        // TIME

        timeLabel = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        floatingTimelineContent.addView(
            timeLabel,
            LinearLayout.LayoutParams(-1, dp(27))
        )

        floatingTimelineContent.addView(
            controls,
            LinearLayout.LayoutParams(-1, dp(58))
        )

        // =====================================
        // SHARED TIMELINE
        // =====================================

        val timelineProjectId = currentProject?.id ?: "default"
        timelineController = SharedTimelineController().apply {
            // Simpan tingkat renggang/rapat timeline per project.
            pixelsPerMs = prefs.getFloat(
                "timeline_zoom_$timelineProjectId", 0.0005f
            ).takeIf { it.isFinite() && it > 0f }?.coerceIn(0.00005f, 0.05f) ?: 0.0005f
            onDiagnostic = { message -> recordPlaybackDiagnostic(message) }
            onZoomChanged = { zoom ->
                currentProject?.let { project ->
                    prefs.edit()
                        .putFloat("timeline_zoom_" + project.id, zoom)
                        .apply()
                }
            }
        }

        // DYNAMIC AUDIO TRACKS CONTAINER
        audioTracksContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        audioTracksScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(audioTracksContainer, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        val effectTracksContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg) }
        effectTracksScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; isFillViewport = false
            addView(effectTracksContainer, android.view.ViewGroup.LayoutParams(-1, -2)); visibility = View.GONE
        }
        thisEffectTracksContainer = effectTracksContainer
        val textTracksContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        textTracksScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = false
            addView(textTracksContainer, android.view.ViewGroup.LayoutParams(-1, -2))
            visibility = View.GONE
        }
        thisTextTracksContainer = textTracksContainer
        refreshOverlayVideoTracks()
        overlayVideoTracksContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        overlayVideoTracksScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = false
            addView(overlayVideoTracksContainer, android.view.ViewGroup.LayoutParams(-1, -2))
            visibility = View.GONE
        }
        refreshOverlayVideoTracks()

        // VIDEO TIMELINE

        timeline = TimelineView(
            this,
            timelineController,
            videoClipManager,
            currentProject?.id ?: "unsaved",
            onTransitionClick = { transition -> showTransitionPicker(transition) },
            onChange = { position ->
                // Gesture pada track utama selalu NORMAL/FLICK; precision hanya
                // berasal dari long-press + drag pada area kosong di bawah track.
                scrubGestureForcedPrecision = false
                pendingScrubPositionMs = position
                beginTimelineScrubbing()
                requestScrubSeek(position)

                handler.removeCallbacks(scrubFinishRunnable)
                handler.postDelayed(scrubFinishRunnable, 140L)
                updateTime()
            },
            onTap = { tappedClip ->
                clearOverlayVideoSelection()
                overlaySelectionOverlay?.invalidate()
                selectedAudioClipId = null
                clearAudioTrackSelection()
                selectedTextClipId = null
                selectedEffectClipId = null
                if (::thisEffectTracksContainer.isInitialized) {
                    for (i in 0 until thisEffectTracksContainer.childCount) {
                        ((thisEffectTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? EffectTrackView)?.select(null)
                    }
                }
                if (::thisTextTracksContainer.isInitialized) {
                    for (i in 0 until thisTextTracksContainer.childCount) {
                        ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                    }
                }
                selectedVideoClipId = tappedClip?.id
                videoSelected = tappedClip != null

                // Pemilihan klip menjalankan ripple navigation: viewport dan
                // playhead bergerak ke frame pertama klip tanpa mengubah urutan klip.
                timeline.selectClip(selectedVideoClipId)
                if (tappedClip != null) {
                    if (player.isPlaying) {
                        player.pause()
                        updatePlayButton()
                    }
                    // Jika playhead sudah berada di dalam klip yang dipilih,
                    // pertahankan posisi timeline agar pengguna bisa langsung memotong.
                    if (!timeline.isPlayheadInsideClip(tappedClip)) {
                        timeline.navigateToClipBoundary(tappedClip)
                    }
                }
                timeline.updateSelection(false)
                playerView.foreground = null
                if (::videoSelectionOverlay.isInitialized) videoSelectionOverlay.invalidate()
                applyPreviewTransform()
                updateTextPreview()
                if (tappedClip == null && player.isPlaying) {
                    player.pause()
                    updatePlayButton()
                }
                updateToolMenu()
            },
            onViewportChanged = {
                updateTimelineLayerLockPositions()
                audioTrackViews.values.forEach { it.invalidate() }
                invalidateTextTrackViews()
                invalidateEffectTrackViews()
                viewInvalidateOverlayTracks()
            },
            onPreviewMoveClip = { clipId, targetStartMs ->
                previewClipMoveAt(clipId, targetStartMs)
            },
            onMoveClip = { clipId, targetStartMs ->
                clearOverlayVideoSelection()
                overlaySelectionOverlay?.invalidate()
                val current = videoClipManager.find(clipId)
                if (current != null) {
                    selectedVideoClipId = clipId
                    selectedAudioClipId = null
                    clearAudioTrackSelection()
                    selectedTextClipId = null
                    selectedEffectClipId = null
                    if (::thisTextTracksContainer.isInitialized) {
                        for (i in 0 until thisTextTracksContainer.childCount) {
                            ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                        }
                    }
                    if (::thisEffectTracksContainer.isInitialized) {
                        for (i in 0 until thisEffectTracksContainer.childCount) {
                            ((thisEffectTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? EffectTrackView)?.select(null)
                        }
                    }
                    videoSelected = true
                    timeline.selectClip(clipId)
                    updateTextPreview()
                    timeline.updateSelection(false)
                    if (current.timelineStartMs != targetStartMs) {
                        // Selama drag, player hanya dipakai untuk preview klip di bawah
                        // playhead. Posisi timeline yang harus dipertahankan adalah posisi
                        // playhead tetap, bukan waktu sumber klip preview sementara.
                        val oldPosition = timelineController.positionMs
                        pushUndoSnapshot()
                        if (videoClipManager.moveToTimelinePosition(clipId, targetStartMs)) {
                            refreshEditedPreview(oldPosition.coerceAtMost(projectDurationMs()))
                            saveCurrentProject()
                        } else if (undoStack.isNotEmpty()) {
                            // Jangan tinggalkan entri Undo untuk gerakan yang tidak mengubah urutan.
                            undoStack.removeLast()
                        }
                    }
                    updateToolMenu()
                }
            },
            onNavigateToPosition = { targetPosition ->
                recordPlaybackDiagnostic("TIMELINE_SEEK target=${targetPosition}ms isPlaying=${player.isPlaying} state=${player.playbackState} position=${player.currentPosition}ms")
                seekTimelinePosition(targetPosition)
                updateTime()
            },
            onTrimClip = { clipId, leftDeltaMs, rightDeltaMs ->
                val oldPosition = currentTimelinePosition()
                pushUndoSnapshot()
                if (videoClipManager.trimClipEdges(clipId, leftDeltaMs, rightDeltaMs)) {
                    selectedVideoClipId = clipId
                    timeline.selectClip(clipId)
                    val trimmedClip = videoClipManager.clips.firstOrNull { it.id == clipId }
                    val targetPosition = when {
                        leftDeltaMs != 0L -> trimmedClip?.timelineStartMs
                        rightDeltaMs != 0L -> trimmedClip?.timelineEndMs
                        else -> null
                    } ?: oldPosition.coerceAtMost(projectDurationMs())
                    timelineController.positionMs = targetPosition
                    timelineController.centerPlayhead()
                    refreshEditedPreview(targetPosition.coerceAtMost(projectDurationMs()))
                    saveCurrentProject()
                    updateToolMenu()
                }
            },
            onFlingPreview = { position, mode ->
                // Gunakan klasifikasi velocity OverScroller yang sama dengan #450.
                // Coordinator/native worker menangani coalescing sesuai throughput decoder.
                requestScrubSeek(position, modeOverride = mode)
            },
            onFlingSettled = { position ->
                requestScrubSeek(position, forceExact = true)
            }
        )

        // Auto-scroll dari layer harus menggambar ulang timeline utama dan
        // seluruh layer karena semuanya memakai offset controller yang sama.
        timelineController.onViewportChanged = {
            // Ketika auto-scroll layer menggeser timeline utama, waktu di bawah
            // playhead tengah ikut berubah. Perbarui posisi dan preview pada frame
            // tersebut; jangan biarkan controller/player memakai frame sebelum scroll.
            if (timelineController.shouldHoldPlayheadForLayerDrag() && timeline.width > 0) {
                val viewportPosition = timelineController.xToTime(timeline.width / 2f)
                    .coerceIn(0L, projectDurationMs())
                timelineController.positionMs = viewportPosition
                pendingScrubPositionMs = viewportPosition
                beginTimelineScrubbing()
                requestScrubSeek(viewportPosition)
                handler.removeCallbacks(scrubFinishRunnable)
                handler.postDelayed(scrubFinishRunnable, 180L)
                updateTime()
            }

            timeline.postInvalidateOnAnimation()
            updateTimelineLayerLockPositions()
            audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
            invalidateTextTrackViews()
            invalidateEffectTrackViews()
            viewInvalidateOverlayTracks()
        }

        timeline.updateSelection(videoSelected)

        // Tombol import video berada di layer terpisah dari TimelineView.
        // Sentuhan pada tombol tidak diteruskan ke gesture timeline.
        val timelineFrame = FrameLayout(this)
        timelineFrame.addView(
            timeline,
            FrameLayout.LayoutParams(-1, -1)
        )
        val mainAudioButton = createMainAudioToggleButton()
        timelineFrame.addView(
            mainAudioButton,
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
        )
        updateTimelineLayerLockPositions()

        val importVideoButton = TextView(this).apply {
            text = "+"
            textSize = 17f
            setTextColor(green)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(4).toFloat()
            }
            elevation = dp(8).toFloat()
            contentDescription = "Import video ke timeline"
            isClickable = true
            isFocusable = true
        }
        val importButtonParams = FrameLayout.LayoutParams(
            dp(22), dp(22), Gravity.TOP or Gravity.END
        ).apply {
            topMargin = dp(48)
            marginEnd = dp(8)
        }
        timelineFrame.addView(importVideoButton, importButtonParams)
        importVideoButton.setOnClickListener {
            pickAdditionalVideo.launch(arrayOf("video/*", "image/*"))
        }

        // Main video timeline follows playback controls and time display.
        floatingTimelineContent.addView(
            timelineFrame,
            LinearLayout.LayoutParams(-1, dp(100))
        )


        // Area kosong di bawah layer mendukung drag langsung dan momentum seperti galeri.
        audioTimelineFrame = object : FrameLayout(this) {
            private var emptyPanActive = false
            private var emptyPanLastX = 0f
            private var emptyTapDownX = 0f
            private var emptyTapDownY = 0f
            private var emptyGestureMoved = false
            private var emptyLongPressReady = false
            private var emptyLongPressUsed = false
            private val emptyLongPressRunnable = Runnable {
                if (emptyPanActive && !emptyPinchActive) {
                    emptyLongPressReady = true
                    recordPlaybackDiagnostic("SCRUB_GESTURE_ARMED source=EMPTY_AREA holdMs=280")
                }
            }
            private val emptyTouchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            private var emptyPinchActive = false
            private var panVelocityTracker: VelocityTracker? = null
            private var flingAnimator: ValueAnimator? = null

            private val emptyScaleDetector = ScaleGestureDetector(
                this@MainActivity,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        val responsiveFactor = Math.pow(
                            detector.scaleFactor.toDouble(), 1.8
                        ).toFloat().coerceIn(0.65f, 1.55f)
                        timelineController.zoomAroundPlayhead(responsiveFactor)
                        timeline.invalidate()
                        audioTrackViews.values.forEach { it.invalidate() }
                        invalidateTextTrackViews()
                        invalidateEffectTrackViews()
                        viewInvalidateOverlayTracks()
                        return true
                    }
                }
            )

            private fun isBelowVisibleLanes(y: Float): Boolean {
                val visibleHeight = when (activeLayerGroup) {
                    "AUDIO" -> (audioTracksContainer.height - audioTracksScroll.scrollY).coerceAtLeast(0)
                    "TEXT" -> (thisTextTracksContainer.height - textTracksScroll.scrollY).coerceAtLeast(0)
                    "EFFECT" -> (thisEffectTracksContainer.height - effectTracksScroll.scrollY).coerceAtLeast(0)
                    "OVERLAY" -> (overlayVideoTracksContainer.height - overlayVideoTracksScroll.scrollY).coerceAtLeast(0)
                    else -> 0
                }
                return y > visibleHeight + dp(2)
            }

            private fun applyPanDelta(deltaX: Float) {
                if (deltaX == 0f) return
                // Perbarui batas scroll sebelum xToTime; durasi bisa lebih panjang
                // karena klip layer, bukan hanya karena video utama.
                timelineController.setDuration(projectDurationMs())
                timelineController.offsetPx -= deltaX
                timelineController.clampOffset()
                viewInvalidateOverlayTracks()
                val position = timelineController.xToTime(width / 2f)
                timelineController.positionMs = position
                pendingScrubPositionMs = position
                beginTimelineScrubbing()
                requestScrubSeek(position)
                handler.removeCallbacks(scrubFinishRunnable)
                handler.postDelayed(scrubFinishRunnable, 140L)
                updateTime()
                timeline.postInvalidateOnAnimation()
                audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
                invalidateTextTrackViews()
                invalidateEffectTrackViews()
                viewInvalidateOverlayTracks()
            }

            private fun startPanFling(velocityX: Float) {
                // Area kosong memakai mesin momentum yang sama persis dengan
                // TimelineView utama: OverScroller, velocity scaling, waypoint,
                // landing tail, dan SETTLE_EXACT tidak dibuat ulang di sini.
                flingAnimator?.cancel()
                flingAnimator = null
                handler.removeCallbacks(scrubFinishRunnable)
                timeline.startExternalTimelineFling(velocityX)
            }

            override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    emptyPanActive = isBelowVisibleLanes(event.y)
                    emptyPanLastX = event.x
                    return emptyPanActive
                }
                if (emptyPanActive && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                    emptyPinchActive = true
                }
                return emptyPanActive
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // Area kosong di bawah layer harus bisa menghentikan fling
                        // yang sedang dijalankan TimelineView utama.
                        val brakedMainTimelineFling = timeline.brakeScrubFlingFromEmptyArea()
                        if (brakedMainTimelineFling) {
                            recordPlaybackDiagnostic("FLING_BRAKED source=EMPTY_AREA_TAP")
                        }
                        flingAnimator?.cancel()
                        flingAnimator = null
                        handler.removeCallbacks(scrubFinishRunnable)
                        panVelocityTracker?.recycle()
                        panVelocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                        emptyPanActive = true
                        emptyPinchActive = false
                        emptyPanLastX = event.x
                        emptyTapDownX = event.x
                        emptyTapDownY = event.y
                        emptyGestureMoved = false
                        emptyLongPressReady = false
                        emptyLongPressUsed = false
                        scrubGestureForcedPrecision = false
                        handler.removeCallbacks(emptyLongPressRunnable)
                        handler.postDelayed(emptyLongPressRunnable, 280L)
                        // Seleksi baru dilepas saat gesture benar-benar berupa ketukan,
                        // bukan ketika pengguna sedang menggeser atau zoom timeline.
                        if (player.isPlaying) {
                            player.pause()
                            updatePlayButton()
                        }
                        emptyScaleDetector.onTouchEvent(event)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        panVelocityTracker?.addMovement(event)
                        emptyPinchActive = true
                        emptyLongPressReady = false
                        handler.removeCallbacks(emptyLongPressRunnable)
                        emptyScaleDetector.onTouchEvent(event)
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        panVelocityTracker?.addMovement(event)
                        emptyScaleDetector.onTouchEvent(event)
                        if (emptyPinchActive || event.pointerCount > 1) return true
                        if (kotlin.math.abs(event.x - emptyTapDownX) > emptyTouchSlop ||
                            kotlin.math.abs(event.y - emptyTapDownY) > emptyTouchSlop
                        ) emptyGestureMoved = true
                        if (emptyLongPressReady && emptyGestureMoved && !emptyLongPressUsed) {
                            emptyLongPressUsed = true
                            scrubGestureForcedPrecision = true
                            scrubSlowMode = true
                            scrubFrameIntervalMs = 50L
                            recordPlaybackDiagnostic("SCRUB_GESTURE_MODE mode=PRECISION source=EMPTY_AREA_HOLD")
                        }
                        if (emptyPanActive) {
                            val dx = event.x - emptyPanLastX
                            emptyPanLastX = event.x
                            applyPanDelta(dx)
                        }
                        return true
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        panVelocityTracker?.addMovement(event)
                        emptyScaleDetector.onTouchEvent(event)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        panVelocityTracker?.addMovement(event)
                        emptyScaleDetector.onTouchEvent(event)
                        if (!emptyPinchActive) {
                            if (!emptyGestureMoved) {
                                selectedVideoClipId = null
                                selectedAudioClipId = null
                                selectedTextClipId = null
                                selectedEffectClipId = null
                                clearOverlayVideoSelection()
                                overlayCropModeEnabled = false
                                overlaySelectionOverlay?.setCropMode(false)
                                overlaySelectionOverlay?.invalidate()
                                videoSelected = false
                                timeline.selectClip(null)
                                timeline.updateSelection(false)
                                clearAudioTrackSelection()
                                if (::thisTextTracksContainer.isInitialized) {
                                    for (i in 0 until thisTextTracksContainer.childCount) {
                                        ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                                    }
                                }
                                if (::thisEffectTracksContainer.isInitialized) {
                                    for (i in 0 until thisEffectTracksContainer.childCount) {
                                        ((thisEffectTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? EffectTrackView)?.select(null)
                                    }
                                }
                                playerView.foreground = null
                                updateTextPreview()
                                overlaySelectionOverlay?.invalidate()
                                updateToolMenu()
                            }
                            panVelocityTracker?.computeCurrentVelocity(1000)
                            if (emptyGestureMoved && !emptyLongPressUsed) {
                                startPanFling(panVelocityTracker?.xVelocity ?: 0f)
                            }
                        } else {
                            handler.removeCallbacks(scrubFinishRunnable)
                            handler.postDelayed(scrubFinishRunnable, 140L)
                        }
                        handler.removeCallbacks(emptyLongPressRunnable)
                        emptyLongPressReady = false
                        emptyLongPressUsed = false
                        panVelocityTracker?.recycle()
                        panVelocityTracker = null
                        emptyPanActive = false
                        emptyPinchActive = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(emptyLongPressRunnable)
                        emptyLongPressReady = false
                        emptyLongPressUsed = false
                        scrubGestureForcedPrecision = false
                        emptyScaleDetector.onTouchEvent(event)
                        panVelocityTracker?.recycle()
                        panVelocityTracker = null
                        emptyPanActive = false
                        emptyPinchActive = false
                        handler.removeCallbacks(scrubFinishRunnable)
                        handler.postDelayed(scrubFinishRunnable, 140L)
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }
                }
                return emptyPanActive
            }
        }
        audioTimelineFrame.addView(audioTracksScroll, FrameLayout.LayoutParams(-1, -1))
        audioTimelineFrame.addView(
            textTracksScroll,
            FrameLayout.LayoutParams(-1, -1)
        )
        audioTimelineFrame.addView(effectTracksScroll, FrameLayout.LayoutParams(-1, -1))
        audioTimelineFrame.addView(overlayVideoTracksScroll, FrameLayout.LayoutParams(-1, -1))
        genericLayerPlaceholder = TextView(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(32, 32, 32))
            visibility = View.GONE
        }
        audioTimelineFrame.addView(genericLayerPlaceholder, FrameLayout.LayoutParams(-1, dp(36)))

        val audioPlayheadLine = object : View(this) {
            private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                strokeWidth = dp(2).toFloat()
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val centerX = width / 2f
                canvas.drawLine(centerX, 0f, centerX, height.toFloat(), linePaint)
            }
        }.apply {
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        audioTimelineFrame.addView(
            audioPlayheadLine,
            FrameLayout.LayoutParams(dp(3), -1, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )
        floatingTimelineContent.addView(
            audioTimelineFrame,
            LinearLayout.LayoutParams(-1, dp(136))
        )
        // Spacer mempertahankan posisi menu utama; panel timeline ditampilkan
        // sebagai overlay terpisah agar perubahan tinggi tidak mendorong menu.
        root.addView(
            View(this),
            LinearLayout.LayoutParams(-1, dp(321))
        )

        refreshAudioTracks()
        refreshTextTracks()
        refreshEffectTracks()

        // PANEL FONT dibuat sebagai overlay terpisah agar tidak mengubah ukuran
        // root dan tidak mendorong menu utama ke luar layar.
        fontPickerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundColor(Color.rgb(15, 15, 15))
            visibility = View.GONE
            // Harus berada di atas floatingTimelinePanel (elevation 28dp),
            // agar panel font tetap terlihat dan menerima sentuhan.
            elevation = dp(36).toFloat()
        }

        // BOTTOM TOOLS / MENU UTAMA
        toolsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        root.addView(
            toolsContainer,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        updateToolMenu()

        // Root dibungkus FrameLayout. Panel font ditempatkan sebagai overlay
        // dengan sisi bawah tepat sejajar sisi atas menu utama.
        editorOverlayRoot = FrameLayout(this)
        editorOverlayRoot.addView(root, FrameLayout.LayoutParams(-1, -1))
        editorOverlayRoot.addView(
            floatingTimelinePanel,
            FrameLayout.LayoutParams(-1, dp(321), Gravity.TOP).apply {
                // Preview dimulai setelah header atas (27dp + 48dp).
                // Panel harus dimulai tepat di bawah preview, bukan menumpanginya.
                topMargin = previewSize + dp(27 + 48)
            }
        )
        editorOverlayRoot.addView(
            fontPickerPanel,
            FrameLayout.LayoutParams(-1, dp(420), Gravity.TOP)
        )
        presetTextPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.rgb(15, 15, 15))
            visibility = View.GONE
            // Preset teks juga harus berada di atas floatingTimelinePanel.
            elevation = dp(38).toFloat()
        }
        editorOverlayRoot.addView(
            presetTextPanel,
            FrameLayout.LayoutParams(dp(180), dp(250), Gravity.TOP or Gravity.END)
        )
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            positionFontPickerPanel()
            if (::presetTextPanel.isInitialized && presetTextPanel.visibility == View.VISIBLE) positionPresetTextPanel()
        }
        setContentView(editorOverlayRoot)

        // PREVIEW SELECTION

        playerView.setOnClickListener {
            clearOverlayVideoSelection()
            overlaySelectionOverlay?.invalidate()
            selectedAudioClipId = null
            clearAudioTrackSelection()
            selectedVideoClipId = activeVideoClip()?.id
            videoSelected = selectedVideoClipId != null
            timeline.selectClip(selectedVideoClipId)
            timeline.updateSelection(false)

            playerView.foreground =
                if (videoSelected) {

                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(2), Color.WHITE)
                    }

                } else {
                    null
                }

            updateToolMenu()
        }
    }

    // =====================================
    // LOAD VIDEO
    // =====================================

    private fun loadVideo(uri: Uri) {
        player.pause()
        playbackListener?.let { player.removeListener(it) }

        val savedPosition = currentProject?.position ?: 0L
        var playlistInstalled = false
        var initialPositionApplied = false

        player.volume = if (muteAudio) 0f else 1f

        // Ambil durasi langsung dari metadata/container terlebih dahulu.
        // Jika valid, jangan decode sumber mentah hanya untuk membaca durasi:
        // langsung pasang playlist hasil edit agar decoder tidak dibuat dua kali.
        fun installEditedPlaylist(sourceDuration: Long) {
            if (videoClipManager.clips.isEmpty()) {
                videoClipManager.setSource(uri.toString(), sourceDuration)
            }
            if (videoClipManager.clips.isEmpty()) {
                showMessage("Klip video tidak memiliki durasi yang valid.")
                return
            }

            playlistInstalled = true
            selectedVideoClipId = selectedVideoClipId
                ?.takeIf { id -> videoClipManager.find(id) != null }
                ?: videoClipManager.clips.firstOrNull()?.id

            timeline.setDuration(
                projectDurationMs(),
                savedPosition.coerceIn(0L, projectDurationMs())
            )
            timeline.loadThumbnails(uri, sourceDuration)
            // Still-image thumbnails must be rebuilt after reopening a saved project.
            videoClipManager.clips.asSequence().filter { it.isImage }
                .map { it.sourceUri }.distinct()
                .forEach { imageUri -> timeline.loadImageThumbnail(Uri.parse(imageUri)) }

            recordPlaybackDiagnostic(
                "PLAYLIST_REPLACE source=loadVideo:initial-edited-list isPlaying=${player.isPlaying} " +
                    "state=${player.playbackState} position=${player.currentPosition}ms duration=${sourceDuration}ms"
            )
            player.setMediaItems(buildEditedVideoItems())
        }

        val metadataDuration = readVideoDurationMs(uri)
        if (metadataDuration > 0L) {
            installEditedPlaylist(metadataDuration)
        } else {
            // Fallback kompatibilitas: sebagian container tidak menyediakan durasi
            // melalui metadata, sehingga biarkan ExoPlayer membacanya seperti alur lama.
            recordPlaybackDiagnostic(
                "DURATION_METADATA_UNAVAILABLE fallback=prepare_source"
            )
            recordPlaybackDiagnostic(
                "PLAYLIST_REPLACE source=loadVideo:setMediaItem isPlaying=${player.isPlaying} " +
                    "state=${player.playbackState} position=${player.currentPosition}ms"
            )
            player.setMediaItem(MediaItem.fromUri(uri))
            player.playWhenReady = false
        }

        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING) {
                    recordPlaybackDiagnostic(
                        "BUFFERING item=${player.currentMediaItemIndex} position=${player.currentPosition}ms"
                    )
                }
                if (state != Player.STATE_READY) return

                // Jalur fallback hanya dipakai bila metadata tidak dapat membaca durasi.
                if (!playlistInstalled) {
                    val sourceDuration = max(
                        player.duration.coerceAtLeast(0L),
                        readVideoDurationMs(uri)
                    )
                    if (sourceDuration <= 0L) {
                        showMessage("Durasi video tidak dapat dibaca.")
                        return
                    }
                    installEditedPlaylist(sourceDuration)
                    return
                }

                if (!initialPositionApplied) {
                    initialPositionApplied = true
                    seekTimelinePosition(savedPosition)
                    updateTime()
                    updatePlayButton()
                    handler.post { ensureScrubProxiesInBackground("project-open") }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Simpan item sebelumnya sebelum indeks transisi diperbarui.
                // Perpindahan ImageRenderer -> video memerlukan re-attach output
                // TextureView agar decoder berikutnya mendapat surface aktif.
                val previousItemIndex = lastTransitionItemIndex
                val activeItemIndex = player.currentMediaItemIndex
                val previousWasImage = playbackGroups.getOrNull(previousItemIndex)
                    ?.clips?.firstOrNull()?.isImage == true
                val enteringVideoAfterImage = previousWasImage && groupIsVideo(activeItemIndex)

                lastTransitionElapsedMs = SystemClock.elapsedRealtime()
                lastTransitionItemIndex = activeItemIndex
                recordPlaybackDiagnostic(
                    "TRANSITION item=$lastTransitionItemIndex reason=$reason " +
                        diagnosticClipLabel(lastTransitionItemIndex) +
                        " previous=$previousItemIndex previousImage=$previousWasImage"
                )
                if (::playerView.isInitialized && groupIsVideo(lastTransitionItemIndex)) {
                    // Item video sudah menjadi item aktif. Tutup layer gambar mandiri
                    // secara langsung; jangan bergantung pada posisi controller timeline
                    // yang mungkin masih tertinggal di batas akhir klip gambar.
                    hideMainTimelineImagePreview("media-item-transition-video")
                    playerView.setKeepContentOnPlayerReset(true)

                    if (enteringVideoAfterImage) {
                        val expectedItem = activeItemIndex
                        playerView.post {
                            if (isFinishing || isDestroyed ||
                                player.currentMediaItemIndex != expectedItem ||
                                !groupIsVideo(expectedItem)
                            ) return@post

                            // Lepas lalu pasang kembali PlayerView ke player yang sama.
                            // Ini memaksa Media3 mengirim ulang TextureView sebagai output
                            // video setelah ImageRenderer mengambil alih preview gambar.
                            playerView.player = null
                            playerView.player = player
                            playerView.setKeepContentOnPlayerReset(true)
                            val surface = playerView.videoSurfaceView
                            recordPlaybackDiagnostic(
                                "VIDEO_SURFACE_REATTACH item=$expectedItem " +
                                    "surface=${surface?.javaClass?.simpleName ?: "missing"} " +
                                    "visibility=${surface?.visibility ?: -1} " +
                                    "alpha=${surface?.alpha ?: -1f} " +
                                    "state=${player.playbackState} position=${player.currentPosition}ms"
                            )
                        }
                    }
                } else if (::timelineController.isInitialized) {
                    syncMainTimelineImagePreview(currentTimelinePosition())
                }
                syncVideoClipProperties()
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                recordPlaybackDiagnostic(
                    "PLAYER_ERROR code=${error.errorCodeName} message=${error.message}"
                )
                var cause: Throwable? = error
                var depth = 0
                while (cause != null && depth < 8) {
                    recordPlaybackDiagnostic(
                        "PLAYER_ERROR_CAUSE depth=$depth type=${cause.javaClass.name} message=${cause.message}"
                    )
                    cause = cause.cause
                    depth++
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                scrubRendererBridge?.setPlaybackActive(isPlaying)
                if (isPlaying) { scrubRequestCoordinator?.onPlaybackStarted(); nativePreviewRetained = false }
                updatePlayButton()
                if (isPlaying) {
                    handler.removeCallbacks(frameStepPrewarmRunnable)
                    frameStepPrewarmSerial++
                    frameStepReader?.cancelPending()
                    reverseFrameStepReader?.cancelPending()
                } else {
                    scheduleFrameStepPrewarm("player-paused")
                }
            }
        }

        playbackListener = listener
        player.addListener(listener)

        // Listener terpasang sebelum prepare agar callback frame/state pertama tidak terlewat.
        // Kedua jalur hanya menjalankan prepare satu kali.
        player.prepare()

        // Antisipasi decoder yang sudah READY sebelum callback listener sempat diterima.
        if (playlistInstalled && player.playbackState == Player.STATE_READY && !initialPositionApplied) {
            initialPositionApplied = true
            seekTimelinePosition(savedPosition)
            updateTime()
            updatePlayButton()
        }
    }

    private fun previewProxyDirectory(): File {
        val projectId = currentProject?.id ?: "unassigned"
        return File(cacheDir, "preview_proxies/$projectId").apply { mkdirs() }
    }

    private fun previewProxyFile(clip: VideoClip, quality: Int, fps: Int): File {
        val identity = "${clip.id}| ${clip.sourceUri}|${clip.sourceStartMs}|${clip.durationMs}|$quality|$fps|gop=0.1"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(previewProxyDirectory(), "${digest}.mp4")
    }

    // Chunk 5 detik membuat proxy di sekitar playhead lebih cepat diprioritaskan.
    private val scrubProxyChunkDurationMs = 5_000L

    private fun buildScrubProxyChunks(clip: VideoClip): List<VideoClip> {
        if (clip.isImage || clip.durationMs <= 0L) return emptyList()
        val safeSpeed = clip.speed.coerceIn(0.25f, 4f)
        val chunks = ArrayList<VideoClip>()
        var sourceOffsetMs = 0L
        while (sourceOffsetMs < clip.durationMs) {
            val chunkDurationMs = minOf(scrubProxyChunkDurationMs, clip.durationMs - sourceOffsetMs)
                .coerceAtLeast(1L)
            chunks.add(
                clip.copy(
                    sourceStartMs = clip.sourceStartMs + sourceOffsetMs,
                    durationMs = chunkDurationMs,
                    timelineStartMs = clip.timelineStartMs + (sourceOffsetMs / safeSpeed).toLong()
                )
            )
            sourceOffsetMs += chunkDurationMs
        }
        return chunks
    }

    private fun scrubProxyChunkAt(clip: VideoClip, positionMs: Long): VideoClip {
        val safeSpeed = clip.speed.coerceIn(0.25f, 4f)
        val sourceOffsetMs = (((positionMs - clip.timelineStartMs).coerceAtLeast(0L) * safeSpeed)
            .toLong()).coerceIn(0L, (clip.durationMs - 1L).coerceAtLeast(0L))
        val chunkStartMs = (sourceOffsetMs / scrubProxyChunkDurationMs) * scrubProxyChunkDurationMs
        val chunkDurationMs = minOf(scrubProxyChunkDurationMs, clip.durationMs - chunkStartMs)
            .coerceAtLeast(1L)
        return clip.copy(
            sourceStartMs = clip.sourceStartMs + chunkStartMs,
            durationMs = chunkDurationMs,
            timelineStartMs = clip.timelineStartMs + (chunkStartMs / safeSpeed).toLong()
        )
    }

    private fun scrubProxyChunkLocalPositionMs(clip: VideoClip, positionMs: Long): Long {
        val safeSpeed = clip.speed.coerceIn(0.25f, 4f)
        val sourceOffsetMs = (((positionMs - clip.timelineStartMs).coerceAtLeast(0L) * safeSpeed)
            .toLong()).coerceIn(0L, (clip.durationMs - 1L).coerceAtLeast(0L))
        val chunkStartMs = (sourceOffsetMs / scrubProxyChunkDurationMs) * scrubProxyChunkDurationMs
        return (sourceOffsetMs - chunkStartMs).coerceAtLeast(0L)
    }

    /**
     * Siapkan proxy 540p/30fps khusus scrubbing tanpa popup dan tanpa menunggu
     * pengguna menjalankan menu Buat Proxy. Transformer bekerja asynchronous;
     * preview utama dan timeline tetap dapat digunakan selama proses berlangsung.
     */
    /**
     * Antrean proxy otomatis mengikuti playhead terbaru setelah setiap chunk selesai.
     * Encoding aktif tidak dibatalkan; hanya pekerjaan yang belum dimulai yang diurutkan ulang.
     */
    private fun reprioritizePendingScrubProxyQueue(reason: String) {
        if (!proxyGenerationIsAutomatic || !proxyGeneratingScrubPass || proxyQueue.size < 2) return
        val playheadMs = timelineController.positionMs.coerceIn(0L, projectDurationMs())
        val reordered = proxyQueue.toList().sortedWith(
            compareBy<VideoClip>(
                { chunk -> if (playheadMs >= chunk.timelineStartMs && playheadMs < chunk.timelineEndMs) 0 else 1 },
                { chunk -> kotlin.math.abs((chunk.timelineStartMs + chunk.timelineDurationMs / 2L) - playheadMs) }
            )
        )
        proxyQueue.clear()
        reordered.forEach { proxyQueue.addLast(it) }
        recordPlaybackDiagnostic(
            "SCRUB_PROXY_QUEUE_REPRIORITIZED reason=$reason playhead=${playheadMs}ms " +
                "next=${proxyQueue.firstOrNull()?.timelineStartMs}ms queued=${proxyQueue.size}"
        )
    }

    private fun ensureScrubProxiesInBackground(reason: String) {
        if (videoClipManager.clips.none { !it.isImage }) return
        if (proxyTransformer != null) {
            pendingAutomaticScrubProxy = true
            recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_DEFER reason=$reason activeGeneration=$proxyGenerationId")
            return
        }

        proxyQueue.clear()
        val playheadMs = currentTimelinePosition()
        val pendingChunks = videoClipManager.clips
            .filter { !it.isImage }
            .flatMap { buildScrubProxyChunks(it) }
            .distinctBy { previewProxyFile(it, 540, 30).name }
            .filter { chunk ->
                val cached = previewProxyFile(chunk, 540, 30)
                if (cached.isFile && cached.length() >= 1024L) false
                else {
                    cached.delete()
                    true
                }
            }
            .sortedWith(
                compareBy<VideoClip>(
                    { chunk -> if (playheadMs >= chunk.timelineStartMs && playheadMs < chunk.timelineEndMs) 0 else 1 },
                    { chunk -> kotlin.math.abs((chunk.timelineStartMs + chunk.timelineDurationMs / 2L) - playheadMs) }
                )
            )
        pendingChunks.forEach { proxyQueue.addLast(it) }

        if (proxyQueue.isEmpty()) {
            proxyAutoPaused = false
            proxyGenerationIsAutomatic = false
            proxyGeneratingScrubPass = false
            proxyAutoResumeRunnable?.let { handler.removeCallbacks(it) }
            proxyAutoResumeRunnable = null
            recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_READY reason=$reason clips=${videoClipManager.clips.count { !it.isImage }}")
            return
        }

        proxyTargetQuality = 540
        proxyTargetFps = 30
        proxyGeneratingScrubPass = true
        proxyGenerationIsAutomatic = true
        proxyCompletedCount = 0
        proxyFailedCount = 0
        proxyGenerationId++
        // Mulai transcoding sekarang. Sebelumnya queue hanya dijadwalkan ulang
        // melalui ensureScrubProxiesInBackground(), sehingga tidak pernah
        // mencapai startNextPreviewProxy() dan tidak menghasilkan file proxy.
        proxyAutoPaused = false
        proxyAutoResumeRunnable?.let { handler.removeCallbacks(it) }
        proxyAutoResumeRunnable = null
        recordPlaybackDiagnostic(
            "SCRUB_PROXY_AUTO_QUEUED reason=$reason queued=${proxyQueue.size} quality=540 fps=30"
        )
        recordPlaybackDiagnostic("SCRUB_PROXY_AUTO_START reason=$reason first=${proxyQueue.firstOrNull()?.id?.take(8)}")
        startNextPreviewProxy()
    }

    private fun startNextPreviewProxy() {
        if (proxyQueue.isEmpty()) {
            // Tahap kedua membuat proxy ringan khusus decoder scrubbing.
            // Proxy utama (mis. 720p/60 atau 1080p/30) tetap dipertahankan
            // untuk preview normal; ekspor selalu memakai sumber asli.
            if (!proxyGeneratingScrubPass) {
                proxyGeneratingScrubPass = true
                proxyTargetQuality = 540
                proxyTargetFps = 30
                val playheadMs = currentTimelinePosition()
                val pendingChunks = videoClipManager.clips
                    .filter { !it.isImage }
                    .flatMap { buildScrubProxyChunks(it) }
                    .distinctBy { previewProxyFile(it, 540, 30).name }
                    .filter { chunk ->
                        val cached = previewProxyFile(chunk, 540, 30)
                        if (cached.isFile && cached.length() >= 1024L) false
                        else {
                            cached.delete()
                            true
                        }
                    }
                    .sortedBy { chunk ->
                        kotlin.math.abs(
                            (chunk.timelineStartMs + chunk.timelineDurationMs / 2L) - playheadMs
                        )
                    }
                pendingChunks.forEach { proxyQueue.addLast(it) }
                if (proxyQueue.isNotEmpty()) {
                    proxyProgressText?.text = "Menyiapkan proxy scrubbing 540p..."
                    startNextPreviewProxy()
                    return
                }
            }
            handler.removeCallbacks(proxyProgressRunnable)
            proxyTransformer = null
            proxyDialog?.dismiss()
            proxyDialog = null
            proxyProgressBar = null
            proxyProgressText = null
            proxyGeneratingScrubPass = false
            val wasAutomatic = proxyGenerationIsAutomatic
            proxyGenerationIsAutomatic = false
            if (wasAutomatic) {
                recordPlaybackDiagnostic(
                    "SCRUB_PROXY_AUTO_FINISHED completed=$proxyCompletedCount failed=$proxyFailedCount"
                )
            } else {
                val position = currentTimelinePosition()
                refreshEditedPreview(position)
                showMessage(
                    if (proxyFailedCount == 0) "Proxy preview dan scrubbing selesai dibuat."
                    else "Sebagian proxy gagal. Klip tersebut tetap memakai video asli."
                )
            }
            if (pendingAutomaticScrubProxy) {
                pendingAutomaticScrubProxy = false
                handler.post { ensureScrubProxiesInBackground("deferred-import") }
            }
            return
        }

        val clip = proxyQueue.first()
        val target = previewProxyFile(clip, proxyTargetQuality, proxyTargetFps)
        val temp = File(target.parentFile, "${target.nameWithoutExtension}_tmp_${proxyGenerationId}.mp4")
        temp.delete()
        proxyProgressHolder.progress = 0
        proxyProgressBar?.progress = 0
        proxyProgressText?.text = "Klip ${proxyCompletedCount + 1} dari ${proxyCompletedCount + proxyQueue.size} • 0%"

        try {
            val sourceMediaItem = MediaItem.Builder()
                .setUri(Uri.parse(clip.sourceUri))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clip.sourceStartMs.coerceAtLeast(0L))
                        .setEndPositionMs((clip.sourceStartMs + clip.durationMs)
                                            .coerceAtLeast(clip.sourceStartMs + 1L))
                        .build()
                )
                .build()
            val editedItem = EditedMediaItem.Builder(sourceMediaItem)
                // Proxy hanya untuk gambar saat scrubbing; audio sumber tidak diperlukan.
                .setRemoveAudio(true)
                .setEffects(
                    Effects(
                        emptyList(),
                        listOf(
                            Presentation.createForShortSide(proxyTargetQuality),
                            FrameDropEffect.createDefaultFrameDropEffect(proxyTargetFps.toFloat())
                        )
                    )
                )
                .build()
            val sequence = EditedMediaItemSequence.Builder(listOf(editedItem)).build()
            val composition = Composition.Builder(listOf(sequence)).build()
            val generation = proxyGenerationId
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (generation != proxyGenerationId) {
                        temp.delete()
                        return
                    }
                    proxyTransformer = null
                    handler.removeCallbacks(proxyProgressRunnable)
                    target.delete()
                    try {
                        if (!temp.renameTo(target)) {
                            temp.copyTo(target, overwrite = true)
                            temp.delete()
                        }
                        if (target.exists() && target.length() >= 1024L) proxyCompletedCount++
                        else proxyFailedCount++
                    } catch (_: Exception) {
                        target.delete()
                        temp.delete()
                        proxyFailedCount++
                    }
                    proxyQueue.removeFirstOrNull()
                    reprioritizePendingScrubProxyQueue("chunk-completed")
                    startNextPreviewProxy()
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    if (generation != proxyGenerationId) {
                        temp.delete()
                        return
                    }
                    proxyTransformer = null
                    handler.removeCallbacks(proxyProgressRunnable)
                    temp.delete()
                    proxyFailedCount++
                    proxyQueue.removeFirstOrNull()
                    reprioritizePendingScrubProxyQueue("chunk-failed")
                    startNextPreviewProxy()
                }
            }
            // Proxy memakai GOP 0,1 detik (sekitar 3 frame pada 30 FPS).
            // Seek EXACT kini hanya perlu mendekode sedikit frame setelah keyframe,
            // sehingga scrubbing proxy lebih responsif. Hanya berlaku untuk proxy.
            val proxyVideoEncoderSettings = VideoEncoderSettings.Builder()
                // Bitrate rendah untuk file proxy scrubbing 540p/30 FPS.
                // 2 Mbps menjaga detail UI/game tetap terbaca tanpa file terlalu besar.
                .setBitrate(2_000_000)
                .setiFrameIntervalSeconds(0.1f)
                .build()
            val proxyEncoderFactory = DefaultEncoderFactory.Builder(this)
                .setRequestedVideoEncoderSettings(proxyVideoEncoderSettings)
                .build()
            recordPlaybackDiagnostic(
                "PROXY_ENCODER_CONFIG fps=$proxyTargetFps sizeShortSide=$proxyTargetQuality " +
                    "iFrameInterval=0.1s"
            )
            proxyTransformer = Transformer.Builder(this)
                .setEncoderFactory(proxyEncoderFactory)
                .addListener(listener)
                .build()
            proxyTransformer?.start(composition, temp.absolutePath)
            handler.post(proxyProgressRunnable)
        } catch (_: Exception) {
            proxyTransformer = null
            temp.delete()
            proxyFailedCount++
            proxyQueue.removeFirstOrNull()
            startNextPreviewProxy()
        }
    }

    private fun cancelPreviewProxyGeneration() {
        proxyGenerationId++
        handler.removeCallbacks(proxyProgressRunnable)
        try { proxyTransformer?.cancel() } catch (_: Exception) {}
        proxyTransformer = null
        proxyQueue.clear()
        proxyDialog = null
        proxyProgressBar = null
        proxyProgressText = null
        showMessage("Pembuatan proxy dibatalkan.")
    }

    /**
     * Gabungkan klip berurutan dari file sumber yang sama menjadi satu MediaItem.
     * Main player memakai sumber asli; penggabungan tetap mengikuti speed/volume/opacity.
     */
    private fun buildEditedVideoItems(): List<MediaItem> {
        val groups = mutableListOf<PlaybackGroup>()

        for (clip in videoClipManager.clips) {
            // Main player uses original media; no 540p proxy is selected here.
            val mediaUri = clip.sourceUri
            val usesProxy = false
            val mediaStart = clip.sourceStartMs
            val mediaEnd = clip.sourceEndMs
            val previous = groups.lastOrNull()
            val previousClip = previous?.clips?.lastOrNull()

            val canMerge = !clip.isImage && previousClip?.isImage != true &&
                previous != null && previousClip != null &&
                !usesProxy && !previous.usesProxy &&
                previous.mediaUri == mediaUri &&
                previousClip.sourceEndMs == clip.sourceStartMs &&
                kotlin.math.abs(previousClip.speed - clip.speed) < 0.001f &&
                kotlin.math.abs(previousClip.volume - clip.volume) < 0.001f &&
                kotlin.math.abs(previousClip.opacity - clip.opacity) < 0.001f

            if (canMerge) {
                groups[groups.lastIndex] = previous!!.copy(
                    clips = previous.clips + clip,
                    sourceEndMs = mediaEnd
                )
            } else {
                groups.add(
                    PlaybackGroup(
                        clips = listOf(clip),
                        mediaUri = mediaUri,
                        sourceStartMs = mediaStart,
                        sourceEndMs = mediaEnd,
                        usesProxy = usesProxy
                    )
                )
            }
        }

        playbackGroups = groups
        return groups.map { group ->
            val itemBuilder = MediaItem.Builder().setUri(Uri.parse(group.mediaUri))
            if (group.clips.firstOrNull()?.isImage == true) {
                // Still image: duration comes from the clip, not from source seek positions.
                itemBuilder.setImageDurationMs(
                    (group.sourceEndMs - group.sourceStartMs).coerceAtLeast(1L)
                )
            } else {
                itemBuilder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(group.sourceStartMs.coerceAtLeast(0L))
                        .setEndPositionMs(group.sourceEndMs.coerceAtLeast(group.sourceStartMs + 1L))
                        .build()
                )
            }
            itemBuilder.build()
        }
    }

    private fun groupIsVideo(index: Int): Boolean =
        playbackGroups.getOrNull(index)?.clips?.firstOrNull()?.isImage != true

    private fun showPreviewStillImage(reason: String, mediaItemIndex: Int) {
        if (!::playerView.isInitialized) return
        val imageLayer = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_image)
        if (imageLayer != null) {
            imageLayer.visibility = View.VISIBLE
            imageLayer.alpha = 1f
            imageLayer.invalidate()
            recordPlaybackDiagnostic(
                "IMAGE_LAYER_SHOW reason=$reason item=$mediaItemIndex visibility=VISIBLE"
            )
        } else {
            recordPlaybackDiagnostic(
                "IMAGE_LAYER_MISSING reason=$reason item=$mediaItemIndex"
            )
        }
    }

    /**
     * Menampilkan gambar klip utama berdasarkan waktu timeline absolut.
     * Decode berjalan di worker thread dan di-downsample ke ukuran preview.
     */
    private fun hideMainTimelineImagePreview(reason: String) {
        val imageView = mainStillImageView ?: return
        // Batalkan hasil decode tertunda agar tidak dapat menampilkan gambar lama
        // setelah player sudah berpindah ke klip video.
        mainStillImageRequestId++
        requestedMainStillImageUri = null
        imageView.visibility = View.GONE
        recordPlaybackDiagnostic(
            "MAIN_IMAGE_PREVIEW_HIDE reason=$reason item=${player.currentMediaItemIndex} " +
                "position=${runCatching { currentTimelinePosition() }.getOrDefault(-1L)}ms"
        )
    }

    private fun syncMainTimelineImagePreview(positionMs: Long) {
        val imageView = mainStillImageView ?: return
        if (!::previewFrameContainer.isInitialized) return
        // Saat playback aktif, indeks item Media3 menjadi penentu yang tegas.
        // Ini mencegah controller yang tertinggal membuat gambar menutupi video.
        val activeGroup = playbackGroups.getOrNull(player.currentMediaItemIndex)
        if (player.isPlaying && activeGroup?.clips?.firstOrNull()?.isImage == false) {
            if (imageView.visibility != View.GONE) {
                hideMainTimelineImagePreview("active-player-item-is-video")
            }
            return
        }
        val imageClip = videoClipManager.clips.firstOrNull { clip ->
            clip.isImage && positionMs >= clip.timelineStartMs && positionMs < clip.timelineEndMs
        }
        if (imageClip == null) {
            imageView.visibility = View.GONE
            return
        }

        val uriString = imageClip.sourceUri
        imageView.visibility = View.VISIBLE
        val cached = mainStillImageCache.get(uriString)
        if (cached != null) {
            if (imageView.tag != uriString || imageView.drawable == null) {
                imageView.setImageBitmap(cached)
                imageView.tag = uriString
            }
            return
        }
        if (requestedMainStillImageUri == uriString) return

        requestedMainStillImageUri = uriString
        val requestId = ++mainStillImageRequestId
        val targetWidth = previewFrameContainer.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val targetHeight = previewFrameContainer.height.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels

        mainStillImageExecutor.execute {
            var decoded: Bitmap? = null
            try {
                val uri = Uri.parse(uriString)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    var sample = 1
                    val safeWidth = (targetWidth * 1.5f).toInt().coerceAtLeast(1)
                    val safeHeight = (targetHeight * 1.5f).toInt().coerceAtLeast(1)
                    while (bounds.outWidth / (sample * 2) >= safeWidth &&
                        bounds.outHeight / (sample * 2) >= safeHeight
                    ) sample *= 2
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    contentResolver.openInputStream(uri)?.use {
                        decoded = BitmapFactory.decodeStream(it, null, options)
                    }
                }
            } catch (decodeError: Exception) {
                recordPlaybackDiagnostic(
                    "MAIN_IMAGE_PREVIEW_DECODE_ERROR uri=$uriString ${decodeError.javaClass.simpleName}: ${decodeError.message}"
                )
            }

            val bitmap = decoded
            handler.post {
                if (requestId != mainStillImageRequestId ||
                    requestedMainStillImageUri != uriString ||
                    isFinishing || isDestroyed
                ) {
                    if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                    return@post
                }
                if (bitmap == null) {
                    imageView.visibility = View.GONE
                    recordPlaybackDiagnostic("MAIN_IMAGE_PREVIEW_EMPTY uri=$uriString")
                    return@post
                }
                mainStillImageCache.put(uriString, bitmap)
                val currentPosition = if (::player.isInitialized && player.isPlaying) {
                    currentTimelinePosition()
                } else if (::timelineController.isInitialized) {
                    timelineController.positionMs
                } else positionMs
                val activePlaybackIsVideo = player.isPlaying &&
                    playbackGroups.getOrNull(player.currentMediaItemIndex)
                        ?.clips?.firstOrNull()?.isImage == false
                val stillActive = !activePlaybackIsVideo && videoClipManager.clips.any { clip ->
                    clip.isImage && clip.sourceUri == uriString &&
                        currentPosition >= clip.timelineStartMs && currentPosition < clip.timelineEndMs
                }
                if (stillActive) {
                    imageView.setImageBitmap(bitmap)
                    imageView.tag = uriString
                    imageView.visibility = View.VISIBLE
                    recordPlaybackDiagnostic("MAIN_IMAGE_PREVIEW_READY uri=$uriString size=${bitmap.width}x${bitmap.height}")
                } else {
                    imageView.visibility = View.GONE
                    recordPlaybackDiagnostic(
                        "MAIN_IMAGE_PREVIEW_SKIP_STALE uri=$uriString current=${currentPosition}ms " +
                            "item=${player.currentMediaItemIndex} video=$activePlaybackIsVideo"
                    )
                }
            }
        }
    }

    private fun hidePreviewStillImage(reason: String, mediaItemIndex: Int) {
        if (!::playerView.isInitialized) return
        val imageLayer = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_image)
        if (imageLayer != null) {
            imageLayer.visibility = View.GONE
            imageLayer.alpha = 0f
            imageLayer.invalidate()
            recordPlaybackDiagnostic(
                "IMAGE_LAYER_HIDE reason=$reason item=$mediaItemIndex visibility=GONE"
            )
        } else {
            recordPlaybackDiagnostic(
                "IMAGE_LAYER_MISSING reason=$reason item=$mediaItemIndex"
            )
        }
    }

    /** Klip timeline yang sedang berada di bawah posisi playback aktif. */
    /**
     * Ketuk singkat menjalankan listener klik asli. Tekan-tahan memulai frame-step
     * berulang; semua callback dibatalkan saat jari dilepas atau sentuhan dibatalkan.
     */
    private fun bindMinuteFrameStepButton(button: View, direction: Int) {
        var holding = false; var inFlight = false; var session = 0
        lateinit var repeat: Runnable
        val timeout = Runnable { if (inFlight) { inFlight = false; holding = false; recordScrubEngineDiagnostic("STEP_HOLD_STOP direction=$direction reason=request_timeout") } }
        fun requestNext() {
            if (!holding || inFlight) return
            inFlight = true; val requestSession = session; val started = SystemClock.elapsedRealtime()
            handler.removeCallbacks(timeout); handler.postDelayed(timeout, 1800L)
            requestNativeFrameStep(direction) { success, frameDuration ->
                if (requestSession != session) return@requestNativeFrameStep
                handler.removeCallbacks(timeout); inFlight = false
                if (!holding) return@requestNativeFrameStep
                if (!success) { holding = false; recordScrubEngineDiagnostic("STEP_HOLD_STOP direction=$direction reason=native_step_failed"); return@requestNativeFrameStep }
                val period = (frameDuration * 2L).coerceIn(16L, 500L)
                handler.postDelayed(repeat, (period - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L))
            }
        }
        repeat = Runnable { requestNext() }
        val longPress = Runnable {
            holding = true; session++; inFlight = false
            if (::timeline.isInitialized) timeline.cancelScrubMotionForFrameStep()
            handler.removeCallbacks(scrubFinishRunnable); if (player.isPlaying) player.pause()
            recordScrubEngineDiagnostic("STEP_HOLD_START direction=$direction pacing=SOURCE_HALF_SPEED"); requestNext()
        }
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { holding = false; inFlight = false; handler.removeCallbacks(longPress); handler.postDelayed(longPress, 350L); true }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (holding) { holding = false; session++; handler.removeCallbacks(repeat); handler.removeCallbacks(timeout); recordScrubEngineDiagnostic("STEP_HOLD_STOP direction=$direction positionMs=$pendingScrubPositionMs"); updateTime() }
                    else view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (holding) { holding = false; session++; handler.removeCallbacks(repeat); handler.removeCallbacks(timeout); recordScrubEngineDiagnostic("STEP_HOLD_CANCEL direction=$direction") }
                    true
                }
                else -> true
            }
        }
    }

    /** FPS sumber asli, di-cache agar pembacaan metadata hanya terjadi sekali per file. */
    /**
     * Prepare directional frame-step decoders after the playhead has settled.
     * Reverse GOP reconstruction runs first so the expensive first reverse step
     * can be served from YUV cache instead of opening/seeking on button press.
     */
    private fun scheduleFrameStepPrewarm(reason: String) {
        recordScrubEngineDiagnostic("FRAME_STEP_PREWARM_NATIVE_ENGINE reason=$reason")
    }

    private fun prewarmFrameStepAtPlayhead(serial: Long) {
        if (serial != frameStepPrewarmSerial || !::player.isInitialized ||
            isDestroyed || isFinishing || player.isPlaying || player.playWhenReady ||
            player.playbackState != Player.STATE_READY || isTimelineScrubbing ||
            scrubFinishing || frameStepPreviewActive || isLayerTailPlaying
        ) return

        val positionMs = runCatching { currentTimelinePosition() }
            .getOrDefault(player.currentPosition)
            .coerceIn(0L, videoClipManager.durationMs)
        val clip = videoClipManager.clips.firstOrNull {
            positionMs >= it.timelineStartMs && positionMs < it.timelineEndMs
        } ?: return
        if (clip.isImage) return

        val speed = clip.speed.coerceIn(0.25f, 4f).toDouble()
        val sourceOffsetMs = ((positionMs - clip.timelineStartMs).coerceAtLeast(0L) * speed)
            .roundToLong().coerceIn(0L, (clip.durationMs - 1L).coerceAtLeast(0L))
        val sourceTimeMs = clip.sourceStartMs + sourceOffsetMs
        val expectedIntervalUs = expectedFrameStepIntervalUs(clip, -1)
        val cacheBudget = 80 * 1024 * 1024

        val reverseReader = reverseFrameStepReader ?: FrameStepReader(
            this, cacheBytes = cacheBudget,
            diagnostic = { message -> recordPlaybackDiagnostic(message) }
        ).also { reverseFrameStepReader = it }
        val forwardReader = frameStepReader ?: FrameStepReader(
            this, cacheBytes = cacheBudget,
            diagnostic = { message -> recordPlaybackDiagnostic(message) }
        ).also { frameStepReader = it }

        reverseReader.cancelPending()
        forwardReader.cancelPending()
        recordPlaybackDiagnostic(
            "FRAME_STEP_PREWARM_START clip=${clip.id.take(8)} timeline=${positionMs}ms " +
                "source=${sourceTimeMs}ms directions=reverse,forward"
        )
        reverseReader.request(
            clip.sourceUri, sourceTimeMs, direction = -1,
            expectedFrameIntervalUs = expectedIntervalUs
        ) { bitmap, ptsUs ->
            bitmap?.let { runCatching { it.recycle() } }
            if (serial != frameStepPrewarmSerial || isDestroyed || isFinishing ||
                player.isPlaying || player.playWhenReady || frameStepPreviewActive
            ) return@request
            recordPlaybackDiagnostic(
                "FRAME_STEP_PREWARM_REVERSE_READY clip=${clip.id.take(8)} ptsUs=${ptsUs}"
            )
            forwardReader.request(clip.sourceUri, sourceTimeMs, direction = 1) { forwardBitmap, forwardPtsUs ->
                forwardBitmap?.let { runCatching { it.recycle() } }
                if (serial == frameStepPrewarmSerial && !isDestroyed && !isFinishing &&
                    !player.isPlaying && !player.playWhenReady && !frameStepPreviewActive
                ) {
                    recordPlaybackDiagnostic(
                        "FRAME_STEP_PREWARM_FORWARD_READY clip=${clip.id.take(8)} ptsUs=${forwardPtsUs}"
                    )
                }
            }
        }
    }

    private fun frameStepSourceFps(clip: VideoClip): Double {
        if (clip.isImage) return 30.0
        return frameStepFpsCache.getOrPut(clip.sourceUri) {
            val fps = runCatching {
                inspectExportSource(clip.sourceUri)?.frameRate?.toDouble() ?: 0.0
            }.getOrDefault(0.0)
            if (fps in 1.0..240.0) fps else 30.0
        }
    }

    private fun frameStepCadenceKey(clip: VideoClip, direction: Int): String =
        "${clip.id}:${if (direction < 0) "reverse" else "forward"}"

    private fun observedFrameStepIntervalUs(clip: VideoClip, direction: Int): Long? {
        val samples = frameStepObservedIntervalsUs[frameStepCadenceKey(clip, direction)] ?: return null
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        return sorted[sorted.size / 2].takeIf { it in 1_000L..1_000_000L }
    }

    private fun recordFrameStepSourcePts(clip: VideoClip, direction: Int, ptsUs: Long) {
        if (ptsUs < 0L) return
        val key = frameStepCadenceKey(clip, direction)
        val previous = frameStepLastSourcePtsUs.put(key, ptsUs)
        if (previous != null) {
            val delta = kotlin.math.abs(ptsUs - previous)
            if (delta in 1_000L..1_000_000L) {
                val samples = frameStepObservedIntervalsUs.getOrPut(key) { mutableListOf() }
                samples.add(delta)
                while (samples.size > 7) samples.removeAt(0)
            }
        }
    }

    private fun expectedFrameStepIntervalUs(clip: VideoClip, direction: Int): Long {
        // Use the source's nominal cadence, capped at the 30fps stepping grid.
        // Do not learn the next target interval from the spacing of frames that
        // this same stepper already presented: a slow/missed decode otherwise
        // feeds back into the next target (e.g. 33ms -> 66ms -> 100ms), causing
        // progressively larger timeline jumps and making the cadence self-slow.
        // Actual PTS is still recorded for diagnostics and used to place the
        // playhead after decoding; it must not redefine the requested cadence.
        val metadataIntervalUs = (1_000_000.0 / frameStepSourceFps(clip)).roundToLong()
            .coerceAtLeast(1L)
        return maxOf(33_333L, metadataIntervalUs)
    }

    /**
     * Hitung target satu frame sumber berikutnya tanpa mengubah playhead/UI.
     * Commit dilakukan hanya setelah frame target berhasil didekode.
     */
    private fun stepTimelineFrame(positionMs: Long, direction: Int): Long {
        val clips = videoClipManager.clips
        if (clips.isEmpty()) {
            val frameDurationMs = (1000.0 / 30.0).roundToLong().coerceAtLeast(1L)
            return (positionMs + frameDurationMs * direction)
                .coerceIn(0L, projectDurationMs())
        }

        val position = positionMs.coerceIn(0L, videoClipManager.durationMs)
        val clipIndex = clips.indexOfFirst {
            position >= it.timelineStartMs && position < it.timelineEndMs
        }.let { if (it < 0) clips.lastIndex else it }
        val clip = clips[clipIndex]
        val fps = frameStepSourceFps(clip)
        val speed = clip.speed.coerceIn(0.25f, 4f).toDouble()
        val sourcePositionMs = clip.sourceStartMs +
            ((position - clip.timelineStartMs).coerceAtLeast(0L) * speed).toDouble()
        val sourceIntervalMs = expectedFrameStepIntervalUs(clip, direction) / 1_000.0
        val nextSourcePositionMs = (sourcePositionMs + direction * sourceIntervalMs)
            .coerceIn(clip.sourceStartMs.toDouble(), (clip.sourceStartMs + clip.durationMs).toDouble())
        var target = clip.timelineStartMs +
            ((nextSourcePositionMs - clip.sourceStartMs).coerceAtLeast(0.0) / speed).roundToLong()

        if (direction < 0 && target >= position && position > clip.timelineStartMs) {
            val frameTimelineMs = (sourceIntervalMs / speed).roundToLong().coerceAtLeast(1L)
            target = (position - frameTimelineMs).coerceAtLeast(clip.timelineStartMs)
        }

        if (direction < 0 && target < clip.timelineStartMs && clipIndex > 0) {
            val previous = clips[clipIndex - 1]
            val previousFps = frameStepSourceFps(previous)
            val previousSpeed = previous.speed.coerceIn(0.25f, 4f).toDouble()
            val previousSourceEnd = previous.sourceStartMs + previous.durationMs
            val previousIntervalMs = expectedFrameStepIntervalUs(previous, direction) / 1_000.0
            val previousFrameSourceMs = previousSourceEnd.toDouble() - previousIntervalMs
            target = previous.timelineStartMs +
                ((previousFrameSourceMs - previous.sourceStartMs).coerceAtLeast(0.0) /
                    previousSpeed).roundToLong()
        } else if (direction > 0 && target >= clip.timelineEndMs && clipIndex < clips.lastIndex) {
            target = clips[clipIndex + 1].timelineStartMs
        }
        return target.coerceIn(0L, videoClipManager.durationMs)
    }

    private fun advanceFrameStep(sessionId: Long, direction: Int) {
        if (!frameStepPreviewActive || sessionId != frameStepSessionId || isDestroyed) return
        val current = frameStepPositionMs
        val target = stepTimelineFrame(current, direction)
        // Callback decode dan callback presentasi sama-sama dapat membuka slot pipeline.
        // Karena posisi baru di-commit saat presentasi, keduanya bisa menghitung target
        // identik. Pesan target sebelum request agar tidak ada decode ganda/frame berulang.
        if (target == frameStepLastRequestedPositionMs) {
            recordPlaybackDiagnostic("FRAME_STEP_DUPLICATE_ADVANCE_IGNORED target=${target}ms direction=$direction")
            return
        }
        recordPlaybackDiagnostic("FRAME_STEP_TARGET current=${current}ms target=${target}ms direction=$direction")
        frameStepLastRequestedPositionMs = target
        if (target == current) {
            frameStepPreviewActive = false
            recordPlaybackDiagnostic("FRAME_STEP_REACHED_BOUNDARY position=${current}ms direction=$direction")
            return
        }
        requestFrameStepPreview(target, direction, sessionId)
    }

    private fun commitFrameStepPosition(positionMs: Long) {
        frameStepPositionMs = positionMs.coerceIn(0L, projectDurationMs())
        timelineController.setPosition(frameStepPositionMs)
        pendingScrubPositionMs = frameStepPositionMs
        updateTime()
        timeline.invalidate()
    }

    /**
     * Decode-ahead satu frame: decoder menyiapkan target berikutnya segera setelah
     * frame aktif dipasang. Bitmap cadangan ditahan sampai cadence 0.50x tercapai.
     */
    private fun requestFrameStepPreview(positionMs: Long, direction: Int, sessionId: Long) {
        if (!frameStepPreviewActive || sessionId != frameStepSessionId) return
        // Never queue more than one decoder request at a time.
        if (frameStepDecodeInFlight) return
        frameStepDecodeInFlight = true
        val imageView = scrubPreviewImageView ?: run {
            frameStepDecodeInFlight = false
            frameStepPreviewActive = false
            recordPlaybackDiagnostic("FRAME_STEP_ABORT reason=preview-image-view-missing target=${positionMs}ms")
            return
        }
        val clip = videoClipManager.clips.firstOrNull {
            positionMs >= it.timelineStartMs && positionMs < it.timelineEndMs
        }
        if (clip == null || clip.isImage) {
            frameStepDecodeInFlight = false
            recordPlaybackDiagnostic("FRAME_STEP_SKIP_FRAME reason=${if (clip == null) "no-video-clip" else "image-clip"} target=${positionMs}ms")
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            commitFrameStepPosition(positionMs)
            imageView.postOnAnimation {
                if (frameStepPreviewActive && sessionId == frameStepSessionId &&
                    frameStepPendingPresentations < 2 && !frameStepDecodeInFlight) {
                    advanceFrameStep(sessionId, direction)
                }
            }
            return
        }

        val fps = frameStepSourceFps(clip).coerceIn(1.0, 240.0)
        val speed = clip.speed.coerceIn(0.25f, 4f).toDouble()
        val timelineOffsetMs = (positionMs - clip.timelineStartMs).coerceAtLeast(0L)
        val sourceOffsetMs = (timelineOffsetMs * speed).roundToLong()
            .coerceIn(0L, (clip.durationMs - 1L).coerceAtLeast(0L))
        // Target hanya titik pencarian; FrameStepReader mengembalikan PTS aktual
        // dari frame yang benar-benar tersedia (termasuk sumber variable-frame-rate).
        val sourceFrameIndex = ((clip.sourceStartMs + sourceOffsetMs) * fps / 1000.0)
            .roundToLong().coerceAtLeast(0L)
        val sourceFrameTimeMs = (sourceFrameIndex * 1000.0 / fps).roundToLong()
        scrubPreviewRequestId++
        val activeReader = if (direction < 0) {
            reverseFrameStepReader ?: FrameStepReader(this, cacheBytes = 160 * 1024 * 1024, diagnostic = { message -> recordPlaybackDiagnostic(message) }).also {
                reverseFrameStepReader = it
            }
        } else {
            frameStepReader ?: FrameStepReader(this, cacheBytes = 160 * 1024 * 1024, diagnostic = { message -> recordPlaybackDiagnostic(message) }).also {
                frameStepReader = it
            }
        }
        val expectedIntervalUs = expectedFrameStepIntervalUs(clip, direction)
        activeReader.request(
            clip.sourceUri,
            sourceFrameTimeMs,
            direction,
            expectedFrameIntervalUs = if (direction < 0) expectedIntervalUs else -1L
        ) { bitmap, actualPtsUs ->
            if (!frameStepPreviewActive || sessionId != frameStepSessionId || isDestroyed) return@request
            frameStepDecodeInFlight = false
            if (bitmap == null) {
                frameStepPendingPresentations = 0
                frameStepPreviewActive = false
                recordPlaybackDiagnostic(
                    "FRAME_STEP_SOURCE_DECODE_MISS clip=${clip.id.take(8)} " +
                        "source=${sourceFrameTimeMs}ms fps=$fps"
                )
                return@request
            }
            recordFrameStepSourcePts(clip, direction, actualPtsUs)
            // Pertahankan tampilan sekitar 30 frame/detik: sumber 60 fps
            // menampilkan setiap frame kedua (33 ms), sumber 30 fps tiap frame.
            val baseIntervalMs = (maxOf(33.0, 1_000.0 / fps) / speed)
                .roundToLong().coerceAtLeast(1L)
            // Reverse playback must run at 0.50x of the source timeline:
            // each decoded timeline step represents one normal frame interval,
            // so hold it for twice that interval before presenting the next frame.
            // This is independent of decoder speed; late decode never shortens it.
            // Forward stepping retains its existing 30fps presentation cap.
            val frameIntervalMs = if (direction < 0) {
                maxOf(66L, baseIntervalMs * 2L)
            } else {
                maxOf(33L, baseIntervalMs)
            }
            val now = SystemClock.uptimeMillis()
            // Deadline ini hanya diperbarui saat bitmap benar-benar ditampilkan,
            // bukan saat decode selesai. Jika main thread terlambat lalu beberapa
            // callback menumpuk, setiap callback tetap harus menunggu interval penuh.
            val waitMs = (frameStepNextPresentationAtMs - now).coerceAtLeast(0L)
            recordPlaybackDiagnostic(
                "FRAME_STEP_PREFETCH_READY clip=${clip.id.take(8)} requested=${sourceFrameTimeMs}ms actualPts=${actualPtsUs}us " +
                    "fps=$fps interval=${frameIntervalMs}ms wait=$waitMs"
            )
            val actualSourceMs = if (actualPtsUs >= 0L) actualPtsUs / 1_000L else sourceFrameTimeMs
            val actualTimelineMs = (clip.timelineStartMs +
                ((actualSourceMs - clip.sourceStartMs).coerceAtLeast(0L) / speed).roundToLong())
                .coerceIn(clip.timelineStartMs, clip.timelineEndMs)
            frameStepPendingPresentations = (frameStepPendingPresentations + 1).coerceAtMost(2)
            recordPlaybackDiagnostic(
                "FRAME_STEP_PIPELINE pending=${frameStepPendingPresentations} direction=$direction"
            )
            val presentFrame = object : Runnable {
                override fun run() {
                    if (!frameStepPreviewActive || sessionId != frameStepSessionId || isDestroyed) return
                    // Strict presentation throttle: late decode/UI callbacks never
                    // receive a catch-up burst. Measure from the previous actual
                    // presentation, then re-check when this runnable executes.
                    val presentNow = SystemClock.uptimeMillis()
                    val remainingMs = frameStepNextPresentationAtMs - presentNow
                    if (remainingMs > 0L) {
                        handler.postDelayed(this, remainingMs)
                        return
                    }
                    frameStepNextPresentationAtMs = presentNow + frameIntervalMs
                    frameStepPendingPresentations = (frameStepPendingPresentations - 1).coerceAtLeast(0)
                    imageView.setImageBitmap(bitmap)
                    imageView.visibility = View.VISIBLE
                    applyPreviewTransform()
                    frameStepLastPresentedAtMs = presentNow
                    recordPlaybackDiagnostic(
                        "FRAME_STEP_SOURCE_FRAME_READY clip=${clip.id.take(8)} " +
                            "sourcePts=${actualPtsUs}us fps=$fps size=${bitmap.width}x${bitmap.height} " +
                            "presentedAt=$presentNow"
                    )
                    commitFrameStepPosition(actualTimelineMs)
                    // Refill the single decode-ahead slot only when presentation frees
                    // capacity. This prevents a fast reverse decoder from building an
                    // unbounded queue of stale bitmaps behind the presentation clock.
                    if (frameStepPendingPresentations < 2 && !frameStepDecodeInFlight) {
                        advanceFrameStep(sessionId, direction)
                    }
                }
            }
            // Runnable itself enforces the deadline at execution time.
            presentFrame.run()

            // Keep at most two frames pending presentation: the visible frame and
            // one decoded-ahead frame. The next request is serialized by the reader.
            if (frameStepPendingPresentations < 2 && !frameStepDecodeInFlight) {
                advanceFrameStep(sessionId, direction)
            }
        }
    }

    private fun activeVideoClip(): VideoClip? {
        val group = playbackGroups.getOrNull(player.currentMediaItemIndex) ?: return null
        if (group.usesProxy) return group.clips.firstOrNull()
        val sourcePosition = group.sourceStartMs + player.currentPosition.coerceAtLeast(0L)
        return group.clips.firstOrNull { sourcePosition < it.sourceEndMs }
            ?: group.clips.lastOrNull()
    }

    /** Posisi sumber lokal untuk klip aktif. */
    private fun activeClipSourcePosition(clip: VideoClip): Long {
        val group = playbackGroups.getOrNull(player.currentMediaItemIndex)
            ?: return clip.sourceStartMs
        val offset = player.currentPosition.coerceAtLeast(0L)
        return (if (group.usesProxy) clip.sourceStartMs + offset else group.sourceStartMs + offset)
            .coerceIn(clip.sourceStartMs, clip.sourceEndMs)
    }

    /** Posisi player dalam timeline hasil edit, bukan posisi file sumber. */
    private fun currentTimelinePosition(): Long {
        if (nativePreviewRetained || isTimelineScrubbing) return pendingScrubPositionMs.coerceIn(0L, projectDurationMs())
        if (isLayerTailPositionActive) {
            if (isLayerTailPlaying) updateLayerTailPosition()
            return layerTailPositionMs.coerceIn(videoClipManager.durationMs, projectDurationMs())
        }
        if (videoClipManager.clips.isEmpty()) return player.currentPosition.coerceAtLeast(0L)
        val group = playbackGroups.getOrNull(player.currentMediaItemIndex)
            ?: return timelineController.positionMs
        val playerPosition = player.currentPosition.coerceAtLeast(0L)

        if (group.usesProxy) {
            val clip = group.clips.firstOrNull() ?: return timelineController.positionMs
            val localTimeline = (playerPosition / clip.speed.coerceIn(0.25f, 4f)).toLong()
            return (clip.timelineStartMs + localTimeline).coerceIn(0L, projectDurationMs())
        }

        val sourcePosition = (group.sourceStartMs + playerPosition).coerceIn(
            group.sourceStartMs, group.sourceEndMs
        )
        for (clip in group.clips) {
            if (sourcePosition < clip.sourceEndMs || clip.id == group.clips.lastOrNull()?.id) {
                val sourceOffset = (sourcePosition - clip.sourceStartMs).coerceIn(0L, clip.durationMs)
                val localTimeline = (sourceOffset / clip.speed.coerceIn(0.25f, 4f)).toLong()
                return (clip.timelineStartMs + localTimeline).coerceIn(0L, projectDurationMs())
            }
        }
        return timelineController.positionMs
    }

    /**
     * Posisi acuan saat membuat clip baru di layer.
     * Dalam mode Proxy Ekstrem, player utama sengaja tidak mengikuti scrub;
     * karena itu currentTimelinePosition() dapat mengembalikan posisi lama.
     * Selama gesture gunakan target scrub terbaru, setelahnya gunakan posisi
     * controller yang menjadi sumber waktu timeline saat Proxy aktif.
     */
    private fun layerInsertionPositionMs(): Long {
        val position = when {
            isTimelineScrubbing || scrubFinishing -> pendingScrubPositionMs
            dedicatedScrubProxyActive -> timelineController.positionMs
            else -> currentTimelinePosition()
        }
        return position.coerceIn(0L, projectDurationMs())
    }

    /**
     * Navigasi pemilihan clip untuk SEMUA layer memakai satu controller timeline.
     * Seek player hanya dilakukan sekali setelah animasi selesai agar pemilihan clip
     * tidak memicu rangkaian seek/decoder restart seperti gesture scrubbing.
     */
    private fun navigateToLayerClipBoundary(startTimeMs: Long, endTimeMs: Long) {
        if (endTimeMs <= startTimeMs || !::timeline.isInitialized) return

        if (player.isPlaying) {
            player.pause()
            updatePlayButton()
        }

        // Bila playhead sudah di dalam clip, jangan mengganggu scrub yang sedang
        // menyelesaikan preview pada posisi tersebut.
        val currentPosition = timelineController.positionMs
        if (currentPosition >= startTimeMs && currentPosition < endTimeMs) return

        // Navigasi clip baru mengambil alih target scrub lama. Hapus callback tertunda
        // agar seek lama tidak datang setelah animasi navigasi selesai.
        handler.removeCallbacks(scrubFinishRunnable)
        handler.removeCallbacks(scrubSeekRunnable)
        handler.removeCallbacks(scrubSettleRunnable)
        handler.removeCallbacks(scrubSeekWatchdogRunnable)
        scrubSeekScheduled = false
        scrubSeekInFlight = false
        scrubFinishing = false
        if (isTimelineScrubbing) {
            if (player.isScrubbingModeEnabled) player.setScrubbingModeEnabled(false)
            player.setSeekParameters(SeekParameters.EXACT)
            recordPlaybackDiagnostic("SCRUB_SEEK_MODE mode=MEDIA3 enabled=false reason=navigate")
            isTimelineScrubbing = false
        }

        timeline.navigateToTimeRange(startTimeMs, endTimeMs)
    }

    /**
     * Decoder video kedua untuk scrub. Hanya aktif jika proxy klip sudah tersedia;
     * player utama tetap pause dan menjadi sumber final seek/audio.
     */
    private fun startDedicatedScrubProxy(positionMs: Long) {
        // Scrubbing must stay on the main PlayerView and original media.
        if (isTimelineScrubbing) return
        if (!::playerView.isInitialized || mainPreviewSuspendedForExport) return
        val clip = videoClipManager.clips.firstOrNull {
            positionMs >= it.timelineStartMs && positionMs < it.timelineEndMs && !it.isImage
        } ?: return
        val proxyChunk = scrubProxyChunkAt(clip, positionMs)
        val proxy = previewProxyFile(proxyChunk, 540, 30)
            .takeIf { it.exists() && it.length() >= 1024L } ?: run {
                // Jangan lepaskan PlayerView dari proxy yang sedang tampil hanya
                // karena target flick masuk chunk yang belum tersedia. Pertahankan
                // frame terakhir; proxy baru akan diaktifkan saat chunk siap.
                recordPlaybackDiagnostic(
                    "SCRUB_PROXY_CHUNK_UNAVAILABLE_HOLD clip=${clip.id.take(8)} " +
                        "chunkStart=${proxyChunk.sourceStartMs - clip.sourceStartMs}ms " +
                        "holding=${dedicatedScrubProxyActive}"
                )
                return
            }
        val scrubPlayer = dedicatedScrubPlayer ?: ExoPlayer.Builder(this).build().also {
            dedicatedScrubPlayer = it
            it.setVideoFrameMetadataListener(dedicatedScrubVideoFrameMetadataListener)
            it.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    val stateName = when (state) {
                        Player.STATE_IDLE -> "IDLE"
                        Player.STATE_BUFFERING -> "BUFFERING"
                        Player.STATE_READY -> "READY"
                        Player.STATE_ENDED -> "ENDED"
                        else -> state.toString()
                    }
                    val proxyPlayer = dedicatedScrubPlayer
                    recordPlaybackDiagnostic(
                        "SCRUB_PROXY_STATE state=$stateName " +
                            "playWhenReady=${proxyPlayer?.playWhenReady} " +
                            "isPlaying=${proxyPlayer?.isPlaying} " +
                            "position=${proxyPlayer?.currentPosition}ms " +
                            "clip=${dedicatedScrubProxyClipId?.take(8)}"
                    )
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    recordPlaybackDiagnostic(
                        "SCRUB_PROXY_ERROR code=${error.errorCodeName} " +
                            "message=${error.message?.take(180)}"
                    )
                }

                override fun onRenderedFirstFrame() {
                    if (dedicatedScrubProxyActive && isTimelineScrubbing) {
                        handoffScrubPreviewFrame()
                        recordPlaybackDiagnostic("SCRUB_PROXY_FRAME_HANDOFF clip=${dedicatedScrubProxyClipId?.take(8)} position=${it.currentPosition}ms")
                    }
                }
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    // Callback ini hanya menandakan posisi seek berubah, bukan frame
                    // baru selesai didekode. Slot seek dilepas oleh frame metadata listener.
                    if (dedicatedScrubProxyActive && isTimelineScrubbing && scrubSeekInFlight) {
                        recordPlaybackDiagnostic(
                            "SCRUB_PROXY_POSITION_CHANGED position=${newPosition.positionMs}ms " +
                                "waitingForFrame=true"
                        )
                    }
                }
            })
        }
        // Samakan efek pada decoder proxy dengan pipeline preview utama. State shader
        // dibagi agar grading/effect mengikuti posisi timeline pada setiap seek.
        updatePreviewVisualPipeline()
        val proxyEffects = effectClipManager.clips.filter { clip ->
            clip.effectName in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar") ||
                clip.colorGrading != null || clip.effectName == "Sesuaikan"
        }
        val proxyRegularEffects = proxyEffects.filterNot(::isCustomFilterClip)
        val proxyCustomSlots = customFilterPipelineSlotCount(proxyEffects)
        val proxySignature = "base=true;effects=" +
            proxyRegularEffects.joinToString(",") { it.id } + ";customSlots=" + proxyCustomSlots
        if (dedicatedScrubVisualPipelineSignature != proxySignature) {
            scrubPlayer.setVideoEffects(buildLivePreviewVideoEffects(true, proxyEffects))
            dedicatedScrubVisualPipelineSignature = proxySignature
        }
        val changedClip = dedicatedScrubProxyClipId != clip.id || dedicatedScrubProxyUri != proxy.absolutePath
        dedicatedScrubProxyActive = true
        dedicatedScrubProxyClipId = clip.id
        dedicatedScrubProxyUri = proxy.absolutePath
        playerView.player = scrubPlayer
        scrubPlayer.volume = 0f
        // During a gesture, a 50 ms tolerance lets the decoder use the nearest
        // sync frame. The proxy has keyframes every 100 ms, keeping preview close
        // to the requested position without always decoding forward from an older keyframe.
        scrubPlayer.setSeekParameters(
            if (scrubSlowMode) SeekParameters.EXACT
            else SeekParameters(50_000L, 50_000L)
        )
        val localMs = scrubProxyChunkLocalPositionMs(clip, positionMs)
        if (changedClip) {
            scrubPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(proxy)), localMs)
            scrubPlayer.prepare()
        } else {
            scrubPlayer.seekTo(localMs)
        }
        recordPlaybackDiagnostic(
            "SCRUB_PROXY_START clip=${clip.id.take(8)} size=${proxy.length()} " +
                "local=${localMs}ms dedicated=true source=PROXY"
        )
    }

    private fun dedicatedScrubProxyPositionInClip(): Long {
        val clip = videoClipManager.clips.firstOrNull { it.id == dedicatedScrubProxyClipId } ?: return -1L
        return scrubProxyChunkLocalPositionMs(clip, pendingScrubPositionMs)
    }

    /** true bila target berhasil dikirim ke decoder proxy khusus. */
    private fun seekDedicatedScrubProxy(positionMs: Long, exact: Boolean = false): Boolean {
        if (!dedicatedScrubProxyActive) return false
        val clip = videoClipManager.clips.firstOrNull {
            positionMs >= it.timelineStartMs && positionMs < it.timelineEndMs && !it.isImage
        } ?: run { stopDedicatedScrubProxy(); return false }
        val proxyChunk = scrubProxyChunkAt(clip, positionMs)
        val proxy = previewProxyFile(proxyChunk, 540, 30)
            .takeIf { it.exists() && it.length() >= 1024L } ?: run {
                // Chunk tujuan belum siap bukan alasan untuk mematikan decoder
                // proxy yang sudah aktif. Tahan frame terakhir agar preview tidak
                // berubah menjadi kosong ketika swipe melintasi chunk.
                recordPlaybackDiagnostic(
                    "SCRUB_PROXY_CHUNK_MISS_HOLD clip=${clip.id.take(8)} " +
                        "chunkStart=${proxyChunk.sourceStartMs - clip.sourceStartMs}ms " +
                        "holding=${dedicatedScrubProxyActive}"
                )
                return dedicatedScrubProxyActive
            }
        val scrubPlayer = dedicatedScrubPlayer ?: return false
        // State uniform diperbarui untuk target playhead sebelum frame proxy dirender.
        updatePreviewVisualPipeline()
        // Gesture preview may use the nearest sync frame; the final seek on
        // finger release remains EXACT so the settled position does not drift.
        scrubPlayer.setSeekParameters(
            if (exact || scrubSlowMode) SeekParameters.EXACT
            else SeekParameters(50_000L, 50_000L)
        )
        val localMs = scrubProxyChunkLocalPositionMs(clip, positionMs)
        if (dedicatedScrubProxyClipId != clip.id || dedicatedScrubProxyUri != proxy.absolutePath) {
            dedicatedScrubProxyClipId = clip.id
            dedicatedScrubProxyUri = proxy.absolutePath
            scrubPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(proxy)), localMs)
            scrubPlayer.prepare()
            recordPlaybackDiagnostic("SCRUB_PROXY_SWITCH clip=${clip.id.take(8)} local=${localMs}ms")
        } else {
            scrubPlayer.seekTo(localMs)
        }
        return true
    }

    /**
     * Recovery satu kali per sesi jika decoder proxy berhenti mengirim frame.
     * Player/listener tetap dipertahankan, tetapi codec dan MediaItem dibangun ulang.
     */
    private fun resetDedicatedScrubDecoderForRecovery(targetMs: Long) {
        val scrubPlayer = dedicatedScrubPlayer ?: return
        runCatching {
            scrubPlayer.pause()
            scrubPlayer.stop()
            scrubPlayer.clearMediaItems()
            dedicatedScrubProxyClipId = null
            dedicatedScrubProxyUri = null
            dedicatedScrubProxyActive = false
            startDedicatedScrubProxy(targetMs)
            recordPlaybackDiagnostic(
                "SCRUB_PROXY_DECODER_RESET active=$dedicatedScrubProxyActive " +
                    "state=${scrubPlayer.playbackState} target=${targetMs}ms"
            )
        }.onFailure { error ->
            dedicatedScrubProxyActive = false
            if (::playerView.isInitialized && ::player.isInitialized) playerView.player = player
            recordPlaybackDiagnostic(
                "SCRUB_PROXY_DECODER_RESET_FAILED error=${error.javaClass.simpleName} " +
                    "message=${error.message?.take(120)}"
            )
        }
    }

    private fun stopDedicatedScrubProxy() {
        if (!dedicatedScrubProxyActive) return
        dedicatedScrubProxyActive = false
        if (::playerView.isInitialized && ::player.isInitialized) playerView.player = player
        dedicatedScrubPlayer?.pause()
        recordPlaybackDiagnostic("SCRUB_PROXY_STOP restoredMainPlayer=true")
    }

    /**
     * Play mengambil alih sepenuhnya dari sesi scrub yang mungkin masih menunggu
     * frame, watchdog, fallback seek, atau settle. Callback lama tidak boleh
     * mengirim seek/menahan status scrubbing setelah playback dimulai.
     */
    private fun cancelPendingScrubSessionForPlayback(targetMs: Long) {
        handler.removeCallbacks(scrubFinishRunnable)
        handler.removeCallbacks(scrubSeekRunnable)
        handler.removeCallbacks(scrubSettleRunnable)
        handler.removeCallbacks(scrubSeekWatchdogRunnable)
        handler.removeCallbacks(scrubExactHoverRunnable)
        handler.removeCallbacks(scrubResumeRunnable)
        scrubResumeAfterSettle = false
        if (scrubVolumeTemporarilyMuted) {
            player.volume = scrubPreviousPlayerVolume
            scrubVolumeTemporarilyMuted = false
        }
        scrubWasPlayingBeforeGesture = false

        scrubSeekScheduled = false
        scrubSeekInFlight = false
        scrubFinishing = false
        isTimelineScrubbing = false
        scrubSettleStartedAtMs = 0L
        dedicatedScrubExpectedFramePositionMs = -1L

        if (player.isScrubbingModeEnabled) {
            player.setScrubbingModeEnabled(false)
        }
        player.setSeekParameters(SeekParameters.EXACT)

        recordPlaybackDiagnostic(
            "SCRUB_SESSION_CANCEL reason=play target=" + targetMs +
                "ms proxy=" + dedicatedScrubProxyActive
        )
    }

    /** Mulai scrubbing dengan preview adaptif mengikuti kecepatan gerakan jari. */
    private fun beginTimelineScrubbing() {
        if (isTimelineScrubbing) return
        handler.removeCallbacks(scrubFinishRunnable); handler.removeCallbacks(scrubSeekRunnable); handler.removeCallbacks(scrubSettleRunnable)
        handler.removeCallbacks(scrubSeekWatchdogRunnable); handler.removeCallbacks(scrubExactHoverRunnable); handler.removeCallbacks(scrubResumeRunnable)
        if (isLayerTailPlaying) pauseLayerTailPlayback()
        pauseAutomaticScrubProxy("native-timeline-scrub")
        stopDedicatedScrubProxy()
        hideScrubPreviewFrame()
        nativePreviewRetained = false; isTimelineScrubbing = true; scrubFinishing = false
        scrubFastSwipeModeLatched = false
        lastScrubFastDispatchTargetMs = -1L
        pendingScrubPositionMs = timelineController.positionMs.coerceIn(0L, projectDurationMs())
        lastScrubInputPositionMs = pendingScrubPositionMs; lastScrubInputElapsedMs = SystemClock.elapsedRealtime()
        player.pause()
        if (player.isScrubbingModeEnabled) player.setScrubbingModeEnabled(false)
        player.setSeekParameters(SeekParameters.EXACT)
        if (::playerView.isInitialized) playerView.player = player
        scrubRendererBridge?.setPlaybackActive(false); scrubRequestCoordinator?.begin()
        recordScrubEngineDiagnostic("NATIVE_SCRUB_BEGIN positionMs=$pendingScrubPositionMs")
        updatePlayButton()
    }

    /**
     * Tampilkan frame cache terdekat sebagai lapisan sementara selama gesture.
     * Waktu timeline dipetakan kembali ke waktu sumber, termasuk trim dan speed.
     * Cache miss tidak menahan Proxy Preview: player tetap mencari frame aslinya.
     */
    private fun requestScrubPreviewFrame(positionMs: Long) {
        val imageView = scrubPreviewImageView ?: return

        // Proxy adalah satu-satunya sumber gambar ketika decoder proxy aktif.
        // Batalkan callback cache yang mungkin masih berjalan agar bitmap lama
        // tidak muncul kembali di atas frame proxy beberapa milidetik kemudian.
        if (dedicatedScrubProxyActive) {
            val hadCacheOverlay = imageView.visibility == View.VISIBLE ||
                lastScrubPreviewRequestKey != null
            scrubPreviewRequestId++
            lastScrubPreviewRequestKey = null
            lastScrubPreviewClipId = null
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            if (hadCacheOverlay) {
                recordPlaybackDiagnostic(
                    "SCRUB_CACHE_SUPPRESSED source=PROXY target=${positionMs}ms"
                )
            }
            return
        }

        // Cache hanya menjadi fallback ketika decoder proxy belum aktif.
        val clip = videoClipManager.clips.firstOrNull {
            positionMs >= it.timelineStartMs && positionMs < it.timelineEndMs
        }
        if (clip == null || clip.isImage) {
            if (lastScrubPreviewRequestKey != null) {
                scrubPreviewRequestId++
                lastScrubPreviewRequestKey = null
                lastScrubPreviewClipId = null
                imageView.setImageDrawable(null)
                imageView.visibility = View.GONE
                recordPlaybackDiagnostic("SCRUB_CACHE_HIDE reason=" + if (clip?.isImage == true) "image-clip" else "no-video-clip")
            }
            return
        }

        val localTimelineMs = (positionMs - clip.timelineStartMs).coerceAtLeast(0L)
        val sourceTimeMs = clip.sourceStartMs +
            (localTimelineMs * clip.speed.coerceIn(0.25f, 4f)).toLong()
        val projectId = currentProject?.id ?: return
        val bucketMs = (((sourceTimeMs.coerceAtLeast(0L) + 125L) / 250L) * 250L)
        val requestKey = "$projectId/${clip.id}/$bucketMs"

        // Pertahankan frame lama sampai frame cache untuk bucket terbaru siap.
        if (requestKey == lastScrubPreviewRequestKey) return
        if (lastScrubPreviewClipId != null && lastScrubPreviewClipId != clip.id) {
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
        }

        lastScrubPreviewRequestKey = requestKey
        lastScrubPreviewClipId = clip.id
        val requestId = ++scrubPreviewRequestId
        recordPlaybackDiagnostic(
            "SCRUB_CACHE_REQUEST clip=${clip.id.take(8)} source=${bucketMs}ms " +
                "visible=${imageView.visibility == View.VISIBLE}"
        )
        scrubPreviewCache.request(
            projectId = projectId,
            clipId = clip.id,
            sourceUri = clip.sourceUri,
            sourceTimeMs = sourceTimeMs
        ) { bitmap ->
            if (requestId != scrubPreviewRequestId || !isTimelineScrubbing || isDestroyed) return@request
            if (bitmap == null) {
                recordPlaybackDiagnostic("SCRUB_CACHE_MISS clip=${clip.id.take(8)} source=${bucketMs}ms")
                return@request
            }
            val currentClip = videoClipManager.clips.firstOrNull {
                pendingScrubPositionMs >= it.timelineStartMs &&
                    pendingScrubPositionMs < it.timelineEndMs
            }
            if (currentClip?.id != clip.id) return@request
            imageView.setImageBitmap(bitmap)
            imageView.visibility = View.VISIBLE
            applyPreviewTransform()
            recordPlaybackDiagnostic(
                "SCRUB_CACHE_DISPLAY clip=${clip.id.take(8)} source=${bucketMs}ms " +
                    "size=${bitmap.width}x${bitmap.height}"
            )
        }
    }

    private fun handoffScrubPreviewFrame() {
        // Batalkan callback lama tetapi simpan bucket terakhir agar frame cache
        // yang sama tidak langsung menutupi kembali frame video yang baru tampil.
        scrubPreviewRequestId++
        scrubPreviewImageView?.apply {
            setImageDrawable(null)
            visibility = View.GONE
        }
    }

    private fun hideScrubPreviewFrame() {
        scrubPreviewRequestId++
        lastScrubPreviewRequestKey = null
        lastScrubPreviewClipId = null
        scrubPreviewImageView?.apply {
            setImageDrawable(null)
            visibility = View.GONE
        }
    }

    /** Cache preview dan seek Media3 berjalan terpisah; seek hanya dikirim terjadwal. */
    private fun requestScrubSeek(
        positionMs: Long,
        forceFastSwipe: Boolean = false,
        forceExact: Boolean = false,
        modeOverride: ScrubMode? = null
    ) {
        val target = positionMs.coerceIn(0L, projectDurationMs()); val now = SystemClock.elapsedRealtime()
        val previous = lastScrubInputPositionMs; val elapsed = (now - lastScrubInputElapsedMs).coerceAtLeast(1L); val delta = target - previous
        val pxPerSec = kotlin.math.abs(delta).toDouble() * timelineController.pixelsPerMs.toDouble() * 1000.0 / elapsed
        val speedDp = pxPerSec / resources.displayMetrics.density.coerceAtLeast(0.1f)
        // Jangan turunkan mode ketika OverScroller masih membawa momentum.
        // Kecepatan tiap frame memang terus turun, tetapi itu bukan akhir Fast Swipe.
        val flingMomentumActive = timeline.isScrubFlingActive()
        var mode = modeOverride ?: when {
            forceExact || scrubGestureForcedPrecision -> ScrubMode.SETTLE_EXACT
            forceFastSwipe || flingMomentumActive || scrubFastSwipeModeLatched || speedDp > 650.0 -> ScrubMode.FAST_SWIPE
            speedDp >= 140.0 -> ScrubMode.NORMAL_DRAG
            else -> ScrubMode.SLOW_DRAG
        }
        if (mode == ScrubMode.FAST_SWIPE) scrubFastSwipeModeLatched = true
        val direction = when { delta > 0L -> 1; delta < 0L -> -1; else -> 0 }
        pendingScrubPositionMs = target
        if (!isTimelineScrubbing) beginTimelineScrubbing()
        lastScrubInputPositionMs = target; lastScrubInputElapsedMs = now
        // Exact landing mengambil alih sesi momentum. Batalkan timer fallback
        // agar tidak mengirim SETTLE_EXACT kedua setelah landing native selesai.
        if (forceExact) {
            handler.removeCallbacks(scrubFinishRunnable)
        }
        // Target yang hanya berbeda beberapa milidetik tidak menghasilkan frame
        // visual baru, tetapi tetap membebani antrean decoder dan membuat PTS tertinggal.
        if (mode == ScrubMode.FAST_SWIPE && !forceExact &&
            lastScrubFastDispatchTargetMs >= 0L &&
            kotlin.math.abs(target - lastScrubFastDispatchTargetMs) < 20L
        ) {
            recordScrubEngineDiagnostic("FAST_SWIPE_SAMPLE_SKIPPED reason=too-close targetMs=$target")
            handler.removeCallbacks(scrubFinishRunnable)
            handler.postDelayed(scrubFinishRunnable, 900L)
            updateTime()
            return
        }
        if (mode == ScrubMode.FAST_SWIPE) lastScrubFastDispatchTargetMs = target
        scrubRequestCoordinator?.request(target, mode, direction) ?: seekTimelinePosition(target)
        handler.removeCallbacks(scrubFinishRunnable); handler.postDelayed(scrubFinishRunnable, if (mode == ScrubMode.FAST_SWIPE) 900L else 140L)
        updateTime()
    }

    /** True bila frame normal yang baru dikirim renderer sudah sesuai dengan target. */
    private fun normalScrubFrameAlreadyMatches(positionMs: Long): Boolean {
        val expectedMs = expectedMainPlayerFramePositionMs(positionMs)
        if (expectedMs < 0L) return false
        val frameMs = lastScrubRenderedFramePositionMs
        val frameAgeMs = SystemClock.elapsedRealtime() - lastScrubRenderedFrameElapsedMs
        // Toleransi 50ms mencakup pembulatan timestamp dan satu frame video umum.
        return frameMs >= 0L && frameAgeMs in 0L..600L &&
            kotlin.math.abs(frameMs - expectedMs) <= 50L
    }

    /** PTS metadata frame memakai waktu lokal MediaItem, bukan waktu timeline global. */
    private fun expectedMainPlayerFramePositionMs(positionMs: Long): Long {
        val target = positionMs.coerceIn(0L, projectDurationMs())
        val clip = videoClipManager.clips.firstOrNull {
            target >= it.timelineStartMs && target < it.timelineEndMs && !it.isImage
        } ?: return -1L
        val localTimelineMs = (target - clip.timelineStartMs).coerceIn(0L, clip.timelineDurationMs)
        val sourceOffset = (localTimelineMs * clip.speed.coerceIn(0.25f, 4f)).toLong()
            .coerceIn(0L, clip.durationMs)
        val groupIndex = playbackGroups.indexOfFirst { group -> group.clips.any { it.id == clip.id } }
        val group = playbackGroups.getOrNull(groupIndex) ?: return -1L
        return if (group.usesProxy) sourceOffset else {
            (clip.sourceStartMs + sourceOffset - group.sourceStartMs).coerceAtLeast(0L)
        }
    }

    /** Memetakan waktu timeline ke grup playback dan offset sumber yang benar. */
    private fun seekTimelinePosition(positionMs: Long) {
        if (nativePreviewRetained && !isTimelineScrubbing) {
            val bridge = scrubRendererBridge
            if (bridge != null) { nativePreviewRetained = false; bridge.fallbackToExoPlayer { seekTimelinePosition(positionMs) }; return }
        }
        // Catat pemanggil seek agar feedback loop UI dapat dibuktikan tanpa mengubah perilaku player.
        val seekCaller = Throwable().stackTrace.firstOrNull {
            it.className.startsWith("com.kanzz.editor.") &&
                it.methodName != "seekTimelinePosition"
        }?.let { "${it.className.substringAfterLast('.') }#${it.methodName}:${it.lineNumber}" }
            ?: "unknown"
        recordPlaybackDiagnostic(
            "SEEK_REQUEST target=${positionMs.coerceAtLeast(0L)}ms caller=$seekCaller " +
                "state=${player.playbackState} playWhenReady=${player.playWhenReady} " +
                "isPlaying=${player.isPlaying} item=${player.currentMediaItemIndex} " +
                "position=${player.currentPosition}ms"
        )
        // ExoPlayer dapat tetap menyimpan playWhenReady=true setelah mencapai akhir.
        // Pause dahulu agar seek kembali dari STATE_ENDED tidak memulai video otomatis.
        if (player.playbackState == Player.STATE_ENDED) {
            player.pause()
            recordPlaybackDiagnostic("SEEK_FROM_ENDED paused=true target=${positionMs.coerceAtLeast(0L)}ms")
        }

        if (videoClipManager.clips.isEmpty()) {
            player.seekTo(positionMs.coerceAtLeast(0L))
            return
        }

        val target = positionMs.coerceIn(0L, projectDurationMs())
        // Keluar dari mode tail SEBELUM jalur Proxy. Jalur Proxy dapat return lebih
        // awal; jika cleanup dilakukan setelahnya, PlayerView tetap INVISIBLE dan
        // preview terlihat hitam meskipun frame proxy sudah berhasil di-seek.
        if (target < videoClipManager.durationMs) {
            isLayerTailPlaying = false
            isLayerTailPositionActive = false
            handler.removeCallbacks(layerTailPlaybackRunnable)
            setLayerTailPreview(false)
        }

        // Semua perpindahan posisi saat jeda diarahkan ke decoder Proxy yang
        // sedang menempel di PlayerView. Player utama tidak disentuh.
        if (dedicatedScrubProxyActive && target < videoClipManager.durationMs) {
            pendingScrubPositionMs = target
            timelineController.setPosition(target)
            val targetClip = videoClipManager.clips.firstOrNull {
                target >= it.timelineStartMs && target < it.timelineEndMs && !it.isImage
            }
            dedicatedScrubExpectedFramePositionMs = targetClip?.let {
                scrubProxyChunkLocalPositionMs(it, target)
            } ?: -1L
            if (seekDedicatedScrubProxy(target)) {
                updateTime()
                return
            }
        }
        if (target >= videoClipManager.durationMs && target <= projectDurationMs()) {
            player.pause()
            player.playWhenReady = false
            isLayerTailPlaying = false
            isLayerTailPositionActive = true
            handler.removeCallbacks(layerTailPlaybackRunnable)
            layerTailPositionMs = target
            setLayerTailPreview(true)
            timelineController.setPosition(target)
            updateTime()
            updatePlayButton()
            return
        }
        isLayerTailPlaying = false
        isLayerTailPositionActive = false
        handler.removeCallbacks(layerTailPlaybackRunnable)
        setLayerTailPreview(false)
        val clip = videoClipManager.clips.firstOrNull { target < it.timelineEndMs }
            ?: videoClipManager.clips.last()
        val localTimelineMs = (target - clip.timelineStartMs).coerceIn(0L, clip.timelineDurationMs)
        val sourceOffset = (localTimelineMs * clip.speed.coerceIn(0.25f, 4f)).toLong()
            .coerceIn(0L, clip.durationMs)
        val groupIndex = playbackGroups.indexOfFirst { group -> group.clips.any { it.id == clip.id } }
        val group = playbackGroups.getOrNull(groupIndex) ?: return
        val playerOffset = if (group.usesProxy) sourceOffset else {
            (clip.sourceStartMs + sourceOffset - group.sourceStartMs).coerceAtLeast(0L)
        }
        val currentItemIndex = player.currentMediaItemIndex
        val samePlaybackItem = currentItemIndex == groupIndex
        recordPlaybackDiagnostic(
            "SEEK_MAP target=${target}ms clip=${clip.id.take(8)} " +
                "targetItem=$groupIndex currentItem=$currentItemIndex sameItem=$samePlaybackItem " +
                "proxy=${group.usesProxy} sourceOffset=${sourceOffset}ms playerOffset=${playerOffset}ms " +
                "itemCount=${playbackGroups.size} " +
                "groupClipCount=${group.clips.size} source=${Uri.parse(group.mediaUri).lastPathSegment}"
        )
        player.seekTo(groupIndex, playerOffset)
    }

    /**
     * Preview frame saat klip digeser: hitung susunan sementara tanpa mengubah project,
     * lalu arahkan player ke sumber klip yang berada tepat di bawah playhead.
     */
    private fun previewClipMoveAt(clipId: String, targetStartMs: Long) {
        // Jangan melakukan seek player selama jari masih menggeser klip.
        // Seek sementara membuat callback ExoPlayer mengubah waktu preview,
        // sehingga koordinat drag dan posisi klip dapat saling memengaruhi.
        // Susunan klip tetap diperlihatkan oleh TimelineView secara visual.
        // Preview player diperbarui sekali saja setelah klip dilepas,
        // melalui refreshEditedPreview() di callback onMoveClip.
    }

    /** Rebuild playlist setelah edit, lalu seek dan lanjutkan playback setelah decoder siap. */
    private fun refreshEditedPreview(positionMs: Long = currentTimelinePosition()) {
        syncAutoCaptionPositions()
        if (::thisTextTracksContainer.isInitialized) refreshTextTracks()
        val caller = Thread.currentThread().stackTrace
            .dropWhile { it.methodName != "refreshEditedPreview" }
            .drop(1)
            .take(6)
            .joinToString(" <- ") { "${it.methodName}:${it.lineNumber}" }
        recordPlaybackDiagnostic("REFRESH_PREVIEW_REQUEST caller=$caller isPlaying=${player.isPlaying} state=${player.playbackState} position=${player.currentPosition}ms target=${positionMs}ms")
        val generation = ++previewRefreshGeneration
        // Kunci posisi visual agar callback playlist lama/tidak sinkron tidak
        // menggeser seluruh timeline sebelum seek ke titik edit selesai.
        isRefreshingEditedPreview = true

        // Refresh hasil edit selalu menjadi tanggung jawab Player utama.
        // Jika Proxy sedang memegang PlayerView, lepaskan lebih dahulu sebelum
        // playlist utama diganti. Jika tidak, Player utama bisa READY dan PLAY
        // sementara PlayerView masih menampilkan output Scrub Player yang sudah pause.
        val proxyWasActive = dedicatedScrubProxyActive
        if (proxyWasActive) {
            stopDedicatedScrubProxy()
            recordPlaybackDiagnostic(
                "EDIT_REFRESH_PROXY_HANDOFF generation=$generation restoredMainPlayer=true"
            )
        }
        // Setelah handoff, refresh selalu membatalkan seluruh callback scrub lama.
        handler.removeCallbacks(scrubFinishRunnable)
        handler.removeCallbacks(scrubSeekRunnable)
        handler.removeCallbacks(scrubSettleRunnable)
        handler.removeCallbacks(scrubSeekWatchdogRunnable)
        scrubSeekScheduled = false
        scrubSeekInFlight = false
        scrubFinishing = false
        isTimelineScrubbing = false
        normalScrubExpectedFramePositionMs = -1L
        if (player.isScrubbingModeEnabled) {
            player.setScrubbingModeEnabled(false)
            recordPlaybackDiagnostic("SCRUB_SEEK_MODE mode=MEDIA3 enabled=false reason=edit-refresh")
        }
        player.setSeekParameters(SeekParameters.EXACT)

        if (videoClipManager.clips.isEmpty()) {
            isRefreshingEditedPreview = false
            player.pause()
            // Timeline tetap punya panjang kerja meskipun track video utama kosong.
            // Batas scroll mengikuti klip paling kanan dari seluruh layer.
            val layerEnd = projectDurationMs()
            val safeLayerPosition = positionMs.coerceIn(0L, layerEnd)
            timelineController.setDuration(layerEnd)
            timelineController.setPosition(safeLayerPosition)
            if (::timeline.isInitialized) {
                timeline.setDuration(layerEnd, safeLayerPosition)
            } else {
                timeline.invalidate()
            }
            updateTime()
            return
        }

        val wasPlaying = player.isPlaying
        val safePosition = positionMs.coerceIn(0L, projectDurationMs())

        player.pause()
        player.playWhenReady = false
        recordPlaybackDiagnostic("PLAYLIST_REPLACE source=refreshEditedPreview generation=$generation wasPlaying=$wasPlaying state=${player.playbackState} position=${player.currentPosition}ms target=${safePosition}ms")
        player.setMediaItems(buildEditedVideoItems())

        timelineController.setDuration(projectDurationMs())
        timelineController.setPosition(safePosition)
        timeline.invalidate()

        // Jangan seek atau mulai memutar saat playlist/track audio baru belum READY.
        // Ini menghindari audio bawaan video terlambat aktif setelah klip dipotong.
        val refreshListener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_READY) return
                player.removeListener(this)
                if (generation != previewRefreshGeneration) return

                if (::playerView.isInitialized) {
                    // Setelah beberapa kali split, Media3 kadang mempertahankan
                    // output Surface lama walau playlist sudah READY. Pasang ulang
                    // output utama sebelum seek final agar frame playlist baru tampil.
                    playerView.player = null
                    playerView.player = player
                    playerView.setKeepContentOnPlayerReset(true)
                    recordPlaybackDiagnostic(
                        "EDIT_REFRESH_SURFACE_REATTACHED generation=$generation " +
                            "itemCount=${player.mediaItemCount} surface=${playerView.videoSurfaceView?.javaClass?.simpleName}"
                    )
                }
                seekTimelinePosition(safePosition)
                syncVideoClipProperties()
                updateTime()
                isRefreshingEditedPreview = false
                if (wasPlaying) {
                    recordPlaybackDiagnostic(
                        "EDIT_REFRESH_RESUME generation=$generation target=${safePosition}ms"
                    )
                    player.play()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                player.removeListener(this)
                if (generation == previewRefreshGeneration) {
                    isRefreshingEditedPreview = false
                    updateTime()
                }
            }
        }
        player.addListener(refreshListener)
        player.prepare()
        updateTime()
    }

    // =====================================
    // PLAY BUTTON
    // =====================================

    private fun updatePlayButton() {

        if (!::playButton.isInitialized) return

        playButton.text = if (player.isPlaying || isLayerTailPlaying) {
            "Ⅱ"
        } else {
            "▶"
        }
    }

    // =====================================
    // BOTTOM MENU
    // =====================================

    private fun showPlaybackDiagnosticsDialog() {
        val content = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(14), dp(12), dp(14), dp(12))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        fun refreshReport() {
            val report = buildPlaybackDiagnosticReport()
            content.text = if (report.isBlank()) {
                "Belum ada data. Lakukan scrubbing pada video Overlay atau putar project, lalu buka Diagnostik."
            } else report
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(22, 22, 22))
            addView(content)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Diagnostik Rendering")
            .setView(scroll)
            .setNegativeButton("TUTUP", null)
            .setNeutralButton("RESET", null)
            .setPositiveButton("SALIN") { _, _ ->
                val report = buildPlaybackDiagnosticReport()
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("CAPCAKE playback diagnostics", report)
                )
                Toast.makeText(this, "Diagnostik disalin. Tempelkan di chat ini.", Toast.LENGTH_LONG).show()
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                resetPlaybackDiagnostics()
                refreshReport()
                Toast.makeText(this, "Diagnostik direset.", Toast.LENGTH_SHORT).show()
            }
        }
        refreshReport()
        dialog.show()
    }

    /**
     * GS first pass: decode source frames, run the active segmentation model,
     * and save the green-screen frame sequence off the UI thread.
     */
    private fun showOverlayGsPopup() {
        val clip = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId }
        if (clip == null) {
            showMessage("Pilih satu klip overlay terlebih dahulu.")
            return
        }

        val previewWidth = dp(232)
        val popupContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(25, 25, 25))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), green)
            }
            elevation = dp(20).toFloat()
        }
        val previewFrame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val previewPlayerView = PlayerView(this).apply {
            useController = false
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
        }
        val previewPlayer = ExoPlayer.Builder(this).build()
        previewPlayerView.player = previewPlayer
        previewFrame.addView(previewPlayerView, FrameLayout.LayoutParams(-1, -1))
        popupContent.addView(previewFrame, LinearLayout.LayoutParams(previewWidth, dp(130)))

        runCatching {
            previewPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(clip.sourceUri)))
            previewPlayer.seekTo(clip.sourceStartMs)
            previewPlayer.prepare()
            previewPlayer.playWhenReady = false
        }.onFailure { Log.w("CAPCAKE_GS", "Gagal memuat preview klip overlay", it) }

        val progressFrame = FrameLayout(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.DKGRAY)
        }
        progressFrame.addView(progressBar, FrameLayout.LayoutParams(-1, dp(8), Gravity.CENTER))
        val progressPercent = TextView(this).apply {
            text = "Siap"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        progressFrame.addView(progressPercent, FrameLayout.LayoutParams(-1, dp(22), Gravity.CENTER))
        popupContent.addView(progressFrame, LinearLayout.LayoutParams(previewWidth, dp(28)))

        fun makeGsButton(label: String, accent: Boolean = false): TextView =
            TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(if (accent) Color.BLACK else Color.WHITE)
                isClickable = true
                isFocusable = true
                setPadding(dp(8), dp(9), dp(8), dp(9))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (accent) green else Color.rgb(48, 48, 48))
                    cornerRadius = dp(7).toFloat()
                }
            }

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val playButton = makeGsButton("▶ Play")
        val renderButton = makeGsButton("Render", true)
        actionRow.addView(playButton, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(5) })
        actionRow.addView(renderButton, LinearLayout.LayoutParams(0, dp(38), 1f).apply { leftMargin = dp(5) })
        popupContent.addView(actionRow, LinearLayout.LayoutParams(previewWidth, dp(38)))

        val trainingButton = makeGsButton("⚙  GS Training Center")
        popupContent.addView(trainingButton, LinearLayout.LayoutParams(previewWidth, dp(36)).apply { topMargin = dp(6) })

        val confirmRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val cancelButton = makeGsButton("Cancel")
        val okButton = makeGsButton("OK", true)
        confirmRow.addView(cancelButton, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(5) })
        confirmRow.addView(okButton, LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(5) })
        popupContent.addView(confirmRow, LinearLayout.LayoutParams(previewWidth, dp(36)).apply { topMargin = dp(8) })

        var worker: GsFrameSequenceWorker? = null
        var renderStarted = false
        val popup = android.widget.PopupWindow(
            popupContent,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(20).toFloat()
            setOnDismissListener {
                if (renderStarted) worker?.cancel()
                previewPlayerView.player = null
                previewPlayer.release()
            }
        }

        playButton.setOnClickListener {
            previewPlayer.playWhenReady = !previewPlayer.isPlaying
            playButton.text = if (previewPlayer.isPlaying) "Ⅱ Pause" else "▶ Play"
        }
        trainingButton.setOnClickListener {
            popup.dismiss()
            startActivity(android.content.Intent(this, com.kanzz.editor.gs.GsTrainingCenterActivity::class.java))
        }
        renderButton.setOnClickListener {
            if (renderStarted) return@setOnClickListener
            renderStarted = true
            renderButton.isEnabled = false
            progressBar.progress = 0
            progressPercent.text = "Memeriksa model GS…"
            val outputDir = File(cacheDir, "gs_frames_${System.currentTimeMillis()}")
            val sourceUri = Uri.parse(clip.sourceUri)
            val sourceStart = clip.sourceStartMs
            val sourceDuration = clip.durationMs.coerceAtLeast(1L)
            worker = GsFrameSequenceWorker(
                context = this,
                source = sourceUri,
                sourceStartMs = sourceStart,
                durationMs = sourceDuration,
                outputDir = outputDir,
                onProgress = { phase, percent, completed, total ->
                    handler.post {
                        if (!popup.isShowing) return@post
                        progressBar.progress = percent
                        progressBar.progressTintList = android.content.res.ColorStateList.valueOf(
                            if (phase == GsFrameSequenceWorker.Phase.DETECTING) green else Color.rgb(45, 145, 255)
                        )
                        progressPercent.text = when (phase) {
                            GsFrameSequenceWorker.Phase.DETECTING -> "Deteksi & segmentasi • $completed/$total • $percent%"
                            GsFrameSequenceWorker.Phase.WRITING_FRAMES -> "Menyimpan frame • $completed/$total • $percent%"
                            GsFrameSequenceWorker.Phase.COMPLETE -> "Frame selesai • 100%"
                        }
                    }
                },
                onComplete = { result ->
                    handler.post {
                        if (!popup.isShowing) return@post
                        progressBar.progress = 100
                        progressPercent.text = "Frame siap: ${result.frameCount} • ${result.fps.toInt()} FPS"
                        showMessage("Tahap GS 1 selesai. Frame hijau tersimpan sementara; penggabungan menjadi video belum dilakukan.")
                        renderButton.isEnabled = true
                        renderButton.text = "Selesai"
                    }
                },
                onError = { error ->
                    handler.post {
                        if (!popup.isShowing) return@post
                        progressPercent.text = "GS gagal"
                        renderButton.isEnabled = true
                        renderStarted = false
                        Log.e("CAPCAKE_GS", "GS frame processing failed", error)
                        showMessage(error.message ?: "Proses GS gagal.")
                    }
                }
            )
            gsProcessingExecutor.execute { worker?.run() }
        }
        cancelButton.setOnClickListener {
            worker?.cancel()
            popup.dismiss()
        }
        okButton.setOnClickListener {
            if (renderStarted && progressBar.progress < 100) {
                showMessage("Tunggu proses GS selesai sebelum menekan OK.")
            } else {
                popup.dismiss()
            }
        }
        popup.showAtLocation(editorOverlayRoot, Gravity.CENTER, 0, 0)
    }

    /**
     * Popup MOVE ditempatkan tepat di atas menu utama tanpa menutupi timeline.
     * Pilihan hanya bekerja pada klip video main timeline yang sedang terseleksi.
     */
    private fun showMoveVideoToOverlayPopup() {
        val selected = videoClipManager.find(selectedVideoClipId)
        if (selected == null || !videoSelected) {
            showMessage("Pilih satu klip video di timeline utama terlebih dahulu.")
            return
        }

        val popupContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(25, 25, 25))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), green)
            }
            elevation = dp(18).toFloat()
        }
        fun addChoice(label: String, action: () -> Unit) {
            val button = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                isClickable = true
                isFocusable = true
                setPadding(dp(18), dp(11), dp(18), dp(11))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(38, 38, 38))
                    cornerRadius = dp(6).toFloat()
                }
                setOnClickListener {
                    action()
                }
            }
            popupContent.addView(
                button,
                LinearLayout.LayoutParams(dp(205), dp(42)).apply {
                    bottomMargin = dp(5)
                }
            )
        }
        val popup = android.widget.PopupWindow(
            popupContent,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(18).toFloat()
        }
        addChoice("Pindah sebagai overlay") {
            popup.dismiss()
            transferSelectedMainVideoToOverlay(copy = false)
        }
        addChoice("Salin sebagai overlay") {
            popup.dismiss()
            transferSelectedMainVideoToOverlay(copy = true)
        }
        popupContent.getChildAt(popupContent.childCount - 1)?.let { last ->
            (last.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = 0
        }
        // Menu utama berada di bagian paling bawah editor; popup dinaikkan
        // setinggi area menu agar terlihat menempel tepat di atasnya.
        popup.showAtLocation(
            editorOverlayRoot,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            0,
            dp(126)
        )
    }

    private fun transferSelectedMainVideoToOverlay(copy: Boolean) {
        val clip = videoClipManager.find(selectedVideoClipId) ?: run {
            showMessage("Klip video yang dipilih tidak ditemukan.")
            return
        }
        val originalStart = clip.timelineStartMs
        val originalPosition = timelineController.positionMs
        val sourceDuration = clip.durationMs.coerceAtLeast(1L)
        val sourceUri = Uri.parse(clip.sourceUri)
        val dimensions = readOverlayVideoDimensions(sourceUri)
        val displayName = runCatching {
            sourceUri.lastPathSegment?.substringAfterLast('/')?.substringBefore('?')
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Overlay Video"

        val lane = findAvailableOverlayTrack(
            overlayVideoClips,
            originalStart,
            sourceDuration,
            maxTrackIndex = 31
        )
        if (lane == null) {
            showMessage("Tidak ada layer overlay kosong pada waktu klip tersebut.")
            return
        }

        pushUndoSnapshot()
        val overlay = OverlayVideoClip(
            sourceUri = clip.sourceUri,
            startTimeMs = originalStart,
            sourceStartMs = clip.sourceStartMs,
            durationMs = sourceDuration,
            sourceDurationMs = clip.sourceDurationMs.coerceAtLeast(sourceDuration),
            name = displayName,
            trackIndex = lane,
            volume = clip.volume.coerceIn(0f, 2f),
            videoWidth = dimensions.first,
            videoHeight = dimensions.second
        )
        overlayVideoClips.add(overlay)

        if (!copy) {
            videoClipManager.remove(clip.id)
            timeline.deleteClipThumbnailCache(clip.id)
            scrubPreviewCache.deleteClipCache(currentProject?.id.orEmpty(), clip.id)
            selectedVideoClipId = null
            videoSelected = false
            selectedAudioClipId = null
            selectedTextClipId = null
            selectedEffectClipId = null
            selectedOverlayVideoClipId = overlay.id
            activeLayerGroup = "OVERLAY"

            // Memindahkan klip terakhir dari video utama ke layer tidak boleh
            // memendekkan area kerja jika masih ada klip lain di layer.
            val newDuration = projectDurationMs()
            val nextPosition = originalPosition.coerceAtMost(newDuration)
            timeline.setDuration(newDuration, nextPosition)
            refreshEditedPreview(nextPosition)
        } else {
            selectedVideoClipId = null
            videoSelected = false
            selectedOverlayVideoClipId = overlay.id
            activeLayerGroup = "OVERLAY"
        }

        updateLayerGroupVisibility()
        refreshOverlayVideoTracks()
        updateToolMenu()
        saveCurrentProject()
        syncOverlayVideoPreview()
        Toast.makeText(
            this,
            if (copy) "Klip disalin ke layer overlay." else "Klip dipindahkan ke layer overlay.",
            Toast.LENGTH_SHORT
        ).show()
    }


    private fun autoCutLayerClipCount(): Int =
        overlayVideoClips.size + textClipManager.clips.size +
            effectClipManager.clips.size + audioClipManager.clips.size

    private fun showAutoCaptionPopup() {
        val modelReady = AutoCaptionEngine.isModelReady(this)
        val popupContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(22, 22, 22))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(75, 78, 80))
            }
        }
        val title = TextView(this).apply {
            text = "AUTO CAPTION • Bahasa Indonesia"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(4), dp(8), dp(9))
        }
        popupContent.addView(title, LinearLayout.LayoutParams(-1, dp(34)))

        val popup = android.widget.PopupWindow(
            popupContent,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(18).toFloat()
        }

        fun addChoice(label: String, detail: String? = null, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(36, 36, 36))
                    cornerRadius = dp(7).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    popup.dismiss()
                    action()
                }
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
            })
            if (detail != null) {
                row.addView(TextView(this).apply {
                    text = detail
                    textSize = 10f
                    setTextColor(Color.LTGRAY)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            popupContent.addView(row, LinearLayout.LayoutParams(-1, dp(if (detail == null) 42 else 48)).apply {
                bottomMargin = dp(5)
            })
        }

        addChoice(
            if (modelReady) "Model Whisper: SIAP (offline)" else "Unduh model Whisper-small",
            if (modelReady) "Siap digunakan tanpa internet" else "Ukuran unduhan sekitar 360 MB"
        ) {
            if (modelReady) showMessage("Model Whisper sudah siap digunakan offline.")
            else downloadAutoCaptionModel()
        }
        addChoice("Impor cadangan model (.zip)") {
            importAutoCaptionModel.launch(arrayOf("application/zip", "application/octet-stream"))
        }
        addChoice("Simpan cadangan model (.zip)") {
            if (!AutoCaptionEngine.isModelReady(this)) {
                showMessage("Unduh atau impor model terlebih dahulu.")
            } else exportAutoCaptionModel.launch("CUPCAKE-Whisper-small-model.zip")
        }
        addChoice("Buat caption per kata dari timeline") {
            if (!AutoCaptionEngine.isModelReady(this)) {
                showMessage("Impor cadangan model atau unduh model terlebih dahulu.")
            } else {
                val languageModes = arrayOf("Pertahankan ucapan asli • tanpa normalisasi")
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("PILIH GAYA BAHASA")
                    .setItems(languageModes) { _, languageMode ->
                        val captionStyles = arrayOf(
                            "Versi 1 • Satu kata bergantian",
                            "Versi 2 • Empat kata, susunan 2×2",
                            "Versi 3 • Perkata dalam kelompok kalimat"
                        )
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle(languageModes[languageMode])
                            .setItems(captionStyles) { _, captionMode ->
                                runAutoCaptionForTimeline(captionMode, languageMode)
                            }
                            .setNegativeButton("KEMBALI", null)
                            .show()
                    }
                    .setNegativeButton("TUTUP", null)
                    .show()
            }
        }
        popupContent.getChildAt(popupContent.childCount - 1)?.let { last ->
            (last.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = 0
        }

        // Panel mengisi celah antara batas bawah preview dan garis atas menu utama.
        val rootLocation = IntArray(2)
        val previewLocation = IntArray(2)
        val menuLocation = IntArray(2)
        editorOverlayRoot.getLocationOnScreen(rootLocation)
        previewFrameContainer.getLocationOnScreen(previewLocation)
        toolsContainer.getLocationOnScreen(menuLocation)
        val topInRoot = (previewLocation[1] + previewFrameContainer.height - rootLocation[1]).coerceAtLeast(0)
        val availableHeight = (menuLocation[1] - previewLocation[1] - previewFrameContainer.height).coerceAtLeast(dp(120))
        popup.height = availableHeight
        popup.width = editorOverlayRoot.width
        popup.showAtLocation(
            editorOverlayRoot,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            0,
            topInRoot
        )
    }

    private fun downloadAutoCaptionModel() {
        val dialog = android.app.ProgressDialog(this).apply {
            setTitle("Mengunduh Whisper-small")
            setMessage("Model diunduh satu kali dan disimpan di perangkat.")
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            setCancelable(false)
            show()
        }
        autoCutExecutor.execute {
            try {
                AutoCaptionEngine.downloadModel(this) { value ->
                    handler.post { if (!isFinishing && !isDestroyed) dialog.progress = value }
                }
                handler.post {
                    if (!isFinishing && !isDestroyed) {
                        dialog.dismiss()
                        showMessage("Model Whisper berhasil disimpan. Siap digunakan offline.")
                    }
                }
            } catch (error: Exception) {
                handler.post {
                    if (!isFinishing && !isDestroyed) {
                        dialog.dismiss()
                        showMessage("Unduh model gagal: ${error.message}")
                    }
                }
            }
        }
    }

    private fun runAutoCaptionForTimeline(captionMode: Int = 0, languageMode: Int = 0) {
        if (autoCutRunning) {
            showMessage("Proses analisis lain sedang berjalan. Tunggu sampai selesai.")
            return
        }
        val sourceClips = videoClipManager.clips.filter { !it.isImage }.map { it.copy() }
        if (sourceClips.isEmpty()) {
            showMessage("Timeline belum memiliki klip video dengan audio.")
            return
        }

        val progressDialog = android.app.ProgressDialog(this).apply {
            setTitle("AUTO CAPTION")
            setMessage("Menyiapkan transkripsi per kata…")
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            setCancelable(false)
            show()
        }
        autoCutRunning = true
        autoCutExecutor.execute {
            try {
                val wordsByUri = linkedMapOf<String, List<AutoCaptionEngine.Word>>()
                val uniqueUris = sourceClips.map { it.sourceUri }.distinct()
                uniqueUris.forEachIndexed { index, source ->
                    val words = AutoCaptionEngine.transcribe(this, Uri.parse(source)) { stage, percent ->
                        handler.post {
                            if (!isFinishing && !isDestroyed) {
                                if (stage == "AUTO CAPTION") {
                                    val overall = ((index + percent.coerceIn(0, 100) / 100f) /
                                        uniqueUris.size * 100f).toInt().coerceIn(0, 100)
                                    progressDialog.isIndeterminate = false
                                    progressDialog.progress = overall
                                    progressDialog.setMessage(
                                        "AUTO CAPTION • ${percent.coerceIn(0, 100)}% • Sumber ${index + 1}/${uniqueUris.size}"
                                    )
                                } else {
                                    // Pemindaian energi biasanya sangat cepat; tampilkan status saja,
                                    // tanpa persentase yang tidak sempat terbaca.
                                    progressDialog.isIndeterminate = true
                                    progressDialog.setMessage(
                                        "Memeriksa jeda dan energi audio… • Sumber ${index + 1}/${uniqueUris.size}"
                                    )
                                }
                            }
                        }
                    }
                    wordsByUri[source] = words
                }

                val generated = mutableListOf<TextClip>()
                // Posisi versi 2 memakai koordinat relatif terhadap titik tengah preview.
                val previewW = if (::previewFrameContainer.isInitialized) previewFrameContainer.width.toFloat() else 0f
                val previewH = if (::previewFrameContainer.isInitialized) previewFrameContainer.height.toFloat() else 0f
                sourceClips.forEach { clip ->
                    val generatedStartIndex = generated.size
                    val speed = clip.speed.coerceIn(0.25f, 4f)
                    val mapped = wordsByUri[clip.sourceUri].orEmpty().mapNotNull { word ->
                        val sourceStart = maxOf(word.startMs, clip.sourceStartMs)
                        val sourceEnd = minOf(word.endMs, clip.sourceEndMs)
                        if (sourceEnd <= sourceStart || word.text.isBlank()) null else {
                            val start = clip.timelineStartMs +
                                ((sourceStart - clip.sourceStartMs) / speed).toLong()
                            val end = clip.timelineStartMs +
                                ((sourceEnd - clip.sourceStartMs) / speed).toLong()
                            Triple(AutoCaptionTextMode.apply(word.text, languageMode), start.coerceAtLeast(0L), end.coerceAtLeast(start + 40L))
                        }
                    }.sortedBy { it.second }

                    if (captionMode == 0) {
                        mapped.forEach { (word, start, end) ->
                            generated.add(TextClip(text = word, startTimeMs = start,
                                durationMs = (end - start).coerceIn(40L, 1_500L)))
                        }
                    } else if (captionMode == 1) {
                        // Versi 2: satu kelompok maksimal empat kata dengan susunan 2×2.
                        val speechGroups = mutableListOf<MutableList<Triple<String, Long, Long>>>()
                        mapped.forEach { word ->
                            val current = speechGroups.lastOrNull()
                            val previousText = current?.lastOrNull()?.first.orEmpty()
                            val sentenceEnded = previousText
                                .trimEnd('"', '\'', ')', ']', '}', '»', '”', '’')
                                .let { it.endsWith(".") || it.endsWith("?") || it.endsWith("!") || it.endsWith("…") }
                            if (current == null || current.size >= 4 || sentenceEnded ||
                                word.second - current.last().third > 650L) {
                                speechGroups.add(mutableListOf())
                            }
                            speechGroups.last().add(word)
                        }
                        speechGroups.forEach { group ->
                            // Pakai akhir timestamp terjauh agar overlap token tidak
                            // memotong tampilan kata terakhir dalam kelompok.
                            val groupEnd = group.maxOf { it.third }
                            group.forEachIndexed { index, item ->
                                val column = index % 2
                                val row = index / 2
                                val x = if (column == 0) -previewW * 0.22f else previewW * 0.22f
                                // Seluruh teks berada di bawah garis tengah horizontal.
                                val y = previewH * if (row == 0) 0.16f else 0.31f
                                generated.add(TextClip(
                                    text = item.first,
                                    startTimeMs = item.second,
                                    durationMs = (groupEnd - item.second).coerceAtLeast(40L)
                                ).apply {
                                    positionX = x
                                    positionY = y
                                    scale = 0.82f
                                })
                            }
                        }
                    } else {
                        // Versi 3: satu CaptionSegment menjadi satu TextClip.
                        // Segmen dipotong berdasarkan jeda, tanda baca, jumlah kata,
                        // dan panjang karakter agar timeline tetap satu track.
                        val segments = mutableListOf<MutableList<Triple<String, Long, Long>>>()
                        mapped.forEach { word ->
                            val current = segments.lastOrNull()
                            val previous = current?.lastOrNull()
                            val currentText = current.orEmpty().joinToString(" ") { it.first }
                            val candidateText = if (currentText.isEmpty()) word.first else "$currentText ${word.first}"
                            val previousText = previous?.first.orEmpty()
                                .trimEnd('"', '\'', ')', ']', '}', '»', '”', '’')
                            val punctuationEnded = previousText.endsWith(".") ||
                                previousText.endsWith(",") || previousText.endsWith("?") ||
                                previousText.endsWith("!") || previousText.endsWith("…")
                            val silenceGap = previous != null && word.second - previous.third > 350L
                            val wordLimit = current != null && current.size >= 5
                            val characterLimit = current != null && candidateText.length > 30
                            if (current == null || punctuationEnded || silenceGap || wordLimit || characterLimit) {
                                segments.add(mutableListOf())
                            }
                            segments.last().add(word)
                        }

                        val segmentRanges = segments.map { segment ->
                            Triple(
                                segment.joinToString(" ") { it.first },
                                segment.first().second,
                                segment.maxOf { it.third }
                            )
                        }
                        segmentRanges.forEachIndexed { index, segment ->
                            val nextStart = segmentRanges.getOrNull(index + 1)?.second
                            // Segmen berurutan tidak boleh saling tumpang tindih.
                            // Minimal 400 ms agar caption satu kata yang sangat singkat
                            // tetap sempat dibaca. Tetap batasi di awal segmen berikutnya
                            // supaya caption tidak saling tumpang tindih.
                            val minimumEnd = segment.second + 400L
                            val desiredEnd = maxOf(segment.third, minimumEnd)
                            val safeEnd = if (nextStart != null)
                                minOf(desiredEnd, nextStart - 1L)
                            else desiredEnd
                            val duration = (safeEnd - segment.second).coerceAtLeast(40L)
                            generated.add(TextClip(
                                text = segment.first,
                                startTimeMs = segment.second,
                                durationMs = duration
                            ).apply {
                                // Anchor tengah-bawah: baseline area caption berada sekitar 85% tinggi video.
                                positionX = 0f
                                positionY = previewH * 0.35f
                                scale = 1f
                                autoCaptionSegment = true
                            })
                        }
                    }

                    // Simpan rentang waktu sumber agar caption mengikuti clip video
                    // setelah split, trim, pemindahan, atau ripple pada timeline.
                    generated.subList(generatedStartIndex, generated.size).forEach { caption ->
                        val relativeStart = ((caption.startTimeMs - clip.timelineStartMs).coerceAtLeast(0L) * speed).toLong()
                        val relativeEnd = ((caption.endTimeMs - clip.timelineStartMs).coerceAtLeast(0L) * speed).toLong()
                        caption.autoCaptionSourceUri = clip.sourceUri
                        caption.autoCaptionSourceStartMs = (clip.sourceStartMs + relativeStart)
                            .coerceIn(clip.sourceStartMs, clip.sourceEndMs - 1L)
                        caption.autoCaptionSourceEndMs = (clip.sourceStartMs + relativeEnd)
                            .coerceIn(caption.autoCaptionSourceStartMs + 1L, clip.sourceEndMs)
                    }
                }

                handler.post {
                    autoCutRunning = false
                    if (isFinishing || isDestroyed) return@post
                    progressDialog.dismiss()
                    if (generated.isEmpty()) {
                        showMessage("Tidak ada kata bertimestamp yang bisa ditempatkan ke timeline.")
                        return@post
                    }
                    pushUndoSnapshot()
                    generated.forEach { textClipManager.add(it) }
                    activeLayerGroup = "TEXT"
                    selectedTextClipId = null
                    selectedAudioClipId = null
                    selectedEffectClipId = null
                    refreshTextTracks()
                    updateTextPreview()
                    saveCurrentProject()
                    updateToolMenu()
                    val captionResult = when (captionMode) {
                        1 -> "Caption empat kata 2×2 ditambahkan ke layer Text."
                        2 -> "Caption perkata dalam kelompok kalimat ditambahkan ke layer Text."
                        else -> "Caption satu kata ditambahkan ke layer Text."
                    }
                    showMessage(
                        "AUTO CAPTION : BERHASIL\\nAUDIO SCANNING : DIGUNAKAN\\n$captionResult"
                    )
                }
            } catch (error: Exception) {
                handler.post {
                    autoCutRunning = false
                    if (!isFinishing && !isDestroyed) {
                        progressDialog.dismiss()
                        showMessage("AUTO CAPTION gagal: ${error.message}")
                    }
                }
            }
        }
    }

    private fun formatActionCutTime(ms: Long): String = String.format(Locale.US, "%02d:%02d", ms / 60000L, (ms / 1000L) % 60L)

    private fun actionCutFormatTime(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0L) / 1000L)
        return String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L)
    }

    private fun showActionCutPopup() {
        if (actionCutRunning) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18)); setStroke(dp(1), Color.rgb(55, 55, 55)); cornerRadius = dp(14).toFloat()
            }
        }
        fun section(label: String) {
            root.addView(TextView(this).apply {
                text = label; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(green); setPadding(0, dp(9), 0, dp(4))
            })
        }
        fun button(label: String, action: () -> Unit) = TextView(this).apply {
            text = label; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(6), dp(9), dp(6), dp(9))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(34, 34, 34)); setStroke(dp(1), Color.rgb(75, 75, 75)); cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { action() }
        }
        root.addView(TextView(this).apply {
            text = "Scan gambar target lalu potong otomatis. Hasil potongan tetap bisa di-trim manual di timeline."
            textSize = 11f; setTextColor(Color.LTGRAY)
        })
        section("KONFIRMASI ANGKA / TEKS (OCR)")
        root.addView(android.widget.CheckBox(this).apply {
            text = "Deteksi kenaikan kill point"; textSize = 11f; setTextColor(Color.WHITE)
            buttonTintList = android.content.res.ColorStateList.valueOf(green)
            isChecked = actionCutUsePointOcr
            setOnCheckedChangeListener { _, checked -> actionCutUsePointOcr = checked }
        })
        root.addView(TextView(this).apply {
            text = "Angka point bebas: nilai berapa pun dapat menjadi konfirmasi. Tengkorak tetap wajib terdeteksi."
            textSize = 10f; setTextColor(Color.LTGRAY)
        })
        root.addView(android.widget.CheckBox(this).apply {
            text = "Deteksi nama pemain"; textSize = 11f; setTextColor(Color.WHITE)
            buttonTintList = android.content.res.ColorStateList.valueOf(green)
            isChecked = actionCutUsePlayerNameOcr
            setOnCheckedChangeListener { _, checked -> actionCutUsePlayerNameOcr = checked }
        })
        val playerNameInput = EditText(this).apply {
            hint = "Masukkan nama persis seperti di game"
            setText(actionCutPlayerName); setSingleLine(true); textSize = 11f
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        root.addView(playerNameInput, LinearLayout.LayoutParams(-1, dp(40)))
        root.addView(TextView(this).apply {
            text = "Area point memakai kotak referensi tengkorak yang sama. Pastikan kotak referensi mencakup tengkorak dan angka point."
            textSize = 10f; setTextColor(Color.LTGRAY)
        })
        root.addView(button("ATUR AREA NAMA PEMAIN") { captureActionCutOcrRegion(false) },
            LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(4) })
        playerNameInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { actionCutPlayerName = s?.toString().orEmpty() }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        section("GAMBAR REFERENSI")
        val refs = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (actionCutReferences.isEmpty()) {
            refs.addView(TextView(this).apply {
                text = "Belum ada target. Contoh: BASOKA, KILL, HEADSHOT."
                textSize = 11f; setTextColor(Color.GRAY); gravity = Gravity.CENTER
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
        } else actionCutReferences.forEach { ref ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(5), dp(6), dp(5))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(27, 27, 27)); cornerRadius = dp(8).toFloat()
                }
            }
            row.addView(ImageView(this).apply {
                setImageBitmap(ref.bitmap); scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            row.addView(TextView(this).apply {
                text = ref.name + (if (ref.sourceTimeMs != null) " • Preview " + formatActionCutTime(ref.sourceTimeMs) + " • ROI khusus" else " • Impor • seluruh frame")
                textSize = 11f; setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            if (ref.id != "builtin_skull") row.addView(TextView(this).apply {
                text = "✕"; textSize = 17f; setTextColor(Color.RED); setPadding(dp(10), dp(5), dp(5), dp(5))
                setOnClickListener {
                    actionCutReferences.removeAll { it.id == ref.id }
                    actionCutDetections.clear(); actionCutSelectedMatchKeys.clear()
                    showActionCutPopup()
                }
            })
            refs.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        root.addView(refs)
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val refButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        refButtons.addView(button("＋ PILIH REFERENSI TENGKORAK") {
            dialog?.dismiss(); pickActionCutImage.launch(arrayOf("image/*"))
        }, LinearLayout.LayoutParams(-1, dp(40)))
        root.addView(refButtons)

        section("AREA PENCARIAN")
        root.addView(TextView(this).apply {
            text = "Untuk rekaman gameplay 1:1, area tengkorak sudah ditetapkan otomatis di HUD tengah-bawah. Scanner hanya mencari di area kecil itu; impor satu gambar referensi tengkorak, tanpa memilih kotak area dari preview."
            textSize = 10f; setTextColor(Color.LTGRAY)
        })
        section("JARAK POTONG DI SEKITAR KEJADIAN")
        fun durationSlider(label: String, initial: Int, changed: (Int) -> Unit) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val value = TextView(this).apply {
                text = String.format(Locale.US, "%.1f dtk", initial / 1000f)
                textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(green)
            }
            line.addView(TextView(this).apply { text = label; textSize = 11f; setTextColor(Color.WHITE) },
                LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(value); root.addView(line)
            root.addView(SeekBar(this).apply {
                max = 100; progress = initial / 100
                progressTintList = android.content.res.ColorStateList.valueOf(green)
                thumbTintList = android.content.res.ColorStateList.valueOf(green)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                        changed(p * 100); value.text = String.format(Locale.US, "%.1f dtk", p / 10f)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }, LinearLayout.LayoutParams(-1, dp(34)))
        }
        durationSlider("Sebelum kejadian", actionCutBeforeMs) { actionCutBeforeMs = it }
        durationSlider("Sesudah kejadian", actionCutAfterMs) { actionCutAfterMs = it }
        section("KECEPATAN SCAN FRAME")
        val samplingText = TextView(this).apply {
            text = String.format(Locale.US, "%.2f detik / frame", actionCutScanIntervalMs / 1000f)
            textSize = 11f; setTextColor(green); gravity = Gravity.END
        }
        root.addView(samplingText)
        root.addView(SeekBar(this).apply {
            max = 27
            progress = ((actionCutScanIntervalMs - 150) / 50).coerceIn(0, 27)
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    actionCutScanIntervalMs = 150 + p * 50
                    samplingText.text = String.format(Locale.US, "%.2f detik / frame", actionCutScanIntervalMs / 1000f)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(-1, dp(34)))
        root.addView(TextView(this).apply {
            text = "Lebih rapat = lebih teliti tetapi lebih lama. Lebih renggang = scan lebih cepat, namun aksi singkat bisa terlewat."
            textSize = 9f; setTextColor(Color.GRAY)
        })

        section("KEPEKAAN DETEKSI")
        val sensitivityText = TextView(this).apply {
            text = "$actionCutSensitivity%"; textSize = 11f; setTextColor(green); gravity = Gravity.END
        }
        root.addView(sensitivityText)
        root.addView(SeekBar(this).apply {
            max = 100; progress = actionCutSensitivity
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    actionCutSensitivity = p; sensitivityText.text = "$p%"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(-1, dp(34)))

        section("HASIL SCAN")
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (actionCutDetections.isEmpty()) {
            results.addView(TextView(this).apply {
                text = "Belum ada hasil scan."; textSize = 10f; setTextColor(Color.GRAY)
            })
        } else {
            results.addView(TextView(this).apply {
                text = actionCutDetections.size.toString() + " titik kejadian terdeteksi. Semua akan dipotong otomatis."
                textSize = 10f; setTextColor(Color.LTGRAY)
            })
            actionCutDetections.forEach { match ->
                results.addView(TextView(this).apply {
                    text = match.targetName + " • " + formatActionCutTime(match.sourceTimeMs) +
                        " • " + match.score + "% • " + match.positionLabel +
                        " • " + String.format(Locale.US, "%.1f%% × %.1f%% frame", match.widthRatio * 100f, match.heightRatio * 100f)
                    textSize = 11f; setTextColor(Color.WHITE); setPadding(dp(2), dp(3), dp(2), dp(3))
                })
            }
        }
        root.addView(ScrollView(this).apply { addView(results) }, LinearLayout.LayoutParams(-1, dp(140)))
        root.addView(button("TERAPKAN CUT  •  SCAN + POTONG OTOMATIS") {
            dialog?.dismiss(); startActionCutScan()
        }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })

        dialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("ACTION CUT")
            .setView(ScrollView(this).apply { isFillViewport = true; addView(root) })
            .setNegativeButton("TUTUP", null).create()
        dialog?.setOnShowListener {
            dialog?.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18)); setStroke(dp(1), Color.rgb(55, 55, 55)); cornerRadius = dp(14).toFloat()
            })
            dialog?.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.LTGRAY)
            dialog?.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(),
                (resources.displayMetrics.heightPixels * 0.82f).toInt())
        }
        dialog?.show()
    }

    private fun startActionCutScan() {
        if (actionCutRunning || autoCutRunning) return
        if (actionCutReferences.isEmpty()) { showMessage("Tambahkan gambar referensi tengkorak/objek kill terlebih dahulu. Point dan nama pemain hanya sebagai konfirmasi."); return }
        if (autoCutLayerClipCount() > 0) {
            showMessage("Kosongkan layer audio, text, effect, dan overlay sebelum ACTION CUT agar sinkronisasi aman.")
            return
        }
        if (actionCutUsePlayerNameOcr && !actionCutNameRoiConfigured) { showMessage("Pilih area layar NAMA PEMAIN terlebih dahulu."); return }
        val clips = videoClipManager.clips.map { it.copy() }.filter { !it.isImage }
        if (clips.isEmpty()) { showMessage("Tidak ada video di timeline utama."); return }
        val templates = actionCutReferences.map { ref ->
            val calibrationSourceTimeMs = ref.sourceTimeMs?.let { previewTimeMs ->
                clips.firstOrNull { previewTimeMs >= it.timelineStartMs && previewTimeMs < it.timelineEndMs }
                    ?.let { sourceClip ->
                        sourceClip.sourceStartMs +
                            ((previewTimeMs - sourceClip.timelineStartMs) * sourceClip.speed).toLong()
                    }
            }
            ActionCutTemplate(
                ref.id, ref.name, ref.bitmap,
                ref.roiLeft, ref.roiTop, ref.roiRight, ref.roiBottom,
                calibrationSourceTimeMs
            )
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        actionCutCancelFlag = cancelled; actionCutRunning = true
        // Simpan posisi visual lalu hentikan seluruh sesi editor, termasuk callback
        // scrub/proxy otomatis. Cache proxy tidak dihapus; hanya decoder aktif dilepas.
        if (isLayerTailPlaying) pauseLayerTailPlayback()
        val scanPositionMs = when {
            isLayerTailPositionActive -> layerTailPositionMs
            dedicatedScrubProxyActive || isTimelineScrubbing -> timelineController.positionMs
            else -> currentTimelinePosition()
        }.coerceIn(0L, projectDurationMs())
        timelineController.setPosition(scanPositionMs)
        pauseAutomaticScrubProxy("action-cut-scan")
        resetScrubSessionForProjectSwitch("action-cut-scan")
        player.pause(); player.playWhenReady = false
        dedicatedScrubPlayer?.pause()
        overlayPreviewSessions.values.forEach { session -> runCatching { session.player.pause() } }
        hideScrubPreviewFrame()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(16), dp(18), dp(10))
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        val status = TextView(this).apply { text = "ACTION CUT aktif di layar • editor dijeda sementara"; textSize = 12f; setTextColor(Color.WHITE) }
        val percent = TextView(this).apply { text = "0%"; textSize = 12f; setTextColor(green); gravity = Gravity.END }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = android.content.res.ColorStateList.valueOf(green)
        }
        val cancel = TextView(this).apply {
            text = "BATALKAN"; gravity = Gravity.CENTER; textSize = 12f; setTextColor(Color.WHITE)
            setOnClickListener { cancelled.set(true); text = "MEMBATALKAN..."; isEnabled = false }
        }
        box.addView(status); box.addView(percent); box.addView(bar, LinearLayout.LayoutParams(-1, dp(8)))
        box.addView(cancel, LinearLayout.LayoutParams(-1, dp(44)))
        val progressDialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(box).create()
        progressDialog.setCancelable(false); progressDialog.setCanceledOnTouchOutside(false)
        progressDialog.setOnDismissListener {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        progressDialog.show()
        progressDialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progressDialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.86f).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT)

        autoCutExecutor.execute {
            try {
                val matches = mutableListOf<ActionCutMatch>()
                clips.forEachIndexed { index, clip ->
                    if (cancelled.get()) throw InterruptedException("Dibatalkan")
                    if (templates.isNotEmpty()) {
                        matches.addAll(ActionCutTemplateScanner.scanClip(
                            this, clip, templates, actionCutSensitivity, actionCutScanIntervalMs, cancelled
                        ) { local ->
                            val total = (((index + local / 200f) / clips.size) * 100f).toInt().coerceIn(0, 99)
                            handler.post {
                                if (actionCutRunning && !isFinishing && !isDestroyed) {
                                    bar.progress = total; percent.text = "$total%"
                                    status.text = "Deteksi objek • video " + (index + 1) + "/" + clips.size
                                }
                            }
                        })
                    }
                    val skullCandidateTimes = matches.filter {
                        it.clipId == clip.id && !it.targetId.startsWith("ocr_")
                    }.map { it.sourceTimeMs }.distinct()
                    if (skullCandidateTimes.isNotEmpty() &&
                        (actionCutUsePointOcr || (actionCutUsePlayerNameOcr && actionCutPlayerName.isNotBlank()))) {
                        val sharedSkullPointRoi = actionCutReferences.firstOrNull { it.sourceTimeMs != null }
                        val settings = ActionCutOcrSettings(
                            playerName = if (actionCutUsePlayerNameOcr) actionCutPlayerName.trim() else "",
                            minimumPoints = 1,
                            pointsLeft = ActionCutTemplateScanner.POINT_ROI_LEFT,
                            pointsTop = ActionCutTemplateScanner.POINT_ROI_TOP,
                            pointsRight = ActionCutTemplateScanner.POINT_ROI_RIGHT,
                            pointsBottom = ActionCutTemplateScanner.POINT_ROI_BOTTOM,
                            nameLeft = actionCutNameRoi.left, nameTop = actionCutNameRoi.top,
                            nameRight = actionCutNameRoi.right, nameBottom = actionCutNameRoi.bottom
                        )
                        val ocrEvents = ActionCutOcrScanner.scanClip(
                            this, clip, settings, actionCutScanIntervalMs, cancelled, skullCandidateTimes
                        ) { local ->
                            val total = (((index + 0.5f + local / 200f) / clips.size) * 100f).toInt().coerceIn(0, 99)
                            handler.post {
                                if (actionCutRunning && !isFinishing && !isDestroyed) {
                                    bar.progress = total; percent.text = "$total%"
                                    status.text = "OCR poin/nama • video " + (index + 1) + "/" + clips.size
                                }
                            }
                        }
                        ocrEvents.forEach { event ->
                            if ((event.evidence == "POINT" && actionCutUsePointOcr) ||
                                (event.evidence == "PLAYER_NAME" && actionCutUsePlayerNameOcr)) {
                                matches.add(ActionCutMatch(
                                    clipId = clip.id,
                                    targetId = "ocr_" + event.evidence.lowercase(),
                                    targetName = if (event.evidence == "POINT") "KILL POINT" else "NAMA PEMAIN",
                                    sourceTimeMs = event.startMs,
                                    score = event.confidence,
                                    eventEndMs = event.endMs
                                ))
                            }
                        }
                    }
                }
                if (cancelled.get()) throw InterruptedException("Dibatalkan")
                handler.post {
                    progressDialog.dismiss(); actionCutRunning = false; actionCutCancelFlag = null
                    // Kelompokkan frame berdekatan dari target yang sama dan pilih skor tertinggi.
                    val bestMatches = matches.groupBy { it.clipId + "|" + it.targetId }
                        .values.flatMap { group ->
                            val ordered = group.sortedBy { it.sourceTimeMs }
                            val clusters = mutableListOf<MutableList<ActionCutMatch>>()
                            ordered.forEach { item ->
                                val last = clusters.lastOrNull()
                                if (last == null || item.sourceTimeMs - last.last().sourceTimeMs >
                                    maxOf(900L, actionCutScanIntervalMs.toLong() + 350L)) {
                                    clusters.add(mutableListOf(item))
                                } else last.add(item)
                            }
                            clusters.mapNotNull { cluster -> cluster.maxByOrNull { it.score } }
                        }
                    // TENGKORAK/OBJEK adalah pemicu wajib. OCR tidak pernah membuat event
                    // sendiri; point dan nama hanya menguatkan objek yang sudah ditemukan.
                    val objectMatches = bestMatches.filterNot { it.targetId.startsWith("ocr_") }
                    val pointEvidence = bestMatches.filter { it.targetId == "ocr_point" }
                    val nameEvidence = bestMatches.filter { it.targetId == "ocr_player_name" }
                    val confirmedObjects = objectMatches.map { skull ->
                        val nearbyPoint = if (actionCutUsePointOcr) pointEvidence.firstOrNull { evidence ->
                            evidence.clipId == skull.clipId &&
                                kotlin.math.abs(evidence.sourceTimeMs - skull.sourceTimeMs) <= 2500L
                        } else null
                        // Nama pemain dipakai sebagai fallback jika point tidak terbaca/
                        // tidak meyakinkan di sekitar deteksi objek.
                        val nearbyName = if (nearbyPoint == null && actionCutUsePlayerNameOcr) {
                            nameEvidence.firstOrNull { evidence ->
                                evidence.clipId == skull.clipId &&
                                    kotlin.math.abs(evidence.sourceTimeMs - skull.sourceTimeMs) <= 2500L
                            }
                        } else null
                        when {
                            nearbyPoint != null -> skull.copy(
                                score = (skull.score + 5).coerceAtMost(100),
                                targetName = skull.targetName + " • POINT OK"
                            )
                            nearbyName != null -> skull.copy(
                                score = (skull.score + 3).coerceAtMost(100),
                                targetName = skull.targetName + " • NAMA OK"
                            )
                            else -> skull
                        }
                    }
                    // Kelompokkan hanya deteksi objek/tengkorak. OCR tidak menggeser
                    // timestamp, tidak memperpanjang event, dan tidak bisa membuat cut.
                    val fusedMatches = confirmedObjects.groupBy { it.clipId }.values.flatMap { clipMatches ->
                        val ordered = clipMatches.sortedBy { it.sourceTimeMs }
                        val groups = mutableListOf<MutableList<ActionCutMatch>>()
                        ordered.forEach { item ->
                            val current = groups.lastOrNull()
                            val previousEnd = current?.maxOfOrNull { it.eventEndMs ?: it.sourceTimeMs }
                            if (current == null || item.sourceTimeMs - (previousEnd ?: current.last().sourceTimeMs) >
                                maxOf(1500L, actionCutScanIntervalMs.toLong() * 2L)) {
                                groups.add(mutableListOf(item))
                            } else current.add(item)
                        }
                        groups.map { group ->
                            if (group.size == 1) group.first() else {
                                val first = group.minByOrNull { it.sourceTimeMs }!!
                                val best = group.maxByOrNull { it.score }!!
                                val lastEnd = group.maxOf { it.eventEndMs ?: it.sourceTimeMs }
                                first.copy(
                                    targetId = "kill_object_" + first.clipId + "_" + first.sourceTimeMs,
                                    targetName = best.targetName,
                                    score = group.maxOf { it.score },
                                    eventEndMs = lastEnd
                                )
                            }
                        }
                    }
                    actionCutDetections.clear()
                    actionCutDetections.addAll(fusedMatches.sortedBy { match ->
                        val clip = clips.firstOrNull { it.id == match.clipId }
                        (clip?.timelineStartMs ?: 0L) + ((match.sourceTimeMs - (clip?.sourceStartMs ?: 0L)) /
                            (clip?.speed ?: 1f)).toLong()
                    })
                    actionCutSelectedMatchKeys.clear()
                    actionCutDetections.forEach { match ->
                        actionCutSelectedMatchKeys.add(match.clipId + "|" + match.targetId + "|" + match.sourceTimeMs)
                    }
                    if (actionCutDetections.isEmpty()) {
                        restoreActionCutEditor(scanPositionMs, rebuildMainPreview = true)
                        showActionCutPopup()
                        handler.postDelayed({
                            if (!isFinishing && !isDestroyed) showMessage("Tidak ditemukan kecocokan. Coba crop referensi lebih rapat atau naikkan kepekaan deteksi.")
                        }, 350L)
                    } else {
                        val cutPosition = applyActionCutSelection(
                            actionCutBeforeMs.toLong(), actionCutAfterMs.toLong()
                        )
                        if (cutPosition != null) {
                            // Hasil ACTION CUT bisa jauh lebih pendek dari video asal.
                            // Pulihkan preview pada posisi valid di hasil baru, bukan
                            // posisi scan lama yang mungkin sudah berada di ujung timeline.
                            restoreActionCutEditor(cutPosition, rebuildMainPreview = true)
                        } else {
                            restoreActionCutEditor(0L, rebuildMainPreview = true)
                        }
                    }
                }
            } catch (error: Exception) {
                val wasCancelled = cancelled.get() || error is InterruptedException
                handler.post {
                    progressDialog.dismiss(); actionCutRunning = false; actionCutCancelFlag = null
                    if (!isFinishing && !isDestroyed) restoreActionCutEditor(scanPositionMs, rebuildMainPreview = true)
                    if (!wasCancelled && !isFinishing && !isDestroyed) {
                        showMessage("ACTION CUT gagal: " + (error.localizedMessage ?: error.javaClass.simpleName))
                    }
                    if (wasCancelled && !isFinishing && !isDestroyed) showActionCutPopup()
                }
            }
        }
    }

    private fun restoreActionCutEditor(positionMs: Long, rebuildMainPreview: Boolean) {
        if (isFinishing || isDestroyed) return
        val safePosition = positionMs.coerceIn(0L, projectDurationMs())
        handler.removeCallbacks(layerTailPlaybackRunnable)
        isLayerTailPlaying = false
        layerTailPositionMs = safePosition
        isLayerTailPositionActive = safePosition >= videoClipManager.durationMs &&
            safePosition < projectDurationMs()
        setLayerTailPreview(isLayerTailPositionActive)
        timelineController.setPosition(safePosition)
        if (::playerView.isInitialized && ::player.isInitialized) playerView.player = player
        if (rebuildMainPreview) {
            refreshEditedPreview(safePosition)
        } else {
            syncOverlayVideoPreview()
            updateTime()
        }
        scheduleAutomaticScrubProxyResume("action-cut-finished")
        updatePlayButton()
    }

    private fun applyActionCutSelection(beforeMs: Long, afterMs: Long): Long? {
        if (actionCutSelectedMatchKeys.isEmpty()) { showMessage("Pilih minimal satu kejadian."); return null }
        if (autoCutLayerClipCount() > 0) {
            showMessage("Kosongkan layer audio, text, effect, dan overlay sebelum menerapkan ACTION CUT.")
            return null
        }
        val originals = videoClipManager.clips.map { it.copy() }
        val selected = actionCutDetections.filter {
            actionCutSelectedMatchKeys.contains(it.clipId + "|" + it.targetId + "|" + it.sourceTimeMs)
        }.groupBy { it.clipId }
        val result = mutableListOf<VideoClip>()
        val firstIds = mutableMapOf<String, String>()
        val lastIds = mutableMapOf<String, String>()
        var eventCount = 0
        originals.forEach { clip ->
            if (clip.isImage) {
                result.add(clip); firstIds[clip.id] = clip.id; lastIds[clip.id] = clip.id
            } else {
                // Slider ACTION CUT memakai satuan waktu timeline. Koordinat deteksi
                // dan batas klip berada pada waktu sumber, jadi padding harus dikonversi
                // dengan speed agar durasi hasil tetap sesuai nilai yang dipilih.
                val sourcePaddingBeforeMs =
                    (beforeMs * clip.speed.coerceIn(0.25f, 4f)).toLong()
                val sourcePaddingAfterMs =
                    (afterMs * clip.speed.coerceIn(0.25f, 4f)).toLong()
                val ranges = selected[clip.id].orEmpty().mapNotNull { match ->
                    val a = (match.sourceTimeMs - sourcePaddingBeforeMs)
                        .coerceAtLeast(clip.sourceStartMs)
                    val eventEnd = match.eventEndMs ?: match.sourceTimeMs
                    val b = (eventEnd + sourcePaddingAfterMs)
                        .coerceAtMost(clip.sourceStartMs + clip.durationMs)
                    if (b - a >= 250L) a..b else null
                }.sortedBy { it.first }
                val merged = mutableListOf<LongRange>()
                ranges.forEach { range ->
                    val previous = merged.lastOrNull()
                    if (previous != null && range.first <= previous.last + 250L) {
                        merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
                    } else merged.add(range)
                }
                val generated = merged.map { range ->
                    clip.copy(id = java.util.UUID.randomUUID().toString(),
                        sourceStartMs = range.first, durationMs = range.last - range.first)
                }.filter { it.durationMs >= 250L }
                result.addAll(generated)
                if (generated.isNotEmpty()) {
                    firstIds[clip.id] = generated.first().id; lastIds[clip.id] = generated.last().id
                    eventCount += selected[clip.id].orEmpty().size
                }
            }
        }
        if (result.none { !it.isImage }) { showMessage("Tidak ada bagian video valid untuk dipertahankan."); return null }
        val transitions = videoClipManager.transitions.mapNotNull { old ->
            val left = lastIds[old.leftClipId] ?: return@mapNotNull null
            val right = firstIds[old.rightClipId] ?: return@mapNotNull null
            old.copy(leftClipId = left, rightClipId = right)
        }
        pushUndoSnapshot()
        videoClipManager.clips.clear(); videoClipManager.clips.addAll(result)
        videoClipManager.transitions.clear(); videoClipManager.transitions.addAll(transitions)
        videoClipManager.recalculateTimeline()
        selectedVideoClipId = videoClipManager.clips.firstOrNull { !it.isImage }?.id
            ?: videoClipManager.clips.firstOrNull()?.id
        selectedAudioClipId = null; videoSelected = false
        if (::timeline.isInitialized) timeline.selectClip(selectedVideoClipId)
        // Setelah timeline dihitung ulang, posisi scan lama mungkin sudah melewati
        // durasi video hasil cut. Jangan seek tepat ke STATE_ENDED karena preview
        // akan menampilkan frame terakhir seolah-olah macet.
        val target = timelineController.positionMs.coerceIn(
            0L, (videoClipManager.durationMs - 1L).coerceAtLeast(0L)
        )
        timelineController.positionMs = target
        timelineController.centerPlayhead()
        saveCurrentProject(); updateToolMenu()
        actionCutDetections.clear(); actionCutSelectedMatchKeys.clear()
        showMessage("ACTION CUT selesai. " + eventCount + " kejadian dipertahankan. Undo tersedia.")
        return target
    }

    private fun captureActionCutOcrRegion(forPoints: Boolean) {
        if (!::playerView.isInitialized) { showMessage("Preview belum siap."); return }
        val texture = playerView.videoSurfaceView as? android.view.TextureView
        val bitmap = runCatching { texture?.bitmap }.getOrNull()
            ?: (scrubPreviewImageView?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            ?: (mainStillImageView?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (bitmap == null) { showMessage("Frame preview belum tersedia. Geser playhead ke frame yang menampilkan poin/nama, lalu coba lagi."); return }
        val label = if (forPoints) "KILL POINT" else "NAMA PEMAIN"
        showActionCutCropDialog(bitmap.copy(Bitmap.Config.ARGB_8888, false), null, true) { roi ->
            if (forPoints) {
                actionCutPointsRoi = roi
                actionCutPointsRoiConfigured = true
            } else {
                actionCutNameRoi = roi
                actionCutNameRoiConfigured = true
            }
            showMessage("Area OCR " + label + " berhasil disimpan.")
        }
    }

    private fun captureActionCutPreviewFrame() {
        if (!::playerView.isInitialized) { showMessage("Preview belum siap."); return }
        val texture = playerView.videoSurfaceView as? android.view.TextureView
        val bitmap = runCatching { texture?.bitmap }.getOrNull()
            ?: (scrubPreviewImageView?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            ?: (mainStillImageView?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (bitmap == null) {
            showMessage("Frame preview belum tersedia. Geser playhead ke frame video, tunggu gambar tampil, lalu coba lagi.")
            return
        }
        val time = if (::timelineController.isInitialized) timelineController.positionMs else currentTimelinePosition()
        showActionCutCropDialog(bitmap.copy(Bitmap.Config.ARGB_8888, false), time, useSelectionAsRoi = true)
    }

    private fun showActionCutCropDialog(source: Bitmap, sourceTimeMs: Long?, useSelectionAsRoi: Boolean, onRoiSelected: ((RectF) -> Unit)? = null) {
        class CropSelector(context: Context, private val image: Bitmap) : View(context) {
            val selected = RectF()
            private val imageRect = RectF()
            private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
            private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = green; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
            }
            private var dragging = false
            private var startX = 0f
            private var startY = 0f
            private fun updateImageRect() {
                val scale = min(width.toFloat() / image.width, height.toFloat() / image.height)
                val w = image.width * scale; val h = image.height * scale
                imageRect.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas); updateImageRect(); canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(image, null, imageRect, bitmapPaint)
                if (!selected.isEmpty) {
                    val outside = Path().apply {
                        fillType = Path.FillType.EVEN_ODD
                        addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                        addRect(selected, Path.Direction.CW)
                    }
                    canvas.drawPath(outside, shadePaint); canvas.drawRect(selected, borderPaint)
                } else {
                    val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = dp(12).toFloat(); textAlign = Paint.Align.CENTER }
                    canvas.drawText("Tarik jari untuk memilih area gambar", width / 2f, height - dp(14).toFloat(), hint)
                }
            }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                updateImageRect()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val x = event.x.coerceIn(imageRect.left, imageRect.right)
                        val y = event.y.coerceIn(imageRect.top, imageRect.bottom)
                        startX = x; startY = y
                        selected.set(x, y, x, y); dragging = true; invalidate(); return true
                    }
                    MotionEvent.ACTION_MOVE -> if (dragging) {
                        val x = event.x.coerceIn(imageRect.left, imageRect.right)
                        val y = event.y.coerceIn(imageRect.top, imageRect.bottom)
                        selected.set(min(startX, x), min(startY, y), max(startX, x), max(startY, y))
                        invalidate(); return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        if (selected.width() < dp(8) || selected.height() < dp(8)) selected.setEmpty()
                        invalidate(); return true
                    }
                }
                return true
            }
            fun normalizedSelection(): RectF {
                if (selected.isEmpty || !useSelectionAsRoi) return RectF(0f, 0f, 1f, 1f)
                return RectF(
                    ((selected.left - imageRect.left) / imageRect.width()).coerceIn(0f, 1f),
                    ((selected.top - imageRect.top) / imageRect.height()).coerceIn(0f, 1f),
                    ((selected.right - imageRect.left) / imageRect.width()).coerceIn(0f, 1f),
                    ((selected.bottom - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
                )
            }
            fun croppedBitmap(): Bitmap {
                if (selected.isEmpty) return image.copy(Bitmap.Config.ARGB_8888, false)
                val sx = image.width / imageRect.width(); val sy = image.height / imageRect.height()
                val left = ((selected.left - imageRect.left) * sx).toInt().coerceIn(0, image.width - 1)
                val top = ((selected.top - imageRect.top) * sy).toInt().coerceIn(0, image.height - 1)
                val right = ((selected.right - imageRect.left) * sx).toInt().coerceIn(left + 1, image.width)
                val bottom = ((selected.bottom - imageRect.top) * sy).toInt().coerceIn(top + 1, image.height)
                return Bitmap.createBitmap(image, left, top, right - left, bottom - top)
            }
        }
        val selector = CropSelector(this, source)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(4)); setBackgroundColor(Color.rgb(18, 18, 18))
            addView(selector, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(TextView(this@MainActivity).apply {
                text = if (onRoiSelected != null) "Pilih area layar khusus untuk OCR. Area ini disimpan terpisah dari parameter lainnya." else if (useSelectionAsRoi) "Pada frame preview, pilih kotak lokasi objek. Kotak ini menjadi ROI sekaligus gambar referensi target." else "Pilih bagian penting pada gambar referensi. Karena lokasi target belum ditentukan dari preview, pencarian memakai seluruh frame."
                textSize = 10f; setTextColor(Color.LTGRAY); setPadding(dp(4), dp(8), dp(4), dp(6))
            })
        }
        val cropDialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("PILIH AREA REFERENSI")
            .setView(content).setNegativeButton("BATAL", null).setPositiveButton("GUNAKAN AREA", null).create()
        cropDialog.setOnShowListener {
            cropDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).apply {
                setTextColor(green)
                setOnClickListener {
                    val cropped = selector.croppedBitmap()
                    val roi = selector.normalizedSelection()
                    cropDialog.dismiss()
                    if (onRoiSelected != null) onRoiSelected(roi)
                    else showActionCutReferenceNameDialog(cropped, sourceTimeMs, roi)
                }
            }
            cropDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.LTGRAY)
            cropDialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            cropDialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(),
                (resources.displayMetrics.heightPixels * 0.72f).toInt())
        }
        cropDialog.show()
    }

    private fun showActionCutReferenceNameDialog(bitmap: Bitmap, sourceTimeMs: Long?, roi: RectF = RectF(0f, 0f, 1f, 1f)) {
        val input = EditText(this).apply {
            hint = "Contoh: BASOKA / KILL / HEADSHOT"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setSingleLine(true); setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(35, 35, 35)); setStroke(dp(1), Color.rgb(75, 75, 75)); cornerRadius = dp(8).toFloat()
            }
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("NAMA TARGET").setView(input)
            .setNegativeButton("BATAL", null).setPositiveButton("SIMPAN", null).create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).apply {
                setTextColor(green)
                setOnClickListener {
                    val name = input.text.toString().trim().ifBlank { "TARGET ${actionCutReferences.size + 1}" }
                    actionCutReferences.add(ActionCutReference(java.util.UUID.randomUUID().toString(), name, bitmap, sourceTimeMs, roi.left, roi.top, roi.right, roi.bottom))
                    actionCutDetections.clear(); actionCutSelectedMatchKeys.clear()
                    dialog.dismiss(); showActionCutPopup()
                }
            }
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.LTGRAY)
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }
        dialog.show()
    }

    private fun showAutoCutPopup() {
        if (autoCutRunning) {
            showMessage("AUTO CUT sedang berjalan. Tunggu sampai proses selesai atau batalkan prosesnya.")
            return
        }
        if (autoCutLayerClipCount() > 0) {
            showMessage("AUTO CUT hanya dapat digunakan jika semua layer kosong.")
            return
        }
        if (videoClipManager.clips.none { !it.isImage }) {
            showMessage("Tidak ada clip video di timeline utama untuk dianalisis.")
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        val pages = FrameLayout(this)
        val speechPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val effectPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        var activePage = 0

        fun addSlider(parent: LinearLayout, title: String, description: String,
                      maxValue: Int, initial: Int, valueText: (Int) -> String,
                      changed: (Int) -> Unit) {
            val heading = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            heading.addView(TextView(this).apply {
                text = title; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val value = TextView(this).apply {
                text = valueText(initial); textSize = 12f; setTextColor(green)
            }
            heading.addView(value)
            parent.addView(heading)
            parent.addView(TextView(this).apply {
                text = description; textSize = 10f; setTextColor(Color.LTGRAY)
                setPadding(0, dp(3), 0, 0)
            })
            parent.addView(SeekBar(this).apply {
                max = maxValue; progress = initial
                progressTintList = android.content.res.ColorStateList.valueOf(green)
                thumbTintList = android.content.res.ColorStateList.valueOf(green)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                        value.text = valueText(p); changed(p)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }, LinearLayout.LayoutParams(-1, dp(42)))
        }

        var toleranceMs = 0
        var speechSensitivity = 55
        addSlider(speechPage, "JARAK SEBELUM / SESUDAH BICARA",
            "-200 ms memangkas • NORMAL 0 ms • +200 ms menambah bagian sebelum/sesudah.",
            400, 200, { p -> val ms = p - 200; if (ms > 0) "+$ms ms" else "$ms ms" }
        ) { toleranceMs = it - 200 }
        addSlider(speechPage, "KEPEKAAN DETEKSI",
            "Semakin tinggi, semakin mudah percakapan terdeteksi.",
            100, speechSensitivity, { "$it%" }) { speechSensitivity = it }

        var effectBeforeMs = 1000
        var effectAfterMs = 500
        addSlider(effectPage, "POTONGAN SEBELUM AUDIO",
            "Jarak dihitung mundur dari awal suara referensi yang terdeteksi.",
            5000, 1000, { "$it ms" }) { effectBeforeMs = it }
        addSlider(effectPage, "POTONGAN SESUDAH AUDIO",
            "Jarak dihitung maju dari akhir suara referensi yang terdeteksi.",
            5000, 500, { "$it ms" }) { effectAfterMs = it }

        val assetList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun refreshAssets() {
            assetList.removeAllViews()
            val assets = AudioEffectReferenceLibrary.list(this)
            if (assets.isEmpty()) {
                assetList.addView(TextView(this).apply {
                    text = "Belum ada audio referensi. Tambahkan suara kill, tembakan, ledakan, atau efek game."
                    textSize = 11f; setTextColor(Color.LTGRAY); setPadding(0, dp(8), 0, dp(8))
                })
            } else assets.forEach { asset ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(5), dp(4), dp(5))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.rgb(31, 31, 31)); cornerRadius = dp(7).toFloat()
                    }
                }
                val checked = CheckBox(this).apply {
                    text = asset.name; textSize = 12f; setTextColor(Color.WHITE)
                    buttonTintList = android.content.res.ColorStateList.valueOf(green)
                    isChecked = true; tag = asset.id
                }
                row.addView(checked, LinearLayout.LayoutParams(0, -2, 1f))
                val remove = TextView(this).apply {
                    text = "✕"; textSize = 16f; setTextColor(Color.LTGRAY)
                    setPadding(dp(12), dp(5), dp(8), dp(5))
                    setOnClickListener {
                        AudioEffectReferenceLibrary.delete(this@MainActivity, asset.id)
                        refreshAssets()
                    }
                }
                row.addView(remove)
                assetList.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(5)
                })
            }
        }
        val addAudio = TextView(this).apply {
            text = "+ TAMBAH AUDIO REFERENSI"
            gravity = Gravity.CENTER; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(green); setPadding(dp(10), dp(12), dp(10), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(30, 42, 37)); setStroke(dp(1), green)
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener {
                importAudioEffectReference.launch(arrayOf("audio/*", "application/octet-stream"))
            }
        }
        effectPage.addView(TextView(this).apply {
            text = "PILIH SUARA YANG AKAN DICARI"
            textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
        })
        effectPage.addView(TextView(this).apply {
            text = "Audio tersimpan sebagai aset aplikasi dan tetap tersedia meskipun proyek dihapus. Pilih beberapa referensi sekaligus."
            textSize = 10f; setTextColor(Color.LTGRAY); setPadding(0, dp(4), 0, dp(8))
        })
        effectPage.addView(addAudio, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(10)
        })
        effectPage.addView(assetList)
        refreshAssets()

        pages.addView(speechPage, FrameLayout.LayoutParams(-1, -2))
        pages.addView(effectPage, FrameLayout.LayoutParams(-1, -2))
        effectPage.visibility = View.GONE

        fun selectTab(index: Int) {
            activePage = index.coerceIn(0, 1)
            autoCutLastSelectedTab = activePage
            speechPage.visibility = if (index == 0) View.VISIBLE else View.GONE
            effectPage.visibility = if (index == 1) View.VISIBLE else View.GONE
            for (i in 0 until tabs.childCount) {
                val button = tabs.getChildAt(i) as TextView
                button.setTextColor(if (i == index) green else Color.LTGRAY)
                button.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (i == index) Color.rgb(34, 48, 41) else Color.rgb(25, 25, 25))
                    cornerRadius = dp(7).toFloat()
                    if (i == index) setStroke(dp(1), green)
                }
            }
        }
        listOf("UCAPAN KATA", "AUDIO EFFECT").forEachIndexed { index, title ->
            tabs.addView(TextView(this).apply {
                text = title; gravity = Gravity.CENTER; textSize = 11f
                typeface = Typeface.DEFAULT_BOLD; setPadding(dp(8), dp(12), dp(8), dp(12))
                setOnClickListener { selectTab(index) }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index == 0) rightMargin = dp(6) else leftMargin = dp(6)
            })
        }
        root.addView(tabs)
        root.addView(pages)

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("AUTO CUT").setView(root)
            .setNegativeButton("TUTUP", null).setPositiveButton("CUT NOW", null).create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18)); setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(12).toFloat()
            })
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.LTGRAY)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.apply {
                setTextColor(green)
                setOnClickListener {
                    if (activePage == 0) {
                        dialog.dismiss()
                        startAutoCut(toleranceMs.toLong(), speechSensitivity)
                    } else {
                        val selectedIds = (0 until assetList.childCount).mapNotNull { index ->
                            val row = assetList.getChildAt(index) as? LinearLayout ?: return@mapNotNull null
                            val check = row.getChildAt(0) as? CheckBox ?: return@mapNotNull null
                            if (check.isChecked) check.tag as? String else null
                        }.toSet()
                        val selected = AudioEffectReferenceLibrary.list(this@MainActivity)
                            .filter { it.id in selectedIds }
                        if (selected.isEmpty()) {
                            showMessage("Pilih atau tambahkan minimal satu audio referensi.")
                        } else {
                            dialog.dismiss()
                            startAudioEffectCut(selected, effectBeforeMs.toLong(), effectAfterMs.toLong())
                        }
                    }
                }
            }
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.90f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        selectTab(autoCutLastSelectedTab)
    }

    private fun startAutoCut(toleranceMs: Long, sensitivity: Int) {
        if (autoCutRunning) {
            showMessage("AUTO CUT sedang berjalan. Tunggu sampai selesai atau batalkan prosesnya."); return
        }
        if (autoCutLayerClipCount() > 0) {
            showMessage("Kosongkan semua layer sebelum menjalankan AUTO CUT."); return
        }
        val sourceClips = videoClipManager.clips.map { it.copy() }
        val videos = sourceClips.filter { !it.isImage }
        if (videos.isEmpty()) { showMessage("Tidak ada video untuk dianalisis."); return }

        autoCutRunning = true
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        autoCutCancelFlag = cancelled
        player.pause()
        player.playWhenReady = false

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(12))
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        val status = TextView(this).apply {
            text = "Menyiapkan deteksi suara manusia..."; textSize = 13f; setTextColor(Color.WHITE)
        }
        val percent = TextView(this).apply {
            text = "0%"; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(green); gravity = Gravity.END
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(green)
        }
        val cancel = TextView(this).apply {
            text = "BATALKAN"; gravity = Gravity.CENTER; textSize = 13f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(8))
            setOnClickListener {
                cancelled.set(true); text = "MEMBATALKAN..."; isEnabled = false; alpha = 0.6f
            }
        }
        box.addView(status)
        box.addView(percent, LinearLayout.LayoutParams(-1, dp(28)))
        box.addView(bar, LinearLayout.LayoutParams(-1, dp(8)))
        box.addView(cancel, LinearLayout.LayoutParams(-1, dp(48)))
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(box).create()
        dialog.setCancelable(false); dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18)); setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(12).toFloat()
            })
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.86f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()

        autoCutExecutor.execute {
            try {
                val uris = videos.map { it.sourceUri }.distinct()
                val speech = linkedMapOf<String, List<AutoCutSpeechAnalyzer.Segment>>()
                uris.forEachIndexed { index, uri ->
                    if (cancelled.get()) throw InterruptedException("Dibatalkan")
                    speech[uri] = AutoCutSpeechAnalyzer.analyze(this, uri, sensitivity, cancelled) { p ->
                        val total = if (p < 12) p.coerceIn(0, 11) else
                            (12f + ((index + (p - 12).coerceAtLeast(0) / 88f) / uris.size) * 88f)
                                .toInt().coerceIn(12, 99)
                        handler.post {
                            if (autoCutRunning && !isFinishing && !isDestroyed) {
                                bar.progress = total; percent.text = "$total%"
                                status.text = "Menganalisis suara manusia • ${index + 1}/${uris.size}"
                            }
                        }
                    }
                }
                if (cancelled.get()) throw InterruptedException("Dibatalkan")

                val resultClips = mutableListOf<VideoClip>()
                val firstId = mutableMapOf<String, String>()
                val lastId = mutableMapOf<String, String>()
                var kept = 0
                sourceClips.forEach { clip ->
                    if (clip.isImage) {
                        resultClips.add(clip)
                        firstId[clip.id] = clip.id; lastId[clip.id] = clip.id
                    } else {
                        val detected = speech[clip.sourceUri].orEmpty()
                        val ranges = detected.mapNotNull { segment ->
                            val a = maxOf(segment.startMs, clip.sourceStartMs)
                            val b = minOf(segment.endMs, clip.sourceEndMs)
                            if (b <= a) null else {
                                // Nilai positif menambah padding; nilai negatif memangkas
                                // kedua ujung segmen sesuai angka slider yang ditampilkan.
                                val start = (a - clip.sourceStartMs - toleranceMs).coerceAtLeast(0L)
                                val end = (b - clip.sourceStartMs + toleranceMs).coerceAtMost(clip.durationMs)
                                if (end <= start || end - start < 280L) null
                                else AutoCutSpeechAnalyzer.Segment(start, end)
                            }
                        }.sortedBy { it.startMs }
                        val merged = mutableListOf<AutoCutSpeechAnalyzer.Segment>()
                        ranges.forEach { range ->
                            val previous = merged.lastOrNull()
                            if (previous != null && range.startMs <= previous.endMs + 120L) {
                                merged[merged.lastIndex] = AutoCutSpeechAnalyzer.Segment(
                                    previous.startMs, maxOf(previous.endMs, range.endMs))
                            } else merged.add(range)
                        }
                        val generated = mutableListOf<VideoClip>()
                        merged.forEach { range ->
                            val duration = range.endMs - range.startMs
                            if (duration >= 280L) {
                                generated.add(clip.copy(
                                    id = java.util.UUID.randomUUID().toString(),
                                    sourceStartMs = clip.sourceStartMs + range.startMs,
                                    durationMs = duration
                                ))
                            }
                        }
                        resultClips.addAll(generated)
                        if (generated.isNotEmpty()) {
                            firstId[clip.id] = generated.first().id
                            lastId[clip.id] = generated.last().id
                            kept += generated.size
                        }
                    }
                }
                if (cancelled.get()) throw InterruptedException("Dibatalkan")
                if (kept == 0) {
                    handler.post {
                        dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null
                        showMessage("Tidak ditemukan percakapan manusia. Timeline tidak diubah.")
                    }
                    return@execute
                }
                val transitions = videoClipManager.transitions.mapNotNull { old ->
                    val left = lastId[old.leftClipId] ?: return@mapNotNull null
                    val right = firstId[old.rightClipId] ?: return@mapNotNull null
                    old.copy(leftClipId = left, rightClipId = right)
                }
                handler.post {
                    if (cancelled.get() || isFinishing || isDestroyed) {
                        dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null
                        return@post
                    }
                    // Lepaskan status sibuk sebelum operasi UI/proyek yang lebih berat.
                    // Jika salah satu langkah refresh gagal, tombol AUTO CUT tidak terkunci.
                    autoCutRunning = false
                    autoCutCancelFlag = null
                    autoCutWorker = null
                    bar.progress = 100; percent.text = "100%"; status.text = "Menerapkan hasil pemotongan..."
                    pushUndoSnapshot()
                    videoClipManager.clips.clear()
                    videoClipManager.clips.addAll(resultClips)
                    videoClipManager.transitions.clear()
                    videoClipManager.transitions.addAll(transitions)
                    videoClipManager.recalculateTimeline()
                    selectedVideoClipId = videoClipManager.clips.firstOrNull { !it.isImage }?.id
                        ?: videoClipManager.clips.firstOrNull()?.id
                    selectedAudioClipId = null; videoSelected = false
                    if (::timeline.isInitialized) timeline.selectClip(selectedVideoClipId)
                    val target = timelineController.positionMs.coerceIn(0L, projectDurationMs())
                    refreshEditedPreview(target)
                    saveCurrentProject(); updateToolMenu()
                    dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null
                    showMessage("AUTO CUT selesai. $kept bagian percakapan dipertahankan.")
                }
            } catch (error: Exception) {
                val wasCancelled = cancelled.get() || error is InterruptedException
                handler.post {
                    dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null
                    if (!isFinishing && !isDestroyed && !wasCancelled) {
                        showMessage("AUTO CUT gagal: ${error.localizedMessage ?: error.javaClass.simpleName}")
                    }
                }
            }
        }
    }


    private fun startAudioEffectCut(references: List<AudioEffectReferenceLibrary.Asset>, beforeMs: Long, afterMs: Long) {
        if (autoCutRunning) {
            showMessage("AUTO CUT sedang berjalan. Tunggu sampai selesai atau batalkan prosesnya."); return
        }
        if (autoCutLayerClipCount() > 0) {
            showMessage("Kosongkan semua layer sebelum menjalankan AUDIO EFFECT."); return
        }
        val sourceClips = videoClipManager.clips.map { it.copy() }
        val videos = sourceClips.filter { !it.isImage }
        if (videos.isEmpty()) { showMessage("Tidak ada video untuk dianalisis."); return }

        autoCutRunning = true
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        autoCutCancelFlag = cancelled
        player.pause()
        player.playWhenReady = false

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(12))
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        val status = TextView(this).apply {
            text = "Menyiapkan pencarian audio effect..."; textSize = 13f; setTextColor(Color.WHITE)
        }
        lateinit var progressDialog: androidx.appcompat.app.AlertDialog
        val percent = TextView(this).apply {
            text = "0%"; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(green); gravity = Gravity.END
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(green)
        }
        val cancel = TextView(this).apply {
            text = "BATALKAN"; gravity = Gravity.CENTER; textSize = 13f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(8))
            setOnClickListener {
                cancelled.set(true)
                autoCutWorker?.cancel(true)
                text = "MEMBATALKAN..."; isEnabled = false; alpha = 0.6f
                progressDialog.dismiss()
            }
        }
        box.addView(status)
        box.addView(percent, LinearLayout.LayoutParams(-1, dp(28)))
        box.addView(bar, LinearLayout.LayoutParams(-1, dp(8)))
        box.addView(cancel, LinearLayout.LayoutParams(-1, dp(48)))
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(box).create()
        progressDialog = dialog
        dialog.setCancelable(false); dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18)); setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(12).toFloat()
            })
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.86f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()

        autoCutWorker = autoCutExecutor.submit {
            try {
                // Gabungkan rentang sumber yang benar-benar dipakai klip timeline.
                // Bagian media yang sudah ter-trim tidak ikut didekode atau dipindai.
                val rangesByUri = videos.groupBy { it.sourceUri }.mapValues { (_, clips) ->
                    val sorted = clips.map { clip ->
                        clip.sourceStartMs.coerceAtLeast(0L) to
                            (clip.sourceStartMs + clip.durationMs).coerceAtLeast(clip.sourceStartMs + 1L)
                    }.sortedBy { it.first }
                    val merged = mutableListOf<Pair<Long, Long>>()
                    sorted.forEach { range ->
                        val previous = merged.lastOrNull()
                        if (previous != null && range.first <= previous.second) {
                            merged[merged.lastIndex] = previous.first to maxOf(previous.second, range.second)
                        } else merged.add(range)
                    }
                    merged
                }
                val scanTasks = rangesByUri.entries.flatMap { (uri, ranges) ->
                    ranges.map { range -> Triple(uri, range.first, range.second) }
                }
                val matches = linkedMapOf<String, MutableList<AudioEffectReferenceMatcher.Match>>()
                scanTasks.forEachIndexed { taskIndex, task ->
                    if (cancelled.get()) throw InterruptedException("Dibatalkan")
                    val (uri, rangeStart, rangeEnd) = task
                    val found = AudioEffectReferenceMatcher.findMatches(
                        this, uri, references, 55, cancelled, rangeStart, rangeEnd
                    ) { p ->
                        val total = if (p < 12) {
                            (taskIndex * 100 / scanTasks.size + p * 12 / 100 / scanTasks.size)
                                .coerceIn(0, 99)
                        } else {
                            (12 + (taskIndex * 88 / scanTasks.size) +
                                (p - 12).coerceAtLeast(0) * 88 / 100 / scanTasks.size)
                                .coerceIn(12, 99)
                        }
                        handler.post {
                            if (autoCutRunning && dialog.isShowing && !isFinishing && !isDestroyed) {
                                bar.progress = total; percent.text = "$total%"
                                status.text = "Memindai bagian timeline • ${taskIndex + 1}/${scanTasks.size}"
                            }
                        }
                    }
                    matches.getOrPut(uri) { mutableListOf() }.addAll(found)
                }
                if (cancelled.get()) throw InterruptedException("Dibatalkan")

                val resultClips = mutableListOf<VideoClip>()
                val firstId = mutableMapOf<String, String>()
                val lastId = mutableMapOf<String, String>()
                var kept = 0
                val totalMatches = matches.values.sumOf { it.size }
                var overlappingMatches = 0
                var discardedShortMatches = 0
                sourceClips.forEach { clip ->
                    if (clip.isImage) {
                        resultClips.add(clip)
                        firstId[clip.id] = clip.id; lastId[clip.id] = clip.id
                    } else {
                        val detected = matches[clip.sourceUri].orEmpty()
                        val ranges = detected.mapNotNull { match ->
                            // Padding memakai batas asli suara yang cocok: sebelum dari
                            // awal referensi, sesudah dari akhir referensi (bukan titik tengah).
                            val matchStart = maxOf(match.startMs, clip.sourceStartMs)
                            val matchEnd = minOf(match.endMs, clip.sourceEndMs)
                            if (matchEnd <= matchStart) null else {
                                overlappingMatches++
                                val start = (match.startMs - beforeMs - clip.sourceStartMs)
                                    .coerceAtLeast(0L)
                                val end = (match.endMs + afterMs - clip.sourceStartMs)
                                    .coerceAtMost(clip.durationMs)
                                if (end <= start || end - start < 80L) {
                                    discardedShortMatches++
                                    null
                                } else AutoCutSpeechAnalyzer.Segment(start, end)
                            }
                        }.sortedBy { it.startMs }
                        val merged = mutableListOf<AutoCutSpeechAnalyzer.Segment>()
                        ranges.forEach { range ->
                            val previous = merged.lastOrNull()
                            if (previous != null && range.startMs <= previous.endMs + 120L) {
                                merged[merged.lastIndex] = AutoCutSpeechAnalyzer.Segment(
                                    previous.startMs, maxOf(previous.endMs, range.endMs))
                            } else merged.add(range)
                        }
                        val generated = mutableListOf<VideoClip>()
                        merged.forEach { range ->
                            val duration = range.endMs - range.startMs
                            if (duration >= 280L) {
                                generated.add(clip.copy(
                                    id = java.util.UUID.randomUUID().toString(),
                                    sourceStartMs = clip.sourceStartMs + range.startMs,
                                    durationMs = duration
                                ))
                            }
                        }
                        resultClips.addAll(generated)
                        if (generated.isNotEmpty()) {
                            firstId[clip.id] = generated.first().id
                            lastId[clip.id] = generated.last().id
                            kept += generated.size
                        }
                    }
                }
                if (cancelled.get()) throw InterruptedException("Dibatalkan")
                if (kept == 0) {
                    val sampleTimes = matches.values.flatten().take(3).joinToString(", ") {
                        "${it.assetName} ${it.startMs / 1000.0}s"
                    }.ifBlank { "tidak ada timestamp" }
                    handler.post {
                        dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null; autoCutWorker = null
                        showMessage("Diagnostik AUDIO EFFECT: $totalMatches deteksi matcher, " +
                            "$overlappingMatches cocok dengan rentang klip, $discardedShortMatches terlalu pendek. " +
                            "$sampleTimes. Timeline tidak diubah.")
                    }
                    return@submit
                }
                val transitions = videoClipManager.transitions.mapNotNull { old ->
                    val left = lastId[old.leftClipId] ?: return@mapNotNull null
                    val right = firstId[old.rightClipId] ?: return@mapNotNull null
                    old.copy(leftClipId = left, rightClipId = right)
                }
                handler.post {
                    if (cancelled.get() || isFinishing || isDestroyed) {
                        dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null; autoCutWorker = null
                        return@post
                    }
                    // Hindari flag sibuk tertinggal jika refresh timeline melempar error.
                    autoCutRunning = false
                    autoCutCancelFlag = null
                    autoCutWorker = null
                    bar.progress = 100; percent.text = "100%"; status.text = "Menerapkan hasil pemotongan..."
                    pushUndoSnapshot()
                    videoClipManager.clips.clear()
                    videoClipManager.clips.addAll(resultClips)
                    videoClipManager.transitions.clear()
                    videoClipManager.transitions.addAll(transitions)
                    videoClipManager.recalculateTimeline()
                    selectedVideoClipId = videoClipManager.clips.firstOrNull { !it.isImage }?.id
                        ?: videoClipManager.clips.firstOrNull()?.id
                    selectedAudioClipId = null; videoSelected = false
                    if (::timeline.isInitialized) timeline.selectClip(selectedVideoClipId)
                    val target = timelineController.positionMs.coerceIn(0L, projectDurationMs())
                    refreshEditedPreview(target)
                    saveCurrentProject(); updateToolMenu()
                    dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null
                    val sampleTimes = matches.values.flatten().take(3).joinToString(", ") {
                        "${it.assetName} ${it.startMs / 1000.0}s"
                    }
                    showMessage("AUDIO EFFECT selesai: $totalMatches deteksi, $overlappingMatches masuk rentang klip, " +
                        "$kept potongan dibuat. ${sampleTimes.take(90)}")
                }
            } catch (error: Exception) {
                val wasCancelled = cancelled.get() || error is InterruptedException
                handler.post {
                    dialog.dismiss(); autoCutRunning = false; autoCutCancelFlag = null
                    if (!isFinishing && !isDestroyed && !wasCancelled) {
                        showMessage("AUDIO EFFECT gagal: ${error.localizedMessage ?: error.javaClass.simpleName}")
                    }
                }
            }
        }
    }


    private fun showTextMovePopup(sourceClip: TextClip) {
        if (textClipManager.find(sourceClip.id) == null) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18))
                setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(16).toFloat()
            }
        }
        root.addView(TextView(this).apply {
            text = "POSISI TEXT"; textSize = 16f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Salin transformasi dari teks terpilih ke target."
            textSize = 11f; setTextColor(Color.LTGRAY)
            setPadding(0, dp(4), 0, dp(10))
        })
        val targets = linkedMapOf<String, CheckBox>()
        val properties = linkedMapOf<String, CheckBox>()
        fun section(title: String) {
            root.addView(TextView(this).apply {
                text = title; textSize = 12f
                typeface = Typeface.DEFAULT_BOLD; setTextColor(green)
                setPadding(0, dp(8), 0, dp(3))
            })
        }
        fun check(label: String, key: String, map: MutableMap<String, CheckBox>) {
            val box = CheckBox(this).apply {
                text = label; textSize = 13f; setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
                minHeight = dp(38); isChecked = false
            }
            map[key] = box
            root.addView(box, LinearLayout.LayoutParams(-1, dp(38)))
        }
        section("TARGET")
        check("Playhead (clip yang sedang aktif)", "PLAYHEAD", targets)
        textClipManager.clips.map { it.trackIndex }.distinct().sorted().forEach { lane ->
            check("Layer " + (lane + 1), "LAYER:" + lane, targets)
        }
        root.addView(View(this).apply { setBackgroundColor(Color.rgb(55, 55, 55)) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(5); bottomMargin = dp(5) })
        section("PROPERTI")
        check("Posisi", "POSITION", properties)
        check("Ukuran", "SIZE", properties)
        check("Rotasi", "ROTATION", properties)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        fun action(label: String, primary: Boolean) = TextView(this).apply {
            text = label; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.BLACK else Color.LTGRAY)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (primary) green else Color.rgb(38, 38, 38))
                cornerRadius = dp(9).toFloat()
            }
        }
        val cancel = action("BATAL", false)
        val apply = action("TERAPKAN", true)
        actions.addView(cancel, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(8) })
        actions.addView(apply, LinearLayout.LayoutParams(-2, dp(40)))
        root.addView(actions)
        val scroll = ScrollView(this).apply { isFillViewport = false; addView(root) }
        val dialog = android.app.Dialog(this)
        dialog.setContentView(scroll)
        cancel.setOnClickListener { dialog.dismiss() }
        apply.setOnClickListener {
            val chosenTargets = targets.filterValues { it.isChecked }.keys
            val chosenProperties = properties.filterValues { it.isChecked }.keys
            if (chosenTargets.isEmpty()) { showMessage("Pilih minimal satu target."); return@setOnClickListener }
            if (chosenProperties.isEmpty()) { showMessage("Pilih minimal satu properti."); return@setOnClickListener }
            val playhead = timelineController.positionMs.coerceAtLeast(0L)
            val destination = textClipManager.clips.filter { target ->
                target.id != sourceClip.id && chosenTargets.any { key ->
                    when {
                        key == "PLAYHEAD" -> playhead >= target.startTimeMs && playhead < target.endTimeMs
                        key.startsWith("LAYER:") -> target.trackIndex == key.substringAfter(":").toIntOrNull()
                        else -> false
                    }
                }
            }
            if (destination.isEmpty()) { showMessage("Tidak ada Text clip lain pada target yang dipilih."); return@setOnClickListener }
            pushUndoSnapshot()
            destination.forEach { target ->
                if ("POSITION" in chosenProperties) {
                    target.positionX = sourceClip.positionX
                    target.positionY = sourceClip.positionY
                }
                if ("SIZE" in chosenProperties) target.scale = sourceClip.scale
                if ("ROTATION" in chosenProperties) target.rotation = sourceClip.rotation
            }
            updateTextPreview()
            refreshTextTracks()
            saveCurrentProject()
            dialog.dismiss()
            showMessage("Transformasi diterapkan ke " + destination.size + " Text clip.")
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setWindowAnimations(R.style.CapcakeBottomSheetAnimation)
            setLayout(
                (resources.displayMetrics.widthPixels * 0.96f).toInt(),
                (resources.displayMetrics.heightPixels * 0.48f).toInt()
            )
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply { dimAmount = 0f }
        }
    }

    private fun updateToolMenu() {

        if (::videoSelectionOverlay.isInitialized) videoSelectionOverlay.invalidate()
        if (!::toolsContainer.isInitialized) return

        // Menu hanya perlu dibangun ulang saat kelompok tombol benar-benar berubah.
        // Ketukan berulang pada klip/area kosong dan Play/Pause tidak boleh
        // menghapus lalu membuat ulang tombol yang sama.
        val selectedEffectClip = effectClipManager.find(selectedEffectClipId)
        val menuSignature = when {
            selectedEffectClip != null -> if (selectedEffectClip.colorGrading != null) "custom_filter" else "effect"
            selectedTextClipId != null -> "text"
            selectedOverlayVideoClipId != null -> "overlay:" + overlayCropModeEnabled
            selectedAudioClipId != null -> "audio"
            videoSelected -> "video"
            else -> "main"
        }
        if (menuSignature == renderedToolMenuSignature) return
        renderedToolMenuSignature = menuSignature

        // Simpan posisi horizontal sebelum menu dibangun ulang. Mengetuk area
        // kosong di atas menu dapat memicu refresh UI, tetapi tidak boleh
        // mengembalikan daftar menu ke posisi paling kiri.
        val previousMenuScroll = (0 until toolsContainer.childCount)
            .mapNotNull { toolsContainer.getChildAt(it) as? HorizontalScrollView }
            .firstOrNull()
        if (previousMenuScroll != null) mainToolMenuScrollX = previousMenuScroll.scrollX

        toolsContainer.removeAllViews()

        // Garis pemisah tipis yang menandai batas tetap antara area layer dan menu utama.
        toolsContainer.addView(
            View(this).apply {
                setBackgroundColor(Color.rgb(92, 92, 92))
                alpha = 0.85f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(-1, dp(1))
        )

        val names = if (selectedEffectClip != null) {
            // Custom Filter memakai kontrol clip layer yang sama dengan Effect.
            listOf("⚙" to "Atur", "✂" to "Potong", "▣" to "Duplikat", "⌫" to "Hapus", "◐" to "Opasitas")
        } else if (selectedTextClipId != null) {
            listOf(
                "✎" to "Edit Text", "Aa" to "Font", "▣" to "Salin",
                "⌫" to "Hapus", "✂" to "Potong", "●" to "Warna",
                "◐" to "Opasitas", "▤" to "Gaya", "✧" to "Animasi",
                "<A>" to "POSISI", "P̲T̲" to "Preset Text"
            )
        } else if (selectedOverlayVideoClipId != null) {
            listOf(
                "♫" to "Volume", "✂" to "Potong",
                "▱" to if (overlayCropModeEnabled) "Selesai Crop" else "Crop",
                "⌫" to "Hapus", "◉" to "Warna", "✧" to "Animasi",
                "▣" to "Salin", "◐" to "Opasitas",
                "🟩" to "Chroma Key", "GS" to "GS"
            )
        } else if (selectedAudioClipId != null) {

            listOf(
                "♫" to "Volume",
                "◒" to "PUDAR",
                "▤" to "Duplikat",
                "⌫" to "Hapus",
                "✂" to "Pisah",
                "◷" to "Kecepatan"
            )

        } else if (videoSelected) {

            listOf(
                "✂" to "Potong",
                "♫" to "Volume",
                "⌫" to "Hapus",
                "◉" to "Sesuaikan",
                "◷" to "Kecepatan",
                "✧" to "Animasi",
                "♫" to "Pisah Audio",
                "▣" to "Gaya",
                "◎" to "Tracking",
                "☆" to "Filter",
                "▧" to "Overlay",
                "◇" to "Stabilkan",
                "▤" to "Duplikat",
                "◐" to "Opasitas",
                "♪" to "Irama",
                "⇧" to "MOVE"
            )

        } else {

            listOf(
                "♫" to "Audio",
                "T" to "Text",
                "▧" to "Overlay",
                "✧" to "Effect",
                "▣" to "Rasio",
                "CC+" to "AUTO CAPTION",
                "♫" to "Normalisasi",
                "☆" to "Filter",
                "◉" to "Custom Filter",
                "☺" to "Sticker",
                "▤" to "LAPISAN",
                "⚡" to "ACTION CUT"
            )
        }

        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            setBackgroundColor(bg)
            setOnScrollChangeListener { _, x, _, _, _ -> mainToolMenuScrollX = x }
        }

        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }

        // Tombol AUTO CUT hanya milik Menu Utama, bukan menu clip apa pun.
        val menuItems = if (menuSignature == "main") names + ("✂" to "AUTO CUT") else names

        menuItems.forEach { pair ->

            val item = createToolItem(pair.first, pair.second)
            if (pair.second == "Normalisasi") item.tag = "tool:Normalisasi"

            item.setOnClickListener {
                if (pair.second != "Font" && ::fontPickerPanel.isInitialized &&
                    fontPickerPanel.visibility == View.VISIBLE) {
                    fontPickerClipId?.let { id ->
                        textClipManager.find(id)?.let { target ->
                            target.fontName = fontPickerOriginalFont ?: target.fontName
                        }
                    }
                    fontPickerPanel.visibility = View.GONE
                    fontPickerClipId = null
                    fontPickerOriginalFont = null
                    updateTextPreview()
                }

                when (pair.second) {

                    "AUTO CUT" -> showAutoCutPopup()
                    "ACTION CUT" -> showActionCutPopup()
                    "AUTO CAPTION" -> showAutoCaptionPopup()

                    "Potong" -> {
                        if (selectedOverlayVideoClipId != null) {
                            val clip = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } ?: return@setOnClickListener
                            val position = timelineController.positionMs
                            if (position <= clip.startTimeMs || position >= clip.endTimeMs) {
                                showMessage("Geser playhead ke dalam klip overlay untuk memotong.")
                            } else {
                                pushUndoSnapshot()
                                val firstDuration = position - clip.startTimeMs
                                val exitZoomDuration = clip.zoomOutDurationMs
                                val second = clip.copy(id = java.util.UUID.randomUUID().toString(),
                                    startTimeMs = position, sourceStartMs = clip.sourceStartMs + firstDuration,
                                    durationMs = clip.durationMs - firstDuration,
                                    zoomInDurationMs = 0L, zoomOutDurationMs = exitZoomDuration)
                                clip.durationMs = firstDuration
                                clip.zoomOutDurationMs = 0L
                                overlayVideoClips.add(second)
                                selectedOverlayVideoClipId = second.id
                                refreshOverlayVideoTracks(); saveCurrentProject(); updateToolMenu()
                            }
                            return@setOnClickListener
                        }
                        if (selectedEffectClipId != null) {
                            val effect = effectClipManager.find(selectedEffectClipId) ?: return@setOnClickListener
                            // Gunakan sumber posisi timeline yang sama dengan operasi
                            // layer saat scrubbing/proxy agar pemotongan mengikuti playhead
                            // yang terlihat, bukan posisi player utama yang mungkin tertinggal.
                            val splitPositionMs = layerInsertionPositionMs()
                            pushUndoSnapshot()
                            val secondEffect = effectClipManager.split(effect.id, splitPositionMs)
                            if (secondEffect != null) { selectedEffectClipId = secondEffect.id; refreshEffectTracks(); saveCurrentProject(); updateToolMenu() }
                            else { undoStack.removeLastOrNull(); Toast.makeText(this, "Geser playhead ke dalam clip Effect untuk memotong.", Toast.LENGTH_SHORT).show() }
                            return@setOnClickListener
                        }
                        if (selectedTextClipId != null) {
                            splitSelectedText()
                            return@setOnClickListener
                        }
                        val clip = videoClipManager.find(selectedVideoClipId)
                        // Playhead pada controller adalah posisi yang benar-benar terlihat
                        // setelah pengguna scrub. Posisi player bisa tertinggal saat seek cepat.
                        val editPosition = timelineController.positionMs
                            .coerceIn(0L, projectDurationMs())
                        pushUndoSnapshot()
                        val second = videoClipManager.split(clip?.id, editPosition)
                        if (second != null) {
                            selectedVideoClipId = second.id
                            timeline.selectClip(second.id)
                            refreshEditedPreview(editPosition)
                            saveCurrentProject()
                            updateToolMenu()
                            // Pemotongan berhasil tanpa dialog/notifikasi pop-up.
                        } else {
                            showMessage("Geser playhead ke bagian dalam klip video yang dipilih.")
                        }
                    }

                    "MOVE" -> showMoveVideoToOverlayPopup()

                    // Custom Filter pada main menu selalu membuat adjustment layer mandiri.
                    // Jangan memeriksa selectedVideoClipId di sini: ID video bisa masih tersimpan
                    // walaupun tidak ada clip yang sedang dipilih, sehingga sebelumnya panel
                    // grading video terbuka dan tidak pernah membuat layer.
                    "Custom Filter" -> createCustomFilterLayer()

                    // Sesuaikan tetap dipakai oleh menu saat sebuah clip video benar-benar dipilih.
                    "Sesuaikan" -> {
                        val videoClip = videoClipManager.find(selectedVideoClipId)
                        if (videoSelected && videoClip != null) showVideoColorGrading(videoClip)
                        else showAdjustmentLayerGrading()
                    }

                    "Atur" -> {
                        effectClipManager.find(selectedEffectClipId)?.let { clip ->
                            if (clip.colorGrading != null || clip.effectName == "Sesuaikan") showAdjustmentLayerGrading(clip)
                            else if (clip.effectName in setOf("Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar")) showEffectPanel()
                            else showMessage("Pengaturan ${clip.effectName} belum tersedia.")
                        }
                    }
                    "Volume" -> {
                        val overlayClip = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId }
                        if (overlayClip != null) showOverlayVideoVolume(overlayClip)
                        else if (selectedAudioClipId != null) audioClipManager.clips.firstOrNull { it.id == selectedAudioClipId }?.let { showAudioClipVolume(it) }
                        else videoClipManager.find(selectedVideoClipId)?.let { showVideoClipVolume(it) }
                    }
                    "Warna" -> {
                        // Label tombol sama untuk overlay dan teks, tetapi editor warnanya berbeda.
                        if (selectedOverlayVideoClipId != null) showOverlayVideoModifyDialog()
                        else if (selectedTextClipId != null) showTextColorPicker()
                    }
                    "GS" -> openPicsartBackgroundRemover()
                    "Chroma Key" -> showOverlayChromaKeyDialog()
                    "Crop", "Selesai Crop" -> toggleOverlayCropMode()
                    "Edit Text" -> editSelectedText()
                    "POSISI" -> selectedTextClip()?.let { showTextMovePopup(it) }
                    "Font" -> showTextFontPicker()
                    "Preset Text" -> showPresetTextPanel()
                    "Salin" -> {
                        if (selectedOverlayVideoClipId != null) {
                            val original = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } ?: return@setOnClickListener
                            pushUndoSnapshot()
                            val copyStart = original.endTimeMs
                            val copyTrack = findAvailableOverlayTrack(
                                overlayVideoClips, copyStart, original.durationMs, maxTrackIndex = 31
                            )
                            if (copyTrack == null) {
                                showMessage("Tidak ada layer overlay kosong pada posisi salinan.")
                                return@setOnClickListener
                            }
                            val copy = original.copy(
                                id = java.util.UUID.randomUUID().toString(),
                                startTimeMs = copyStart,
                                trackIndex = copyTrack
                            )
                            overlayVideoClips.add(copy); selectedOverlayVideoClipId = copy.id
                            refreshOverlayVideoTracks(); saveCurrentProject(); updateToolMenu()
                        } else duplicateSelectedText()
                    }
                    "Gaya" -> toggleSelectedTextStyle()
                    "Animasi" -> showClipAnimationPopup()
                    "Opasitas" -> {
                        if (selectedOverlayVideoClipId != null) {
                            overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId }?.let { showOverlayVideoOpacity(it) }
                        } else if (selectedEffectClipId != null) effectClipManager.find(selectedEffectClipId)?.let { showEffectOpacityDialog(it) }
                        else showTextOpacityDialog()
                    }
                    "Hapus" -> {
                        if (selectedOverlayVideoClipId != null) {
                            pushUndoSnapshot()
                            overlayVideoClips.removeAll { it.id == selectedOverlayVideoClipId }
                            OverlayGopIndexCache.retainSources(
                                overlayVideoClips.filterNot { it.isImage }.map { it.sourceUri }.toSet()
                            )
                            clearOverlayVideoSelection()
                            refreshOverlayVideoTracks(); saveCurrentProject(); updateToolMenu()
                        } else if (selectedEffectClipId != null) {
                            pushUndoSnapshot()
                            effectClipManager.remove(selectedEffectClipId)
                            selectedEffectClipId = null
                            refreshEffectTracks(); saveCurrentProject(); updateToolMenu()
                        } else if (selectedTextClipId != null) {
                            pushUndoSnapshot()
                            textClipManager.remove(selectedTextClipId)
                            selectedTextClipId = null
                            refreshTextTracks()
                            updateTextPreview()
                            saveCurrentProject()
                        } else if (selectedAudioClipId != null) {
                            val id = selectedAudioClipId ?: return@setOnClickListener
                            pushUndoSnapshot()
                            audioClipManager.removeClip(id)
                            audioPlayers.remove(id)?.release()
                            selectedAudioClipId = null
                            saveCurrentProject()
                            refreshAudioTracks()
                        } else if (videoSelected) {
                            val removedClip = videoClipManager.find(selectedVideoClipId)
                            if (removedClip != null) {
                                val removedStartMs = removedClip.timelineStartMs
                                val removedEndMs = removedClip.timelineEndMs
                                val removedDurationMs = (removedEndMs - removedStartMs).coerceAtLeast(0L)
                                pushUndoSnapshot()

                                if (videoClipManager.remove(selectedVideoClipId)) {
                                    // Cache persisten hanya milik clip yang benar-benar dihapus.
                                    timeline.deleteClipThumbnailCache(selectedVideoClipId)
                                    scrubPreviewCache.deleteClipCache(
                                        currentProject?.id.orEmpty(), selectedVideoClipId.orEmpty()
                                    )
                                    // Ripple delete berlaku serentak untuk seluruh layer.
                                    // Clip yang menyentuh rentang waktu terhapus dibuang utuh,
                                    // sedangkan clip setelahnya bergeser ke kiri sebesar durasi
                                    // clip video utama yang dihapus.
                                    if (!isTimelineLayerLocked("OVERLAY", "0")) {
                                        val removedOverlayIds = overlayVideoClips.filter { clip ->
                                            clip.startTimeMs < removedEndMs && clip.endTimeMs > removedStartMs
                                        }.map { it.id }.toSet()
                                        overlayVideoClips.removeAll { it.id in removedOverlayIds }
                                        OverlayGopIndexCache.retainSources(
                                            overlayVideoClips.filterNot { it.isImage }.map { it.sourceUri }.toSet()
                                        )
                                        overlayVideoClips.forEach { clip ->
                                            if (clip.startTimeMs >= removedEndMs) clip.startTimeMs = (clip.startTimeMs - removedDurationMs).coerceAtLeast(0L)
                                        }
                                    }

                                    val removedTextIds = textClipManager.clips.filter { clip ->
                                        !isTimelineLayerLocked("TEXT", clip.trackIndex.toString()) &&
                                            clip.startTimeMs < removedEndMs && clip.endTimeMs > removedStartMs
                                    }.map { it.id }.toSet()
                                    textClipManager.clips.removeAll { it.id in removedTextIds }
                                    textClipManager.clips.forEach { clip ->
                                        if (!isTimelineLayerLocked("TEXT", clip.trackIndex.toString()) && clip.startTimeMs >= removedEndMs)
                                            clip.startTimeMs = (clip.startTimeMs - removedDurationMs).coerceAtLeast(0L)
                                    }
                                    if (textClipManager.clips.none { isTimelineLayerLocked("TEXT", it.trackIndex.toString()) }) textClipManager.compactLanes()

                                    val removedEffectIds = effectClipManager.clips.filter { clip ->
                                        !isTimelineLayerLocked("EFFECT", clip.trackIndex.toString()) &&
                                            clip.startTimeMs < removedEndMs && clip.endTimeMs > removedStartMs
                                    }.map { it.id }.toSet()
                                    effectClipManager.clips.removeAll { it.id in removedEffectIds }
                                    effectClipManager.clips.forEach { clip ->
                                        if (!isTimelineLayerLocked("EFFECT", clip.trackIndex.toString()) && clip.startTimeMs >= removedEndMs)
                                            clip.startTimeMs = (clip.startTimeMs - removedDurationMs).coerceAtLeast(0L)
                                    }
                                    if (effectClipManager.clips.none { isTimelineLayerLocked("EFFECT", it.trackIndex.toString()) }) effectClipManager.compactLanes()

                                    val removedAudioIds = audioClipManager.clips.filter { clip ->
                                        val laneId = audioClipManager.lanes.firstOrNull { lane -> lane.clips.any { it.id == clip.id } }?.id
                                        laneId != null && !isTimelineLayerLocked("AUDIO", laneId) &&
                                            clip.startTimeMs < removedEndMs && clip.endTimeMs > removedStartMs
                                    }.map { it.id }.toSet()
                                    removedAudioIds.forEach { id ->
                                        audioClipManager.removeClip(id)
                                        audioPlayers.remove(id)?.release()
                                        audioGainProcessors.remove(id)
                                    }
                                    audioClipManager.clips.forEach { clip ->
                                        val laneId = audioClipManager.lanes.firstOrNull { lane -> lane.clips.any { it.id == clip.id } }?.id
                                        if (laneId != null && !isTimelineLayerLocked("AUDIO", laneId) && clip.startTimeMs >= removedEndMs)
                                            clip.startTimeMs = (clip.startTimeMs - removedDurationMs).coerceAtLeast(0L)
                                    }

                                    selectedOverlayVideoClipId = null
                                    selectedTextClipId = null
                                    selectedEffectClipId = null
                                    selectedAudioClipId = null
                                    videoSelected = true
                                    val nextClip = videoClipManager.clips.firstOrNull {
                                        it.timelineStartMs >= removedStartMs
                                    }
                                    val remainingLastClip = videoClipManager.clips.lastOrNull()
                                    val targetClip = nextClip ?: remainingLastClip
                                    selectedVideoClipId = targetClip?.id
                                    val newPosition = if (nextClip == null && remainingLastClip != null) {
                                        remainingLastClip.timelineEndMs
                                    } else {
                                        targetClip?.timelineStartMs ?: removedStartMs.coerceAtMost(projectDurationMs())
                                    }

                                    refreshOverlayVideoTracks()
                                    refreshTextTracks()
                                    refreshEffectTracks()
                                    refreshAudioTracks()
                                    if (::timeline.isInitialized) {
                                        timeline.setDuration(projectDurationMs(), newPosition)
                                        timelineController.setDuration(projectDurationMs())
                                    }
                                    refreshEditedPreview(newPosition.coerceAtMost(projectDurationMs()))
                                    saveCurrentProject()
                                }
                            }
                        }
                        updateToolMenu()
                    }

                    "Duplikat" -> {
                        if (selectedOverlayVideoClipId != null) {
                            val original = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } ?: return@setOnClickListener
                            pushUndoSnapshot()
                            val copyStart = original.endTimeMs
                            val copyTrack = findAvailableOverlayTrack(
                                overlayVideoClips, copyStart, original.durationMs, maxTrackIndex = 31
                            )
                            if (copyTrack == null) {
                                showMessage("Tidak ada layer overlay kosong pada posisi salinan.")
                                return@setOnClickListener
                            }
                            val copy = original.copy(
                                id = java.util.UUID.randomUUID().toString(),
                                startTimeMs = copyStart,
                                trackIndex = copyTrack
                            )
                            overlayVideoClips.add(copy); selectedOverlayVideoClipId = copy.id
                            refreshOverlayVideoTracks(); saveCurrentProject(); updateToolMenu()
                            return@setOnClickListener
                        }
                        if (selectedEffectClipId != null) {
                            val originalEffect = effectClipManager.find(selectedEffectClipId) ?: return@setOnClickListener
                            pushUndoSnapshot()
                            val copiedEffect = originalEffect.copy(id = java.util.UUID.randomUUID().toString(), startTimeMs = originalEffect.endTimeMs)
                            effectClipManager.add(copiedEffect)
                            selectedEffectClipId = copiedEffect.id
                            refreshEffectTracks(); saveCurrentProject(); updateToolMenu()
                            return@setOnClickListener
                        }
                        if (selectedTextClipId != null) {
                            duplicateSelectedText()
                            return@setOnClickListener
                        }
                        if (selectedAudioClipId != null) {
                            val original = audioClipManager.clips.firstOrNull { it.id == selectedAudioClipId }
                            if (original != null) {
                                pushUndoSnapshot()
                                val copy = original.copy(
                                    id = java.util.UUID.randomUUID().toString(),
                                    startTimeMs = original.endTimeMs
                                )
                                audioClipManager.addClip(copy)
                                selectedAudioClipId = copy.id
                                refreshAudioTracks()
                                saveCurrentProject()
                                updateToolMenu()
                            }
                            return@setOnClickListener
                        }
                        pushUndoSnapshot()
                        val copy = videoClipManager.duplicate(selectedVideoClipId)
                        if (copy != null) {
                            selectedVideoClipId = copy.id
                            timeline.selectClip(copy.id)
                            refreshEditedPreview(copy.timelineStartMs)
                            saveCurrentProject()
                            showMessage("Klip berhasil diduplikat dan masuk ke preview.")
                        } else showMessage("Pilih klip video terlebih dahulu.")
                    }

                    "Rasio" -> {
                        showAspectRatioPicker()
                    }
                    "LAPISAN" -> showVisualLayerOrderDialog()
                    "Effect" -> {
                        val switchingGroup = activeLayerGroup != "EFFECT"
                        activeLayerGroup = "EFFECT"
                        selectedAudioClipId = null
                        selectedTextClipId = null
                        selectedEffectClipId = null
                        selectedVideoClipId = null
                        videoSelected = false
                        updateLayerGroupVisibility()
                        updateToolMenu()
                        // Saat berpindah kelompok, tampilkan layer yang sudah ada.
                        // Picker hanya dibuka jika kelompok Effect masih kosong,
                        // atau pengguna memang sedang berada di kelompok Effect.
                        if (effectClipManager.clips.isEmpty() || !switchingGroup) showEffectPicker()
                    }

                    "Normalisasi" -> normalizeAllAudioClips()

                    "Audio" -> {
                        val switchingGroup = activeLayerGroup != "AUDIO"
                        activeLayerGroup = "AUDIO"
                        selectedTextClipId = null
                        selectedEffectClipId = null
                        selectedAudioClipId = null
                        selectedVideoClipId = null
                        videoSelected = false
                        updateLayerGroupVisibility()
                        updateToolMenu()
                        // Jika berpindah ke kelompok yang sudah berisi clip,
                        // cukup tampilkan layer-nya. Jika kosong, buka pustaka audio.
                        if (audioClipManager.clips.isEmpty() || !switchingGroup) showAudioLibraryMenu()
                    }

                    "Text" -> {
                        val switchingGroup = activeLayerGroup != "TEXT"
                        activeLayerGroup = "TEXT"
                        selectedAudioClipId = null
                        selectedTextClipId = null
                        selectedEffectClipId = null
                        selectedVideoClipId = null
                        videoSelected = false
                        updateLayerGroupVisibility()
                        updateToolMenu()
                        // Keyboard/editor otomatis muncul hanya jika belum ada clip Text,
                        // atau tombol Text ditekan lagi saat kelompok Text sudah aktif.
                        if (textClipManager.clips.isEmpty() || !switchingGroup) showTextEditor()
                    }

                    "Overlay", "Sticker" -> {
                        if (pair.second == "Overlay") {
                            val wasOverlayVisible = activeLayerGroup == "OVERLAY"
                            activeLayerGroup = "OVERLAY"
                            selectedAudioClipId = null
                            selectedTextClipId = null
                            selectedEffectClipId = null
                            clearOverlayVideoSelection()
                            clearAudioTrackSelection()
                            updateLayerGroupVisibility()
                            updateToolMenu()
                            // Jika layer overlay sudah ada tetapi sedang diminimize,
                            // ketukan pertama hanya membukanya. Ketukan berikutnya
                            // baru membuka pemilih berkas/galeri.
                            if (overlayVideoClips.isEmpty() || wasOverlayVisible) {
                                pickOverlayVideo.launch(arrayOf("video/*", "image/jpeg", "image/png"))
                            }
                        } else {
                            activeLayerGroup = "STICKER"
                            selectedAudioClipId = null
                            selectedTextClipId = null
                            selectedEffectClipId = null
                            clearOverlayVideoSelection()
                            updateLayerGroupVisibility()
                            updateToolMenu()
                        }
                    }

                    "Pisah" -> {
                        pushUndoSnapshot()
                        val second = audioClipManager.splitAudio(
                            timelineController.positionMs,
                            selectedAudioClipId
                        )
                        if (second != null) {
                            refreshAudioTracks()
                            selectAudioClip(selectedAudioClipId)
                        } else {
                            showMessage("Geser playhead ke dalam klip audio terpilih untuk memisahkannya.")
                        }
                    }

                    "PUDAR" -> {
                        selectedAudioClipId?.let { id ->
                            audioClipManager.clips.firstOrNull { it.id == id }?.let { showAudioFadeDialog(it) }
                        }
                    }

                    "Volume" -> {
                        if (selectedAudioClipId != null) {
                            val clip = audioClipManager.clips
                                .firstOrNull { it.id == selectedAudioClipId }
                            if (clip != null) showAudioClipVolume(clip)
                        } else {
                            val clip = videoClipManager.find(selectedVideoClipId)
                            if (clip != null) showVideoClipVolume(clip)
                        }
                    }

                    "Kecepatan" -> {
                        if (selectedAudioClipId != null) {
                            audioClipManager.clips.firstOrNull { it.id == selectedAudioClipId }?.let { showAudioClipSpeed(it) }
                        } else {
                            val clip = videoClipManager.find(selectedVideoClipId)
                            if (clip != null) showVideoClipSpeed(clip)
                        }
                    }

                    "Opasitas" -> {
                        if (selectedEffectClipId != null) {
                            effectClipManager.find(selectedEffectClipId)?.let { showEffectOpacityDialog(it) }
                            return@setOnClickListener
                        }
                        val clip = videoClipManager.find(selectedVideoClipId)
                        if (clip != null) showVideoClipOpacity(clip)
                    }

                    else -> {

                        showMessage(
                            "${pair.second} akan mendapatkan fungsi pada tahap berikutnya."
                        )
                    }
                }
            }

            row.addView(
                item,
                LinearLayout.LayoutParams(dp(78), dp(82))
            )
        }

        // Diagnostik playback hanya tersedia dari Menu Utama.
        if (menuSignature == "main") {
            val diagnosticsItem = createToolItem("⌁", "Diagnostik").apply {
                setOnClickListener { showPlaybackDiagnosticsDialog() }
            }
            row.addView(
                diagnosticsItem,
                LinearLayout.LayoutParams(dp(78), dp(82))
            )
        }

        scroll.addView(row)
        scroll.post { scroll.scrollTo(mainToolMenuScrollX.coerceAtLeast(0), 0) }

        toolsContainer.addView(
            scroll,
            LinearLayout.LayoutParams(-1, dp(90))
        )

        val toggle = TextView(this).apply {

            text = when {
                selectedAudioClipId != null || selectedTextClipId != null || selectedEffectClipId != null || selectedOverlayVideoClipId != null || videoSelected -> "KEMBALI KE MENU UTAMA"
                else -> "MENU VIDEO"
            }

            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(green)
        }

        toggle.setOnClickListener {
            if (selectedOverlayVideoClipId != null) {
                clearOverlayVideoSelection()
                refreshOverlayVideoTracks()
            } else if (selectedEffectClipId != null) {
                selectedEffectClipId = null
                refreshEffectTracks()
            } else if (selectedAudioClipId != null) {
                selectedAudioClipId = null
                clearAudioTrackSelection()
            } else if (selectedTextClipId != null) {
                selectedTextClipId = null
                refreshTextTracks()
            } else {
                videoSelected = !videoSelected
            }
            timeline.updateSelection(videoSelected)
            updateToolMenu()
        }

        // Tombol navigasi kembali tetap berada di bawah barisan menu utama.
        toolsContainer.addView(
            toggle,
            LinearLayout.LayoutParams(-1, dp(30))
        )
    }

    private fun showVisualLayerOrderDialog() {
        val dialog = android.app.Dialog(this)
        // Edit a draft: BATAL/outside-tap must never modify the active project order.
        val draftOrder = visualLayerOrder.toMutableList()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            setBackgroundColor(Color.rgb(22, 22, 22))
        }
        root.addView(TextView(this).apply {
            text = "URUTAN LAPISAN"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Urutan dari atas ke bawah. Perubahan diterapkan setelah SIMPAN."
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(5), 0, dp(12))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun renderRows() {
            list.removeAllViews()
            draftOrder.forEachIndexed { index, group ->
                val rowView = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(4), dp(4), dp(4))
                }
                rowView.addView(TextView(this).apply {
                    text = group
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                }, LinearLayout.LayoutParams(0, dp(42), 1f))
                val up = TextView(this).apply {
                    text = "▲"
                    gravity = Gravity.CENTER
                    setTextColor(if (index > 0) green else Color.DKGRAY)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    isEnabled = index > 0
                    setOnClickListener {
                        if (index > 0) {
                            java.util.Collections.swap(draftOrder, index, index - 1)
                            renderRows()
                        }
                    }
                }
                val down = TextView(this).apply {
                    text = "▼"
                    gravity = Gravity.CENTER
                    setTextColor(if (index < draftOrder.lastIndex) green else Color.DKGRAY)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    isEnabled = index < draftOrder.lastIndex
                    setOnClickListener {
                        if (index < draftOrder.lastIndex) {
                            java.util.Collections.swap(draftOrder, index, index + 1)
                            renderRows()
                        }
                    }
                }
                rowView.addView(up)
                rowView.addView(down)
                list.addView(rowView)
            }
        }
        renderRows()
        root.addView(list)
        val actions = LinearLayout(this).apply { gravity = Gravity.END }
        val cancel = TextView(this).apply {
            text = "BATAL"
            setTextColor(Color.LTGRAY)
            setPadding(dp(14), dp(12), dp(14), dp(8))
            setOnClickListener { dialog.dismiss() }
        }
        val save = TextView(this).apply {
            text = "SIMPAN"
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(12), dp(8), dp(8))
            setOnClickListener {
                visualLayerOrder.clear()
                visualLayerOrder.addAll(draftOrder)
                syncOverlayVideoPreview()
                updateTextPreview()
                saveCurrentProject()
                dialog.dismiss()
                showMessage("Urutan kelompok lapisan disimpan.")
            }
        }
        actions.addView(cancel)
        actions.addView(save)
        root.addView(actions)
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout((resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(dp(260)), -2)
            setGravity(Gravity.CENTER)
        }
    }

    // Elevation preview mengikuti urutan kelompok yang dipilih.
    // Nilai kecil menjaga kontrol seleksi tetap berada di atas konten.
    private fun isVisualGroupAbove(upperGroup: String, lowerGroup: String): Boolean {
        val upperIndex = visualLayerOrder.indexOf(upperGroup).let { if (it >= 0) it else Int.MAX_VALUE }
        val lowerIndex = visualLayerOrder.indexOf(lowerGroup).let { if (it >= 0) it else Int.MAX_VALUE }
        return upperIndex < lowerIndex
    }

    /**
     * EFFECT always affects the base video. It also affects overlay video only
     * when EFFECT is ordered above OVERLAY. Preview uses a clip-local clock;
     * export uses the composition-wide timeline clock.
     */
    private fun buildEffectsForOverlayLayer(
        clip: OverlayVideoClip,
        timelineOffsetMs: Long
    ): List<androidx.media3.common.Effect> {
        if (!isVisualGroupAbove("EFFECT", "OVERLAY")) return emptyList()
        return effectClipManager.clips.mapNotNull { effectClip ->
            if (effectClip.effectName !in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar")) return@mapNotNull null
            if (effectClip.intensity * effectClip.opacity <= 0.001f) return@mapNotNull null
            val overlapStart = maxOf(effectClip.startTimeMs, clip.startTimeMs)
            val overlapEnd = minOf(effectClip.endTimeMs, clip.endTimeMs)
            if (overlapEnd <= overlapStart) return@mapNotNull null
            val startUs = (overlapStart - timelineOffsetMs).coerceAtLeast(0L) * 1000L
            val endUs = (overlapEnd - timelineOffsetMs).coerceAtLeast(0L) * 1000L
            if (endUs <= startUs) return@mapNotNull null
            DreamyGlEffect(
                intensity = effectClip.intensity * effectClip.opacity,
                glowSpread = effectClip.glowSpread,
                warmth = effectClip.warmth,
                startTimeUs = startUs,
                endTimeUs = endUs,
                effectMode = when (effectClip.effectName) {
                    "Black & White" -> 1f
                    "Cahaya Lembut" -> 2f
                    "Guncang" -> 3f
                    "Chrome Blur" -> 4f
                    "Jantung Bergetar" -> 5f
                    else -> 0f
                },
                softFocus = effectClip.softFocus
            )
        }
    }

    private fun visualGroupElevation(group: String): Float {
        val index = visualLayerOrder.indexOf(group).let { if (it >= 0) it else visualLayerOrder.size - 1 }
        return dp(((visualLayerOrder.size - index) * 4)).toFloat()
    }

    private fun updateDreamyPreviewOverlay() {
        val position = if (::timelineController.isInitialized) currentTimelinePosition() else 0L
        // Effect Layer diproses sebagai beberapa pass shader berurutan.
        // State utama hanya menangani color grading dan transisi/zoom.
        dreamyPreviewState.intensity = 0f
        dreamyPreviewState.effectMode = 0f
        dreamyPreviewState.effectTimeSeconds = 0f
        dreamyPreviewState.glowSpread = 0.35f
        dreamyPreviewState.warmth = 0.5f
        dreamyPreviewState.softFocus = 0.35f
        // Ambil clip langsung dari PlaybackGroup/clock sumber aktif.
        // currentTimelinePosition() dapat tertahan pada batas clip saat playlist
        // memakai proxy atau beberapa clip digabung; itu membuat zoom clip pertama
        // terbawa ke clip berikutnya. Clock sumber memastikan state zoom dihitung
        // ulang dari nol untuk setiap clip yang benar-benar sedang diputar.
        val activeVideo = activeVideoClip()
        val activeVideoLocalMs = activeVideo?.let { clip ->
            val sourcePosition = activeClipSourcePosition(clip)
            ((sourcePosition - clip.sourceStartMs).coerceAtLeast(0L) /
                clip.speed.coerceIn(0.25f, 4f)).toLong().coerceIn(0L, clip.timelineDurationMs)
        } ?: 0L
        dreamyPreviewState.colorGrading = liveColorGradingPreview
            ?: activeVideo?.colorGrading ?: ColorGrading()
        dreamyPreviewState.animationZoomScale = activeVideo?.let {
            clipZoomScale(activeVideoLocalMs, it.timelineDurationMs, it.zoomInDurationMs, it.zoomOutDurationMs, it.zoomInMode, it.zoomOutMode)
        } ?: 1f

        // Transisi melewati satu frame hitam: klip kiri zoom + fade-out,
        // klip kanan fade-in dari hitam. Zoom dibuat lebih tegas hingga 2x.
        val incomingTransition = activeVideo?.let { incoming ->
            videoClipManager.transitions.firstOrNull {
                it.rightClipId == incoming.id && it.type == VideoTransition.Type.PULL_IN
            }
        }
        val outgoingTransition = activeVideo?.let { outgoing ->
            videoClipManager.transitions.firstOrNull {
                it.leftClipId == outgoing.id && it.type == VideoTransition.Type.PULL_IN
            }
        }
        dreamyPreviewState.pullInZoom = 1f
        dreamyPreviewState.pullInBlur = 0f
        dreamyPreviewState.pullInFade = 0f

        if (activeVideo != null && incomingTransition != null) {
            val durationMs = incomingTransition.durationMs.coerceIn(100L, 3000L)
                .coerceAtMost(activeVideo.timelineDurationMs.coerceAtLeast(1L))
            val localMs = activeVideoLocalMs.coerceAtLeast(0L)
            if (localMs < durationMs) {
                val progress = (localMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val eased = progress * progress * (3f - 2f * progress)
                dreamyPreviewState.pullInFade = 1f - eased
            }
        } else if (activeVideo != null && outgoingTransition != null) {
            val durationMs = outgoingTransition.durationMs.coerceIn(100L, 3000L)
                .coerceAtMost(activeVideo.timelineDurationMs.coerceAtLeast(1L))
            val localMs = activeVideoLocalMs.coerceAtLeast(0L)
            val transitionStartMs = (activeVideo.timelineDurationMs - durationMs).coerceAtLeast(0L)
            if (localMs >= transitionStartMs && localMs < activeVideo.timelineDurationMs) {
                val progress = ((localMs - transitionStartMs).toFloat() /
                    durationMs.toFloat()).coerceIn(0f, 1f)
                val eased = progress * progress * (3f - 2f * progress)
                dreamyPreviewState.pullInZoom = 1f + eased
                dreamyPreviewState.pullInFade = eased
            }
        }

        // Tidak memakai tint overlay; frame preview diproses oleh shader GPU.
        dreamyPreviewOverlay?.visibility = View.GONE
        updatePreviewVisualPipeline()
    }

    /**
     * Demand-based visual preview:
     * shader hanya dipasang saat ada fitur visual aktif. Nilai slider tetap live
     * melalui PreviewState; perubahan intensitas tidak membangun ulang pipeline.
     */
    private var previewVisualPipelineSignature: String = "OFF"
    // Perubahan SurfaceProcessor ditunda saat scrub/BUFFERING agar tidak
    // mengganggu proses seek dan membuat decoder tertahan di BUFFERING.
    private var previewVisualPipelineUpdatePending = false
    // Satu state/pass untuk setiap lane Effect reguler. Clip berurutan dalam
    // lane yang sama hanya mengganti uniform, bukan menambah SurfaceProcessor.
    private val effectLanePreviewStates = linkedMapOf<Int, DreamyPreviewState>()
    // Custom Filter yang tidak saling tumpang tindih berbagi satu GPU pass.
    // Slot tambahan hanya diperlukan bila beberapa filter benar-benar overlap.
    private val customFilterPreviewStates = mutableListOf<DreamyPreviewState>()

    private fun customFilterPipelineSlotCount(clips: List<EffectClip>): Int {
        val slotEnds = mutableListOf<Long>()
        clips.filter(::isCustomFilterClip)
            .sortedWith(compareBy<EffectClip> { it.startTimeMs }.thenBy { it.trackIndex })
            .forEach { clip ->
                val reusableSlot = slotEnds.indexOfFirst { it <= clip.startTimeMs }
                if (reusableSlot >= 0) slotEnds[reusableSlot] = clip.endTimeMs
                else slotEnds.add(clip.endTimeMs)
            }
        return slotEnds.size
    }

    /**
     * Satu sumber waktu untuk semua efek visual preview.
     * Saat scrub, playhead UI mendahului posisi decoder karena seek di-debounce.
     * Saat pause, posisi timeline adalah acuan; saat playback, gunakan clock player
     * yang sudah dipetakan ke timeline (termasuk speed dan PlaybackGroup).
     */
    private fun visualPreviewTimelinePosition(): Long {
        if (!::timelineController.isInitialized) {
            return if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else 0L
        }
        return when {
            isTimelineScrubbing -> pendingScrubPositionMs
            ::player.isInitialized && player.isPlaying -> currentTimelinePosition()
            else -> timelineController.positionMs
        }.coerceAtLeast(0L)
    }

    private fun updatePreviewVisualPipeline() {
        if (!::player.isInitialized) return

        val gradeActive = !dreamyPreviewState.colorGrading.isDefault
        val transitionActive = dreamyPreviewState.pullInFade > 0.001f ||
            dreamyPreviewState.pullInBlur > 0.001f ||
            dreamyPreviewState.pullInZoom > 1.001f
        val previewClip = activeVideoClip()
        val zoomActive = previewClip?.let {
            it.zoomInDurationMs > 0L || it.zoomOutDurationMs > 0L
        } == true

        val position = visualPreviewTimelinePosition()
        // Semua klip Effect yang didukung dipasang sebagai pass tetap. Status aktif
        // hanya mengubah uniform shader (intensity/mode), bukan daftar SurfaceProcessor.
        // Dengan begitu melewati awal/akhir Effect tidak memanggil setVideoEffects()
        // saat playback dan tidak mereset/menahan decoder.
        // Daftarkan pass Custom Filter sejak clip dibuat, meskipun grading masih
        // default. Dengan begitu CONFIRM hanya mengubah uniform/state shader dan
        // tidak menambah/membangun ulang SurfaceProcessor ketika playback berjalan.
        val supportedEffects = effectClipManager.clips.filter { clip ->
            clip.effectName in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar") ||
                clip.colorGrading != null || clip.effectName == "Sesuaikan"
        }
        val customFilters = supportedEffects.filter(::isCustomFilterClip)
        val regularEffects = supportedEffects.filterNot(::isCustomFilterClip)
        val regularLanes = regularEffects.map { it.trackIndex }.distinct().sorted()
        effectLanePreviewStates.keys.retainAll(regularLanes.toSet())

        regularLanes.forEach { lane ->
            val state = effectLanePreviewStates.getOrPut(lane) { DreamyPreviewState() }
            // Dalam satu lane, clip tidak boleh overlap. Ambil satu clip aktif;
            // saat playhead berada di jeda, pass tetap ada tetapi intensity nol.
            val clip = regularEffects.lastOrNull {
                it.trackIndex == lane && position >= it.startTimeMs && position < it.endTimeMs
            }
            val isActive = clip != null && clip.intensity * clip.opacity > 0.001f
            state.colorGrading = ColorGrading()
            state.intensity = if (isActive) (clip!!.intensity * clip.opacity).coerceIn(0f, 1f) else 0f
            state.glowSpread = clip?.glowSpread?.coerceIn(0f, 1f) ?: 0.35f
            state.warmth = clip?.warmth?.coerceIn(0f, 1f) ?: 0.5f
            state.softFocus = clip?.softFocus?.coerceIn(0f, 1f) ?: 0.35f
            state.effectTimeSeconds = if (clip != null) {
                ((position - clip.startTimeMs).coerceAtLeast(0L) / 1000f)
            } else 0f
            state.effectMode = if (isActive) when (clip!!.effectName) {
                "Black & White" -> 1f
                "Cahaya Lembut" -> 2f
                "Guncang" -> 3f
                "Chrome Blur" -> 4f
                "Jantung Bergetar" -> 5f
                else -> 0f
            } else 0f
        }

        val customSlotCount = customFilterPipelineSlotCount(customFilters)
        while (customFilterPreviewStates.size < customSlotCount) {
            customFilterPreviewStates.add(DreamyPreviewState())
        }
        while (customFilterPreviewStates.size > customSlotCount) {
            customFilterPreviewStates.removeAt(customFilterPreviewStates.lastIndex)
        }
        // Satu pass melayani semua filter berurutan. Filter yang overlap memakai
        // slot berurutan sendiri agar hasil grading bertumpuk tetap dipertahankan.
        val activeCustomFilters = customFilters.filter {
            position >= it.startTimeMs && position < it.endTimeMs
        }
        customFilterPreviewStates.forEachIndexed { index, state ->
            val activeClip = activeCustomFilters.getOrNull(index)
            state.colorGrading = activeClip?.colorGrading ?: ColorGrading()
            state.intensity = 0f
            state.effectMode = 0f
        }

        val baseShaderActive = gradeActive || transitionActive || zoomActive
        // Split pada filter berurutan tidak mengubah jumlah pass GPU.
        val includeBasePass = baseShaderActive || supportedEffects.isNotEmpty()
        // Signature hanya merepresentasikan topologi GPU. ID clip sengaja
        // tidak dipakai: split/undo dalam lane yang sama tidak mengubah jumlah pass.
        val signature = "base=" + includeBasePass +
            ";effectLanes=" + regularLanes.joinToString(",") +
            ";customSlots=" + customSlotCount
        if (signature == previewVisualPipelineSignature) {
            previewVisualPipelineUpdatePending = false
            return
        }
        // Jangan mengganti SurfaceProcessor ketika decoder sedang berjalan atau
        // sudah diberi perintah play. setVideoEffects dapat mereset jalur frame
        // Media3 dan menyebabkan preview macet setelah split/undo.
        // Simpan perubahan struktur; listener playback akan menerapkannya setelah pause.
        if (isTimelineScrubbing || player.playbackState != Player.STATE_READY ||
            player.isPlaying || player.playWhenReady) {
            previewVisualPipelineUpdatePending = true
            recordPlaybackDiagnostic(
                "VISUAL_PIPELINE_DEFERRED playing=${player.isPlaying} " +
                    "playWhenReady=${player.playWhenReady} state=${player.playbackState}"
            )
            return
        }

        val effects = buildLivePreviewVideoEffects(includeBasePass, supportedEffects)
        player.setVideoEffects(effects)
        previewVisualPipelineSignature = signature
        recordPlaybackDiagnostic(
            "VISUAL_PIPELINE signature=" + signature + " effects=" + effects.size +
                " grade=" + gradeActive + " effectLayers=" + supportedEffects.size +
                " transition=" + transitionActive
        )
    }
    private fun buildLivePreviewVideoEffects(
        includeBasePass: Boolean,
        supportedEffects: List<EffectClip>
    ): List<androidx.media3.common.Effect> {
        val customFilters = supportedEffects.filter(::isCustomFilterClip)
        val regularEffects = supportedEffects.filterNot(::isCustomFilterClip)
        val customSlotCount = customFilterPipelineSlotCount(customFilters)
        val regularLanes = regularEffects.map { it.trackIndex }.distinct().sorted()
        while (customFilterPreviewStates.size < customSlotCount) {
            customFilterPreviewStates.add(DreamyPreviewState())
        }
        val effects = ArrayList<androidx.media3.common.Effect>(
            regularLanes.size + customSlotCount + 1
        )
        if (includeBasePass) {
            effects.add(DreamyGlEffect(
                intensity = 0f,
                glowSpread = 0.35f,
                warmth = 0.5f,
                previewState = dreamyPreviewState
            ))
        }
        // Satu GPU pass per lane reguler, bukan per clip. Urutan lane
        // dipertahankan agar susunan layer tetap konsisten.
        regularLanes.forEach { lane ->
            val state = effectLanePreviewStates.getOrPut(lane) { DreamyPreviewState() }
            effects.add(DreamyGlEffect(
                intensity = 1f,
                glowSpread = 0.35f,
                warmth = 0.5f,
                previewState = state
            ))
        }
        // Custom Filter tetap memakai slot interval tersendiri agar grading
        // yang overlap tetap diproses berlapis seperti sebelumnya.
        if (customSlotCount > 0) {
            customFilterPreviewStates.take(customSlotCount).forEach { state ->
                effects.add(DreamyGlEffect(
                    intensity = 1f,
                    glowSpread = 0.35f,
                    warmth = 0.5f,
                    previewState = state
                ))
            }
        }
        return effects
    }

    private fun buildDreamyColorMatrix(amount: Float): RgbMatrix {
        val strength = amount.coerceIn(0f, 1f)
        val scale = 1f - 0.12f * strength
        val lift = 0.035f * strength
        val matrix = floatArrayOf(
            scale, 0f, 0f, 0f,
            0f, scale, 0f, 0f,
            0f, 0f, scale, 0f,
            lift + 0.018f * strength, lift, lift + 0.008f * strength, 1f
        )
        return RgbMatrix { _, _ -> matrix }
    }

    private fun buildDreamyVideoEffects(amount: Float): List<androidx.media3.common.Effect> =
        if (amount > 0.001f) listOf(buildDreamyColorMatrix(amount)) else emptyList()

    private fun isCustomFilterClip(clip: EffectClip): Boolean =
        clip.effectName == "Custom Filter" || clip.effectName == "Sesuaikan" || clip.colorGrading != null

    private fun createCustomFilterLayer() {
        // Ikuti perilaku tombol Text: jika sudah ada Custom Filter,
        // tombol hanya membuka kelompok Effect. Keputusan ini tidak bergantung
        // pada posisi playhead maupun clip yang sedang tampil.
        val customClips = effectClipManager.clips.filter(::isCustomFilterClip)
        if (customClips.isNotEmpty()) {
            selectedEffectClipId = null
            activeLayerGroup = "EFFECT"
            refreshEffectTracks()
            updateLayerGroupVisibility()
            updateToolMenu()
            // Jangan membuat clip, menggeser playhead, atau memilih clip lama.
            return
        }
        // Hanya buat clip pertama ketika belum ada Custom Filter sama sekali.
        val position = layerInsertionPositionMs()
        // Jika playhead sedang berada di dalam Custom Filter, buat clip baru.
        // Panel grading baru dibuka setelah pengguna memilih clip manual lalu menekan Atur.
        var stage = "posisi"
        var createdClip: EffectClip? = null
        try {
            stage = "undo"
            pushUndoSnapshot()

            stage = "buat clip"
            val clip = EffectClip(
                effectName = "Custom Filter",
                startTimeMs = position,
                durationMs = 5000L,
                colorGrading = ColorGrading()
            )
            effectClipManager.add(clip)
            createdClip = clip

            stage = "atur seleksi"
            selectedEffectClipId = null
            selectedTextClipId = null
            selectedAudioClipId = null
            selectedOverlayVideoClipId = null
            selectedVideoClipId = null
            videoSelected = false
            clearAudioTrackSelection()
            activeLayerGroup = "EFFECT"

            // Jangan menyentuh seleksi TimelineView video di sini. Layer Effect
            // memiliki seleksi sendiri dan clip baru memang harus belum terpilih.
            stage = "refresh layer"
            refreshEffectTracks()

            stage = "simpan project"
            saveCurrentProject()

            stage = "perbarui menu"
            updateToolMenu()
        } catch (error: Throwable) {
            // Jangan biarkan satu kegagalan UI saat menambah layer menutup editor.
            createdClip?.let { effectClipManager.remove(it.id) }
            runCatching { refreshEffectTracks() }
            runCatching { updateToolMenu() }
            Log.e("CUPCAKE_CUSTOM_FILTER", "Gagal membuat layer pada tahap: $stage", error)
            showMessage("Custom Filter gagal pada tahap $stage: ${error.javaClass.simpleName}")
        }
    }

    private fun showAdjustmentLayerGrading(existing: EffectClip? = null) {
        val isNewLayer = existing == null
        val position = existing?.startTimeMs ?: layerInsertionPositionMs()
        val target = existing ?: EffectClip(
            effectName = "Custom Filter",
            startTimeMs = position,
            durationMs = 5000L,
            colorGrading = ColorGrading()
        )
        // Pastikan layer sudah benar-benar terdaftar di timeline sebelum panel
        // grading dibuka. Saat CONFIRM, panel hanya memperbarui datanya.
        if (isNewLayer) effectClipManager.add(target)
        // Pilih layer secara eksplisit sebelum membuka panel grading.
        selectedEffectClipId = target.id
        selectedTextClipId = null
        selectedAudioClipId = null
        selectedOverlayVideoClipId = null
        selectedVideoClipId = null
        videoSelected = false
        clearAudioTrackSelection()
        activeLayerGroup = "EFFECT"
        refreshEffectTracks()
        updateToolMenu()
        val previewClip = VideoClip(
            sourceUri = "adjustment://layer",
            sourceStartMs = 0L,
            durationMs = target.durationMs.coerceAtLeast(1L),
            sourceDurationMs = target.durationMs.coerceAtLeast(1L),
            timelineStartMs = target.startTimeMs
        )
        showVideoColorGrading(previewClip, target, removeAdjustmentOnCancel = isNewLayer)
    }

    private fun showEffectPicker() {
        val options = listOf("Guncang", "Chrome Blur", "Jantung Bergetar", "Cahaya Lembut", "Black & White")
        var chosen = options.first()
        val dialog = android.app.Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply { setColor(Color.rgb(20, 20, 20)); cornerRadius = dp(18).toFloat() }
        }
        root.addView(TextView(this).apply { text = "PILIH EFFECT"; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE) })
        root.addView(TextView(this).apply { text = "Pilih efek untuk ditambahkan ke timeline"; textSize = 11f; setTextColor(Color.LTGRAY); setPadding(0, dp(5), 0, dp(12)) })
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        options.forEachIndexed { index, name ->
            val radio = RadioButton(this).apply { text = name; setTextColor(Color.WHITE); buttonTintList = android.content.res.ColorStateList.valueOf(green); id = View.generateViewId(); textSize = 14f; isChecked = index == 0 }
            radio.setOnCheckedChangeListener { _, checked -> if (checked) chosen = name }
            group.addView(radio, RadioGroup.LayoutParams(-1, dp(44)))
        }
        root.addView(group)
        val actions = LinearLayout(this).apply { gravity = Gravity.END }
        val cancel = TextView(this).apply { text = "BATAL"; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER; setPadding(dp(16), dp(12), dp(16), dp(8)) }
        val confirm = TextView(this).apply { text = "KONFIRMASI"; setTextColor(green); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(dp(16), dp(12), dp(8), dp(8)) }
        actions.addView(cancel); actions.addView(confirm); root.addView(actions)
        dialog.setContentView(root)
        cancel.setOnClickListener { dialog.dismiss() }
        confirm.setOnClickListener {
            pushUndoSnapshot()
            val clip = EffectClip(
                effectName = chosen,
                startTimeMs = layerInsertionPositionMs(),
                durationMs = 5000L,
                intensity = if (chosen == "Black & White") 1f else if (chosen == "Jantung Bergetar") 0.95f else 0.65f,
                glowSpread = if (chosen == "Jantung Bergetar") 0.35f else 0.35f,
                warmth = if (chosen == "Jantung Bergetar") 0.45f else 0.5f,
                softFocus = if (chosen == "Jantung Bergetar") 0.90f else 0.35f
            )
            effectClipManager.add(clip)
            selectedEffectClipId = clip.id
            selectedTextClipId = null; selectedAudioClipId = null; selectedVideoClipId = null; videoSelected = false
            activeLayerGroup = "EFFECT"
            dialog.dismiss(); refreshEffectTracks(); saveCurrentProject(); updateToolMenu()
        }
        dialog.show()
        dialog.window?.apply { setLayout(-1, -2); setGravity(Gravity.BOTTOM); setBackgroundDrawableResource(android.R.color.transparent) }
        root.post {
            root.translationY = root.height.toFloat().coerceAtLeast(dp(220).toFloat())
            root.animate().translationY(0f).setDuration(260L).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun showEffectOpacityDialog(clip: EffectClip) {
        pushUndoSnapshot()
        val originalOpacity = clip.opacity
        val seek = SeekBar(this).apply { max = 100; progress = (clip.opacity * 100).toInt().coerceIn(0, 100) }
        val label = TextView(this).apply { text = "Opasitas " + seek.progress + "%"; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { label.text = "Opasitas " + value + "%"; clip.opacity = value / 100f }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8)); addView(label); addView(seek) }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Opasitas Effect").setView(box)
            .setNegativeButton("Batal") { _, _ -> clip.opacity = originalOpacity; refreshEffectTracks() }
            .setPositiveButton("Simpan") { _, _ -> saveCurrentProject(); refreshEffectTracks() }.show()
    }
    private fun showVideoColorGrading(
        clip: VideoClip,
        adjustmentTarget: EffectClip? = null,
        removeAdjustmentOnCancel: Boolean = false
    ) {
        var working = adjustmentTarget?.colorGrading ?: clip.colorGrading
        var applyToAll = false
        var confirmed = false
        var activeCategory = "CAHAYA"
        var selectedColor = "red"

        data class GradeControl(
            val title: String, val min: Float, val max: Float, val suffix: String = "",
            val read: (ColorGrading) -> Float,
            val write: (ColorGrading, Float) -> ColorGrading
        )
        val categories = linkedMapOf(
            "CAHAYA" to listOf(
                GradeControl("Exposure", -2f, 2f, " EV", { it.exposure }, { g, v -> g.copy(exposure = v) }),
                GradeControl("Contrast", -100f, 100f, "", { it.contrast }, { g, v -> g.copy(contrast = v) }),
                GradeControl("Highlights", -100f, 100f, "", { it.highlights }, { g, v -> g.copy(highlights = v) }),
                GradeControl("Shadows", -100f, 100f, "", { it.shadows }, { g, v -> g.copy(shadows = v) }),
                GradeControl("Whites", -100f, 100f, "", { it.whites }, { g, v -> g.copy(whites = v) }),
                GradeControl("Blacks", -100f, 100f, "", { it.blacks }, { g, v -> g.copy(blacks = v) })
            ),
            "WARNA" to listOf(
                GradeControl("Temperature", -100f, 100f, "", { it.temperature }, { g, v -> g.copy(temperature = v) }),
                GradeControl("Tint", -100f, 100f, "", { it.tint }, { g, v -> g.copy(tint = v) }),
                GradeControl("Vibrance", -100f, 100f, "", { it.vibrance }, { g, v -> g.copy(vibrance = v) }),
                GradeControl("Saturation", -100f, 100f, "", { it.saturation }, { g, v -> g.copy(saturation = v) })
            ),
            "CC" to emptyList(),
            "EFEK" to listOf(
                GradeControl("Texture", -100f, 100f, "", { it.texture }, { g, v -> g.copy(texture = v) }),
                GradeControl("Clarity", -100f, 100f, "", { it.clarity }, { g, v -> g.copy(clarity = v) }),
                GradeControl("Dehaze", -100f, 100f, "", { it.dehaze }, { g, v -> g.copy(dehaze = v) }),
                GradeControl("Vignette", -100f, 100f, "", { it.vignette }, { g, v -> g.copy(vignette = v) }),
                GradeControl("Grain", 0f, 100f, "", { it.grain }, { g, v -> g.copy(grain = v) })
            ),
            "DETAIL" to listOf(
                GradeControl("Sharpening", 0f, 100f, "", { it.sharpening }, { g, v -> g.copy(sharpening = v) }),
                GradeControl("Noise Reduction", 0f, 100f, "", { it.noiseReduction }, { g, v -> g.copy(noiseReduction = v) })
            )
        )
        val colorNames = listOf(
            "red" to "MERAH", "orange" to "ORANYE", "yellow" to "KUNING", "green" to "HIJAU",
            "aqua" to "CYAN", "blue" to "BIRU", "purple" to "UNGU", "magenta" to "MAGENTA"
        )
        fun colorControls(color: String): List<GradeControl> {
            val title = colorNames.first { it.first == color }.second
            return listOf(
                GradeControl("Hue • $title", -100f, 100f, "", { g -> when (color) {
                    "red" -> g.redHue; "orange" -> g.orangeHue; "yellow" -> g.yellowHue; "green" -> g.greenHue
                    "aqua" -> g.aquaHue; "blue" -> g.blueHue; "purple" -> g.purpleHue; else -> g.magentaHue
                } }, { g, v -> when (color) {
                    "red" -> g.copy(redHue = v); "orange" -> g.copy(orangeHue = v); "yellow" -> g.copy(yellowHue = v); "green" -> g.copy(greenHue = v)
                    "aqua" -> g.copy(aquaHue = v); "blue" -> g.copy(blueHue = v); "purple" -> g.copy(purpleHue = v); else -> g.copy(magentaHue = v)
                } }),
                GradeControl("Saturation • $title", -100f, 100f, "", { g -> when (color) {
                    "red" -> g.redSaturation; "orange" -> g.orangeSaturation; "yellow" -> g.yellowSaturation; "green" -> g.greenSaturation
                    "aqua" -> g.aquaSaturation; "blue" -> g.blueSaturation; "purple" -> g.purpleSaturation; else -> g.magentaSaturation
                } }, { g, v -> when (color) {
                    "red" -> g.copy(redSaturation = v); "orange" -> g.copy(orangeSaturation = v); "yellow" -> g.copy(yellowSaturation = v); "green" -> g.copy(greenSaturation = v)
                    "aqua" -> g.copy(aquaSaturation = v); "blue" -> g.copy(blueSaturation = v); "purple" -> g.copy(purpleSaturation = v); else -> g.copy(magentaSaturation = v)
                } }),
                GradeControl("Luminance • $title", -100f, 100f, "", { g -> when (color) {
                    "red" -> g.redLuminance; "orange" -> g.orangeLuminance; "yellow" -> g.yellowLuminance; "green" -> g.greenLuminance
                    "aqua" -> g.aquaLuminance; "blue" -> g.blueLuminance; "purple" -> g.purpleLuminance; else -> g.magentaLuminance
                } }, { g, v -> when (color) {
                    "red" -> g.copy(redLuminance = v); "orange" -> g.copy(orangeLuminance = v); "yellow" -> g.copy(yellowLuminance = v); "green" -> g.copy(greenLuminance = v)
                    "aqua" -> g.copy(aquaLuminance = v); "blue" -> g.copy(blueLuminance = v); "purple" -> g.copy(purpleLuminance = v); else -> g.copy(magentaLuminance = v)
                } })
            )
        }

        val dialog = android.app.Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(17, 17, 17))
                setStroke(dp(1), Color.rgb(55, 55, 55))
                cornerRadius = dp(18).toFloat()
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "SESUAIKAN"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, dp(38), 1f))
        val resetButton = TextView(this).apply {
            text = "↻"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(38, 38, 38))
                setStroke(dp(1), Color.rgb(85, 85, 85))
                shape = android.graphics.drawable.GradientDrawable.OVAL
            }
            contentDescription = "Reset kategori"
        }
        header.addView(resetButton, LinearLayout.LayoutParams(dp(38), dp(38)))
        root.addView(header)
        root.addView(TextView(this).apply {
            text = "COLOR GRADING  •  NON-DESTRUCTIVE"
            textSize = 10f
            setTextColor(Color.GRAY)
            setPadding(0, dp(2), 0, dp(7))
        })

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(3), dp(5), dp(3), dp(5))
        }
        val scroll = ScrollView(this).apply { isFillViewport = false; addView(content) }
        val status = TextView(this).apply { textSize = 10f; setTextColor(green); setPadding(dp(2), dp(2), dp(2), dp(2)) }

        var pendingPausedPreviewRefresh: Runnable? = null
        fun refreshPreview() {
            liveColorGradingPreview = working
            updateDreamyPreviewOverlay()

            // Saat video berhenti, perubahan uniform shader tidak otomatis meminta
            // frame baru. Seek ke posisi yang sama (dengan debounce) memaksa decoder
            // merender ulang frame diam tanpa menjalankan playback.
            if (!player.isPlaying && player.playbackState == Player.STATE_READY) {
                pendingPausedPreviewRefresh?.let(handler::removeCallbacks)
                val previewPosition = currentTimelinePosition()
                val refreshFrame = Runnable {
                    if (dialog.isShowing && !player.isPlaying &&
                        player.playbackState == Player.STATE_READY
                    ) {
                        seekTimelinePosition(previewPosition)
                        playerView.postInvalidate()
                    }
                }
                pendingPausedPreviewRefresh = refreshFrame
                handler.postDelayed(refreshFrame, 45L)
            }
        }
        fun addSlider(control: GradeControl, ccColor: Int? = null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(3), dp(2), dp(5))
            }
            val label = TextView(this).apply { textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
            val seek = SeekBar(this).apply {
                max = 1000
                thumbTintList = android.content.res.ColorStateList.valueOf(ccColor ?: green)
                if (ccColor == null) {
                    progressTintList = android.content.res.ColorStateList.valueOf(green)
                } else {
                    val gradientColors = when {
                        control.title.startsWith("Hue") -> intArrayOf(
                            Color.RED, Color.rgb(255, 145, 0), Color.YELLOW,
                            Color.GREEN, Color.CYAN, Color.BLUE, Color.rgb(145, 45, 210),
                            Color.MAGENTA, Color.RED
                        )
                        control.title.startsWith("Saturation") -> intArrayOf(
                            Color.rgb(105, 105, 105), ccColor, Color.WHITE
                        )
                        else -> intArrayOf(Color.BLACK, ccColor, Color.WHITE)
                    }
                    val trackHeight = dp(8)
                    val trackBackground = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = (trackHeight / 2f)
                        setColor(Color.rgb(48, 48, 48))
                    }
                    val gradientTrack = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                        gradientColors
                    ).apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = trackHeight / 2f
                    }
                    val progressTrack = android.graphics.drawable.ClipDrawable(
                        gradientTrack, Gravity.LEFT, android.graphics.drawable.ClipDrawable.HORIZONTAL
                    )
                    val layers = android.graphics.drawable.LayerDrawable(
                        arrayOf(trackBackground, progressTrack)
                    ).apply {
                        setId(0, android.R.id.background)
                        setId(1, android.R.id.progress)
                        setLayerHeight(0, trackHeight)
                        setLayerHeight(1, trackHeight)
                        setLayerGravity(0, Gravity.CENTER_VERTICAL)
                        setLayerGravity(1, Gravity.CENTER_VERTICAL)
                    }
                    progressDrawable = layers
                    minimumHeight = dp(30)
                }
            }
            fun showValue(value: Float) {
                label.text = if (control.suffix == " EV") {
                    "${control.title}    ${String.format(Locale.US, "%+.2f", value)} EV"
                } else "${control.title}    ${value.toInt()}"
            }
            val initial = control.read(working).coerceIn(control.min, control.max)
            seek.progress = (((initial - control.min) / (control.max - control.min)) * 1000f).toInt()
            showValue(initial)
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val value = control.min + (control.max - control.min) * progress / 1000f
                    showValue(value)
                    working = control.write(working, value)
                    refreshPreview()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
            row.addView(label)
            row.addView(seek)
            content.addView(row)
        }
        fun renderCategory() {
            content.removeAllViews()
            if (activeCategory == "CC") {
                val palette = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
                val colorRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val swatches = mapOf(
                    "red" to Color.rgb(235,65,65), "orange" to Color.rgb(245,145,45),
                    "yellow" to Color.rgb(245,220,55), "green" to Color.rgb(65,190,90),
                    "aqua" to Color.rgb(45,205,195), "blue" to Color.rgb(55,120,235),
                    "purple" to Color.rgb(150,85,210), "magenta" to Color.rgb(220,65,165)
                )
                colorNames.forEach { (key, label) ->
                    val colorValue = swatches[key] ?: Color.WHITE
                    val selected = selectedColor == key
                    val swatch = TextView(this).apply {
                        text = if (selected) "✓" else ""
                        textSize = 17f
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        setTextColor(Color.WHITE)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(colorValue)
                            setStroke(dp(if (selected) 3 else 1), if (selected) Color.WHITE else Color.rgb(85, 85, 85))
                        }
                        alpha = if (selected) 1f else 0.82f
                        elevation = dp(if (selected) 4 else 1).toFloat()
                        setOnClickListener {
                            selectedColor = key
                            renderCategory()
                        }
                        contentDescription = label
                    }
                    colorRow.addView(swatch, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                        marginStart = dp(5)
                        marginEnd = dp(5)
                    })
                }
                palette.addView(colorRow)
                content.addView(palette)
                content.addView(TextView(this).apply {
                    text = colorNames.first { it.first == selectedColor }.second
                    textSize = 10f
                    setTextColor(Color.LTGRAY)
                    setPadding(dp(3), 0, 0, dp(2))
                })
                colorControls(selectedColor).forEach { addSlider(it, swatches[selectedColor]) }
            } else {
                categories[activeCategory].orEmpty().forEach { addSlider(it) }
            }
        }
        fun updateTabs() {
            tabs.removeAllViews()
            categories.keys.forEach { name ->
                val selected = name == activeCategory
                val tab = TextView(this).apply {
                    text = name
                    textSize = 10f
                    typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    gravity = Gravity.CENTER
                    setTextColor(if (selected) green else Color.LTGRAY)
                    setPadding(dp(5), dp(10), dp(5), dp(10))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(if (selected) Color.rgb(31, 48, 40) else Color.TRANSPARENT)
                        cornerRadius = dp(8).toFloat()
                    }
                    setOnClickListener {
                        activeCategory = name
                        updateTabs()
                        renderCategory()
                    }
                }
                tabs.addView(tab, LinearLayout.LayoutParams(0, dp(38), 1f))
            }
        }
        resetButton.setOnClickListener {
            if (activeCategory == "CC") {
                colorControls(selectedColor).forEach { control -> working = control.write(working, 0f) }
                status.text = "CC ${colorNames.first { it.first == selectedColor }.second} direset."
            } else {
                categories[activeCategory].orEmpty().forEach { control -> working = control.write(working, 0f) }
                status.text = "Slider ${activeCategory.lowercase(Locale.ROOT)} direset."
            }
            renderCategory()
            refreshPreview()
        }
        updateTabs()
        renderCategory()
        root.addView(tabs)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Kontrol tambahan agar play dan replay tetap bisa dipakai saat panel menutupi tombol utama.
        val playbackControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        }
        fun playbackControl(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(37, 37, 37))
                setStroke(dp(1), Color.rgb(75, 75, 75))
                cornerRadius = dp(9).toFloat()
            }
        }
        var repeatSelectedClip = false
        val replayButton = playbackControl("↶ 10s")
        replayButton.setOnClickListener {
            val wasPlaying = player.isPlaying
            val target = (currentTimelinePosition() - 10_000L).coerceAtLeast(0L)
            seekTimelinePosition(target)
            updateTime()
            if (wasPlaying && !player.isPlaying) player.play()
            updatePlayButton()
        }
        val panelPlayButton = playbackControl("▶  PLAY")
        val selectedClipLoopRunnable = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (repeatSelectedClip) {
                    val position = currentTimelinePosition()
                    val reachedSelectedClipEnd = position >= clip.timelineEndMs - 25L ||
                        player.playbackState == Player.STATE_ENDED
                    if (reachedSelectedClipEnd) {
                        seekTimelinePosition(clip.timelineStartMs)
                        player.play()
                    }
                }
                handler.postDelayed(this, 35L)
            }
        }
        panelPlayButton.setOnClickListener {
            if (player.isPlaying || repeatSelectedClip) {
                repeatSelectedClip = false
                player.pause()
            } else {
                val position = currentTimelinePosition()
                if (position < clip.timelineStartMs || position >= clip.timelineEndMs) {
                    seekTimelinePosition(clip.timelineStartMs)
                }
                repeatSelectedClip = true
                player.play()
            }
            panelPlayButton.text = if (repeatSelectedClip) "Ⅱ  PAUSE" else "▶  PLAY"
            updatePlayButton()
        }
        handler.post(selectedClipLoopRunnable)
        playbackControls.addView(replayButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(5) })
        playbackControls.addView(panelPlayButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(5) })
        root.addView(playbackControls)
        root.addView(status)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        fun actionButton(title: String, color: Int, weight: Float, onClick: () -> Unit) {
            val button = TextView(this).apply {
                text = title
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(color)
                setPadding(dp(7), dp(11), dp(7), dp(11))
                setOnClickListener { onClick() }
            }
            actions.addView(button, LinearLayout.LayoutParams(0, dp(40), weight))
        }
        actionButton("RESET ALL", Color.LTGRAY, 0.9f) {
            working = ColorGrading()
            applyToAll = false
            status.text = "Semua slider color grading dikembalikan ke nilai awal."
            renderCategory()
            refreshPreview()
        }
        if (adjustmentTarget == null) actionButton("FOR ALL", Color.LTGRAY, 0.9f) {
            applyToAll = !applyToAll
            status.text = if (applyToAll) "Akan diterapkan ke semua klip saat CONFIRM." else ""
        }
        actionButton("CONFIRM", green, 1.2f) {
            pushUndoSnapshot()
            if (adjustmentTarget != null) {
                adjustmentTarget.colorGrading = working
                if (effectClipManager.clips.none { it.id == adjustmentTarget.id }) effectClipManager.add(adjustmentTarget)
                selectedEffectClipId = adjustmentTarget.id
                selectedTextClipId = null
                selectedAudioClipId = null
                selectedOverlayVideoClipId = null
                selectedVideoClipId = null
                videoSelected = false
                clearAudioTrackSelection()
                activeLayerGroup = "EFFECT"
                refreshEffectTracks()
            } else if (applyToAll) videoClipManager.clips.forEach { it.colorGrading = working }
            else clip.colorGrading = working
            liveColorGradingPreview = null
            confirmed = true
            saveCurrentProject()
            updateDreamyPreviewOverlay()
            updateToolMenu()
            dialog.dismiss()
        }
        root.addView(actions)
        dialog.setContentView(root)
        // Tetapkan ukuran dan posisi sebelum dialog ditampilkan agar window
        // tidak berpindah dari posisi default saat animasi sedang berjalan.
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setWindowAnimations(R.style.CapcakeBottomSheetAnimation)
            setGravity(Gravity.BOTTOM)
            setLayout(
                (resources.displayMetrics.widthPixels * 0.96f).toInt(),
                (resources.displayMetrics.heightPixels * 0.60f).toInt()
            )
            attributes = attributes.apply { dimAmount = 0f }
        }
        dialog.setOnDismissListener {
            handler.removeCallbacks(selectedClipLoopRunnable)
            pendingPausedPreviewRefresh?.let(handler::removeCallbacks)
            repeatSelectedClip = false
            if (!confirmed) {
                liveColorGradingPreview = null
                updateDreamyPreviewOverlay()
                // Layer baru hanya dipertahankan setelah pengguna menekan CONFIRM.
                if (removeAdjustmentOnCancel && adjustmentTarget != null) {
                    effectClipManager.remove(adjustmentTarget.id)
                    if (selectedEffectClipId == adjustmentTarget.id) selectedEffectClipId = null
                    refreshEffectTracks()
                    updateToolMenu()
                }
            }
        }
        dialog.show()
    }

    private fun showEffectPanel() {
        val clip = effectClipManager.find(selectedEffectClipId)
        if (clip == null || clip.effectName !in setOf("Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar")) {
            showMessage("Pilih klip Guncang, Chrome Blur, Jantung Bergetar, atau Cahaya Lembut terlebih dahulu.")
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(12))
            setBackgroundColor(Color.rgb(19, 19, 19))
        }
        panel.addView(TextView(this).apply {
            text = clip.effectName.uppercase(); textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
        })
        panel.addView(TextView(this).apply {
            text = when (clip.effectName) {
                "Guncang" -> "Atur kekuatan guncangan kamera."
                "Chrome Blur" -> "Atur kekuatan pemisahan warna dan blur."
                "Jantung Bergetar" -> "Sapuan radial halus tanpa bayangan frame ganda."
                else -> "Atur sebaran cahaya, kelembutan, dan warna."
            }
            textSize = 11f; setTextColor(Color.LTGRAY); setPadding(0, dp(5), 0, dp(12))
        })
        fun addSlider(title: String, initial: Float, onValue: (Float) -> Unit) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(5), 0, dp(7)) }
            val value = TextView(this).apply {
                text = "${title}  ${(initial * 100).toInt()}%"
                textSize = 12f; setTextColor(Color.WHITE)
            }
            val seek = SeekBar(this).apply {
                max = 100
                progress = (initial.coerceIn(0f, 1f) * 100).toInt()
                progressTintList = android.content.res.ColorStateList.valueOf(green)
                thumbTintList = android.content.res.ColorStateList.valueOf(green)
            }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val amount = progress / 100f
                    value.text = "${title}  ${progress}%"
                    onValue(amount)
                    updateDreamyPreviewOverlay()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
            row.addView(value); row.addView(seek); panel.addView(row)
        }
        val oldIntensity = clip.intensity
        val oldSpread = clip.glowSpread
        val oldWarmth = clip.warmth
        val oldSoftFocus = clip.softFocus
        if (clip.effectName == "Cahaya Lembut") {
            addSlider("Intensity", clip.intensity) { clip.intensity = it }
            addSlider("Light Spread", clip.glowSpread) { clip.glowSpread = it }
            addSlider("Tone / Warmth", clip.warmth) { clip.warmth = it }
            addSlider("Soft Focus / Blur", clip.softFocus) { clip.softFocus = it }
        } else if (clip.effectName == "Chrome Blur") {
            addSlider("Kekuatan Zoom Radial", clip.intensity) { clip.intensity = it }
            addSlider("Pemisahan RGB", clip.glowSpread) { clip.glowSpread = it }
            addSlider("Radial Blur", clip.softFocus) { clip.softFocus = it }
        } else if (clip.effectName == "Jantung Bergetar") {
            addSlider("Kekuatan Sapuan", clip.intensity) { clip.intensity = it }
            addSlider("Panjang Garis Sapuan", clip.softFocus) { clip.softFocus = it }
            addSlider("Area Fokus Tengah", clip.glowSpread) { clip.glowSpread = it }
            addSlider("Kecepatan Denyut", clip.warmth) { clip.warmth = it }
        } else {
            addSlider("Intensity", clip.intensity) { clip.intensity = it }
            addSlider("Kekuatan Guncangan", clip.intensity) { clip.intensity = it }
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(panel).setNegativeButton("BATAL", null)
            .setPositiveButton("SELESAI", null).create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(19, 19, 19)); setStroke(dp(1), Color.rgb(58, 58, 58)); cornerRadius = dp(14).toFloat()
            })
            dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.apply {
                setTextColor(Color.LTGRAY)
                setOnClickListener {
                    clip.intensity = oldIntensity
                    clip.glowSpread = oldSpread
                    clip.warmth = oldWarmth
                    clip.softFocus = oldSoftFocus
                    updateDreamyPreviewOverlay()
                    dialog.dismiss()
                }
            }
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.apply {
                setTextColor(green)
                setOnClickListener {
                    pushUndoSnapshot()
                    saveCurrentProject()
                    refreshEffectTracks()
                    updateDreamyPreviewOverlay()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
    private fun showAspectRatioPicker() {
        val ratios = listOf("9:16", "16:9", "1:1", "4:3", "3:4")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(14), dp(10), dp(14))
            setBackgroundColor(Color.BLACK)
        }

        lateinit var ratioDialog: androidx.appcompat.app.AlertDialog
        ratios.forEach { ratio ->
            val parts = ratio.split(":")
            val widthRatio = parts[0].toFloat()
            val heightRatio = parts[1].toFloat()
            val maxSide = dp(48)
            val boxWidth: Int
            val boxHeight: Int
            if (widthRatio >= heightRatio) {
                boxWidth = maxSide
                boxHeight = (maxSide * heightRatio / widthRatio).toInt().coerceAtLeast(dp(18))
            } else {
                boxHeight = maxSide
                boxWidth = (maxSide * widthRatio / heightRatio).toInt().coerceAtLeast(dp(18))
            }

            val selected = selectedPreviewRatio == ratio
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(3), dp(8), dp(3), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (selected) Color.rgb(35, 48, 38) else Color.rgb(27, 27, 27))
                    setStroke(dp(1), if (selected) green else Color.rgb(58, 58, 58))
                    cornerRadius = dp(9).toFloat()
                }
            }
            val shape = TextView(this).apply {
                text = " "
                gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(38, 38, 38))
                    setStroke(dp(2), if (selected) green else Color.LTGRAY)
                    cornerRadius = dp(3).toFloat()
                }
            }
            item.addView(shape, LinearLayout.LayoutParams(boxWidth, boxHeight))
            val label = TextView(this).apply {
                text = ratio
                textSize = 11f
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (selected) green else Color.WHITE)
                setPadding(0, dp(8), 0, 0)
            }
            item.addView(label, LinearLayout.LayoutParams(-1, dp(24)))
            item.setOnClickListener {
                applyPreviewAspectRatio(ratio)
                ratioDialog.dismiss()
            }
            content.addView(
                item,
                LinearLayout.LayoutParams(0, dp(94), 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
            )
        }

        val titleView = TextView(this).apply {
            text = "RASIO KANVAS"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        ratioDialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(titleView)
            .setView(content)
            .setNegativeButton("RESET", null)
            .setPositiveButton("TUTUP", null)
            .create()
        ratioDialog.setCanceledOnTouchOutside(true)
        ratioDialog.setOnShowListener {
            ratioDialog.window?.setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(15, 15, 15))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(12).toFloat()
                }
            )
            ratioDialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.94f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            ratioDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.apply {
                setTextColor(green)
                setOnClickListener {
                    applyPreviewAspectRatio("")
                    ratioDialog.dismiss()
                }
            }
            ratioDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                ?.setTextColor(Color.LTGRAY)
        }
        ratioDialog.show()
    }

    private fun applyPreviewAspectRatio(ratio: String) {
        selectedPreviewRatio = ratio
        val projectKey = currentProject?.id ?: "default"
        if (ratio.isBlank()) {
            // Reset mengembalikan rasio, zoom, rotasi, dan posisi ke tampilan sumber.
            previewScale = 1f
            previewRotation = 0f
            previewTranslateX = 0f
            previewTranslateY = 0f
            previewMagnetVertical = false
            previewMagnetHorizontal = false
            prefs.edit()
                .putFloat("preview_scale_$projectKey", 1f)
                .putFloat("preview_rotation_$projectKey", 0f)
                .putFloat("preview_tx_$projectKey", 0f)
                .putFloat("preview_ty_$projectKey", 0f)
                .putString("preview_ratio_$projectKey", "")
                .apply()
        } else {
            prefs.edit().putString("preview_ratio_$projectKey", ratio).apply()
        }
        previewRatioOverlay?.isEnabled = ratio.isNotBlank()
        previewRatioOverlay?.invalidate()
        if (::playerView.isInitialized) playerView.invalidate()
        applyPreviewTransform()
        Toast.makeText(
            this,
            "Rasio preview: " + if (ratio.isBlank()) "Asli" else ratio,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setupPreviewTransformGesture(overlay: View) {
        var lastX = 0f
        var lastY = 0f
        var lastAngle = 0f
        var downX = 0f
        var downY = 0f
        var moved = false
        val scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    videoClipManager.find(selectedVideoClipId)?.let { clip -> clip.transformScale = (clip.transformScale * detector.scaleFactor).coerceIn(0.35f, 5f) }
                    applyPreviewTransform()
                    return true
                }
            })

        fun angle(event: MotionEvent): Float {
            if (event.pointerCount < 2) return 0f
            return Math.toDegrees(atan2(
                (event.getY(1) - event.getY(0)).toDouble(),
                (event.getX(1) - event.getX(0)).toDouble()
            )).toFloat()
        }
        fun normalizeAngle(value: Float): Float {
            var result = value
            while (result > 180f) result -= 360f
            while (result < -180f) result += 360f
            return result
        }

        overlay.setOnTouchListener { _, event ->
            // Gestur zoom/geser/rotasi hanya aktif setelah pengguna memilih rasio kanvas.
            if (selectedPreviewRatio.isBlank()) return@setOnTouchListener false
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    downX = event.x
                    downY = event.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) lastAngle = angle(event)
                    moved = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        val currentAngle = angle(event)
                        videoClipManager.find(selectedVideoClipId)?.let { clip -> clip.rotationDegrees += normalizeAngle(currentAngle - lastAngle) }
                        // Magnet rotasi ringan di kelipatan 90 derajat (lurus/datar/tegak).
                        videoClipManager.find(selectedVideoClipId)?.let { clip ->
                            val nearestRightAngle = kotlin.math.round(clip.rotationDegrees / 90f) * 90f
                            if (abs(clip.rotationDegrees - nearestRightAngle) <= 1.5f) clip.rotationDegrees = nearestRightAngle
                        }
                        lastAngle = currentAngle
                        applyPreviewTransform()
                        moved = true
                    } else if (event.pointerCount == 1) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        if (abs(event.x - downX) > dp(5) || abs(event.y - downY) > dp(5)) moved = true
                        videoClipManager.find(selectedVideoClipId)?.let { clip -> clip.transformX += dx; clip.transformY += dy }
                        // Magnet posisi dibuat ringan: hanya mengunci sangat dekat pusat.
                        val snap = dp(3).toFloat()
                        videoClipManager.find(selectedVideoClipId)?.let { clip ->
                            previewMagnetVertical = abs(clip.transformX) < snap
                            previewMagnetHorizontal = abs(clip.transformY) < snap
                            if (previewMagnetVertical) clip.transformX = 0f
                            if (previewMagnetHorizontal) clip.transformY = 0f
                        }
                        lastX = event.x
                        lastY = event.y
                        applyPreviewTransform()
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.pointerCount > 1) {
                        val remainingIndex = if (event.actionIndex == 0) 1 else 0
                        lastX = event.getX(remainingIndex)
                        lastY = event.getY(remainingIndex)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    previewMagnetVertical = false
                    previewMagnetHorizontal = false
                    previewRatioOverlay?.invalidate()
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        playerView.performClick()
                    } else {
                        val key = currentProject?.id ?: "default"
                        prefs.edit()
                            .putFloat("preview_scale_$key", previewScale)
                            .putFloat("preview_rotation_$key", previewRotation)
                            .putFloat("preview_tx_$key", previewTranslateX)
                            .putFloat("preview_ty_$key", previewTranslateY)
                            .apply()
                    }
                    true
                }
                else -> true
            }
        }
    }

    /**
     * Routes active GL transition windows to the isolated two-decoder preview.
     * Main ExoPlayer remains the master timeline clock and audio source.
     */
    private fun updateGlTransitionPreview() {
        val session = glTransitionPreviewSession ?: return
        if (isLayerTailPlaying || videoClipManager.clips.size < 2) {
            session.suspend()
            setGlTransitionPreviewVisibility(false)
            return
        }
        val positionMs = when {
            isTimelineScrubbing -> timelineController.positionMs
            player.isPlaying -> currentTimelinePosition()
            else -> timelineController.positionMs
        }.coerceAtLeast(0L)
        val frame = GlTransitionPreviewResolver.resolveAt(videoClipManager, positionMs)
        if (frame == null) {
            session.suspend()
            if (glTransitionPreviewView?.visibility != View.GONE) {
                setGlTransitionPreviewVisibility(false)
            }
            return
        }
        val outgoing = videoClipManager.find(frame.outgoingClipId)
        val incoming = videoClipManager.find(frame.incomingClipId)
        if (outgoing == null || incoming == null) {
            session.suspend()
            setGlTransitionPreviewVisibility(false)
            return
        }
        // Keep the normal preview visible until both GL decoders have produced
        // a frame for the current transition. This avoids a black flash while
        // either source is preparing or an EGL surface is being recreated.
        // GLSurfaceView must be attached and visible to create its EGL surface.
        // Keep it transparent during warm-up so the normal PlayerView remains visible.
        setGlTransitionPreviewLoading()
        val glFrameReady = session.render(
            frame,
            outgoing,
            incoming,
            player.isPlaying && !isTimelineScrubbing
        )
        if (glFrameReady) setGlTransitionPreviewVisibility(true)
    }

    private fun setGlTransitionPreviewLoading() {
        val view = glTransitionPreviewView ?: return
        view.visibility = View.VISIBLE
        view.alpha = 0f
        glTransitionPreviewShowing = false
        val content = if (::playerView.isInitialized) {
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        } else null
        content?.alpha = 1f
    }

    private fun setGlTransitionPreviewVisibility(visible: Boolean) {
        val view = glTransitionPreviewView ?: return
        if (!visible) {
            glTransitionPreviewShowing = false
            view.alpha = 0f
            view.visibility = View.GONE
        } else {
            glTransitionPreviewShowing = true
            view.visibility = View.VISIBLE
            view.alpha = 1f
        }
        val content = if (::playerView.isInitialized) {
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        } else null
        content?.alpha = if (visible) 0f else 1f
    }

    private fun applyPreviewTransform() {
        if (!::playerView.isInitialized) return
        val content = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        val transformEnabled = selectedPreviewRatio.isNotBlank()
        content.scaleX = if (transformEnabled) previewScale else 1f
        content.scaleY = if (transformEnabled) previewScale else 1f
        val activeClip = activeVideoClip() ?: videoClipManager.find(selectedVideoClipId)
        val clipScale = activeClip?.transformScale ?: 1f
        val clipRotation = activeClip?.rotationDegrees ?: 0f
        val clipX = activeClip?.transformX ?: 0f
        val clipY = activeClip?.transformY ?: 0f
        content.scaleX = if (transformEnabled) clipScale else 1f
        content.scaleY = if (transformEnabled) clipScale else 1f
        content.rotation = (if (transformEnabled) previewRotation else 0f) + clipRotation
        content.translationX = if (transformEnabled) previewTranslateX + clipX else 0f
        content.translationY = if (transformEnabled) previewTranslateY + clipY else 0f
        mainStillImageView?.apply {
            scaleX = content.scaleX
            scaleY = content.scaleY
            rotation = content.rotation
            translationX = content.translationX
            translationY = content.translationY
        }
        scrubPreviewImageView?.apply {
            scaleX = content.scaleX
            scaleY = content.scaleY
            rotation = content.rotation
            translationX = content.translationX
            translationY = content.translationY
        }
        previewRatioOverlay?.invalidate()
        if (::videoSelectionOverlay.isInitialized) videoSelectionOverlay.invalidate()
    }

    private fun showTransitionPicker(transition: VideoTransition) {
        // Semua pilihan berasal dari satu katalog. Renderer preview dan ekspor
        // tetap menjadi adapter backend, bukan daftar pilihan yang berdiri sendiri.
        val presets = TransitionEngineCatalog.presets
        val selectedPresetId = when {
            transition.glTransitionName.isNotBlank() ->
                "gl.${transition.glTransitionName}"
            transition.type == VideoTransition.Type.PULL_IN ->
                TransitionEngineCatalog.BUILT_IN_ZOOM_IN_FADE
            else -> "none"
        }
        var selectedPreset = presets.firstOrNull { it.id == selectedPresetId }
            ?: presets.first()
        var durationMs = transition.durationMs.coerceIn(100L, 3000L)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(4))
            setBackgroundColor(Color.BLACK)
        }
        val choices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        presets.forEach { preset ->
            val radio = RadioButton(this).apply {
                id = View.generateViewId()
                text = when (preset.id) {
                    "none" -> "Tanpa transisi"
                    TransitionEngineCatalog.BUILT_IN_ZOOM_IN_FADE -> "Zoom In + Fade"
                    else -> when (preset.glTransitionName) {
                        "DirectionalWipe" -> "Directional Wipe"
                        "CrossZoom" -> "Cross Zoom"
                        "OutlineTear" -> "Outline Tear"
                        "PaperLayers" -> "Paper Layers"
                        "WhipPan" -> "Whip Pan"
                        "ColorDistance" -> "Color Distance"
                        "ZoomInOut" -> "Zoom In Out"
                        "SimpleZoom" -> "Simple Zoom"
                        else -> preset.glTransitionName ?: preset.title
                    }
                }
                textSize = 14f
                setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
                isChecked = preset.id == selectedPreset.id
                setPadding(dp(8), dp(2), dp(8), dp(2))
            }
            choices.addView(radio, RadioGroup.LayoutParams(-1, dp(40)))
            if (preset.id == selectedPreset.id) choices.check(radio.id)
            radio.setOnClickListener { selectedPreset = preset }
        }

        val choiceScroll = ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(choices, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        content.addView(choiceScroll, LinearLayout.LayoutParams(-1, dp(400)))

        val durationTitle = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, dp(4))
        }
        content.addView(durationTitle)
        val durationSeek = SeekBar(this).apply {
            max = 29
            progress = ((durationMs - 100L) / 100L).toInt().coerceIn(0, 29)
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
        }
        fun updateDurationLabel(value: Int) {
            durationMs = 100L + value * 100L
            durationTitle.text = "Durasi: %.1f detik".format(Locale.US, durationMs / 1000f)
        }
        updateDurationLabel(durationSeek.progress)
        durationSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateDurationLabel(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        content.addView(durationSeek)

        val titleView = TextView(this).apply {
            text = "DAFTAR TRANSISI"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(titleView)
            .setView(content)
            .setPositiveButton("TERAPKAN", null)
            .setNegativeButton("BATAL", null)
            .create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(15, 15, 15))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(12).toFloat()
                }
            )
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.94f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setTextColor(green)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                .setTextColor(Color.LTGRAY)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val leftId = transition.leftClipId
                val rightId = transition.rightClipId
                val applied = when (selectedPreset.backend) {
                    TransitionBackend.NONE ->
                        videoClipManager.setTransition(leftId, rightId, VideoTransition.Type.NONE, durationMs)
                    TransitionBackend.BUILT_IN_CLIP_EFFECT ->
                        videoClipManager.setTransition(
                            leftId, rightId,
                            selectedPreset.builtInType ?: VideoTransition.Type.PULL_IN,
                            durationMs
                        )
                    TransitionBackend.GL_TWO_SOURCE ->
                        videoClipManager.setGlTransition(
                            leftId, rightId,
                            selectedPreset.glTransitionName.orEmpty(),
                            durationMs
                        )
                }
                if (applied) {
                    timeline.invalidate()
                    saveCurrentProject()
                } else {
                    showMessage("Pilih dua klip yang bersebelahan untuk memasang transisi.")
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /**
     * Area piksel video utama yang benar-benar terlihat di dalam content frame.
     * PlayerView dapat memiliki kanvas rasio persegi, sementara sumber videonya portrait/landscape.
     */
    private fun getMainVideoContentRectInSelectionOverlay(): RectF {
        val overlay = videoSelectionOverlay
        val frameW = previewFrameContainer.width.toFloat().coerceAtLeast(1f)
        val frameH = previewFrameContainer.height.toFloat().coerceAtLeast(1f)

        // Utamakan ukuran video aktif dari decoder. Jika belum tersedia (misalnya
        // sebelum frame pertama), baca metadata file sumber klip yang sedang dipilih.
        val videoSize = player.videoSize
        var aspect = if (videoSize.width > 0 && videoSize.height > 0) {
            var w = videoSize.width.toFloat()
            var h = videoSize.height.toFloat()
            if (videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270) {
                val swap = w; w = h; h = swap
            }
            w / h.coerceAtLeast(1f)
        } else 0f

        val selected = videoClipManager.find(selectedVideoClipId)
        val sourceUri = selected?.sourceUri
        if (aspect <= 0f && !sourceUri.isNullOrBlank()) {
            if (cachedMainVideoAspectSourceUri != sourceUri) {
                cachedMainVideoAspectSourceUri = sourceUri
                cachedMainVideoAspectRatio = null
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(this, Uri.parse(sourceUri))
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toFloatOrNull()
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toFloatOrNull()
                    val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (w != null && h != null && w > 0f && h > 0f) {
                        cachedMainVideoAspectRatio = if (rotation == 90 || rotation == 270) h / w else w / h
                    }
                } catch (error: Exception) {
                    recordPlaybackDiagnostic("SELECTION_ASPECT_METADATA_ERROR ${error.javaClass.simpleName}: ${error.message}")
                } finally {
                    runCatching { retriever.release() }
                }
            }
            aspect = cachedMainVideoAspectRatio ?: 0f
        }
        if (aspect <= 0f) aspect = frameW / frameH

        // PlayerView memakai RESIZE_MODE_FIT: gambar sumber dipusatkan dan
        // diperkecil proporsional di dalam seluruh preview frame.
        val fittedW: Float
        val fittedH: Float
        if (aspect >= frameW / frameH) {
            fittedW = frameW
            fittedH = frameW / aspect
        } else {
            fittedH = frameH
            fittedW = frameH * aspect
        }
        val left = (overlay.width - frameW) / 2f
        val top = (overlay.height - frameH) / 2f
        val cx = left + frameW / 2f
        val cy = top + frameH / 2f
        return RectF(cx - fittedW / 2f, cy - fittedH / 2f, cx + fittedW / 2f, cy + fittedH / 2f)
    }

    /**
     * Satu sistem koordinat kanonis untuk preview dan export.
     * Posisi disimpan dalam piksel relatif terhadap previewFrameContainer.
     * Presentation FIT menyesuaikan ukuran sumber ke setiap kanvas, sehingga
     * skala pengguna tidak perlu dihitung ulang berdasarkan rasio kanvas.
     *
     * Anchor compositor berada pada rentang [-1, 1]. Sumbu Y Android positif
     * ke bawah, sedangkan sumbu Y anchor compositor positif ke atas.
     */
    private data class OverlayExportGeometry(
        val scale: Float,
        val anchorX: Float,
        val anchorY: Float
    )

    private fun calculateOverlayExportGeometry(
        clip: OverlayVideoClip,
        canvasWidth: Int,
        canvasHeight: Int
    ): OverlayExportGeometry {
        val previewW = previewFrameContainer.width.coerceAtLeast(1).toFloat()
        val previewH = previewFrameContainer.height.coerceAtLeast(1).toFloat()
        val exportW = canvasWidth.coerceAtLeast(2).toFloat()
        val exportH = canvasHeight.coerceAtLeast(2).toFloat()

        // Overlay memakai bidang referensi dengan rasio yang sama seperti Preview.
        // Ukurannya mengikuti kepadatan piksel sisi terpanjang kanvas ekspor,
        // bukan dipaksa FIT ke rasio ekspor (yang membuat skala berubah pada 4:3/3:4).
        val referenceSize = OverlayExportCoordinateSpace.referenceFrameSize(
            canvasWidth, canvasHeight
        )
        val referenceW = referenceSize.width.toFloat()
        val referenceH = referenceSize.height.toFloat()
        val sourceAspect = if (clip.videoWidth > 0 && clip.videoHeight > 0) {
            clip.videoWidth.toFloat() / clip.videoHeight.toFloat()
        } else previewW / previewH
        val referenceAspect = referenceW / referenceH
        val fittedW: Float
        val fittedH: Float
        if (sourceAspect >= referenceAspect) {
            fittedW = referenceW
            fittedH = referenceW / sourceAspect
        } else {
            fittedH = referenceH
            fittedW = referenceH * sourceAspect
        }
        val cropOffsetX = (clip.cropLeft - clip.cropRight).coerceIn(-0.97f, 0.97f) * fittedW / 2f
        val cropOffsetY = (clip.cropTop - clip.cropBottom).coerceIn(-0.97f, 0.97f) * fittedH / 2f
        val radians = Math.toRadians(clip.rotationDegrees.toDouble())
        val scale = clip.transformScale.coerceIn(0.2f, 4f)
        val rotatedOffsetX = scale * (cropOffsetX * kotlin.math.cos(radians) - cropOffsetY * kotlin.math.sin(radians)).toFloat()
        val rotatedOffsetY = scale * (cropOffsetX * kotlin.math.sin(radians) + cropOffsetY * kotlin.math.cos(radians)).toFloat()
        // Preview transform dipetakan ke kepadatan piksel referensi yang sama
        // pada kedua sumbu. Anchor kemudian dinormalisasi terhadap kanvas output.
        val exportTranslateX = clip.transformX * referenceW / previewW
        val exportTranslateY = clip.transformY * referenceH / previewH
        val anchorX = (2f * (exportTranslateX + rotatedOffsetX) / exportW).coerceIn(-4f, 4f)
        val anchorY = (-2f * (exportTranslateY + rotatedOffsetY) / exportH).coerceIn(-4f, 4f)

        recordPlaybackDiagnostic(
            "OVERLAY_CANONICAL id=${clip.id.take(8)} " +
                "preview=${previewW.toInt()}x${previewH.toInt()} export=${exportW.toInt()}x${exportH.toInt()} " +
                "scale=$scale anchor=$anchorX,$anchorY translation=${clip.transformX},${clip.transformY}"
        )
        return OverlayExportGeometry(scale, anchorX, anchorY)
    }

    private fun applyOverlayPreviewTransform(clip: OverlayVideoClip) {
        val view = overlayPreviewSessions[clip.id]?.view ?: return
        val parentWidth = previewFrameContainer.width
        val parentHeight = previewFrameContainer.height
        val videoWidth = clip.videoWidth
        val videoHeight = clip.videoHeight
        if (parentWidth > 0 && parentHeight > 0 && videoWidth > 0 && videoHeight > 0) {
            // Bingkai PlayerView selalu memakai ukuran/rasio sumber.
            // Crop hanya mengubah bagian gambar yang terlihat di dalam bingkai,
            // bukan mengubah posisi atau ukuran overlay.
            val aspect = videoWidth.toFloat() / videoHeight.toFloat()
            val fittedWidth: Int
            val fittedHeight: Int
            if (aspect >= parentWidth.toFloat() / parentHeight.toFloat()) {
                fittedWidth = parentWidth
                fittedHeight = (parentWidth / aspect).toInt().coerceAtLeast(1)
            } else {
                fittedHeight = parentHeight
                fittedWidth = (parentHeight * aspect).toInt().coerceAtLeast(1)
            }
            val params = view.layoutParams as? FrameLayout.LayoutParams
            if (params == null || params.width != fittedWidth || params.height != fittedHeight || params.gravity != Gravity.CENTER) {
                view.layoutParams = FrameLayout.LayoutParams(fittedWidth, fittedHeight, Gravity.CENTER)
            }
        }
        view.alpha = clip.opacity.coerceIn(0f, 1f)
        view.pivotX = view.width / 2f
        view.pivotY = view.height / 2f
        val zoomScale = clipZoomScale(currentTimelinePosition() - clip.startTimeMs, clip.durationMs, clip.zoomInDurationMs, clip.zoomOutDurationMs, clip.zoomInMode, clip.zoomOutMode)
        view.scaleX = clip.transformScale.coerceIn(0.2f, 4f) * zoomScale
        view.scaleY = clip.transformScale.coerceIn(0.2f, 4f) * zoomScale
        view.rotation = clip.rotationDegrees
        view.translationX = clip.transformX
        view.translationY = clip.transformY
        applyOverlayPreviewCropClip(clip, view)
        overlaySelectionOverlay?.invalidate()
    }

    /**
     * Crop preview memakai clipBounds pada PlayerView, bukan Media3 Crop effect.
     * Decoder dan GL effect pipeline tetap hidup saat handle crop digeser/dikonfirmasi.
     */
    private fun applyOverlayPreviewCropClip(clip: OverlayVideoClip, view: PlayerView) {
        val session = overlayPreviewSessions[clip.id] ?: return
        val useCrop = !overlayCropModeEnabled
        val signature = if (useCrop) {
            "${clip.cropLeft}:${clip.cropTop}:${clip.cropRight}:${clip.cropBottom}"
        } else "uncropped"
        if (session.previewCropSignature == signature && view.width > 0 && view.height > 0) return
        session.previewCropSignature = signature
        view.post {
            if (session.view !== view || view.width <= 0 || view.height <= 0) return@post
            val nextBounds = if (useCrop) {
                val left = (view.width * clip.cropLeft.coerceIn(0f, 0.97f)).toInt()
                val top = (view.height * clip.cropTop.coerceIn(0f, 0.97f)).toInt()
                val right = (view.width * (1f - clip.cropRight.coerceIn(0f, 0.97f))).toInt()
                val bottom = (view.height * (1f - clip.cropBottom.coerceIn(0f, 0.97f))).toInt()
                if (right > left && bottom > top) Rect(left, top, right, bottom) else null
            } else null
            if (view.clipBounds != nextBounds) view.clipBounds = nextBounds
            overlaySelectionOverlay?.postInvalidateOnAnimation()
        }
    }

    private fun createOverlayPreviewSession(clip: OverlayVideoClip): OverlayPreviewSession {
        val view = (android.view.LayoutInflater.from(this)
            .inflate(R.layout.preview_player_view, previewFrameContainer, false) as PlayerView).apply {
            useController = false
            setBackgroundColor(Color.TRANSPARENT)
            setShutterBackgroundColor(Color.TRANSPARENT)
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            setKeepContentOnPlayerReset(true)
            visibility = View.VISIBLE
            alpha = clip.opacity.coerceIn(0f, 1f)
        }
        val overlay = ExoPlayer.Builder(this).build().apply {
            volume = 0f
            // Samakan kebijakan seek decoder dengan player utama: pertahankan
            // MediaCodec saat seek kompatibel dalam GOP yang sama dan hindari
            // flush/key-frame reset yang tidak diperlukan selama scrub Overlay.
            setScrubbingModeParameters(
                ScrubbingModeParameters.DEFAULT.buildUpon()
                    .setAllowSkippingMediaCodecFlush(true)
                    .setAllowSkippingKeyFrameReset(true)
                    .build()
            )
        }
        view.player = overlay
        // Chroma key menghasilkan alpha transparan; TextureView harus mengizinkan komposisi alpha.
        (view.videoSurfaceView as? android.view.TextureView)?.isOpaque = false
        val session = OverlayPreviewSession(overlay, view)
        overlay.addListener(object : androidx.media3.common.Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                val currentClip = overlayVideoClips.firstOrNull { it.id == clip.id } ?: return
                var width = videoSize.width
                var height = videoSize.height
                if (videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270) {
                    val swap = width; width = height; height = swap
                }
                if (width > 0 && height > 0 &&
                    (currentClip.videoWidth != width || currentClip.videoHeight != height)
                ) {
                    currentClip.videoWidth = width
                    currentClip.videoHeight = height
                    applyOverlayPreviewTransform(currentClip)
                    overlaySelectionOverlay?.postInvalidateOnAnimation()
                    recordPlaybackDiagnostic("OVERLAY_VIDEO_SIZE clip=${currentClip.id.take(8)} size=${width}x${height}")
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                session.failed = true
                session.scrubSeekInFlight = false
                session.expectedScrubFramePositionUs = C.TIME_UNSET
                session.scrubSeekDispatchNanoTime = 0L
                session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
                session.scrubSeekRunnable = null
                recordPlaybackDiagnostic("OVERLAY_PLAYER_ERROR clip=${clip.id.take(8)} code=${error.errorCodeName} message=${error.message}")
                overlay.pause()
                view.visibility = View.GONE
            }
        })
        // Metadata PTS dari Media3 untuk item yang di-clip memakai timeline
        // relatif terhadap awal clip. Setiap callback frame yang dimulai setelah
        // dispatch seek aktif melepaskan gate; PTS dicatat sebagai observasi saja.
        overlay.setVideoFrameMetadataListener(
            VideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
                val callbackNanoTime = System.nanoTime()
                // Bind this renderer callback to the seek that was active when the
                // callback began. A delayed main-thread post from an older seek must
                // never release the gate for a newer request.
                val callbackSeekDispatchNs = session.scrubSeekDispatchNanoTime
                val callbackExpectedUs = session.expectedScrubFramePositionUs
                handler.post {
                    if (overlayPreviewSessions[clip.id] !== session) return@post
                    if (session.wasScrubbing) {
                        session.scrubFrameCallbackCount++
                        if (session.scrubLastFrameCallbackNs > 0L && callbackNanoTime > session.scrubLastFrameCallbackNs) {
                            session.scrubFrameIntervalTotalNs += callbackNanoTime - session.scrubLastFrameCallbackNs
                            session.scrubFrameIntervalSamples++
                        }
                        session.scrubLastFrameCallbackNs = callbackNanoTime
                    }
                    if (!session.scrubSeekInFlight ||
                        callbackSeekDispatchNs <= 0L ||
                        callbackSeekDispatchNs != session.scrubSeekDispatchNanoTime ||
                        callbackExpectedUs != session.expectedScrubFramePositionUs ||
                        callbackNanoTime < callbackSeekDispatchNs
                    ) return@post

                    // MediaItem clipping makes callback PTS and target clip-relative.
                    // Do not let an unrelated/intermediate frame release the latest-target
                    // queue; wait for a frame reasonably close to the requested position.
                    val observedUs = if (presentationTimeUs != C.TIME_UNSET) presentationTimeUs
                        else overlay.currentPosition.coerceAtLeast(0L) * 1_000L
                    val expectedUs = session.expectedScrubFramePositionUs
                    val ptsDeltaUs = kotlin.math.abs(observedUs - expectedUs)
                    if (presentationTimeUs != C.TIME_UNSET && ptsDeltaUs > 80_000L) {
                        recordPlaybackDiagnostic(
                            "OVERLAY_SCRUB_FRAME_WAIT clip=${clip.id.take(8)} pts=${observedUs / 1000L}ms expected=${expectedUs / 1000L}ms delta=${ptsDeltaUs / 1000L}ms"
                        )
                        return@post
                    }
                    val requestLatencyNs = (callbackNanoTime - callbackSeekDispatchNs).coerceAtLeast(0L)
                    session.scrubMatchedFrameCount++
                    session.scrubRequestLatencyTotalNs += requestLatencyNs
                    session.scrubRequestLatencyMaxNs = maxOf(session.scrubRequestLatencyMaxNs, requestLatencyNs)
                    recordPlaybackDiagnostic(
                        "OVERLAY_SCRUB_FRAME_RELEASE clip=${clip.id.take(8)} pts=${observedUs / 1000L}ms expected=${expectedUs / 1000L}ms delta=${ptsDeltaUs / 1000L}ms latency=${requestLatencyNs / 1_000_000L}ms"
                    )
                    session.scrubSeekInFlight = false
                    session.expectedScrubFramePositionUs = C.TIME_UNSET
                    session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
                    session.scrubSeekRunnable = null
                    dispatchOverlayScrubSeek(clip, session)
                }
            }
        )
        previewFrameContainer.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.elevation = dp(4).toFloat() + clip.trackIndex
        return session
    }

    /**
     * Dispatch one overlay seek at a time. The next latest target is released
     * by VideoFrameMetadataListener after the decoder outputs a frame.
     */
    private fun dispatchOverlayScrubSeek(
        clip: OverlayVideoClip,
        session: OverlayPreviewSession
    ) {
        if (session.scrubSeekInFlight || !isTimelineScrubbing ||
            overlayPreviewSessions[clip.id] !== session || session.failed
        ) return

        val target = session.pendingScrubLocalPositionMs
        if (target < 0L) return
        session.pendingScrubLocalPositionMs = -1L
        session.scrubSeekInFlight = true
        // Karena MediaItem memakai ClippingConfiguration, PTS callback berada
        // pada timeline lokal clip; sourceStartMs tidak ditambahkan di sini.
        session.expectedScrubFramePositionUs = target * 1_000L
        session.scrubSeekDispatchNanoTime = System.nanoTime()
        session.scrubRequestCount++
        val sourceTargetMs = clip.sourceStartMs + target
        val cachedGopStartUs = OverlayGopIndexCache.precedingSyncSampleUs(this, clip.sourceUri, sourceTargetMs)
        if (cachedGopStartUs != null) {
            recordPlaybackDiagnostic("OVERLAY_GOP_INDEX_HIT clip=${clip.id.take(8)} target=${sourceTargetMs}ms gopStart=${cachedGopStartUs / 1000L}ms")
        }
        session.player.setSeekParameters(SeekParameters(50_000L, 50_000L))
        session.player.seekTo(target)
        // Watchdog mencegah gate terkunci jika tidak ada PTS yang cocok.
        session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
        val expectedForWatchdogUs = session.expectedScrubFramePositionUs
        val watchdog = Runnable {
            if (overlayPreviewSessions[clip.id] !== session ||
                !session.scrubSeekInFlight ||
                session.expectedScrubFramePositionUs != expectedForWatchdogUs
            ) return@Runnable
            session.scrubSeekInFlight = false
            session.expectedScrubFramePositionUs = C.TIME_UNSET
            session.scrubSeekRunnable = null
            session.scrubGateTimeoutCount++
            recordPlaybackDiagnostic(
                "OVERLAY_SCRUB_GATE_TIMEOUT clip=${clip.id.take(8)} target=${target}ms"
            )
            dispatchOverlayScrubSeek(clip, session)
        }
        session.scrubSeekRunnable = watchdog
        handler.postDelayed(watchdog, 650L)
        val dispatchedAt = android.os.SystemClock.elapsedRealtime()
        session.lastScrubSeekDispatchAtMs = dispatchedAt
        session.lastHardSeekAtMs = dispatchedAt
        recordPlaybackDiagnostic(
            "OVERLAY_SCRUB_SEEK clip=${clip.id.take(8)} target=${target}ms frameGated=true"
        )
    }

    /**
     * Keep only the newest target while a frame is being decoded. Intermediate
     * seeks are discarded; the decoder is never interrupted by a newer seek.
     */
    private fun queueOverlayScrubSeek(
        clip: OverlayVideoClip,
        session: OverlayPreviewSession,
        localPositionMs: Long
    ) {
        session.pendingScrubLocalPositionMs =
            localPositionMs.coerceIn(0L, clip.durationMs.coerceAtLeast(0L))
        if (!session.scrubSeekInFlight) dispatchOverlayScrubSeek(clip, session)
    }

    private fun clearOverlayPreviewSessions() {
        overlayPreviewSessions.values.toList().forEach { session ->
            session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
            session.scrubSeekRunnable = null
            runCatching { session.player.stop() }
            session.view.player = null
            session.player.release()
            (session.view.parent as? android.view.ViewGroup)?.removeView(session.view)
        }
        overlayPreviewSessions.clear()
    }

    // Preview crop dilakukan pada TextureView, bukan lewat Media3 Effect.
    // Dengan begitu perubahan koordinat crop tidak membangun ulang GL pipeline/decoder.
    // Efek Crop Media3 tetap digunakan pada jalur export.
    /**
     * ExoPlayer menampilkan still image melalui ImageView milik PlayerView,
     * bukan jalur video-effect GL. Karena itu efek Black & White perlu
     * diterapkan langsung ke ImageView agar gambar overlay mengikuti efek
     * timeline seperti video overlay.
     */
    private fun applyOverlayImagePreviewEffect(
        clip: OverlayVideoClip,
        view: PlayerView,
        timelinePositionMs: Long
    ) {
        if (!clip.isImage) return
        val imageView = view.findViewById<android.widget.ImageView>(
            androidx.media3.ui.R.id.exo_image
        ) ?: return
        val activeEffect = if (isVisualGroupAbove("EFFECT", "OVERLAY")) {
            effectClipManager.clips.firstOrNull {
                it.effectName == "Black & White" &&
                    timelinePositionMs >= it.startTimeMs &&
                    timelinePositionMs < it.endTimeMs &&
                    timelinePositionMs >= clip.startTimeMs &&
                    timelinePositionMs < clip.endTimeMs
            }
        } else null
        val intensity = ((activeEffect?.intensity ?: 0f) *
            (activeEffect?.opacity ?: 0f)).coerceIn(0f, 1f)
        imageView.colorFilter = if (intensity > 0.001f) {
            val matrix = android.graphics.ColorMatrix().apply {
                setSaturation(1f - intensity)
            }
            android.graphics.ColorMatrixColorFilter(matrix)
        } else {
            null
        }
    }

    private fun buildOverlayColorMatrix(clip: OverlayVideoClip): RgbMatrix {
        val saturation = clip.saturation.coerceIn(0f, 2f)
        val contrast = clip.contrast.coerceIn(0f, 2f)
        val brightness = clip.brightness.coerceIn(-1f, 1f)
        val sr = 0.213f * (1f - saturation)
        val sg = 0.715f * (1f - saturation)
        val sb = 0.072f * (1f - saturation)
        val offset = 0.5f * (1f - contrast) + brightness
        val matrix = floatArrayOf(
            (sr + saturation) * contrast, sg * contrast, sb * contrast, 0f,
            sr * contrast, (sg + saturation) * contrast, sb * contrast, 0f,
            sr * contrast, sg * contrast, (sb + saturation) * contrast, 0f,
            offset, offset, offset, 1f
        )
        return RgbMatrix { _, _ -> matrix }
    }

    private fun overlayEffectPipelineSignature(clip: OverlayVideoClip): String {
        val relevantEffects = if (isVisualGroupAbove("EFFECT", "OVERLAY")) {
            effectClipManager.clips
                .filter {
                    it.effectName in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar") &&
                        it.intensity * it.opacity > 0.001f
                        it.startTimeMs < clip.endTimeMs && it.endTimeMs > clip.startTimeMs
                }
                .sortedWith(compareBy<EffectClip> { it.trackIndex }.thenBy { it.startTimeMs })
                .joinToString("|") {
                    listOf(it.id, it.effectName, it.startTimeMs, it.durationMs, it.trackIndex,
                        it.intensity, it.opacity, it.glowSpread, it.warmth, it.softFocus).joinToString(":")
                }
        } else {
            "effect-below-overlay"
        }
        return "${visualLayerOrder.joinToString(",")}#${relevantEffects}"
    }

    private fun updateOverlayPreviewEffectState(
        clip: OverlayVideoClip,
        state: DreamyPreviewState,
        timelinePositionMs: Long
    ) {
        val activeEffect = if (isVisualGroupAbove("EFFECT", "OVERLAY")) {
            effectClipManager.clips
                .filter {
                    it.effectName in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar") &&
                        timelinePositionMs >= it.startTimeMs &&
                        timelinePositionMs < it.endTimeMs &&
                        timelinePositionMs >= clip.startTimeMs &&
                        timelinePositionMs < clip.endTimeMs &&
                        it.intensity * it.opacity > 0.001f
                }
                .maxByOrNull { it.trackIndex }
        } else null

        // Overlay preview mengikuti jam timeline utama, bukan PTS sumber video.
        // Ini tetap akurat untuk klip yang dipotong dari sourceStartMs tertentu.
        state.intensity = ((activeEffect?.intensity ?: 0f) *
            (activeEffect?.opacity ?: 0f)).coerceIn(0f, 1f)
        state.effectTimeSeconds = activeEffect?.let { ((timelinePositionMs - it.startTimeMs).coerceAtLeast(0L) / 1000f) } ?: 0f
        state.glowSpread = activeEffect?.glowSpread?.coerceIn(0f, 1f) ?: 0.35f
        state.warmth = activeEffect?.warmth?.coerceIn(0f, 1f) ?: 0.5f
        state.softFocus = activeEffect?.softFocus?.coerceIn(0f, 1f) ?: 0.35f
        state.effectMode = when (activeEffect?.effectName) {
            "Black & White" -> 1f
            "Cahaya Lembut" -> 2f
            "Guncang" -> 3f
            "Chrome Blur" -> 4f
                    "Jantung Bergetar" -> 5f
            else -> 0f
        }
    }

    private fun buildOverlayPreviewEffects(
        clip: OverlayVideoClip,
        chromaEffect: ChromaKeyGlEffect? = null,
        previewState: DreamyPreviewState? = null
    ): List<androidx.media3.common.Effect> {
        val effects = mutableListOf<androidx.media3.common.Effect>()
        // Chroma key harus membaca warna sumber asli sebelum penyesuaian warna.
        // Jika saturasi diterapkan lebih dulu, hijau berubah abu-abu sehingga
        // deteksi key gagal dan sisa objek tampak hitam kehijauan.
        // Keep one persistent shader in the preview pipeline. Enable/disable
        // and sampled-color changes are uniform updates, not decoder rebuilds.
        effects.add(chromaEffect ?: ChromaKeyGlEffect(
            clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness,
            clip.chromaKeyEnabled, clip.brightness, clip.contrast, clip.saturation
        ))
        // Preview memakai state live dari timeline utama. Jangan bergantung pada
        // presentationTimeUs video sumber karena klip overlay dapat memiliki
        // sourceStartMs/cut yang berbeda dari waktu timeline.
        if (previewState != null) {
            effects.add(
                DreamyGlEffect(
                    intensity = 1f,
                    glowSpread = 0.35f,
                    warmth = 0.5f,
                    startTimeUs = 0L,
                    endTimeUs = Long.MAX_VALUE,
                    previewState = previewState
                )
            )
        } else {
            effects.addAll(buildEffectsForOverlayLayer(clip, clip.startTimeMs))
        }
        // Crop is rendered by PlayerView.clipBounds, avoiding a GL graph rebuild.
        return effects
    }

    private fun syncOverlayVideoPreview() {
        if (overlayPreviewSuspendedForExport || isFinishing || isDestroyed || !editorOpen || overlayVideoClips.isEmpty()) {
            clearOverlayPreviewSessions()
            return
        }
        val position = when {
            isTimelineScrubbing -> pendingScrubPositionMs
            player.isPlaying -> currentTimelinePosition()
            else -> timelineController.positionMs
        }.coerceAtLeast(0L)

        val activeClips = overlayVideoClips
            .filter { position >= it.startTimeMs && position < it.endTimeMs }
            .sortedBy { it.trackIndex }
        // Overlay terpilih tetap ditampilkan dalam keadaan pause ketika playhead
        // masih sebelum waktu mulai. Ini memungkinkan pengguna menggeser/rotasi
        // overlay langsung dari preview tanpa harus memindahkan playhead dahulu.
        // Setelah melewati akhir klip, preview tetap dilepas agar frame lama tidak tertinggal.
        val selectedBeforeStart = overlayVideoClips.firstOrNull {
            it.id == selectedOverlayVideoClipId && position < it.startTimeMs
        }
        val desiredClips = (activeClips + listOfNotNull(selectedBeforeStart))
            .distinctBy { it.id }
            .sortedBy { it.trackIndex }
        val desiredIds = desiredClips.map { it.id }.toSet()
        // GOP index is source-scoped: retain it across splits/trims while any Overlay
        // references the source, and evict indexes for sources removed from the project.
        OverlayGopIndexCache.retainSources(overlayVideoClips.filterNot { it.isImage }.map { it.sourceUri }.toSet())

        // Batasi decoder/tekstur hanya untuk clip yang sedang tampil.
        overlayPreviewSessions.keys.toList().filter { it !in desiredIds }.forEach { id ->
            val old = overlayPreviewSessions.remove(id) ?: return@forEach
            runCatching { old.player.stop() }
            old.view.player = null
            old.player.release()
            (old.view.parent as? android.view.ViewGroup)?.removeView(old.view)
        }

        val masterSpeed = player.playbackParameters.speed
        val now = android.os.SystemClock.elapsedRealtime()
        desiredClips.forEach { clip ->
            val session = overlayPreviewSessions.getOrPut(clip.id) { createOverlayPreviewSession(clip) }
            val overlayPlayer = session.player
            val overlayView = session.view
            overlayView.visibility = View.VISIBLE
            overlayView.elevation = visualGroupElevation("OVERLAY") + clip.trackIndex * 0.01f
            applyOverlayPreviewTransform(clip)
            // Bingkai seleksi harus selalu berada di atas PlayerView overlay
            // agar event sentuh drag/rotate tidak tertangkap permukaan video.
            overlaySelectionOverlay?.bringToFront()
            applyOverlayImagePreviewEffect(clip, overlayView, position)
            updateOverlayPreviewEffectState(clip, session.dreamyPreviewState, position)

            // Crop tidak lagi menjadi bagian signature efek preview.
            // Perubahan crop cukup memperbarui Matrix TextureView, bukan memasang ulang efek.
            // Shader color values remain live uniforms. Track only timeline effects/order
            // so edits refresh the overlay effect pipeline without rebuilding on every frame.
            val effectSignature = overlayEffectPipelineSignature(clip)
            val localPosition = (position - clip.startTimeMs).coerceIn(0L, clip.durationMs.coerceAtLeast(0L))
            if (session.preparedClipId != clip.id || session.preparedSourceUri != clip.sourceUri) {
                val previousSourceUri = session.preparedSourceUri
                // Item/sumber baru membatalkan gate dan target dari sumber sebelumnya.
                session.pendingScrubLocalPositionMs = -1L
                session.scrubSeekInFlight = false
                session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
                session.scrubSeekRunnable = null
                session.expectedScrubFramePositionUs = C.TIME_UNSET
                session.scrubSeekDispatchNanoTime = 0L
                val itemBuilder = MediaItem.Builder().setUri(Uri.parse(clip.sourceUri))
                if (clip.isImage) {
                    itemBuilder.setImageDurationMs(clip.durationMs.coerceAtLeast(1L))
                } else {
                    itemBuilder.setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(clip.sourceStartMs.coerceAtLeast(0L))
                            .setEndPositionMs((clip.sourceStartMs + clip.durationMs)
                                            .coerceAtLeast(clip.sourceStartMs + 1L))
                            .build()
                    )
                }
                val item = itemBuilder.build()
                try {
                    overlayPlayer.setMediaItem(item, localPosition)
                    session.chromaKeyEffect = ChromaKeyGlEffect(
                        clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness,
                        clip.chromaKeyEnabled, clip.brightness, clip.contrast, clip.saturation
                    )
                    overlayPlayer.setVideoEffects(
                        buildOverlayPreviewEffects(
                            clip, session.chromaKeyEffect,
                            previewState = session.dreamyPreviewState
                        )
                    )
                    session.effectSignature = effectSignature
                    overlayPlayer.volume = clip.volume.coerceIn(0f, 2f)
                    overlayPlayer.prepare()
                    session.preparedClipId = clip.id
                    session.preparedSourceUri = clip.sourceUri
                    if (!clip.isImage) OverlayGopIndexCache.request(this, clip.sourceUri)
                    if (!previousSourceUri.isNullOrBlank() && previousSourceUri != clip.sourceUri &&
                        overlayVideoClips.none { it.id != clip.id && it.sourceUri == previousSourceUri }) {
                        OverlayGopIndexCache.invalidate(this, previousSourceUri)
                    }
                    session.lastClockSyncAtMs = now
                    session.lastHardSeekAtMs = now
                    session.lastMasterSpeed = masterSpeed
                    session.failed = false
                } catch (error: RuntimeException) {
                    session.failed = true
                    recordPlaybackDiagnostic("OVERLAY_PREPARE_ERROR clip=${clip.id.take(8)} ${error.javaClass.simpleName}: ${error.message}")
                    overlayPlayer.pause()
                    overlayView.visibility = View.GONE
                    return@forEach
                }
            } else if (!session.failed) {
                session.chromaKeyEffect?.updateParameters(
                    clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness,
                    clip.chromaKeyEnabled, clip.brightness, clip.contrast, clip.saturation
                )
                // Keep chroma/color controls as live uniforms. Rebuild the effect
                // list only when effect clips or visual group ordering actually change.
                if (session.effectSignature != effectSignature) {
                    overlayPlayer.setVideoEffects(
                        buildOverlayPreviewEffects(
                            clip, session.chromaKeyEffect,
                            previewState = session.dreamyPreviewState
                        )
                    )
                    session.effectSignature = effectSignature
                    recordPlaybackDiagnostic(
                        "OVERLAY_EFFECT_PIPELINE_REFRESH clip=${clip.id.take(8)} signature=${effectSignature.hashCode()}"
                    )
                }
                overlayPlayer.volume = clip.volume.coerceIn(0f, 2f)
                if (kotlin.math.abs(masterSpeed - session.lastMasterSpeed) > 0.01f) {
                    overlayPlayer.setPlaybackSpeed(masterSpeed)
                    session.lastMasterSpeed = masterSpeed
                }
                if (player.isPlaying && !isTimelineScrubbing && now - session.lastClockSyncAtMs >= 500L) {
                    session.lastClockSyncAtMs = now
                    val drift = localPosition - overlayPlayer.currentPosition
                    when {
                        kotlin.math.abs(drift) in 70L..350L -> {
                            val correction = (1f + drift.toFloat() / 5000f).coerceIn(0.96f, 1.04f)
                            overlayPlayer.setPlaybackSpeed(masterSpeed * correction)
                        }
                        kotlin.math.abs(drift) > 350L && now - session.lastHardSeekAtMs >= 1800L -> {
                            overlayPlayer.seekTo(localPosition)
                            overlayPlayer.setPlaybackSpeed(masterSpeed)
                            session.lastHardSeekAtMs = now
                        }
                        kotlin.math.abs(drift) < 45L && kotlin.math.abs(overlayPlayer.playbackParameters.speed - masterSpeed) > 0.005f ->
                            overlayPlayer.setPlaybackSpeed(masterSpeed)
                    }
                } else if (isTimelineScrubbing) {
                    // Jangan membanjiri decoder dengan seek baru setiap 33 ms.
                    // Simpan target terbaru dan buang target antara yang sudah usang.
                    if (!session.wasScrubbing) {
                        session.scrubDiagnosticStartedNs = System.nanoTime()
                        session.scrubFrameCallbackCount = 0
                        session.scrubFrameIntervalTotalNs = 0L
                        session.scrubFrameIntervalSamples = 0
                        session.scrubLastFrameCallbackNs = 0L
                        session.scrubRequestCount = 0
                        session.scrubMatchedFrameCount = 0
                        session.scrubRequestLatencyTotalNs = 0L
                        session.scrubRequestLatencyMaxNs = 0L
                        session.scrubGateTimeoutCount = 0
                    }
                    session.wasScrubbing = true
                    if (kotlin.math.abs(overlayPlayer.playbackParameters.speed - masterSpeed) > 0.005f) {
                        overlayPlayer.setPlaybackSpeed(masterSpeed)
                    }
                    if (kotlin.math.abs(overlayPlayer.currentPosition - localPosition) > 5L ||
                        session.pendingScrubLocalPositionMs >= 0L
                    ) {
                        queueOverlayScrubSeek(clip, session, localPosition)
                    }
                } else if (!player.isPlaying) {
                    if (session.wasScrubbing) {
                        session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
                        session.scrubSeekRunnable = null
                        session.pendingScrubLocalPositionMs = -1L
                        session.scrubSeekInFlight = false
                        session.scrubSeekRunnable?.let { handler.removeCallbacks(it) }
                        session.scrubSeekRunnable = null
                        session.expectedScrubFramePositionUs = C.TIME_UNSET
                        session.scrubSeekDispatchNanoTime = 0L
                        overlayPlayer.setSeekParameters(SeekParameters.EXACT)
                        overlayPlayer.seekTo(localPosition)
                        session.lastHardSeekAtMs = now
                        session.lastScrubSeekDispatchAtMs = now
                        session.wasScrubbing = false
                        val elapsedMs = if (session.scrubDiagnosticStartedNs > 0L) {
                            (System.nanoTime() - session.scrubDiagnosticStartedNs) / 1_000_000L
                        } else 0L
                        val callbackFps = if (session.scrubFrameIntervalSamples > 0 &&
                            session.scrubFrameIntervalTotalNs > 0L
                        ) {
                            session.scrubFrameIntervalSamples * 1_000_000_000.0 /
                                session.scrubFrameIntervalTotalNs
                        } else 0.0
                        val avgLatencyMs = if (session.scrubMatchedFrameCount > 0) {
                            session.scrubRequestLatencyTotalNs / session.scrubMatchedFrameCount / 1_000_000.0
                        } else 0.0
                        recordPlaybackDiagnostic(
                            "OVERLAY_SCRUB_PERF clip=${clip.id.take(8)} duration=${elapsedMs}ms " +
                                "frameCallbacks=${session.scrubFrameCallbackCount} callbackFps=${String.format(java.util.Locale.US, "%.1f", callbackFps)} " +
                                "requests=${session.scrubRequestCount} frameReleases=${session.scrubMatchedFrameCount} " +
                                "avgRequestToFrameMs=${String.format(java.util.Locale.US, "%.1f", avgLatencyMs)} " +
                                "maxRequestToFrameMs=${session.scrubRequestLatencyMaxNs / 1_000_000L} " +
                                "gateTimeouts=${session.scrubGateTimeoutCount}"
                        )
                        recordPlaybackDiagnostic(
                            "OVERLAY_SCRUB_SETTLE clip=${clip.id.take(8)} target=${localPosition}ms exact=true"
                        )
                    } else if (kotlin.math.abs(overlayPlayer.currentPosition - localPosition) > 45L) {
                        overlayPlayer.setSeekParameters(SeekParameters.EXACT)
                        overlayPlayer.seekTo(localPosition)
                    }
                    overlayPlayer.setPlaybackSpeed(masterSpeed)
                }
            }
            if (!session.failed) {
                val isInsideClip = position >= clip.startTimeMs && position < clip.endTimeMs
                val shouldPlay = player.isPlaying && !isTimelineScrubbing && isInsideClip
                overlayPlayer.playWhenReady = shouldPlay
                if (!shouldPlay) overlayPlayer.pause()
            }
        }
        overlaySelectionOverlay?.postInvalidateOnAnimation()
    }

    private fun toggleOverlayCropMode() {
        val clip = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } ?: return
        overlayCropModeEnabled = !overlayCropModeEnabled
        overlaySelectionOverlay?.setCropMode(overlayCropModeEnabled)

        // Masuk mode crop: tampilkan sumber utuh. Konfirmasi: aktifkan clipBounds.
        // Tidak ada setVideoEffects(), prepare(), atau seek ulang untuk crop.
        overlayPreviewSessions[clip.id]?.view?.let { view ->
            applyOverlayPreviewCropClip(clip, view)
        }
        overlaySelectionOverlay?.postInvalidateOnAnimation()
        if (overlayCropModeEnabled) {
            Toast.makeText(this, "Geser kotak merah, lalu tekan Selesai Crop untuk menerapkan.", Toast.LENGTH_SHORT).show()
        } else {
            saveCurrentProject()
            Toast.makeText(this, "Crop overlay diterapkan.", Toast.LENGTH_SHORT).show()
        }
        updateToolMenu()
        syncOverlayVideoPreview()
    }

    private fun updateOverlayChromaKeyShader(clip: OverlayVideoClip) {
        val session = overlayPreviewSessions[clip.id] ?: return
        session.chromaKeyEffect?.updateParameters(
            clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness,
            clip.chromaKeyEnabled, clip.brightness, clip.contrast, clip.saturation
        )
        // All color/chroma changes are consumed by the persistent shader on
        // the next decoded frame; never seek or replace effects here.
    }

    /**
     * Mengambil warna langsung dari frame sumber overlay yang tampil di preview.
     * Chroma key dan koreksi warna sementara dinonaktifkan agar warna sampel
     * tetap merupakan warna asli yang akan dibaca shader chroma key.
     */
    private fun startOverlayChromaColorSampling(clip: OverlayVideoClip, onSampled: (Int) -> Unit) {
        val session = overlayPreviewSessions[clip.id]
        val previewView = session?.view
        val texture = previewView?.videoSurfaceView as? android.view.TextureView
        if (session == null || previewView == null || texture == null) {
            Toast.makeText(this, "Preview overlay belum siap untuk mengambil sampel.", Toast.LENGTH_SHORT).show()
            return
        }

        val wasEnabled = clip.chromaKeyEnabled
        val oldBrightness = clip.brightness
        val oldContrast = clip.contrast
        val oldSaturation = clip.saturation
        var finished = false
        var sampleRequestedAt = 0L

        fun restorePreview() {
            clip.chromaKeyEnabled = wasEnabled
            clip.brightness = oldBrightness
            clip.contrast = oldContrast
            clip.saturation = oldSaturation
            session.chromaKeyEffect?.updateParameters(
                clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness,
                clip.chromaKeyEnabled, clip.brightness, clip.contrast, clip.saturation
            )
            session.effectSignature = "persistent-gl"
        }

        clip.chromaKeyEnabled = false
        clip.brightness = 0f
        clip.contrast = 1f
        clip.saturation = 1f
        session.chromaKeyEffect?.updateParameters(
            clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness, false,
            0f, 1f, 1f
        )

        val samplingLayer = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.TRANSPARENT)
            elevation = dp(100).toFloat()
            translationZ = dp(100).toFloat()
        }
        samplingLayer.alpha = 0f
        previewFrameContainer.addView(samplingLayer, FrameLayout.LayoutParams(-1, -1))
        samplingLayer.bringToFront()

        fun finishSampling(restore: Boolean) {
            if (finished) return
            finished = true
            (samplingLayer.parent as? android.view.ViewGroup)?.removeView(samplingLayer)
            if (restore) restorePreview()
        }

        // Convert screen touch coordinates to the TextureView's local display coordinates,
        // then invert TextureView's content matrix to locate the corresponding source pixel.
        fun mapTouchToBitmap(event: MotionEvent, bitmap: android.graphics.Bitmap): Pair<Int, Int>? {
            if (texture.width <= 0 || texture.height <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return null
            val globalMatrix = android.graphics.Matrix()
            texture.transformMatrixToGlobal(globalMatrix)
            val rootLocation = IntArray(2)
            previewFrameContainer.rootView.getLocationOnScreen(rootLocation)
            val rootX = event.rawX - rootLocation[0]
            val rootY = event.rawY - rootLocation[1]
            val inverseGlobal = android.graphics.Matrix()
            if (!globalMatrix.invert(inverseGlobal)) return null
            val point = floatArrayOf(rootX, rootY)
            inverseGlobal.mapPoints(point)

            val textureTransform = android.graphics.Matrix()
            texture.getTransform(textureTransform)
            val inverseTextureTransform = android.graphics.Matrix()
            if (textureTransform.invert(inverseTextureTransform)) {
                inverseTextureTransform.mapPoints(point)
            }

            if (point[0] < 0f || point[1] < 0f ||
                point[0] >= texture.width || point[1] >= texture.height
            ) return null

            val px = (point[0] * bitmap.width / texture.width).toInt().coerceIn(0, bitmap.width - 1)
            val py = (point[1] * bitmap.height / texture.height).toInt().coerceIn(0, bitmap.height - 1)
            return px to py
        }

        fun captureSample(event: MotionEvent, attempt: Int = 0) {
            if (finished) return
            // Let the decoder and persistent GL effect publish a fresh un-keyed frame.
            val elapsed = android.os.SystemClock.uptimeMillis() - sampleRequestedAt
            if (elapsed < 280L) {
                samplingLayer.postDelayed({ captureSample(event, attempt) }, 280L - elapsed)
                return
            }
            val bitmap = runCatching { texture.getBitmap() }.getOrNull()
            if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) {
                bitmap?.recycle()
                if (attempt < 12) {
                    samplingLayer.postDelayed({ captureSample(event, attempt + 1) }, 100L)
                } else {
                    Toast.makeText(this, "Frame preview belum tersedia. Coba tekan Ambil Sample lagi.", Toast.LENGTH_LONG).show()
                }
                return
            }
            val mapped = mapTouchToBitmap(event, bitmap)
            if (mapped == null) {
                bitmap.recycle()
                Toast.makeText(this, "Ketuk bagian gambar overlay yang terlihat.", Toast.LENGTH_SHORT).show()
                return
            }
            val sampledColor = bitmap.getPixel(mapped.first, mapped.second)
            bitmap.recycle()

            clip.chromaKeyColor = Color.rgb(
                Color.red(sampledColor), Color.green(sampledColor), Color.blue(sampledColor)
            )
            clip.chromaKeyEnabled = wasEnabled
            clip.brightness = oldBrightness
            clip.contrast = oldContrast
            clip.saturation = oldSaturation
            session.chromaKeyEffect?.updateParameters(
                clip.chromaKeyColor, clip.chromaKeyThreshold, clip.chromaKeySoftness,
                clip.chromaKeyEnabled, clip.brightness, clip.contrast, clip.saturation
            )
            session.effectSignature = "persistent-gl"
            finished = true
            (samplingLayer.parent as? android.view.ViewGroup)?.removeView(samplingLayer)
            onSampled(clip.chromaKeyColor)
            Toast.makeText(
                this,
                "Sampel diambil: #%06X".format(Locale.US, clip.chromaKeyColor and 0xFFFFFF),
                Toast.LENGTH_LONG
            ).show()
        }

        samplingLayer.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    sampleRequestedAt = android.os.SystemClock.uptimeMillis()
                    captureSample(android.view.MotionEvent.obtain(event))
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    finishSampling(restore = true)
                    true
                }
                else -> true
            }
        }

        samplingLayer.postDelayed({
            if (!finished) {
                samplingLayer.animate().alpha(1f).setDuration(100L).start()
                Toast.makeText(this, "Ketuk warna latar pada gambar overlay.", Toast.LENGTH_LONG).show()
            }
        }, 220L)
        samplingLayer.setOnLongClickListener {
            finishSampling(restore = true)
            Toast.makeText(this, "Pengambilan sampel dibatalkan.", Toast.LENGTH_SHORT).show()
            true
        }
    }

    private fun showOverlayChromaKeyDialog() {
        val clip = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } ?: return
        val oldEnabled = clip.chromaKeyEnabled
        val oldColor = clip.chromaKeyColor
        val oldThreshold = clip.chromaKeyThreshold
        val oldSoftness = clip.chromaKeySoftness
        pushUndoSnapshot()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.rgb(55, 55, 55))
            }
        }
        content.addView(TextView(this).apply {
            text = "CHROMA KEY"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        })
        content.addView(TextView(this).apply {
            text = "Hilangkan warna latar dari clip overlay"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(3), 0, dp(12))
        })

        val enabled = CheckBox(this).apply {
            text = "Aktifkan Chroma Key"
            textSize = 13f
            setTextColor(Color.WHITE)
            buttonTintList = android.content.res.ColorStateList.valueOf(green)
            isChecked = oldEnabled
        }
        content.addView(enabled)

        var selectedColor = oldColor

        // Baris sampling: swatch selalu menampilkan warna terakhir yang dipilih.
        val sampleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val sampleSwatch = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(selectedColor)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.WHITE)
            }
        }
        sampleRow.addView(sampleSwatch, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
            marginEnd = dp(10)
        })
        val sampleButton = TextView(this).apply {
            text = "AMBIL SAMPLE DARI PREVIEW"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(15, 15, 15))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(green)
                cornerRadius = dp(10).toFloat()
            }
        }
        sampleButton.text = "PILIH WARNA DI PREVIEW"
        sampleButton.isClickable = false
        sampleButton.isFocusable = false
        sampleRow.addView(sampleButton, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(sampleRow)
        val sampleHint = TextView(this).apply {
            text = "Ketuk langsung warna latar pada jendela preview."
            textSize = 10f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(5))
        }
        content.addView(sampleHint)

        fun addSlider(title: String, initial: Float, min: Float, max: Float, update: (Float) -> Unit) {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val label = TextView(this).apply {
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }
            val value = TextView(this).apply {
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(green)
                gravity = Gravity.END
            }
            header.addView(label, LinearLayout.LayoutParams(0, dp(25), 1f))
            header.addView(value, LinearLayout.LayoutParams(-2, dp(25)))
            content.addView(header)
            val bar = SeekBar(this).apply {
                this.max = 100
                progressTintList = android.content.res.ColorStateList.valueOf(green)
                thumbTintList = android.content.res.ColorStateList.valueOf(green)
                progress = (((initial - min) / (max - min)) * 100f).toInt().coerceIn(0, 100)
            }
            fun updateLabel(progress: Int) {
                val v = min + (max - min) * progress / 100f
                label.text = title
                value.text = String.format(java.util.Locale.US, "%.2f", v)
            }
            updateLabel(bar.progress)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    updateLabel(progress)
                    update(min + (max - min) * progress / 100f)
                    clip.chromaKeyEnabled = enabled.isChecked
                    clip.chromaKeyColor = selectedColor
                    updateOverlayChromaKeyShader(clip)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            content.addView(bar)
            content.addView(View(this), LinearLayout.LayoutParams(-1, dp(6)))
        }
        addSlider("Ambang warna", oldThreshold, 0.01f, 1f) { clip.chromaKeyThreshold = it }
        addSlider("Kelembutan tepi", oldSoftness, 0.001f, 0.5f) { clip.chromaKeySoftness = it }

        enabled.setOnCheckedChangeListener { _, checked ->
            clip.chromaKeyEnabled = checked
            clip.chromaKeyColor = selectedColor
            syncOverlayVideoPreview()
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        fun action(label: String, primary: Boolean) = TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.rgb(15, 15, 15) else Color.LTGRAY)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (primary) green else Color.rgb(38, 38, 38))
                cornerRadius = dp(10).toFloat()
            }
        }
        val cancel = action("BATAL", false)
        val apply = action("TERAPKAN", true)
        actions.addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actions.addView(apply)
        content.addView(actions)

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(
            ScrollView(this).apply { setPadding(dp(2), 0, dp(2), 0); addView(content) }
        ).create()
        dialog.setCanceledOnTouchOutside(false)
        fun restoreOriginal() {
            clip.chromaKeyEnabled = oldEnabled
            clip.chromaKeyColor = oldColor
            clip.chromaKeyThreshold = oldThreshold
            clip.chromaKeySoftness = oldSoftness
            undoStack.removeLastOrNull()
            updateOverlayChromaKeyShader(clip)
            syncOverlayVideoPreview()
        }
        cancel.setOnClickListener { restoreOriginal(); dialog.dismiss() }
        apply.setOnClickListener {
            clip.chromaKeyEnabled = enabled.isChecked
            clip.chromaKeyColor = selectedColor
            syncOverlayVideoPreview()
            saveCurrentProject()
            dialog.dismiss()
        }
        dialog.setOnCancelListener { restoreOriginal() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            // Popup hanya menempati bagian bawah; preview di atas tetap aktif
            // dan tidak diredupkan saat pengguna memilih warna.
            val maxPopupHeight = (resources.displayMetrics.heightPixels * 0.42f)
                .toInt().coerceAtMost(dp(420))
            setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                maxPopupHeight
            )
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { y = dp(10); dimAmount = 0f }
        }

        // Jangan aktifkan sampling otomatis saat dialog dibuka.
        // Sampling membuat lapisan sentuh transparan di atas preview; jika langsung
        // aktif, lapisan itu menangkap gesture drag/rotate overlay dan memunculkan
        // instruksi pemilihan warna setiap kali pengguna hanya membuka pengaturan.
        sampleButton.text = "AMBIL WARNA DARI PREVIEW"
        sampleButton.isClickable = true
        sampleButton.isFocusable = true
        sampleButton.setOnClickListener {
            sampleButton.isClickable = false
            sampleButton.text = "KETUK WARNA DI PREVIEW…"
            sampleHint.text = "Mode sampling aktif. Ketuk warna latar pada overlay; tekan lama untuk batal."
            startOverlayChromaColorSampling(clip) { sampled ->
                selectedColor = sampled
                clip.chromaKeyColor = sampled
                enabled.isChecked = true
                clip.chromaKeyEnabled = true
                sampleSwatch.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(sampled)
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), Color.WHITE)
                }
                sampleButton.text = "AMBIL ULANG SAMPLE"
                sampleButton.isClickable = true
                sampleHint.text = "Warna berhasil dipilih. Tekan TERAPKAN untuk mengaktifkan Chroma Key."
                updateOverlayChromaKeyShader(clip)
            }
        }
    }

    private fun showOverlayVideoOpacity(clip: OverlayVideoClip) {
        val dialog = android.app.Dialog(this)
        val valueLabel = TextView(this).apply {
            text = "Opasitas  ${(clip.opacity * 100f).toInt()}%"
            setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
        }
        val seek = SeekBar(this).apply {
            max = 100
            progress = (clip.opacity.coerceIn(0f, 1f) * 100f).toInt()
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(Color.rgb(25, 27, 29))
            addView(valueLabel, LinearLayout.LayoutParams(-1, dp(24)))
            addView(seek, LinearLayout.LayoutParams(-1, dp(42)))
        }
        var undoSaved = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                clip.opacity = (value / 100f).coerceIn(0f, 1f)
                valueLabel.text = "Opasitas  $value%"
                overlayPreviewSessions[clip.id]?.view?.alpha = clip.opacity
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {
                if (!undoSaved) { pushUndoSnapshot(); undoSaved = true }
            }
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        dialog.setContentView(content)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { saveCurrentProject() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(94) }
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.12f)
        }
    }

    private fun showOverlayVideoVolume(clip: OverlayVideoClip) {
        val dialog = android.app.Dialog(this)
        val valueLabel = TextView(this).apply {
            text = "Volume  ${(clip.volume * 100f).toInt()}%"
            setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
        }
        val seek = SeekBar(this).apply {
            max = 200
            progress = (clip.volume.coerceIn(0f, 2f) * 100f).toInt()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(Color.rgb(25, 27, 29))
            addView(valueLabel, LinearLayout.LayoutParams(-1, dp(24)))
            addView(seek, LinearLayout.LayoutParams(-1, dp(42)))
        }
        fun applyVolume(progress: Int) {
            clip.volume = (progress / 100f).coerceIn(0f, 2f)
            valueLabel.text = "Volume  ${(clip.volume * 100f).toInt()}%"
            overlayPreviewSessions[clip.id]?.player?.volume = clip.volume
            saveCurrentProject()
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) applyVolume(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        dialog.setContentView(content)
        dialog.setOnDismissListener { saveCurrentProject() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(94) }
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.12f)
        }
    }

    private fun showOverlayVideoModifyDialog() {
        val clip = overlayVideoClips.firstOrNull { it.id == selectedOverlayVideoClipId } ?: return
        val oldBrightness = clip.brightness
        val oldContrast = clip.contrast
        val oldSaturation = clip.saturation
        pushUndoSnapshot()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.rgb(55, 55, 55))
            }
        }
        root.addView(TextView(this).apply {
            text = "WARNA OVERLAY"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(3))
        })
        root.addView(TextView(this).apply {
            text = "Atur tampilan warna clip overlay"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(12))
        })

        fun addColorControl(
            title: String,
            initial: Int,
            valueText: (Int) -> String,
            update: (Int) -> Unit
        ) {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val label = TextView(this).apply {
                text = title
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }
            val value = TextView(this).apply {
                text = valueText(initial)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.END
                setTextColor(green)
            }
            header.addView(label, LinearLayout.LayoutParams(0, dp(24), 1f))
            header.addView(value, LinearLayout.LayoutParams(-2, dp(24)))
            root.addView(header)

            val seek = SeekBar(this).apply {
                max = 200
                progress = initial.coerceIn(0, 200)
                progressTintList = android.content.res.ColorStateList.valueOf(green)
                thumbTintList = android.content.res.ColorStateList.valueOf(green)
            }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    value.text = valueText(progress)
                    update(progress)
                    updateOverlayColorPreview(clip)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
            root.addView(seek, LinearLayout.LayoutParams(-1, dp(34)))
            root.addView(View(this), LinearLayout.LayoutParams(-1, dp(7)))
        }

        // Kecerahan: -100..+100; kontras dan saturasi: 0..200, nilai netral 100.
        addColorControl("Kecerahan", (oldBrightness * 100f + 100f).toInt(),
            { "${it - 100}" }) { clip.brightness = (it - 100) / 100f }
        addColorControl("Kontras", (oldContrast * 100f).toInt(),
            { "${it}%" }) { clip.contrast = it / 100f }
        addColorControl("Saturasi", (oldSaturation * 100f).toInt(),
            { "${it}%" }) { clip.saturation = it / 100f }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        fun action(label: String, primary: Boolean) = TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.rgb(15, 15, 15) else Color.LTGRAY)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (primary) green else Color.rgb(38, 38, 38))
                cornerRadius = dp(10).toFloat()
            }
        }
        val cancel = action("BATAL", false)
        val apply = action("TERAPKAN", true)
        actions.addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actions.addView(apply)
        root.addView(actions)

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(root).create()
        dialog.setCanceledOnTouchOutside(false)
        fun restoreOriginal() {
            clip.brightness = oldBrightness
            clip.contrast = oldContrast
            clip.saturation = oldSaturation
            undoStack.removeLastOrNull()
            updateOverlayColorPreview(clip)
        }
        cancel.setOnClickListener { restoreOriginal(); dialog.dismiss() }
        apply.setOnClickListener {
            updateOverlayColorPreview(clip)
            saveCurrentProject()
            refreshOverlayVideoTracks()
            dialog.dismiss()
        }
        dialog.setOnCancelListener { restoreOriginal() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(10); dimAmount = 0.12f }
        }
    }

    private fun updateOverlayColorPreview(clip: OverlayVideoClip) {
        val session = overlayPreviewSessions[clip.id] ?: return
        runCatching {
            session.player.setVideoEffects(
                buildOverlayPreviewEffects(
                    clip, session.chromaKeyEffect,
                    previewState = session.dreamyPreviewState
                )
            )
            session.effectSignature = "persistent-gl"
            if (!player.isPlaying && session.player.playbackState == Player.STATE_READY) {
                session.player.seekTo(session.player.currentPosition)
            }
        }.onFailure {
            recordPlaybackDiagnostic("OVERLAY_COLOR_PREVIEW_ERROR clip=${clip.id.take(8)} ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun readOverlayVideoDimensions(uri: Uri, isImage: Boolean = false): Pair<Int, Int> {
        if (isImage) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            return runCatching {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                options.outWidth.coerceAtLeast(0) to options.outHeight.coerceAtLeast(0)
            }.getOrDefault(0 to 0)
        }
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            var w = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) { val tmp = w; w = h; h = tmp }
            w to h
        } catch (_: Exception) { 0 to 0 } finally { runCatching { retriever.release() } }
    }

    /**
     * Deteksi gambar untuk jalur ekspor Media3. Beberapa document provider
     * mengembalikan MIME kosong dan nama URI tanpa ekstensi; jangan sampai
     * gambar tersebut masuk ke Transformer sebagai video tanpa imageDurationUs.
     */
    private fun isOverlayImageUri(uri: Uri): Boolean {
        val mime = contentResolver.getType(uri).orEmpty().substringBefore(';').lowercase(Locale.US)
        if (mime.startsWith("image/")) return true
        val path = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
        val imageExtensions = listOf(
            ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp",
            ".heic", ".heif", ".avif", ".tif", ".tiff"
        )
        if (imageExtensions.any(path::endsWith)) return true

        // Fallback untuk URI SAF yang tidak memiliki MIME/ekstensi.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return runCatching {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            bounds.outWidth > 0 && bounds.outHeight > 0
        }.getOrDefault(false)
    }

    private fun addOverlayVideoClip(uri: Uri) {
        try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val isImage = isOverlayImageUri(uri)
        val duration = if (isImage) 5_000L else readVideoDurationMs(uri)
        if (duration <= 0L) { showMessage("Durasi video overlay tidak dapat dibaca."); return }
        pushUndoSnapshot()
        val name = runCatching { uri.lastPathSegment?.substringAfterLast("/") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: if (isImage) "Overlay Image" else "Overlay Video"
        val dimensions = readOverlayVideoDimensions(uri, isImage)
        val startTime = layerInsertionPositionMs()
        val availableTrack = findAvailableOverlayTrack(
            overlayVideoClips, startTime, duration, maxTrackIndex = 31
        )
        if (availableTrack == null) {
            showMessage("Semua 32 layer overlay sedang terisi pada waktu ini.")
            return
        }
        val clip = OverlayVideoClip(
            sourceUri = uri.toString(), startTimeMs = startTime,
            durationMs = duration, sourceDurationMs = duration, name = name,
            trackIndex = availableTrack, videoWidth = dimensions.first,
            videoHeight = dimensions.second, isImage = isImage
        )
        overlayVideoClips.add(clip)
        selectedOverlayVideoClipId = clip.id
        selectedVideoClipId = null
        videoSelected = false
        selectedAudioClipId = null
        selectedTextClipId = null
        selectedEffectClipId = null
        timeline.selectClip(null)
        timeline.updateSelection(false)
        activeLayerGroup = "OVERLAY"
        refreshOverlayVideoTracks(); updateLayerGroupVisibility(); saveCurrentProject(); updateToolMenu()
        syncOverlayVideoPreview()
        Toast.makeText(this, if (isImage) "Gambar ditambahkan ke layer overlay (5 detik)." else "Overlay video ditambahkan ke timeline.", Toast.LENGTH_SHORT).show()
    }

    private fun clearOverlayVideoSelection() {
        selectedOverlayVideoClipId = null
        if (::overlayVideoTracksContainer.isInitialized) {
            for (index in 0 until overlayVideoTracksContainer.childCount) {
                val row = overlayVideoTracksContainer.getChildAt(index)
                // TrackView berada di child pertama wrapper FrameLayout (lock row).
                ((row as? FrameLayout)?.getChildAt(0) as? OverlayVideoTrackView)?.select(null)
                row.invalidate()
            }
            overlayVideoTracksContainer.invalidate()
        }
        if (::overlayVideoTracksScroll.isInitialized) overlayVideoTracksScroll.invalidate()
        overlaySelectionOverlay?.invalidate()
    }

    private fun viewInvalidateOverlayTracks() {
        if (!::overlayVideoTracksContainer.isInitialized) return

        // Sama seperti audio/text/effect: invalidate harus dikirim ke View
        // track yang benar-benar menggambar clip, bukan hanya parent container.
        // Parent invalidate saja tidak memaksa child custom View menjalankan onDraw().
        for (index in 0 until overlayVideoTracksContainer.childCount) {
            val row = overlayVideoTracksContainer.getChildAt(index)
            // TrackView berada di dalam wrapper untuk menyediakan tombol gembok.
            // Invalidate langsung custom View agar posisi clip dihitung ulang dari offset timeline.
            (row as? FrameLayout)?.getChildAt(0)?.postInvalidateOnAnimation()
            row.postInvalidateOnAnimation()
        }
        overlayVideoTracksContainer.postInvalidateOnAnimation()
        if (::overlayVideoTracksScroll.isInitialized) {
            overlayVideoTracksScroll.postInvalidateOnAnimation()
        }
        overlaySelectionOverlay?.postInvalidateOnAnimation()
    }

    private fun refreshOverlayVideoTracks() {
        if (!::overlayVideoTracksContainer.isInitialized) return
        overlayVideoTracksContainer.removeAllViews()

        // Overlay mengikuti pola layer lain: tidak ada clip berarti tidak ada track.
        // Ini juga mengosongkan ruang hitam agar area timeline utama bisa digeser.
        if (overlayVideoClips.isEmpty()) {
            if (::overlayVideoTracksScroll.isInitialized) {
                overlayVideoTracksScroll.visibility = View.GONE
            }
            if (activeLayerGroup == "OVERLAY") activeLayerGroup = "AUDIO"
            if (::audioTracksScroll.isInitialized && ::textTracksScroll.isInitialized) {
                updateLayerGroupVisibility()
            }
            overlaySelectionOverlay?.visibility = View.GONE
            return
        }

        if (::overlayVideoTracksScroll.isInitialized) {
            overlayVideoTracksScroll.visibility =
                if (activeLayerGroup == "OVERLAY") View.VISIBLE else View.GONE
        }
        overlaySelectionOverlay?.visibility = View.VISIBLE
        val view = OverlayVideoTrackView(this, timelineController, overlayVideoClips,
            onSelect = { clip ->
                selectedOverlayVideoClipId = clip?.id
                overlayCropModeEnabled = false
                overlaySelectionOverlay?.setCropMode(false)
                selectedAudioClipId = null; selectedTextClipId = null; selectedEffectClipId = null
                selectedVideoClipId = null; videoSelected = false
                clearAudioTrackSelection()
                if (::thisTextTracksContainer.isInitialized) {
                    for (i in 0 until thisTextTracksContainer.childCount) {
                        ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                    }
                }
                if (::thisEffectTracksContainer.isInitialized) {
                    for (i in 0 until thisEffectTracksContainer.childCount) {
                        ((thisEffectTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? EffectTrackView)?.select(null)
                    }
                }
                timeline.selectClip(null)
                timeline.updateSelection(false)
                playerView.foreground = null
                if (::videoSelectionOverlay.isInitialized) videoSelectionOverlay.invalidate()
                activeLayerGroup = "OVERLAY"
                updateLayerGroupVisibility(); updateToolMenu()
                syncOverlayVideoPreview()
                overlaySelectionOverlay?.invalidate()
            },
            onEditStart = { pushUndoSnapshot() },
            // Jangan membongkar/membuat ulang View ketika gesture baru selesai.
            // Mengganti target touch saat ACTION_UP dapat memutus gesture Android
            // dan memicu crash pada beberapa perangkat.
            onChanged = {
                viewInvalidateOverlayTracks()
                saveCurrentProject()
            },
            onTimelineScrolled = { position ->
                pendingScrubPositionMs = position
                beginTimelineScrubbing()
                requestScrubSeek(position)
                handler.removeCallbacks(scrubFinishRunnable)
                handler.postDelayed(scrubFinishRunnable, 140L)
                updateTime()
                timeline.postInvalidateOnAnimation()
                audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
                invalidateTextTrackViews()
                invalidateEffectTrackViews()
                viewInvalidateOverlayTracks()
            },
            onClipTapped = { clip ->
                navigateToLayerClipBoundary(clip.startTimeMs, clip.endTimeMs)
            },
            mainVideoSnapTargets = { videoClipManager.clips.flatMap { listOf(it.timelineStartMs, it.timelineEndMs) } }
        )
        view.select(selectedOverlayVideoClipId)
        overlayVideoTracksContainer.addView(createLayerLockRow(view, layerLockKey("OVERLAY", "0"), -2), LinearLayout.LayoutParams(-1, -2))
        overlayVideoTracksContainer.requestLayout()
        overlayVideoTracksContainer.postInvalidateOnAnimation()
        overlaySelectionOverlay?.postInvalidateOnAnimation()
    }

    private fun restoreOverlayVideoClips(raw: String?) = OverlayVideoCodec.decode(raw, overlayVideoClips)

    private fun updateLayerGroupVisibility() {
        if (!::audioTracksScroll.isInitialized || !::textTracksScroll.isInitialized) return
        audioTracksScroll.visibility = if (activeLayerGroup == "AUDIO") View.VISIBLE else View.GONE
        textTracksScroll.visibility = if (activeLayerGroup == "TEXT") View.VISIBLE else View.GONE
        effectTracksScroll.visibility = if (activeLayerGroup == "EFFECT") View.VISIBLE else View.GONE
        overlayVideoTracksScroll.visibility = if (activeLayerGroup == "OVERLAY") View.VISIBLE else View.GONE
        if (::genericLayerPlaceholder.isInitialized) {
            genericLayerPlaceholder.visibility = if (activeLayerGroup == "STICKER") View.VISIBLE else View.GONE
            genericLayerPlaceholder.text = "Sticker Layer"
        }
    }

    private fun invalidateTextTrackViews() {
        if (!::thisTextTracksContainer.isInitialized) return
        for (i in 0 until thisTextTracksContainer.childCount) {
            val row = thisTextTracksContainer.getChildAt(i)
            (row as? FrameLayout)?.getChildAt(0)?.postInvalidateOnAnimation()
            row.postInvalidateOnAnimation()
        }
    }

    private fun refreshEffectTracks() {
        if (!::thisEffectTracksContainer.isInitialized) return
        thisEffectTracksContainer.removeAllViews()
        val laneCount = (effectClipManager.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
        repeat(laneCount.coerceAtLeast(1)) { lane ->
            val view = EffectTrackView(
                this, timelineController, lane, { effectClipManager.clips },
                onSelected = { clip ->
                    selectedEffectClipId = clip?.id
                    selectedTextClipId = null
                    selectedAudioClipId = null
                    selectedVideoClipId = null
                    videoSelected = false
                    clearAudioTrackSelection()
                    timeline.selectClip(null)
                    timeline.updateSelection(false)
                    for (i in 0 until thisTextTracksContainer.childCount) {
                        ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                    }
                    for (i in 0 until thisEffectTracksContainer.childCount) {
                        ((thisEffectTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? EffectTrackView)?.select(clip?.id)
                    }
                    if (clip != null) {
                        activeLayerGroup = "EFFECT"
                    }
                    updateLayerGroupVisibility()
                    updateToolMenu()
                },
                onEditStarted = { pushUndoSnapshot() },
                onChanged = { saveCurrentProject(); invalidateEffectTrackViews() },
                onClipDrag = { _, _ ->
                    if (!effectDragUndoSaved) { pushUndoSnapshot(); effectDragUndoSaved = true }
                },
                onClipDropped = { clip, rawY ->
                    val lastLaneView = (0 until thisEffectTracksContainer.childCount).lastOrNull()
                        ?.let { thisEffectTracksContainer.getChildAt(it) }
                    val lastLocation = IntArray(2)
                    lastLaneView?.getLocationOnScreen(lastLocation)
                    val below = lastLaneView != null && rawY > lastLocation[1] + lastLaneView.height + dp(6)
                    val targetLane = (0 until thisEffectTracksContainer.childCount).mapNotNull { index ->
                        val row = thisEffectTracksContainer.getChildAt(index)
                        val location = IntArray(2); row.getLocationOnScreen(location)
                        Triple(index, kotlin.math.abs(rawY - (location[1] + row.height / 2f)), location[1])
                    }.minByOrNull { it.second }?.first
                    val canDrop = below || targetLane != null
                    if (canDrop && !effectDragUndoSaved) pushUndoSnapshot()
                    when {
                        below -> effectClipManager.moveClipToNewBottomLane(clip.id)
                        targetLane != null -> {
                            val occupied = effectClipManager.clips
                                .filter { it.id != clip.id && it.trackIndex == targetLane }
                                .map { it.startTimeMs to it.endTimeMs }
                            clip.startTimeMs = TimelineDropPlacement.resolve(
                                clip.startTimeMs, clip.durationMs, occupied
                            )
                            if (targetLane != clip.trackIndex) effectClipManager.moveClipToLane(clip.id, targetLane)
                        }
                    }
                    effectClipManager.compactLanes()
                    selectedEffectClipId = clip.id
                    effectDragUndoSaved = false
                    refreshEffectTracks()
                    saveCurrentProject()
                    updateToolMenu()
                },
                onClipTapped = { clip ->
                    navigateToLayerClipBoundary(clip.startTimeMs, clip.endTimeMs)
                },
                onTimelineScrolled = { position ->
                    pendingScrubPositionMs = position
                    beginTimelineScrubbing()
                    requestScrubSeek(position)
                    handler.removeCallbacks(scrubFinishRunnable)
                    handler.postDelayed(scrubFinishRunnable, 140L)
                    updateTime()
                    // Semua layer membaca offset timeline yang sama; wajib digambar ulang bersama.
                    timeline.postInvalidateOnAnimation()
                    audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
                    invalidateTextTrackViews()
                    invalidateEffectTrackViews()
                },
                mainVideoSnapTargets = { videoClipManager.clips.flatMap { listOf(it.timelineStartMs, it.timelineEndMs) } }
            )
            view.select(selectedEffectClipId)
            thisEffectTracksContainer.addView(createLayerLockRow(view, layerLockKey("EFFECT", lane.toString()), dp(36)), LinearLayout.LayoutParams(-1, dp(36)))
        }
        updateLayerGroupVisibility()
    }

    private fun invalidateEffectTrackViews() {
        if (!::thisEffectTracksContainer.isInitialized) return
        for (i in 0 until thisEffectTracksContainer.childCount) {
            val row = thisEffectTracksContainer.getChildAt(i)
            (row as? FrameLayout)?.getChildAt(0)?.postInvalidateOnAnimation()
            row.postInvalidateOnAnimation()
        }
    }

    private fun refreshTextTracks() {
        if (!::thisTextTracksContainer.isInitialized) return
        thisTextTracksContainer.removeAllViews()
        val laneCount = (textClipManager.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
        repeat(laneCount.coerceAtLeast(1)) { lane ->
            val view = TextTrackView(
                this,
                timelineController,
                laneIndex = lane,
                allClips = { textClipManager.clips },
                onSelected = { clip ->
                    selectedTextClipId = clip?.id
                    if (clip == null && player.isPlaying) {
                        player.pause()
                        updatePlayButton()
                    }
                    selectedAudioClipId = null
                    selectedEffectClipId = null
                    clearAudioTrackSelection()
                    selectedVideoClipId = null
                    videoSelected = false
                    timeline.selectClip(null)
                    timeline.updateSelection(false)
                    for (i in 0 until thisTextTracksContainer.childCount) {
                        ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(clip?.id)
                    }
                    updateTextPreview()
                    updateToolMenu()
                },
                onClipTapped = { clip ->
                    navigateToLayerClipBoundary(clip.startTimeMs, clip.endTimeMs)
                },
                onChanged = {
                    saveCurrentProject()
                    updateTextPreview()
                    invalidateTextTrackViews()
                },
                onTimelineScrolled = { position ->
                    pendingScrubPositionMs = position
                    beginTimelineScrubbing()
                    requestScrubSeek(position)
                    handler.removeCallbacks(scrubFinishRunnable)
                    handler.postDelayed(scrubFinishRunnable, 140L)
                    updateTime()
                    timeline.postInvalidateOnAnimation()
                    invalidateTextTrackViews()
                },
                onClipDropped = { clip, rawY ->
                    val lastLaneView = (0 until thisTextTracksContainer.childCount).lastOrNull()
                        ?.let { thisTextTracksContainer.getChildAt(it) }
                    val lastLocation = IntArray(2)
                    lastLaneView?.getLocationOnScreen(lastLocation)
                    val below = lastLaneView != null && rawY > lastLocation[1] + lastLaneView.height + dp(6)
                    val targetLane = (0 until thisTextTracksContainer.childCount).mapNotNull { index ->
                        val row = thisTextTracksContainer.getChildAt(index)
                        val location = IntArray(2); row.getLocationOnScreen(location)
                        Triple(index, kotlin.math.abs(rawY - (location[1] + row.height / 2f)), location[1])
                    }.minByOrNull { it.second }?.first
                    val canDrop = below || targetLane != null
                    if (canDrop && !textDragUndoSaved) pushUndoSnapshot()
                    when {
                        below -> textClipManager.moveClipToNewBottomLane(clip.id)
                        targetLane != null -> {
                            val occupied = textClipManager.clips
                                .filter { it.id != clip.id && it.trackIndex == targetLane }
                                .map { it.startTimeMs to it.endTimeMs }
                            clip.startTimeMs = TimelineDropPlacement.resolve(
                                clip.startTimeMs, clip.durationMs, occupied
                            )
                            if (targetLane != clip.trackIndex) textClipManager.moveClipToLane(clip.id, targetLane)
                        }
                    }
                    textClipManager.compactLanes()
                    selectedTextClipId = clip.id
                    textDragUndoSaved = false
                    refreshTextTracks()
                    saveCurrentProject()
                    updateTextPreview()
                    updateToolMenu()
                },
                onClipDrag = { _, _ ->
                    if (!textDragUndoSaved) { pushUndoSnapshot(); textDragUndoSaved = true }
                },
                mainVideoSnapTargets = { videoClipManager.clips.flatMap { listOf(it.timelineStartMs, it.timelineEndMs) } }
            )
            view.select(selectedTextClipId)
            thisTextTracksContainer.addView(createLayerLockRow(view, layerLockKey("TEXT", lane.toString()), dp(36)), LinearLayout.LayoutParams(-1, dp(36)))
        }
        updateLayerGroupVisibility()
    }

    private fun showTextEditor() {
        val input = EditText(this).apply {
            hint = "Ketik teks di sini"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 18f
            minLines = 2
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(29, 29, 29))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(15, 15, 15))
        }
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        // Satu baris preset di atas kolom input; item dapat digeser ke samping.
        val savedPresets = runCatching {
            org.json.JSONArray(
                getSharedPreferences("capcake_text_presets", MODE_PRIVATE)
                    .getString("items", "[]") ?: "[]"
            )
        }.getOrDefault(org.json.JSONArray())

        if (savedPresets.length() > 0) {
            val presetScroll = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isFillViewport = false
            }
            val presetRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (index in 0 until savedPresets.length()) {
                val preset = savedPresets.optJSONObject(index) ?: continue
                val presetText = preset.optString("text", "").ifBlank { "Text" }
                val presetFont = preset.optString("font", "Default")
                val fontLabel = when (presetFont) {
                    "Default", "Sans", "" -> "Sans"
                    "Serif" -> "Serif"
                    "Monospace" -> "Monospace"
                    else -> java.io.File(presetFont).nameWithoutExtension
                }
                val presetItem = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.rgb(34, 36, 39))
                        cornerRadius = dp(9).toFloat()
                        setStroke(dp(1), Color.rgb(68, 72, 76))
                    }
                    addView(TextView(this@MainActivity).apply {
                        text = presetText
                        textSize = 15f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                        setTextColor(preset.optInt("color", Color.WHITE))
                        typeface = getLibraryTypeface(presetFont, preset.optBoolean("bold", true))
                    }, LinearLayout.LayoutParams(-1, 0, 1f))
                    addView(TextView(this@MainActivity).apply {
                        text = "FONT: $fontLabel"
                        textSize = 9f
                        maxLines = 1
                        gravity = Gravity.CENTER
                        setTextColor(Color.LTGRAY)
                    }, LinearLayout.LayoutParams(-1, dp(13)))
                    setOnClickListener {
                        pushUndoSnapshot()
                        val clip = TextClip(
                            text = presetText,
                            startTimeMs = layerInsertionPositionMs(),
                            durationMs = 5000L
                        ).apply {
                            color = preset.optInt("color", Color.WHITE)
                            fontName = presetFont
                            scale = preset.optDouble("scale", 1.0).toFloat().coerceIn(0.2f, 6f)
                            positionX = preset.optDouble("positionXNorm", 0.0).toFloat() *
                                previewFrameContainer.width.coerceAtLeast(1)
                            positionY = preset.optDouble("positionYNorm", 0.0).toFloat() *
                                previewFrameContainer.height.coerceAtLeast(1)
                            rotation = preset.optDouble("rotation", 0.0).toFloat()
                            bold = preset.optBoolean("bold", true)
                        }
                        textClipManager.add(clip)
                        selectedTextClipId = null
                        activeLayerGroup = "TEXT"
                        dialog.dismiss()
                        refreshTextTracks()
                        updateTextPreview()
                        saveCurrentProject()
                        updateToolMenu()
                    }
                }
                presetRow.addView(presetItem, LinearLayout.LayoutParams(-2, dp(54)).apply {
                    marginEnd = dp(7)
                })
            }
            presetScroll.addView(presetRow, android.widget.FrameLayout.LayoutParams(-2, -1))
            root.addView(presetScroll, LinearLayout.LayoutParams(-1, dp(62)).apply {
                bottomMargin = dp(8)
            })
        }

        root.addView(input, LinearLayout.LayoutParams(-1, dp(82)))

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        fun outlinedAction(label: String, accent: Boolean): TextView {
            return TextView(this).apply {
                text = label
                textSize = 13f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(8), dp(18), dp(8))
                setTextColor(if (accent) 0xFFE5674E.toInt() else Color.LTGRAY)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), if (accent) 0xFFE5674E.toInt() else Color.rgb(105, 105, 105))
                    cornerRadius = dp(4).toFloat()
                }
            }
        }
        val cancel = outlinedAction("CANCEL", false)
        val confirm = outlinedAction("CONFIRM", true)
        actionRow.addView(cancel, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(8)
            marginEnd = dp(8)
        })
        actionRow.addView(confirm, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(8)
        })
        root.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(root).create()
        cancel.setOnClickListener { dialog.dismiss() }
        confirm.setOnClickListener {
            val value = input.text.toString().trim()
            if (value.isNotEmpty()) {
                pushUndoSnapshot()
                val clip = TextClip(text = value, startTimeMs = layerInsertionPositionMs(), durationMs = 5000L)
                textClipManager.add(clip)
                selectedTextClipId = null
                activeLayerGroup = "TEXT"
                dialog.dismiss()
                refreshTextTracks()
                updateTextPreview()
                saveCurrentProject()
                updateToolMenu()
            } else {
                Toast.makeText(this, "Masukkan teks terlebih dahulu.", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.setOnShowListener {
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT
                )
                setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                )
                val params = attributes
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.y = 0
                attributes = params
            }
            input.requestFocus()
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
        input.post {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun selectedTextClip(): TextClip? = textClipManager.find(selectedTextClipId)

    private fun editSelectedText() {
        val clip = selectedTextClip() ?: return
        val input = EditText(this).apply {
            setText(clip.text)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 18f
            minLines = 2
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(29, 29, 29))
                setStroke(dp(1), Color.rgb(65, 65, 65))
                cornerRadius = dp(12).toFloat()
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18))
                cornerRadius = dp(18).toFloat()
            }
        }
        root.addView(TextView(this).apply {
            text = "EDIT TEXT"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        })
        root.addView(input, LinearLayout.LayoutParams(-1, dp(104)))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        fun action(label: String, primary: Boolean) = TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.rgb(15, 15, 15) else Color.LTGRAY)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (primary) green else Color.rgb(38, 38, 38))
                cornerRadius = dp(10).toFloat()
            }
        }
        val cancel = action("BATAL", false)
        val save = action("SIMPAN", true)
        actions.addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actions.addView(save, LinearLayout.LayoutParams(-2, -2))
        root.addView(actions)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(root).create()
        cancel.setOnClickListener { dialog.dismiss() }
        save.setOnClickListener {
            val value = input.text.toString()
            if (value.isNotBlank()) {
                pushUndoSnapshot()
                clip.text = value
                updateTextPreview()
                refreshTextTracks()
                saveCurrentProject()
                dialog.dismiss()
            } else {
                input.error = "Teks tidak boleh kosong"
            }
        }
        dialog.setOnShowListener {
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            input.requestFocus()
            input.setSelection(input.text.length)
            input.post {
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun fontLibraryDirectory(): File {
        val dir = File(filesDir, "font_library").apply { if (!exists()) mkdirs() }
        val installedMarker = File(dir, ".bundled_fonts_installed")

        // Paket font bawaan diekstrak sekali ke penyimpanan internal aplikasi.
        // File font yang sudah ditambahkan pengguna tidak ditimpa.
        if (!installedMarker.exists()) {
            var extracted = 0
            runCatching {
                assets.open("fonts/DAFTAR FONT.zip").use { input ->
                    java.util.zip.ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            val entryName = entry.name.substringAfterLast('/')
                            if (!entry.isDirectory &&
                                (entryName.endsWith(".ttf", true) || entryName.endsWith(".otf", true))
                            ) {
                                val safeName = entryName.replace(Regex("[^A-Za-z0-9._ -]"), "_")
                                var target = File(dir, safeName)
                                var suffix = 1
                                while (target.exists()) {
                                    val base = safeName.substringBeforeLast(".", safeName)
                                    val ext = safeName.substringAfterLast(".", "")
                                    target = File(dir, base + "_" + suffix++ + if (ext.isNotEmpty()) ".$ext" else "")
                                }
                                runCatching {
                                    target.outputStream().use { output -> zip.copyTo(output) }
                                    if (runCatching { Typeface.createFromFile(target) }.isSuccess) {
                                        extracted++
                                    } else {
                                        target.delete()
                                    }
                                }.onFailure { target.delete() }
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
            }.onSuccess {
                installedMarker.writeText("1")
            }
        }
        return dir
    }

    private fun getLibraryTypeface(fileName: String, bold: Boolean): Typeface {
        if (fileName == "Default" || fileName == "Sans" || fileName.isBlank()) return Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        if (fileName == "Serif" || fileName == "Monospace") return Typeface.create(fileName.lowercase(Locale.ROOT), if (bold) Typeface.BOLD else Typeface.NORMAL)
        val file = File(fontLibraryDirectory(), fileName)
        if (!file.exists()) return Typeface.DEFAULT
        return runCatching { Typeface.createFromFile(file) }.getOrDefault(Typeface.DEFAULT).let { if (bold) Typeface.create(it, Typeface.BOLD) else it }
    }

    private fun importFontFiles(uris: List<Uri>) {
        var added = 0
        var skipped = 0
        val dir = fontLibraryDirectory()
        uris.forEach { uri ->
            runCatching {
                val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "font.ttf"
                if (displayName.endsWith(".zip", true)) {
                    contentResolver.openInputStream(uri)?.use { input -> java.util.zip.ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory && (entry.name.endsWith(".ttf", true) || entry.name.endsWith(".otf", true))) {
                                val name = entry.name.substringAfterLast("/").replace(Regex("[^A-Za-z0-9._ -]"), "_")
                                var target = File(dir, name); var n = 1
                                while (target.exists()) { target = File(dir, name.substringBeforeLast(".") + "_" + n + "." + name.substringAfterLast(".")); n++ }
                                target.outputStream().use { zip.copyTo(it) }
                                if (runCatching { Typeface.createFromFile(target) }.isSuccess) added++ else { target.delete(); skipped++ }
                            }
                            zip.closeEntry(); entry = zip.nextEntry
                        }
                    } } ?: throw IllegalStateException("File tidak dapat dibaca")
                } else if (displayName.endsWith(".ttf", true) || displayName.endsWith(".otf", true)) {
                    val name = displayName.replace(Regex("[^A-Za-z0-9._ -]"), "_")
                    var target = File(dir, name); var n = 1
                    while (target.exists()) { target = File(dir, name.substringBeforeLast(".") + "_" + n + "." + name.substringAfterLast(".")); n++ }
                    contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } } ?: throw IllegalStateException("File tidak dapat dibaca")
                    if (runCatching { Typeface.createFromFile(target) }.isSuccess) added++ else { target.delete(); skipped++ }
                } else skipped++
            }.onFailure { skipped++ }
        }
        showTextFontLibrary()
        Toast.makeText(this, added.toString() + " font ditambahkan" + if (skipped > 0) " • " + skipped + " file dilewati" else "", Toast.LENGTH_LONG).show()
    }

    private fun showTextFontPicker() = showTextFontLibrary()

    private fun showTextFontLibrary() {
        val clip = selectedTextClip() ?: return
        if (!::fontPickerPanel.isInitialized) return

        // Simpan font awal hanya saat panel baru dibuka. Saat kembali dari import,
        // pilihan sementara tetap dipertahankan sampai pengguna konfirmasi/batal.
        if (fontPickerPanel.visibility != View.VISIBLE || fontPickerClipId != clip.id) {
            fontPickerOriginalFont = clip.fontName
            fontPickerClipId = clip.id
        }
        fontPickerPanel.removeAllViews()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Font"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(30), 1f))
        val add = TextView(this).apply {
            text = "＋ Tambah"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(green)
            setPadding(dp(10), 0, dp(10), 0)
            setBackgroundColor(Color.rgb(43, 43, 43))
        }
        header.addView(add, LinearLayout.LayoutParams(-2, dp(30)))
        fontPickerPanel.addView(header, LinearLayout.LayoutParams(-1, dp(34)))

        var showingGroupFont = false
        val fontMenu = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(5))
        }
        var fontTab: TextView? = null
        var fontGroupTab: TextView? = null
        fun styleFontTab(button: TextView, selected: Boolean) {
            button.setTextColor(if (selected) green else Color.LTGRAY)
            button.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (selected) Color.rgb(35,52,43) else Color.rgb(30,30,30))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), if (selected) green else Color.rgb(55,55,55))
            }
        }
        fun makeFontTab(label: String, selected: Boolean, click: () -> Unit) =
            TextView(this).apply {
                text = label; textSize = 10f; gravity = Gravity.CENTER
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(4), 0, dp(4), 0)
                styleFontTab(this, selected)
                setOnClickListener { click() }
            }
        val groupFontPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            visibility = View.GONE
        }
        groupFontPage.addView(TextView(this).apply {
            text = "Pilih kelompok Text yang akan menerima font terpilih."
            textSize = 10f; setTextColor(Color.LTGRAY)
            setPadding(dp(2), dp(2), dp(2), dp(6))
        })
        val groupFontTargets = linkedMapOf<String, CheckBox>()
        fun addFontGroupTarget(label: String, key: String) {
            val check = CheckBox(this).apply {
                text = label; textSize = 12f; setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
                minHeight = dp(32); isChecked = false
            }
            groupFontTargets[key] = check
            groupFontPage.addView(check, LinearLayout.LayoutParams(-1, dp(32)))
        }
        addFontGroupTarget("Playhead", "PLAYHEAD")
        val fontLaneCount = (textClipManager.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
        repeat(fontLaneCount.coerceAtLeast(1)) { lane -> addFontGroupTarget("Layer ${lane + 1}", "LAYER:$lane") }

        // Font library tetap mempertahankan daftar dan fungsi import/kelola font.
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            addView(grid, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        fontPickerPanel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        fontPickerPanel.addView(groupFontPage, LinearLayout.LayoutParams(-1, 0, 1f))
        fontTab = makeFontTab("PILIH FONT", true) {
            showingGroupFont = false
            scroll.visibility = View.VISIBLE
            groupFontPage.visibility = View.GONE
            fontTab?.let { styleFontTab(it, true) }; fontGroupTab?.let { styleFontTab(it, false) }
        }
        fontGroupTab = makeFontTab("FONT GROUP TEXT", false) {
            showingGroupFont = true
            scroll.visibility = View.GONE
            groupFontPage.visibility = View.VISIBLE
            fontTab?.let { styleFontTab(it, false) }; fontGroupTab?.let { styleFontTab(it, true) }
        }
        fontMenu.addView(fontTab!!, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) })
        fontMenu.addView(fontGroupTab!!, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(4) })
        fontPickerPanel.addView(fontMenu, 1)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cancel = TextView(this).apply {
            text = "✕ Batal"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(43, 43, 43))
        }
        val confirm = TextView(this).apply {
            text = "✓ Terapkan"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setBackgroundColor(green)
        }
        actions.addView(cancel, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) })
        actions.addView(confirm, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(6) })
        fontPickerPanel.addView(actions, LinearLayout.LayoutParams(-1, dp(40)))

        fun finishPicker(apply: Boolean) {
            val currentClip = textClipManager.find(fontPickerClipId)
            if (currentClip != null) {
                if (apply) {
                    if (currentClip.fontName != fontPickerOriginalFont) {
                        val chosenFont = currentClip.fontName
                        currentClip.fontName = fontPickerOriginalFont ?: chosenFont
                        pushUndoSnapshot()
                        currentClip.fontName = chosenFont
                        saveCurrentProject()
                    }
                } else {
                    currentClip.fontName = fontPickerOriginalFont ?: currentClip.fontName
                    updateTextPreview()
                }
            }
            fontPickerPanel.visibility = View.GONE
        if (::presetTextPanel.isInitialized) presetTextPanel.visibility = View.GONE
            fontPickerClipId = null
            fontPickerOriginalFont = null
        }

        cancel.setOnClickListener { finishPicker(false) }
        confirm.setOnClickListener {
            if (!showingGroupFont) {
                finishPicker(true)
            } else {
                val selectedTargets = groupFontTargets.filterValues { it.isChecked }.keys
                val playhead = currentTimelinePosition().coerceAtLeast(0L)
                val destination = textClipManager.clips.filter { target ->
                    selectedTargets.any { key ->
                        when {
                            key == "PLAYHEAD" -> playhead >= target.startTimeMs && playhead < target.endTimeMs
                            key.startsWith("LAYER:") -> target.trackIndex == key.substringAfter(":").toIntOrNull()
                            else -> false
                        }
                    }
                }
                val chosenFont = clip.fontName
                val sourceFontChanged = chosenFont != fontPickerOriginalFont
                finishPicker(true)
                if (destination.isNotEmpty()) {
                    // finishPicker(true) sudah membuat snapshot bila font sumber berubah.
                    // Jika tidak berubah, buat snapshot sekarang sebelum menerapkan ke grup.
                    if (!sourceFontChanged) pushUndoSnapshot()
                    destination.forEach { it.fontName = chosenFont }
                    updateTextPreview()
                    refreshTextTracks()
                    saveCurrentProject()
                    showMessage("Font diterapkan ke ${destination.size} Text clip.")
                } else if (selectedTargets.isNotEmpty()) {
                    showMessage("Tidak ada Text clip pada kelompok yang dipilih.")
                } else {
                    showMessage("Pilih minimal satu kelompok Text.")
                }
            }
        }
        add.setOnClickListener { pickFonts.launch(arrayOf("*/*")) }

        fun refresh() {
            val previousScrollY = scroll.scrollY
            grid.removeAllViews()
            val builtIns = listOf("Default", "Sans", "Serif", "Monospace")
            val custom = fontLibraryDirectory().listFiles()
                ?.filter { it.isFile && (it.extension.equals("ttf", true) || it.extension.equals("otf", true)) }
                ?.sortedBy { it.nameWithoutExtension.lowercase(Locale.ROOT) } ?: emptyList()
            val items = builtIns.map { Pair(it, null as File?) } + custom.map { Pair(it.nameWithoutExtension, it) }
            items.chunked(2).forEach { pair ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                pair.forEach { item ->
                    val label = item.first
                    val file = item.second
                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(5), dp(2), dp(2), dp(2))
                        setBackgroundColor(Color.rgb(29, 29, 29))
                    }
                    val sample = TextView(this).apply {
                        text = label
                        textSize = 16f
                        maxLines = 1
                        setTextColor(if (clip.fontName == (file?.name ?: label)) green else Color.WHITE)
                        gravity = Gravity.CENTER_VERTICAL
                        typeface = getLibraryTypeface(file?.name ?: label, clip.bold)
                        setOnClickListener {
                            clip.fontName = file?.name ?: label
                            updateTextPreview()
                            refresh()
                        }
                    }
                    cell.addView(sample, LinearLayout.LayoutParams(0, dp(50), 1f))
                    if (file != null) {
                        val menu = TextView(this).apply {
                            text = "⋮"
                            textSize = 18f
                            setTextColor(Color.LTGRAY)
                            gravity = Gravity.CENTER
                            setOnClickListener {
                                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                    .setItems(arrayOf("Ubah nama", "Hapus")) { _, which ->
                                        if (which == 0) {
                                            val input = EditText(this@MainActivity).apply {
                                                setText(file.nameWithoutExtension)
                                                setSingleLine(true)
                                            }
                                            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                                .setTitle("Ubah nama font").setView(input)
                                                .setNegativeButton("Batal", null)
                                                .setPositiveButton("Simpan") { _, _ ->
                                                    val base = input.text.toString().trim().replace(Regex("[^A-Za-z0-9._ -]"), "_")
                                                    val target = File(file.parentFile, base + "." + file.extension)
                                                    if (base.isBlank()) showMessage("Nama font tidak boleh kosong.")
                                                    else if (target.exists()) showMessage("Nama font sudah digunakan.")
                                                    else if (file.renameTo(target)) refresh()
                                                    else showMessage("Gagal mengubah nama font.")
                                                }.show()
                                        } else {
                                            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                                .setMessage("Hapus font $label?")
                                                .setNegativeButton("Batal", null)
                                                .setPositiveButton("Hapus") { _, _ ->
                                                    if (file.delete()) refresh() else showMessage("Gagal menghapus font.")
                                                }.show()
                                        }
                                    }.show()
                            }
                        }
                        cell.addView(menu, LinearLayout.LayoutParams(dp(26), dp(50)))
                    }
                    row.addView(cell, LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                        if (pair.indexOf(item) == 0) marginEnd = dp(3) else marginStart = dp(3)
                        bottomMargin = dp(3)
                    })
                }
                if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, dp(52), 1f))
                grid.addView(row, LinearLayout.LayoutParams(-1, dp(55)))
            }
            scroll.post { scroll.scrollTo(0, previousScrollY) }
        }

        refresh()
        fontPickerPanel.visibility = View.VISIBLE
        positionFontPickerPanel()
        fontPickerPanel.bringToFront()
    }

    private fun showPresetTextPanel() {
        val clip = selectedTextClip() ?: return
        if (!::presetTextPanel.isInitialized) return

        fun panelButton(label: String, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(42, 45, 48))
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), Color.rgb(70, 75, 80))
                }
                setOnClickListener { onClick() }
            }

        fun readPresets(): org.json.JSONArray {
            val raw = getSharedPreferences("capcake_text_presets", MODE_PRIVATE)
                .getString("items", "[]") ?: "[]"
            return runCatching { org.json.JSONArray(raw) }.getOrDefault(org.json.JSONArray())
        }

        fun refreshList() {
            val list = presetTextPanel.findViewWithTag<LinearLayout>("preset_list") ?: return
            list.removeAllViews()
            val presets = readPresets()
            if (presets.length() == 0) {
                list.addView(TextView(this).apply {
                    text = "Belum ada preset tersimpan"
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setTextColor(Color.GRAY)
                }, LinearLayout.LayoutParams(-1, dp(72)))
                return
            }
            for (index in 0 until presets.length()) {
                val item = presets.optJSONObject(index) ?: continue
                val presetFont = item.optString("font", "Default")
                val fontLabel = when (presetFont) {
                    "Default", "Sans", "" -> "Sans"
                    "Serif" -> "Serif"
                    "Monospace" -> "Monospace"
                    else -> java.io.File(presetFont).nameWithoutExtension
                }
                val sample = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.rgb(28, 30, 33))
                        cornerRadius = dp(8).toFloat()
                        setStroke(dp(1), Color.rgb(52, 56, 60))
                    }
                    addView(TextView(this@MainActivity).apply {
                        text = item.optString("text", "Text")
                        textSize = 16f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER_VERTICAL
                        setTextColor(item.optInt("color", Color.WHITE))
                        typeface = getLibraryTypeface(presetFont, item.optBoolean("bold", true))
                    }, LinearLayout.LayoutParams(0, -1, 1f))
                    addView(TextView(this@MainActivity).apply {
                        text = "FONT: $fontLabel"
                        textSize = 10f
                        maxLines = 2
                        gravity = Gravity.CENTER
                        setTextColor(Color.LTGRAY)
                        setPadding(dp(8), 0, 0, 0)
                    }, LinearLayout.LayoutParams(dp(76), -1))
                    setOnClickListener {
                        val target = selectedTextClip() ?: return@setOnClickListener
                        pushUndoSnapshot()
                        target.text = item.optString("text", target.text)
                        target.color = item.optInt("color", target.color)
                        target.fontName = presetFont
                        target.scale = item.optDouble("scale", target.scale.toDouble()).toFloat().coerceIn(0.2f, 6f)
                        target.positionX = item.optDouble("positionXNorm", 0.0).toFloat() *
                            previewFrameContainer.width.coerceAtLeast(1)
                        target.positionY = item.optDouble("positionYNorm", 0.0).toFloat() *
                            previewFrameContainer.height.coerceAtLeast(1)
                        target.rotation = item.optDouble("rotation", target.rotation.toDouble()).toFloat()
                        target.bold = item.optBoolean("bold", target.bold)
                        updateTextPreview()
                        saveCurrentProject()
                        presetTextPanel.visibility = View.GONE
                    }
                    setOnLongClickListener {
                        val updated = readPresets()
                        if (index in 0 until updated.length()) {
                            updated.remove(index)
                            getSharedPreferences("capcake_text_presets", MODE_PRIVATE)
                                .edit().putString("items", updated.toString()).apply()
                            refreshList()
                            Toast.makeText(this@MainActivity, "Preset dihapus", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                }
                val params = LinearLayout.LayoutParams(-1, dp(54))
                params.bottomMargin = dp(6)
                list.addView(sample, params)
            }
        }

        presetTextPanel.removeAllViews()
        presetTextPanel.setPadding(dp(10), dp(9), dp(10), dp(9))
        presetTextPanel.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.rgb(17, 19, 21))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.rgb(58, 62, 66))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "PRESET TEKS"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        header.addView(panelButton("＋ Simpan") {
            val current = selectedTextClip() ?: return@panelButton
            val presets = readPresets()
            val width = previewFrameContainer.width.coerceAtLeast(1).toFloat()
            val height = previewFrameContainer.height.coerceAtLeast(1).toFloat()
            presets.put(org.json.JSONObject().apply {
                put("text", current.text)
                put("color", current.color)
                put("font", current.fontName)
                put("scale", current.scale.toDouble())
                put("positionXNorm", (current.positionX / width).toDouble())
                put("positionYNorm", (current.positionY / height).toDouble())
                put("rotation", current.rotation.toDouble())
                put("bold", current.bold)
            })
            getSharedPreferences("capcake_text_presets", MODE_PRIVATE)
                .edit().putString("items", presets.toString()).apply()
            refreshList()
            Toast.makeText(this, "Preset teks tersimpan", Toast.LENGTH_SHORT).show()
        })
        val close = TextView(this).apply {
            text = "✕"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(dp(8), 0, dp(2), 0)
            setOnClickListener { presetTextPanel.visibility = View.GONE }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(28), dp(34)))
        presetTextPanel.addView(header, LinearLayout.LayoutParams(-1, dp(36)))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "preset_list"
        }
        scroll.addView(list, android.widget.FrameLayout.LayoutParams(-1, -2))
        presetTextPanel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        presetTextPanel.visibility = View.VISIBLE
        refreshList()
        positionPresetTextPanel()
        presetTextPanel.bringToFront()
    }

    private fun positionPresetTextPanel() {
        if (!::presetTextPanel.isInitialized || !::toolsContainer.isInitialized) return
        val params = presetTextPanel.layoutParams as? FrameLayout.LayoutParams ?: return
        params.width = (resources.displayMetrics.widthPixels / 2).coerceAtLeast(dp(150))
        params.height = dp(250)
        params.gravity = Gravity.TOP or Gravity.END
        params.topMargin = (toolsContainer.top - params.height).coerceAtLeast(fontPickerAnchorView.bottom)
        presetTextPanel.layoutParams = params
    }

    private fun positionFontPickerPanel() {
        if (!::fontPickerPanel.isInitialized || !::toolsContainer.isInitialized) return
        val params = fontPickerPanel.layoutParams as? FrameLayout.LayoutParams ?: return
        // Panel dimulai tepat setelah preview dan memanjang sampai menu utama.
        // Kontrol Play tertutup panel, tetapi jendela preview tetap utuh.
        val top = fontPickerAnchorView.bottom
        val bottom = toolsContainer.top
        params.topMargin = top.coerceAtLeast(0)
        params.height = (bottom - top).coerceAtLeast(dp(180))
        fontPickerPanel.layoutParams = params
    }

    private fun duplicateSelectedText() {
        val original = selectedTextClip() ?: return
        pushUndoSnapshot()
        val copy = original.copy(id = java.util.UUID.randomUUID().toString(), startTimeMs = original.endTimeMs)
        textClipManager.add(copy)
        selectedTextClipId = copy.id
        refreshTextTracks(); updateTextPreview(); saveCurrentProject(); updateToolMenu()
    }

    private fun showTextColorPicker() {
        val clip = selectedTextClip() ?: return
        val originalColor = clip.color
        val originalOpacity = clip.opacity
        val hsv = FloatArray(3)
        Color.colorToHSV(originalColor, hsv)
        var hue = hsv[0]
        var wheelColor = Color.HSVToColor(floatArrayOf(hue, 1f, 1f))
        var blackMix = 1f
        var whiteMix = 1f
        var undoSaved = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.rgb(55, 55, 55))
            }
        }
        fun makePanel(title: String): LinearLayout {
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(27, 27, 27))
                    cornerRadius = dp(13).toFloat()
                    setStroke(dp(1), Color.rgb(54, 54, 54))
                }
            }
            panel.addView(TextView(this).apply {
                text = title
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(green)
                setPadding(0, 0, 0, dp(8))
            })
            return panel
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val textColorPanel = makePanel("WARNA TEXT")
        val colorPickerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val preview = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(originalColor)
                setStroke(dp(1), Color.rgb(90, 90, 90))
                cornerRadius = dp(8).toFloat()
            }
        }
        colorPickerRow.addView(preview, LinearLayout.LayoutParams(dp(66), dp(66)).apply {
            marginEnd = dp(10)
        })
        val wheel = HueSaturationWheel(this, hue, hsv[1]) { selectedHue, saturation ->
            hue = selectedHue
            wheelColor = Color.HSVToColor(floatArrayOf(hue, saturation.coerceIn(0f, 1f), 1f))
            wheelColorChanged?.invoke(wheelColor)
        }
        colorPickerRow.addView(wheel, LinearLayout.LayoutParams(0, dp(92), 1f))
        textColorPanel.addView(colorPickerRow, LinearLayout.LayoutParams(-1, dp(96)))

        fun blend(from: Int, to: Int, amount: Float): Int {
            val t = amount.coerceIn(0f, 1f)
            return Color.rgb(
                (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
                (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
                (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
            )
        }
        fun saveUndoOnce() {
            if (!undoSaved) {
                pushUndoSnapshot()
                undoSaved = true
            }
        }
        fun applyLiveColor() {
            saveUndoOnce()
            val softened = blend(Color.WHITE, wheelColor, whiteMix)
            clip.color = blend(Color.BLACK, softened, blackMix)
            preview.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(clip.color)
                setStroke(dp(1), Color.rgb(90, 90, 90))
                cornerRadius = dp(8).toFloat()
            }
            updateTextPreview()
        }
        val blackSlider = GradientColorSlider(this, Color.BLACK, wheelColor, 100) { value ->
            blackMix = value / 100f
            applyLiveColor()
        }
        textColorPanel.addView(TextView(this).apply {
            text = "KEDALAMAN WARNA"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(8), 0, 0)
        })
        textColorPanel.addView(blackSlider, LinearLayout.LayoutParams(-1, dp(34)))
        val whiteSlider = GradientColorSlider(this, Color.WHITE, wheelColor, 100) { value ->
            whiteMix = value / 100f
            applyLiveColor()
        }
        textColorPanel.addView(TextView(this).apply {
            text = "CAMPURAN PUTIH"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(2), 0, 0)
        })
        textColorPanel.addView(whiteSlider, LinearLayout.LayoutParams(-1, dp(34)))

        val opacityLabel = TextView(this).apply {
            text = "OPASITAS  ${(originalOpacity * 100f).toInt()}%"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(7), 0, 0)
        }
        val opacitySlider = SeekBar(this).apply {
            max = 100
            progress = (originalOpacity.coerceIn(0f, 1f) * 100f).toInt()
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
        }
        opacitySlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                saveUndoOnce()
                clip.opacity = value / 100f
                opacityLabel.text = "OPASITAS  ${value}%"
                updateTextPreview()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        textColorPanel.addView(opacityLabel)
        textColorPanel.addView(opacitySlider, LinearLayout.LayoutParams(-1, dp(36)))
        content.addView(textColorPanel, LinearLayout.LayoutParams(-1, -1))

        val groupPanel = makePanel("WARNA GROUP TEXT")
        groupPanel.addView(TextView(this).apply {
            text = "Pilih kelompok Text yang akan menerima warna ini."
            textSize = 10f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(5))
        })
        val targets = linkedMapOf<String, CheckBox>()
        fun addTarget(label: String, key: String) {
            val row = CheckBox(this).apply {
                text = label
                textSize = 12f
                setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
                minHeight = dp(36)
                isChecked = false
            }
            targets[key] = row
            groupPanel.addView(row, LinearLayout.LayoutParams(-1, dp(36)))
        }
        addTarget("Playhead", "PLAYHEAD")
        val laneCount = (textClipManager.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
        repeat(laneCount.coerceAtLeast(1)) { lane ->
            addTarget("Layer ${lane + 1}", "LAYER:$lane")
        }
        content.addView(groupPanel, LinearLayout.LayoutParams(-1, -1))

        // Bilah menu mengganti halaman di dalam popup; tidak ada ScrollView.
        groupPanel.visibility = View.GONE
        val menuBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(7))
        }
        fun menuTab(label: String, selected: Boolean, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 11f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                setTextColor(if (selected) green else Color.LTGRAY)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (selected) Color.rgb(35, 52, 43) else Color.rgb(30, 30, 30))
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), if (selected) green else Color.rgb(55, 55, 55))
                }
                setOnClickListener { onClick() }
            }
        var colorTab: TextView? = null
        var groupTab: TextView? = null
        fun showColorPage(group: Boolean) {
            textColorPanel.visibility = if (group) View.GONE else View.VISIBLE
            groupPanel.visibility = if (group) View.VISIBLE else View.GONE
            colorTab?.setTextColor(if (group) Color.LTGRAY else green)
            groupTab?.setTextColor(if (group) green else Color.LTGRAY)
            colorTab?.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (group) Color.rgb(30,30,30) else Color.rgb(35,52,43))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), if (group) Color.rgb(55,55,55) else green)
            }
            groupTab?.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (group) Color.rgb(35,52,43) else Color.rgb(30,30,30))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), if (group) green else Color.rgb(55,55,55))
            }
        }
        colorTab = menuTab("WARNA TEXT", true) { showColorPage(false) }
        groupTab = menuTab("WARNA GROUP TEXT", false) { showColorPage(true) }
        menuBar.addView(colorTab!!, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(4) })
        menuBar.addView(groupTab!!, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(4) })
        root.addView(menuBar)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        fun action(label: String, primary: Boolean) = TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.rgb(15, 15, 15) else Color.LTGRAY)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (primary) green else Color.rgb(38, 38, 38))
                cornerRadius = dp(10).toFloat()
            }
        }
        val cancel = action("BATAL", false)
        val done = action("TERAPKAN", true)
        actions.addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actions.addView(done, LinearLayout.LayoutParams(-2, -2))
        root.addView(actions)

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(root).create()
        dialog.setCanceledOnTouchOutside(false)
        cancel.setOnClickListener {
            clip.color = originalColor
            clip.opacity = originalOpacity
            if (undoSaved) undoStack.removeLastOrNull()
            undoSaved = false
            updateTextPreview()
            dialog.dismiss()
        }
        done.setOnClickListener {
            val selectedTargets = targets.filterValues { it.isChecked }.keys
            val playhead = currentTimelinePosition().coerceAtLeast(0L)
            val destination = textClipManager.clips.filter { target ->
                selectedTargets.any { key ->
                    when {
                        key == "PLAYHEAD" ->
                            playhead >= target.startTimeMs && playhead < target.endTimeMs
                        key.startsWith("LAYER:") ->
                            target.trackIndex == key.substringAfter(":").toIntOrNull()
                        else -> false
                    }
                }
            }
            if (selectedTargets.isNotEmpty() && destination.isNotEmpty()) {
                saveUndoOnce()
                destination.forEach { target -> target.color = clip.color }
            }
            if (undoSaved || selectedTargets.isNotEmpty()) {
                if (!undoSaved) saveUndoOnce()
                updateTextPreview()
                refreshTextTracks()
                saveCurrentProject()
            }
            dialog.dismiss()
            if (selectedTargets.isNotEmpty()) {
                showMessage(if (destination.isEmpty()) {
                    "Tidak ada Text clip pada kelompok yang dipilih."
                } else {
                    "Warna diterapkan ke ${destination.size} Text clip."
                })
            }
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setWindowAnimations(R.style.CapcakeBottomSheetAnimation)
            val previewLocation = IntArray(2)
            previewFrameContainer.getLocationInWindow(previewLocation)
            val popupTop = previewLocation[1] + previewFrameContainer.height
            val availableBelowPreview = (resources.displayMetrics.heightPixels - popupTop - dp(8)).coerceAtLeast(dp(220))
            val popupHeight = minOf(availableBelowPreview, dp(430))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.96f).toInt(),
                popupHeight
            )
            setGravity(Gravity.TOP)
            attributes = attributes.apply {
                y = popupTop
                dimAmount = 0f
            }
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            attributes = attributes.apply { dimAmount = 0f }
        }
        wheelColorChanged = { color ->
            wheelColor = color
            blackSlider.setEndColor(color)
            whiteSlider.setEndColor(color)
            applyLiveColor()
        }
    }

    private var wheelColorChanged: ((Int) -> Unit)? = null

    private inner class HueSaturationWheel(
        context: android.content.Context,
        initialHue: Float,
        initialSaturation: Float,
        private val onColorChanged: (Float, Float) -> Unit
    ) : View(context) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private var pickerBitmap: android.graphics.Bitmap? = null
        private var selectedHue = initialHue
        private var selectedSaturation = initialSaturation

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val pixels = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val hueValue = x.toFloat() / (w - 1).coerceAtLeast(1) * 360f
                val saturation = 1f - y.toFloat() / (h - 1).coerceAtLeast(1)
                pixels[y * w + x] = Color.HSVToColor(floatArrayOf(hueValue, saturation, 1f))
            }
            pickerBitmap = android.graphics.Bitmap.createBitmap(
                pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888
            )
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val bitmap = pickerBitmap ?: return
            canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, width, height), paint)
            val x = selectedHue / 360f * width
            val y = (1f - selectedSaturation) * height
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = dp(2).toFloat()
            paint.color = Color.BLACK
            canvas.drawCircle(x, y, dp(8).toFloat(), paint)
            paint.color = Color.WHITE
            canvas.drawCircle(x, y, dp(6).toFloat(), paint)
            paint.style = android.graphics.Paint.Style.FILL
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
                event.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
                selectedHue = (event.x / width.coerceAtLeast(1) * 360f).coerceIn(0f, 360f)
                selectedSaturation = (1f - event.y / height.coerceAtLeast(1)).coerceIn(0f, 1f)
                onColorChanged(selectedHue, selectedSaturation)
                invalidate()
                return true
            }
            return event.actionMasked == android.view.MotionEvent.ACTION_UP
        }
    }

    private inner class GradientColorSlider(
        context: android.content.Context,
        private val startColor: Int,
        endColor: Int,
        initialValue: Int,
        private val onValueChanged: (Int) -> Unit
    ) : View(context) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private var endColorValue = endColor
        private var value = initialValue.coerceIn(0, 100)

        fun setEndColor(color: Int) {
            endColorValue = color
            invalidate()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val left = dp(8).toFloat()
            val right = width - dp(8).toFloat()
            val cy = height / 2f
            val shader = android.graphics.LinearGradient(left, cy, right, cy,
                startColor, endColorValue, android.graphics.Shader.TileMode.CLAMP)
            paint.shader = shader
            canvas.drawRoundRect(left, cy - dp(5), right, cy + dp(5), dp(5).toFloat(), dp(5).toFloat(), paint)
            paint.shader = null
            val x = left + (right - left) * value / 100f
            paint.color = Color.WHITE
            canvas.drawCircle(x, cy, dp(8).toFloat(), paint)
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = dp(2).toFloat()
            paint.color = endColorValue
            canvas.drawCircle(x, cy, dp(8).toFloat(), paint)
            paint.style = android.graphics.Paint.Style.FILL
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                    val left = dp(8).toFloat()
                    val right = width - dp(8).toFloat()
                    value = (((event.x - left) / (right - left).coerceAtLeast(1f)) * 100f).toInt().coerceIn(0, 100)
                    onValueChanged(value)
                    invalidate()
                    return true
                }
                android.view.MotionEvent.ACTION_UP -> return true
                else -> return false
            }
        }
    }

    private fun toggleSelectedTextStyle() {
        val clip = selectedTextClip() ?: return
        pushUndoSnapshot(); clip.bold = !clip.bold
        updateTextPreview(); saveCurrentProject()
        Toast.makeText(this, if (clip.bold) "Teks tebal" else "Teks normal", Toast.LENGTH_SHORT).show()
    }

    private fun showTextOpacityDialog() {
        val clip = selectedTextClip() ?: return
        val seek = SeekBar(this).apply { max = 100; progress = (clip.opacity * 100).toInt().coerceIn(0, 100) }
        val label = TextView(this).apply {
            text = "Opasitas " + seek.progress + "%"; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                label.text = "Opasitas " + value + "%"
                clip.opacity = value / 100f
                updateTextPreview()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(label); addView(seek)
        }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Opasitas").setView(box)
            .setNegativeButton("Batal") { _, _ -> updateTextPreview() }
            .setPositiveButton("Simpan") { _, _ -> pushUndoSnapshot(); saveCurrentProject() }
            .show()
    }

    private fun splitSelectedText() {
        val clip = selectedTextClip() ?: return
        val position = currentTimelinePosition()
        if (position <= clip.startTimeMs || position >= clip.endTimeMs) {
            Toast.makeText(this, "Geser playhead ke dalam clip teks untuk memotong.", Toast.LENGTH_SHORT).show()
            return
        }
        pushUndoSnapshot()
        val oldEnd = clip.endTimeMs
        val exitZoomDuration = clip.zoomOutDurationMs
        val second = clip.copy(
            id = java.util.UUID.randomUUID().toString(),
            startTimeMs = position,
            durationMs = oldEnd - position,
            zoomInDurationMs = 0L,
            zoomOutDurationMs = exitZoomDuration
        )
        clip.durationMs = position - clip.startTimeMs
        clip.zoomOutDurationMs = 0L
        textClipManager.add(second)
        selectedTextClipId = second.id
        refreshTextTracks(); updateTextPreview(); saveCurrentProject(); updateToolMenu()
    }


    private fun clipZoomScale(localTimeMs: Long, durationMs: Long, zoomInMs: Long, zoomOutMs: Long, zoomInMode: Int = 0, zoomOutMode: Int = 0): Float {
        val duration = durationMs.coerceAtLeast(0L)
        val local = localTimeMs.coerceIn(0L, duration)
        val startScale = 0.2f
        fun ease(value: Float): Float {
            val p = value.coerceIn(0f, 1f)
            return p * p * (3f - 2f * p)
        }
        val incoming = if (zoomInMs > 0L && local < zoomInMs) {
            val p = ease(local.toFloat() / zoomInMs.toFloat())
            if (zoomInMode == 1) 2f - p else startScale + (1f - startScale) * p
        } else 1f
        val outgoing = if (zoomOutMs > 0L && local >= duration - zoomOutMs) {
            val p = ease((local - (duration - zoomOutMs)).toFloat() / zoomOutMs.toFloat())
            if (zoomOutMode == 1) 1f + p else 1f - (1f - startScale) * p
        } else 1f
        val combined = if (incoming > 1f || outgoing > 1f) maxOf(incoming, outgoing) else minOf(incoming, outgoing)
        return combined.coerceIn(startScale, 2f)
    }

    private fun showClipAnimationPopup() {
        var type = ""
        var id = ""
        var clipMs = 0L
        var oldIn = 0L
        var oldOut = 0L
        var oldInMode = 0
        var oldOutMode = 0
        when {
            selectedTextClipId != null -> textClipManager.find(selectedTextClipId)?.let { c ->
                type="text"; id=c.id; clipMs=c.durationMs; oldIn=c.zoomInDurationMs; oldOut=c.zoomOutDurationMs; oldInMode=c.zoomInMode; oldOutMode=c.zoomOutMode
            } ?: return
            selectedOverlayVideoClipId != null -> overlayVideoClips.firstOrNull { it.id==selectedOverlayVideoClipId }?.let { c ->
                type="overlay"; id=c.id; clipMs=c.durationMs; oldIn=c.zoomInDurationMs; oldOut=c.zoomOutDurationMs; oldInMode=c.zoomInMode; oldOutMode=c.zoomOutMode
            } ?: return
            else -> videoClipManager.find(selectedVideoClipId)?.let { c ->
                type="video"; id=c.id; clipMs=c.timelineDurationMs; oldIn=c.zoomInDurationMs; oldOut=c.zoomOutDurationMs; oldInMode=c.zoomInMode; oldOutMode=c.zoomOutMode
            } ?: return
        }
        var duration=(listOf(oldIn,oldOut).filter{it>0L}.maxOrNull()?:250L).coerceIn(50L,2000L)
        val dialog=android.app.Dialog(this)
        val root=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(16),dp(16),dp(14))
            background=android.graphics.drawable.GradientDrawable().apply { setColor(Color.rgb(27,27,27)); cornerRadius=dp(18).toFloat(); setStroke(dp(1),Color.rgb(65,65,65)) }
        }
        root.addView(TextView(this).apply { text="ANIMASI CLIP"; textSize=17f; typeface=Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE) })
        root.addView(TextView(this).apply { text="Pilih animasi untuk awal dan akhir clip."; textSize=12f; setTextColor(Color.LTGRAY); setPadding(0,dp(4),0,dp(10)) })
        val tables=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        fun table(title:String, labels:List<String>, selected:Int):RadioGroup {
            val col=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL; setPadding(dp(7),dp(7),dp(7),dp(7))
                background=android.graphics.drawable.GradientDrawable().apply { setColor(Color.rgb(36,36,36)); cornerRadius=dp(10).toFloat(); setStroke(dp(1),Color.rgb(62,62,62)) }
            }
            col.addView(TextView(this).apply { text=title; textSize=13f; typeface=Typeface.DEFAULT_BOLD; setTextColor(green); gravity=Gravity.CENTER; setPadding(0,0,0,dp(5)) })
            val group=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
            labels.forEachIndexed { index,label ->
                group.addView(RadioButton(this).apply {
                    this.id=View.generateViewId(); this.tag=index; text=label; textSize=11f; setTextColor(Color.WHITE)
                    buttonTintList=android.content.res.ColorStateList.valueOf(green); setPadding(0,dp(2),0,dp(2)); isChecked=index==selected
                })
            }
            val scroll=ScrollView(this).apply { isVerticalScrollBarEnabled=true; addView(group) }
            col.addView(scroll,LinearLayout.LayoutParams(-1,dp(100)))
            tables.addView(col,LinearLayout.LayoutParams(0,-2,1f).apply { if(title=="MASUK") marginEnd=dp(5) else marginStart=dp(5) })
            return group
        }
        val inGroup=table("MASUK",listOf("Zoom In\nKecil → normal","Zoom Out\nBesar → normal","Tidak ada"),if(oldIn>0L)oldInMode.coerceIn(0,1) else 2)
        val outGroup=table("KELUAR",listOf("Zoom Out\nNormal → kecil","Zoom In\nNormal → besar","Tidak ada"),if(oldOut>0L)oldOutMode.coerceIn(0,1) else 2)
        root.addView(tables)
        val label=TextView(this).apply { text="Durasi: %.2f detik".format(duration/1000f); textSize=13f; setTextColor(Color.WHITE); setPadding(0,dp(12),0,dp(4)) }
        root.addView(label)
        val slider=SeekBar(this).apply { max=195; progress=((duration-50L)/10L).toInt().coerceIn(0,195); progressTintList=android.content.res.ColorStateList.valueOf(green); thumbTintList=android.content.res.ColorStateList.valueOf(green) }
        root.addView(slider)
        slider.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar:SeekBar?,value:Int,fromUser:Boolean){ duration=50L+value*10L; label.text="Durasi: %.2f detik".format(duration/1000f) }
            override fun onStartTrackingTouch(bar:SeekBar?){}
            override fun onStopTrackingTouch(bar:SeekBar?){}
        })
        val actions=LinearLayout(this).apply { gravity=Gravity.END; setPadding(0,dp(12),0,0) }
        val reset=TextView(this).apply { text="RESET"; setTextColor(Color.LTGRAY); gravity=Gravity.CENTER; setPadding(dp(14),dp(12),dp(14),dp(12)) }
        val confirm=TextView(this).apply { text="KONFIRMASI"; setTextColor(green); typeface=Typeface.DEFAULT_BOLD; gravity=Gravity.CENTER; setPadding(dp(14),dp(12),dp(4),dp(12)) }
        actions.addView(reset); actions.addView(confirm); root.addView(actions)
        fun choice(group:RadioGroup)=(group.findViewById<RadioButton>(group.checkedRadioButtonId)?.tag as? Int ?: 2)
        reset.setOnClickListener {
            inGroup.check(inGroup.getChildAt(if(oldIn>0L)oldInMode.coerceIn(0,1) else 2).id)
            outGroup.check(outGroup.getChildAt(if(oldOut>0L)oldOutMode.coerceIn(0,1) else 2).id)
            duration=(listOf(oldIn,oldOut).filter{it>0L}.maxOrNull()?:250L).coerceIn(50L,2000L)
            slider.progress=((duration-50L)/10L).toInt().coerceIn(0,195); label.text="Durasi: %.2f detik".format(duration/1000f)
        }
        confirm.setOnClickListener {
            val im=choice(inGroup); val om=choice(outGroup); val useIn=im!=2; val useOut=om!=2
            if((if(useIn)duration else 0L)+(if(useOut)duration else 0L)>clipMs){ Toast.makeText(this,"durasi terlalu pendek",Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            pushUndoSnapshot()
            fun apply(inMs:(Long)->Unit,outMs:(Long)->Unit,inMode:(Int)->Unit,outMode:(Int)->Unit) {
                inMs(if(useIn)duration else 0L); outMs(if(useOut)duration else 0L); inMode(if(useIn)im else 0); outMode(if(useOut)om else 0)
            }
            when(type) {
                "text" -> textClipManager.find(id)?.let { c -> apply({c.zoomInDurationMs=it},{c.zoomOutDurationMs=it},{c.zoomInMode=it},{c.zoomOutMode=it}) }
                "overlay" -> overlayVideoClips.firstOrNull{it.id==id}?.let { c -> apply({c.zoomInDurationMs=it},{c.zoomOutDurationMs=it},{c.zoomInMode=it},{c.zoomOutMode=it}) }
                else -> videoClipManager.find(id)?.let { c -> apply({c.zoomInDurationMs=it},{c.zoomOutDurationMs=it},{c.zoomInMode=it},{c.zoomOutMode=it}) }
            }
            applyPreviewTransform(); syncOverlayVideoPreview(); updateTextPreview(); saveCurrentProject(); dialog.dismiss()
        }
        dialog.setContentView(root); dialog.setCanceledOnTouchOutside(true); dialog.show()
        dialog.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setLayout((resources.displayMetrics.widthPixels-dp(36)).coerceAtLeast(dp(280)),-2); setGravity(Gravity.CENTER) }
    }

    private var lastPreviewTextStateKey: Long = Long.MIN_VALUE

    private fun activeVisualEffectForText(timelineMs: Long): EffectClip? {
        if (!isVisualGroupAbove("EFFECT", "TEXT")) return null
        return effectClipManager.clips.firstOrNull {
            timelineMs >= it.startTimeMs && timelineMs < it.endTimeMs &&
                (it.effectName == "Black & White" || it.effectName == "Cahaya Lembut") &&
                it.intensity * it.opacity > 0.001f
        }
    }

    private fun visualEffectTextColor(baseColor: Int, timelineMs: Long): Int {
        val effect = activeVisualEffectForText(timelineMs) ?: return baseColor
        if (effect.effectName != "Black & White") return baseColor
        val amount = (effect.intensity * effect.opacity).coerceIn(0f, 1f)
        val gray = (Color.red(baseColor) * 0.299f + Color.green(baseColor) * 0.587f +
            Color.blue(baseColor) * 0.114f).toInt().coerceIn(0, 255)
        fun mix(channel: Int): Int = (channel + (gray - channel) * amount).toInt().coerceIn(0, 255)
        return Color.argb(Color.alpha(baseColor), mix(Color.red(baseColor)),
            mix(Color.green(baseColor)), mix(Color.blue(baseColor)))
    }

    private fun visualEffectTextGlow(timelineMs: Long, densityScale: Float = 1f): Pair<Float, Int>? {
        val effect = activeVisualEffectForText(timelineMs)
            ?.takeIf { it.effectName == "Cahaya Lembut" } ?: return null
        val amount = (effect.intensity * effect.opacity).coerceIn(0f, 1f)
        val radius = (2f + effect.softFocus.coerceIn(0f, 1f) * 16f) * amount * densityScale
        val alpha = (90f + 130f * amount).toInt().coerceIn(0, 220)
        return radius to Color.argb(alpha, 255, 244, 220)
    }

    private fun syncAutoCaptionPositions() {
        if (videoClipManager.clips.isEmpty()) return
        var changed = false
        textClipManager.clips.forEach { caption ->
            val sourceUri = caption.autoCaptionSourceUri ?: return@forEach
            val sourceStart = caption.autoCaptionSourceStartMs
            val sourceEnd = caption.autoCaptionSourceEndMs
            if (sourceStart < 0L || sourceEnd <= sourceStart) return@forEach
            // Interval setengah terbuka: awal clip termasuk, akhir tidak termasuk.
            val candidates = videoClipManager.clips.filter { video ->
                video.sourceUri == sourceUri && sourceStart >= video.sourceStartMs &&
                    sourceStart < video.sourceEndMs
            }
            val video = candidates.minByOrNull { candidate ->
                val speed = candidate.speed.coerceIn(0.25f, 4f)
                val expected = candidate.timelineStartMs +
                    ((sourceStart - candidate.sourceStartMs) / speed).toLong()
                kotlin.math.abs(expected - caption.startTimeMs)
            } ?: return@forEach
            val speed = video.speed.coerceIn(0.25f, 4f)
            val mappedStart = video.timelineStartMs +
                ((sourceStart - video.sourceStartMs) / speed).toLong()
            val clippedSourceEnd = minOf(sourceEnd, video.sourceEndMs)
            val mappedEnd = video.timelineStartMs +
                ((clippedSourceEnd - video.sourceStartMs) / speed).toLong()
            val newStart = mappedStart.coerceAtLeast(video.timelineStartMs)
            val newEnd = mappedEnd.coerceAtMost(video.timelineEndMs)
            val newDuration = (newEnd - newStart).coerceAtLeast(40L)
            if (caption.startTimeMs != newStart || caption.durationMs != newDuration) {
                caption.startTimeMs = newStart
                caption.durationMs = newDuration
                changed = true
            }
        }
        if (changed) textClipManager.clips.sortWith(
            compareBy<TextClip> { it.trackIndex }.thenBy { it.startTimeMs }
        )
    }

    private fun updateTextPreview(force: Boolean = true) {
        if (!::previewTextOverlay.isInitialized) return
        syncAutoCaptionPositions()

        val position = currentTimelinePosition()
        val selected = textClipManager.find(selectedTextClipId)
        val activeClips = textClipManager.clips.filter {
            position >= it.startTimeMs && position < it.endTimeMs
        }
        var stateKey = selected?.id?.hashCode()?.toLong() ?: 0L
        activeClips.forEach { stateKey = stateKey * 31L + it.id.hashCode() }
        // Text color may depend on the active EFFECT group; include effect state
        // so a timeline edit refreshes text even when the text clips did not change.
        stateKey = stateKey * 31L + visualLayerOrder.joinToString(",").hashCode()
        effectClipManager.clips.filter { position >= it.startTimeMs && position < it.endTimeMs }
            .forEach { effect ->
                stateKey = stateKey * 31L + effect.id.hashCode()
                stateKey = stateKey * 31L + effect.effectName.hashCode()
                stateKey = stateKey * 31L + (effect.intensity * 1000f).toInt()
                stateKey = stateKey * 31L + (effect.opacity * 1000f).toInt()
                stateKey = stateKey * 31L + (effect.softFocus * 1000f).toInt()
            }
        if (!force && activeClips.none { it.zoomInDurationMs > 0L || it.zoomOutDurationMs > 0L } && stateKey == lastPreviewTextStateKey) return
        lastPreviewTextStateKey = stateKey
        // Clip terpilih tetap menjadi target transformasi. Clip aktif lain tetap
        // dirender sebagai TextView terpisah agar dua layer dapat tampil bersamaan.
        val primary = selected ?: activeClips.lastOrNull()
        fun applyText(view: TextView, clip: TextClip?) {
            view.text = clip?.text ?: ""
            // Batas lebar konsisten dengan caption CapCut: 80% kanvas, maksimal dua baris.
            view.maxWidth = if (clip?.autoCaptionSegment == true)
                (previewFrameContainer.width * 0.80f).toInt().coerceAtLeast(dp(120))
                else Int.MAX_VALUE
            view.setHorizontallyScrolling(false)
            view.maxLines = if (clip?.autoCaptionSegment == true) 2 else Int.MAX_VALUE
            if (clip?.autoCaptionSegment == true) {
                view.gravity = Gravity.CENTER
                view.textAlignment = View.TEXT_ALIGNMENT_CENTER
            }
            view.setTextColor(clip?.let { visualEffectTextColor(it.color, position) } ?: Color.WHITE)
            val textGlow = if (clip != null) visualEffectTextGlow(position, resources.displayMetrics.density) else null
            if (textGlow != null) {
                view.setShadowLayer(textGlow.first, 0f, 0f, textGlow.second)
            } else {
                view.setShadowLayer(dp(3).toFloat(), dp(1).toFloat(), dp(2).toFloat(), Color.BLACK)
            }
            view.alpha = clip?.opacity ?: 1f
            view.typeface = clip?.let { getLibraryTypeface(it.fontName, it.bold) } ?: Typeface.DEFAULT
            view.visibility = if (clip == null) View.GONE else View.VISIBLE
            val animatedScale = clip?.let {
                it.scale * clipZoomScale(position - it.startTimeMs, it.durationMs, it.zoomInDurationMs, it.zoomOutDurationMs, it.zoomInMode, it.zoomOutMode)
            } ?: 1f
            view.scaleX = animatedScale
            view.scaleY = animatedScale
            view.rotation = clip?.rotation ?: 0f
            view.translationX = clip?.positionX ?: 0f
            view.translationY = if (clip?.autoCaptionSegment == true) {
                previewFrameContainer.height * 0.35f - view.height / 2f
            } else clip?.positionY ?: 0f
            if (clip?.autoCaptionSegment == true) {
                view.post {
                    if (view.isAttachedToWindow && clip.id in textClipManager.clips.map { it.id }) {
                        view.translationY = previewFrameContainer.height * 0.35f - view.height / 2f
                    }
                }
            }
        }

        previewTextOverlay.elevation = visualGroupElevation("TEXT")
        applyText(previewTextOverlay, primary)

        val additional = activeClips.filter { it.id != primary?.id }
        val activeIds = additional.map { it.id }.toSet()
        val staleIds = additionalTextPreviewViews.keys.filter { it !in activeIds }
        staleIds.forEach { id ->
            additionalTextPreviewViews.remove(id)?.let { previewFrameContainer.removeView(it) }
        }

        additional.forEach { clip ->
            val view = additionalTextPreviewViews.getOrPut(clip.id) {
                TextView(this).apply {
                    gravity = Gravity.CENTER
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    textSize = 32f
                    setShadowLayer(dp(3).toFloat(), dp(1).toFloat(), dp(2).toFloat(), Color.BLACK)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isClickable = false
                    isFocusable = false
                }.also { created ->
                    created.elevation = visualGroupElevation("TEXT")
                    val selectionIndex = if (::textSelectionOverlay.isInitialized) {
                        previewFrameContainer.indexOfChild(textSelectionOverlay).coerceAtLeast(0)
                    } else {
                        previewFrameContainer.childCount
                    }
                    previewFrameContainer.addView(
                        created,
                        selectionIndex,
                        FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
                    )
                }
            }
            applyText(view, clip)
        }

        if (::textSelectionOverlay.isInitialized) {
            textSelectionOverlay.visibility = if (selected != null) View.VISIBLE else View.GONE
            textSelectionOverlay.invalidate()
        }
    }

    private fun encodeTextClips(): String {
        val array = JSONArray()
        textClipManager.clips.forEach { clip ->
            array.put(JSONObject().apply {
                put("id", clip.id); put("text", clip.text)
                put("startTimeMs", clip.startTimeMs); put("durationMs", clip.durationMs)
                put("fontName", clip.fontName); put("trackIndex", clip.trackIndex)
                put("positionX", clip.positionX); put("positionY", clip.positionY)
                put("scale", clip.scale); put("rotation", clip.rotation)
                put("color", clip.color); put("opacity", clip.opacity); put("bold", clip.bold)
                put("zoomInDurationMs", clip.zoomInDurationMs); put("zoomOutDurationMs", clip.zoomOutDurationMs)
                put("zoomInMode", clip.zoomInMode); put("zoomOutMode", clip.zoomOutMode)
                put("autoCaptionSegment", clip.autoCaptionSegment)
                put("autoCaptionSourceUri", clip.autoCaptionSourceUri)
                put("autoCaptionSourceStartMs", clip.autoCaptionSourceStartMs)
                put("autoCaptionSourceEndMs", clip.autoCaptionSourceEndMs)
            })
        }
        return array.toString()
    }

    // Serialisasi eksplisit: hindari reflection agar penyimpanan aman di Android.
    private fun encodeColorGrading(grading: ColorGrading): JSONObject = JSONObject().apply {
        put("exposure", grading.exposure.toDouble())
        put("contrast", grading.contrast.toDouble())
        put("highlights", grading.highlights.toDouble())
        put("shadows", grading.shadows.toDouble())
        put("whites", grading.whites.toDouble())
        put("blacks", grading.blacks.toDouble())
        put("temperature", grading.temperature.toDouble())
        put("tint", grading.tint.toDouble())
        put("vibrance", grading.vibrance.toDouble())
        put("saturation", grading.saturation.toDouble())
        put("texture", grading.texture.toDouble())
        put("clarity", grading.clarity.toDouble())
        put("dehaze", grading.dehaze.toDouble())
        put("vignette", grading.vignette.toDouble())
        put("grain", grading.grain.toDouble())
        put("sharpening", grading.sharpening.toDouble())
        put("noiseReduction", grading.noiseReduction.toDouble())
        put("redHue", grading.redHue.toDouble())
        put("redSaturation", grading.redSaturation.toDouble())
        put("redLuminance", grading.redLuminance.toDouble())
        put("orangeHue", grading.orangeHue.toDouble())
        put("orangeSaturation", grading.orangeSaturation.toDouble())
        put("orangeLuminance", grading.orangeLuminance.toDouble())
        put("yellowHue", grading.yellowHue.toDouble())
        put("yellowSaturation", grading.yellowSaturation.toDouble())
        put("yellowLuminance", grading.yellowLuminance.toDouble())
        put("greenHue", grading.greenHue.toDouble())
        put("greenSaturation", grading.greenSaturation.toDouble())
        put("greenLuminance", grading.greenLuminance.toDouble())
        put("aquaHue", grading.aquaHue.toDouble())
        put("aquaSaturation", grading.aquaSaturation.toDouble())
        put("aquaLuminance", grading.aquaLuminance.toDouble())
        put("blueHue", grading.blueHue.toDouble())
        put("blueSaturation", grading.blueSaturation.toDouble())
        put("blueLuminance", grading.blueLuminance.toDouble())
        put("purpleHue", grading.purpleHue.toDouble())
        put("purpleSaturation", grading.purpleSaturation.toDouble())
        put("purpleLuminance", grading.purpleLuminance.toDouble())
        put("magentaHue", grading.magentaHue.toDouble())
        put("magentaSaturation", grading.magentaSaturation.toDouble())
        put("magentaLuminance", grading.magentaLuminance.toDouble())
    }

    private fun decodeColorGrading(json: JSONObject): ColorGrading = ColorGrading().also { grading ->
        ColorGrading::class.java.declaredFields
            .filter { it.type == java.lang.Float.TYPE }
            .forEach { field ->
                runCatching {
                    field.isAccessible = true
                    field.setFloat(grading, json.optDouble(field.name, 0.0).toFloat())
                }
            }
    }

    private fun encodeEffectClips(): String {
        val array = JSONArray()
        effectClipManager.clips.forEach { clip ->
            array.put(JSONObject().apply {
                put("id", clip.id); put("effectName", clip.effectName)
                put("startTimeMs", clip.startTimeMs); put("durationMs", clip.durationMs)
                put("trackIndex", clip.trackIndex); put("opacity", clip.opacity.toDouble())
                put("intensity", clip.intensity.toDouble()); put("glowSpread", clip.glowSpread.toDouble())
                put("warmth", clip.warmth.toDouble()); put("softFocus", clip.softFocus.toDouble())
                clip.colorGrading?.let { put("colorGrading", encodeColorGrading(it)) }
            })
        }
        return array.toString()
    }

    private fun restoreEffectClips(json: String?) {
        // Jangan paksa rebuild SurfaceProcessor saat undo/redo effect-only.
        // updatePreviewVisualPipeline akan memperbarui uniform dan membandingkan
        // struktur pass aktual setelah snapshot dipulihkan.
        previewVisualPipelineUpdatePending = false
        effectClipManager.clips.clear()
        if (json.isNullOrBlank()) return
        runCatching {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                effectClipManager.clips.add(EffectClip(
                    id = item.optString("id"), effectName = item.optString("effectName", "Dreamy"),
                    startTimeMs = item.optLong("startTimeMs"), durationMs = item.optLong("durationMs", 5000L),
                    trackIndex = item.optInt("trackIndex", 0), opacity = item.optDouble("opacity", 1.0).toFloat(),
                    intensity = item.optDouble("intensity", 0.45).toFloat(),
                    glowSpread = item.optDouble("glowSpread", 0.35).toFloat(),
                    warmth = item.optDouble("warmth", 0.5).toFloat(),
                    softFocus = item.optDouble("softFocus", 0.35).toFloat(),
                    colorGrading = item.optJSONObject("colorGrading")?.let { decodeColorGrading(it) }
                ))
            }
            effectClipManager.compactLanes()
        }.onFailure { effectClipManager.clips.clear() }
    }

    private fun encodeTextAndEffects(): String = JSONObject()
        .put("text", JSONArray(encodeTextClips()))
        .put("effects", JSONArray(encodeEffectClips()))
        .put("overlayVideo", JSONArray(OverlayVideoCodec.encode(overlayVideoClips))).toString()

    private fun restoreVisualLayerOrder() {
        // Urutan lapisan tersimpan terpisah dari JSON clip. Pulihkan juga saat
        // project lama/kosong belum memiliki payload text/effect.
        val savedOrder = currentProject?.let { project ->
            prefs.getString("visual_layer_order_${project.id}", null)
                ?.split(",")
                ?.filter { it in setOf("EFFECT", "OVERLAY", "TEXT") }
                ?.distinct()
        }.orEmpty()
        visualLayerOrder.clear()
        visualLayerOrder.addAll(savedOrder)
        listOf("EFFECT", "OVERLAY", "TEXT").forEach { group ->
            if (group !in visualLayerOrder) visualLayerOrder.add(group)
        }
    }

    private fun restoreTextAndEffects(json: String?) {
        restoreVisualLayerOrder()
        if (json.isNullOrBlank()) {
            restoreTextClips(null)
            restoreEffectClips(null)
            overlayVideoClips.clear()
                    OverlayGopIndexCache.retainSources(emptySet())
            return
        }
        runCatching {
            val root = JSONObject(json)
            restoreTextClips(root.optJSONArray("text")?.toString())
            restoreEffectClips(root.optJSONArray("effects")?.toString())
            OverlayVideoCodec.decode(root.optJSONArray("overlayVideo")?.toString(), overlayVideoClips)
        }.onFailure {
            restoreTextClips(json)
            restoreEffectClips(null)
            overlayVideoClips.clear()
                    OverlayGopIndexCache.retainSources(emptySet())
        }
        if (::overlayVideoTracksContainer.isInitialized) refreshOverlayVideoTracks()
    }

    private fun restoreTextClips(json: String?) {
        textClipManager.clips.clear()
        if (json.isNullOrBlank()) return
        runCatching {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val clip = TextClip(
                    id = item.optString("id"), text = item.optString("text"),
                    startTimeMs = item.optLong("startTimeMs"),
                    durationMs = item.optLong("durationMs", 5000L),
                    fontName = item.optString("fontName", "Default"),
                    trackIndex = item.optInt("trackIndex", 0),
                    positionX = item.optDouble("positionX", 0.0).toFloat(),
                    positionY = item.optDouble("positionY", 0.0).toFloat(),
                    scale = item.optDouble("scale", 1.0).toFloat(),
                    rotation = item.optDouble("rotation", 0.0).toFloat(),
                    color = item.optInt("color", Color.WHITE),
                    opacity = item.optDouble("opacity", 1.0).toFloat(),
                    bold = item.optBoolean("bold", true),
                    zoomInDurationMs = item.optLong("zoomInDurationMs", 0L).coerceAtLeast(0L),
                    zoomOutDurationMs = item.optLong("zoomOutDurationMs", 0L).coerceAtLeast(0L),
                    zoomInMode = item.optInt("zoomInMode", 0).coerceIn(0, 1),
                    zoomOutMode = item.optInt("zoomOutMode", 0).coerceIn(0, 1),
                    autoCaptionSegment = item.optBoolean("autoCaptionSegment", false),
                    autoCaptionSourceUri = item.optString("autoCaptionSourceUri").takeIf { it.isNotBlank() },
                    autoCaptionSourceStartMs = item.optLong("autoCaptionSourceStartMs", -1L),
                    autoCaptionSourceEndMs = item.optLong("autoCaptionSourceEndMs", -1L)
                )
                textClipManager.clips.add(clip)
            }
            textClipManager.compactLanes()
        }.onFailure { textClipManager.clips.clear() }
    }

    private fun refreshAudioTracks() {
        if (!::audioTracksContainer.isInitialized) return

        audioTracksContainer.removeAllViews()
        audioTrackViews.clear()

        audioClipManager.lanes.forEach { lane ->
            val trackView = AudioTrackView(
                this,
                timelineController,
                lane,
                onClipSelected = { clip ->
                    selectedAudioClipId = clip?.id
                    if (clip == null && player.isPlaying) {
                        player.pause()
                        updatePlayButton()
                    }
                    // Satu pilihan aktif untuk seluruh jenis layer.
                    selectedVideoClipId = null
                    selectedTextClipId = null
                    selectedEffectClipId = null
                    videoSelected = false
                    timeline.selectClip(null)
                    timeline.updateSelection(false)
                    playerView.foreground = null
                    if (::thisTextTracksContainer.isInitialized) {
                        for (i in 0 until thisTextTracksContainer.childCount) {
                            ((thisTextTracksContainer.getChildAt(i) as? FrameLayout)?.getChildAt(0) as? TextTrackView)?.select(null)
                        }
                    }
                    audioTrackViews.values.forEach { it.selectClip(clip?.id) }
                    updateTextPreview()
                    updateToolMenu()
                },
                onClipMoved = {
                    syncAudioPlayback()
                },
                onClipTapped = { clip ->
                    navigateToLayerClipBoundary(clip.startTimeMs, clip.endTimeMs)
                },
                onClipTrimStart = { clip ->
                    pushUndoSnapshot()
                    audioPlayers[clip.id]?.pause()
                },
                onClipTrimFinish = { clip ->
                    audioPlayers.remove(clip.id)?.release()
                    saveCurrentProject()
                    syncAudioPlayback()
                },
                onTimelineScrolled = { position ->
                    pendingScrubPositionMs = position
                    beginTimelineScrubbing()
                    requestScrubSeek(position)
                    handler.removeCallbacks(scrubFinishRunnable)
                    handler.postDelayed(scrubFinishRunnable, 140L)
                    updateTime()
                    timeline.postInvalidateOnAnimation()
                    audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
                },
                onClipDropped = { clip, rawY ->
                    val lastLaneEntry = audioTrackViews.entries.lastOrNull()
                    val lastLaneLocation = IntArray(2)
                    lastLaneEntry?.value?.getLocationOnScreen(lastLaneLocation)
                    val droppedBelowLastLane = lastLaneEntry != null &&
                        rawY > lastLaneLocation[1] + lastLaneEntry.value.height + dp(6)

                    if (droppedBelowLastLane) {
                        val oldScrollY = audioTracksScroll.scrollY
                        val moved = audioClipManager.createLaneAndMoveClip(clip.id)
                        if (moved) {
                            selectedAudioClipId = clip.id
                            saveCurrentProject()
                            refreshAudioTracks()
                            audioTracksScroll.post {
                                audioTracksScroll.scrollTo(0, oldScrollY)
                                selectAudioClip(clip.id)
                            }
                            syncAudioPlayback()
                        }
                    } else {
                        val targetEntry = audioTrackViews.entries
                            .mapNotNull { entry ->
                                val location = IntArray(2)
                                entry.value.getLocationOnScreen(location)
                                val top = location[1].toFloat()
                                val bottom = top + entry.value.height
                                if (rawY >= top - dp(6) && rawY <= bottom + dp(6)) {
                                    Triple(entry.key, entry.value, kotlin.math.abs(rawY - (top + bottom) / 2f))
                                } else null
                            }
                            .minByOrNull { it.third }
                            ?: audioTrackViews.entries.map { entry ->
                                val location = IntArray(2)
                                entry.value.getLocationOnScreen(location)
                                val centerY = location[1] + entry.value.height / 2f
                                Triple(entry.key, entry.value, kotlin.math.abs(rawY - centerY))
                            }.minByOrNull { it.third }

                        val sourceLane = audioClipManager.lanes.firstOrNull { lane ->
                            lane.clips.any { it.id == clip.id }
                        }
                        val targetLane = targetEntry?.first?.let { id ->
                            audioClipManager.lanes.firstOrNull { it.id == id }
                        } ?: sourceLane

                        if (targetLane != null) {
                            val occupied = targetLane.clips.filter { it.id != clip.id }
                                .map { it.startTimeMs to it.endTimeMs }
                            clip.startTimeMs = TimelineDropPlacement.resolve(
                                clip.startTimeMs, clip.durationMs, occupied
                            )
                            if (targetLane.id != sourceLane?.id) {
                                pushUndoSnapshot()
                                val oldScrollY = audioTracksScroll.scrollY
                                val moved = audioClipManager.moveClipToLane(clip.id, targetLane.id)
                                if (moved) {
                                    selectedAudioClipId = clip.id
                                    saveCurrentProject()
                                    refreshAudioTracks()
                                    audioTracksScroll.post {
                                        audioTracksScroll.scrollTo(0, oldScrollY)
                                        selectAudioClip(clip.id)
                                        audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
                                    }
                                    syncAudioPlayback()
                                }
                            } else {
                                saveCurrentProject()
                                refreshAudioTracks()
                            }
                        }
                    }
                },
                mainVideoSnapTargets = { videoClipManager.clips.flatMap { listOf(it.timelineStartMs, it.timelineEndMs) } }
            )

            audioTrackViews[lane.id] = trackView
            trackView.selectClip(selectedAudioClipId)
            audioTracksContainer.addView(createLayerLockRow(trackView, layerLockKey("AUDIO", lane.id), dp(36)), LinearLayout.LayoutParams(-1, dp(36)))
        }
        // Muat pola amplitudo audio di background agar UI tidak tersendat.
        audioClipManager.clips.forEach { clip ->
            AudioWaveformDecoder.request(this, clip) { values ->
                audioTrackViews.values.forEach { it.setWaveform(clip.id, values) }
            }
        }
        updateLayerGroupVisibility()
    }

    private fun clearAudioTrackSelection() {
        audioTrackViews.values.forEach { it.selectClip(null) }
    }

    private fun selectAudioClip(clipId: String?) {
        selectedAudioClipId = clipId
        audioTrackViews.values.forEach { it.selectClip(clipId) }
    }

    private fun createGainRenderersFactory(gainProcessor: GainAudioProcessor): DefaultRenderersFactory {
        return object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioProcessors(arrayOf(gainProcessor))
                    .build()
            }
        }
    }

    private fun showAudioFadeDialog(clip: AudioClip) {
        val dialog = android.app.Dialog(this)
        val duration = clip.durationMs.coerceAtLeast(0L)
        var draftFadeIn = clip.fadeInMs.coerceIn(0L, duration)
        var draftFadeOut = clip.fadeOutMs.coerceIn(0L, duration)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setBackground(android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(25, 27, 29))
                cornerRadii = floatArrayOf(dp(18).toFloat(), dp(18).toFloat(),
                    dp(18).toFloat(), dp(18).toFloat(), 0f, 0f, 0f, 0f)
            })
        }
        fun formatTime(ms: Long): String = String.format(java.util.Locale.US, "%.2f detik", ms / 1000.0)

        val inLabel = TextView(this).apply {
            text = "Pudar masuk  •  ${formatTime(draftFadeIn)}"
            textSize = 13f
            setTextColor(Color.LTGRAY)
        }
        val inSlider = SeekBar(this).apply { max = 1000 }
        val outLabel = TextView(this).apply {
            text = "Pudar keluar  •  ${formatTime(draftFadeOut)}"
            textSize = 13f
            setTextColor(Color.LTGRAY)
        }
        val outSlider = SeekBar(this).apply { max = 1000 }

        fun toProgress(ms: Long): Int =
            if (duration <= 0L) 0 else ((ms.toDouble() / duration) * 1000.0).toInt().coerceIn(0, 1000)
        fun fromProgress(progress: Int): Long = duration * progress.coerceIn(0, 1000) / 1000L

        inSlider.progress = toProgress(draftFadeIn)
        outSlider.progress = toProgress(draftFadeOut)
        inSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                draftFadeIn = fromProgress(value)
                inLabel.text = "Pudar masuk  •  ${formatTime(draftFadeIn)}"
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        outSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                draftFadeOut = fromProgress(value)
                outLabel.text = "Pudar keluar  •  ${formatTime(draftFadeOut)}"
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        root.addView(inLabel)
        root.addView(inSlider, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(outLabel)
        root.addView(outSlider, LinearLayout.LayoutParams(-1, dp(42)))

        val actions = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
        }
        val cancel = TextView(this).apply {
            text = "BATAL"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { dialog.dismiss() }
        }
        val confirm = TextView(this).apply {
            text = "OKE"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setPadding(dp(14), dp(4), dp(14), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(0, 210, 125))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                pushUndoSnapshot()
                clip.fadeInMs = draftFadeIn.coerceIn(0L, duration)
                clip.fadeOutMs = draftFadeOut.coerceIn(0L, duration)
                refreshAudioTracks()
                saveCurrentProject()
                updateToolMenu()
                dialog.dismiss()
            }
        }
        actions.addView(cancel)
        actions.addView(confirm, LinearLayout.LayoutParams(dp(66), dp(38)))
        root.addView(actions, LinearLayout.LayoutParams(-1, dp(44)))

        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = 0 }
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.18f)
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        }
        // Samakan animasi dengan popup Effect: naik dari bawah layar.
        root.post {
            root.translationY = root.height.toFloat().coerceAtLeast(dp(220).toFloat())
            root.animate().translationY(0f)
                .setDuration(260L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun showAudioClipVolume(clip: AudioClip) {
        volumePreviewPlayer?.release()
        volumePreviewPlayer = null
        volumePreviewGain = null
        val dialog = android.app.Dialog(this)
        val valueLabel = TextView(this).apply {
            text = "Volume  ${(clip.volume * 100f).toInt()}%"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        val seek = SeekBar(this).apply {
            max = 200
            progress = (clip.volume.coerceIn(0f, 2f) * 100f).toInt()
        }
        val playButton = TextView(this).apply {
            text = "▶  Putar audio"
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(42, 45, 48)); cornerRadius = dp(8).toFloat()
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(Color.rgb(25, 27, 29))
            addView(valueLabel, LinearLayout.LayoutParams(-1, dp(24)))
            addView(seek, LinearLayout.LayoutParams(-1, dp(42)))
            addView(playButton, LinearLayout.LayoutParams(-1, dp(38)))
        }
        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(94) }
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.12f)
        }
        fun applyVolume(progress: Int) {
            clip.volume = (progress / 100f).coerceIn(0f, 2f)
            valueLabel.text = "Volume  ${(clip.volume * 100f).toInt()}%"
            audioGainProcessors[clip.id]?.gain = clip.volume
            volumePreviewGain?.gain = clip.volume
            audioPlayers[clip.id]?.volume = 1f
            saveCurrentProject()
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) applyVolume(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        playButton.setOnClickListener {
            val active = volumePreviewPlayer
            if (active?.isPlaying == true) {
                active.pause()
                playButton.text = "▶  Putar audio"
            } else {
                if (volumePreviewPlayer == null) {
                    val gain = GainAudioProcessor().also { it.gain = clip.volume }
                    volumePreviewGain = gain
                    val factory = createGainRenderersFactory(gain)
                    volumePreviewPlayer = ExoPlayer.Builder(this, factory).build().apply {
                        setMediaItem(
                            MediaItem.Builder().setUri(Uri.parse(clip.filePath))
                                .setClippingConfiguration(
                                    MediaItem.ClippingConfiguration.Builder()
                                        .setStartPositionMs(clip.sourceStartMs.coerceAtLeast(0L))
                                        .setEndPositionMs((clip.sourceStartMs +
                                            (clip.durationMs * clip.speed.coerceIn(0.25f, 4f)).toLong())
                                            .coerceAtLeast(clip.sourceStartMs + 1L))
                                        .build()
                                ).build()
                        )
                        playbackParameters = PlaybackParameters(clip.speed.coerceIn(0.25f, 3.25f))
                        prepare()
                        playWhenReady = true
                    }
                } else {
                    volumePreviewPlayer?.play()
                }
                playButton.text = "Ⅱ  Jeda audio"
            }
        }
        dialog.setOnDismissListener {
            volumePreviewPlayer?.release()
            volumePreviewPlayer = null
            volumePreviewGain = null
            saveCurrentProject()
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(94) }
        }
    }

    private fun showAudioClipSpeed(clip: AudioClip) {
        val accent = green
        val panelBackground = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.rgb(20, 22, 23))
            setStroke(dp(1), Color.rgb(58, 62, 63))
            cornerRadius = dp(12).toFloat()
        }
        val label = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val durationLabel = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            textSize = 13f
        }
        // Pertahankan rentang sumber yang sedang dipakai agar trim dan waveform tetap utuh.
        val oldSpeed = clip.speed.coerceIn(0.25f, 4f)
        val sourceRangeMs = (clip.durationMs * oldSpeed).toLong()
            .coerceIn(1L, (clip.sourceDurationMs - clip.sourceStartMs).coerceAtLeast(1L))
        fun speedAt(progress: Int): Float =
            Math.pow(2.0, (progress.coerceIn(0, 200) - 100) / 50.0).toFloat()
                .coerceIn(0.25f, 4f)
        fun formatDuration(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L) + 500L) / 1000L
            return String.format(Locale.US, "%02d:%02d", totalSeconds / 60L, totalSeconds % 60L)
        }
        val seek = SeekBar(this).apply {
            max = 200
            progress = (100 + 50.0 * (kotlin.math.ln(oldSpeed.toDouble()) / kotlin.math.ln(2.0)))
                .toInt().coerceIn(0, max)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        fun updateLabels() {
            val speed = speedAt(seek.progress)
            val duration = (sourceRangeMs / speed).toLong().coerceAtLeast(1L)
            label.text = String.format(Locale.US, "%.2fx", speed)
            durationLabel.text = "Durasi klip  " + formatDuration(duration)
        }
        updateLabels()
        val centerHint = TextView(this).apply {
            text = "0.25x                         1.00x                         4.00x"
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            textSize = 10f
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                updateLabels()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            setBackground(panelBackground)
            addView(label, LinearLayout.LayoutParams(-1, dp(38)))
            addView(durationLabel, LinearLayout.LayoutParams(-1, dp(24)))
            addView(seek, LinearLayout.LayoutParams(-1, dp(48)))
            addView(centerHint, LinearLayout.LayoutParams(-1, dp(20)))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Kecepatan audio")
            .setView(content)
            .setNegativeButton("Reset", null)
            .setPositiveButton("Terapkan", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                seek.progress = 100
                updateLabels()
            }
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val newSpeed = speedAt(seek.progress)
                val newDuration = (sourceRangeMs / newSpeed).toLong().coerceAtLeast(1L)
                val proposedEnd = clip.startTimeMs + newDuration
                val sourceLane = audioClipManager.lanes.firstOrNull { lane ->
                    lane.clips.any { it.id == clip.id }
                } ?: return@setOnClickListener

                pushUndoSnapshot()
                val currentLaneFits = sourceLane.clips.none { other ->
                    other.id != clip.id &&
                        clip.startTimeMs < other.endTimeMs &&
                        proposedEnd > other.startTimeMs
                }
                var targetLane = if (currentLaneFits) sourceLane else {
                    audioClipManager.lanes.firstOrNull { lane ->
                        lane.id != sourceLane.id &&
                            !isTimelineLayerLocked("AUDIO", lane.id) &&
                            lane.clips.none { other ->
                                clip.startTimeMs < other.endTimeMs &&
                                    proposedEnd > other.startTimeMs
                            }
                    }
                }
                if (targetLane == null && !currentLaneFits) {
                    targetLane = AudioLane()
                    audioClipManager.lanes.add(targetLane)
                }

                clip.speed = newSpeed
                clip.durationMs = newDuration
                if (targetLane != null && targetLane.id != sourceLane.id) {
                    sourceLane.clips.removeAll { it.id == clip.id }
                    targetLane.clips.add(clip)
                    audioClipManager.lanes.removeAll { it.clips.isEmpty() }
                }
                audioPlayers.remove(clip.id)?.release()
                volumePreviewPlayer?.release()
                volumePreviewPlayer = null
                volumePreviewGain = null
                timeline.setDuration(projectDurationMs(), timelineController.positionMs.coerceAtMost(projectDurationMs()))
                refreshAudioTracks()
                selectAudioClip(clip.id)
                syncAudioPlayback()
                saveCurrentProject()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun syncVideoClipProperties() {
        if (!::player.isInitialized || videoClipManager.clips.isEmpty()) return
        val clip = activeVideoClip() ?: return
        videoGainProcessor?.gain = (clip.volume * mainVideoMasterVolume).coerceIn(0f, 4f)
        player.volume = if (muteAudio) 0f else 1f
        if (::playerView.isInitialized) {
            playerView.alpha = clip.opacity.coerceIn(0f, 1f)
        }
        val speed = clip.speed.coerceIn(0.25f, 4f)
        if (kotlin.math.abs(player.playbackParameters.speed - speed) > 0.01f) {
            player.playbackParameters = PlaybackParameters(speed)
        }
        // Jangan menimpa pilihan pengguna dengan klip yang sedang berada di playhead.
    }

    private fun showVideoClipVolume(clip: VideoClip) {
        val dialog = android.app.Dialog(this)
        val panelBackground = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.rgb(20, 22, 23))
            setStroke(dp(1), Color.rgb(58, 62, 63))
            cornerRadius = dp(12).toFloat()
        }
        fun volumeLabel(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            typeface = Typeface.DEFAULT_BOLD
        }
        fun volumeSlider(progress: Int) = SeekBar(this).apply {
            max = 200
            this.progress = progress.coerceIn(0, 200)
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(70, 70, 70))
        }
        val clipLabel = volumeLabel("Volume clip  ${(clip.volume * 100f).toInt()}%")
        val clipSeek = volumeSlider((clip.volume.coerceIn(0f, 2f) * 100f).toInt())
        val masterLabel = volumeLabel("Semua clip utama  ${(mainVideoMasterVolume * 100f).toInt()}%")
        val masterSeek = volumeSlider((mainVideoMasterVolume.coerceIn(0f, 2f) * 100f).toInt())
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            background = panelBackground
            addView(clipLabel, LinearLayout.LayoutParams(-1, dp(24)))
            addView(clipSeek, LinearLayout.LayoutParams(-1, dp(38)))
            addView(View(this@MainActivity).apply {
                setBackgroundColor(Color.rgb(58, 62, 63))
            }, LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(4); bottomMargin = dp(7)
            })
            addView(masterLabel, LinearLayout.LayoutParams(-1, dp(24)))
            addView(masterSeek, LinearLayout.LayoutParams(-1, dp(38)))
        }
        fun applyClipVolume(progress: Int) {
            clip.volume = (progress / 100f).coerceIn(0f, 2f)
            clipLabel.text = "Volume clip  ${(clip.volume * 100f).toInt()}%"
            if (activeVideoClip()?.id == clip.id) {
                videoGainProcessor?.gain = (clip.volume * mainVideoMasterVolume).coerceIn(0f, 4f)
                player.volume = if (muteAudio) 0f else 1f
            }
            saveCurrentProject()
        }
        fun applyMasterVolume(progress: Int) {
            mainVideoMasterVolume = (progress / 100f).coerceIn(0f, 2f)
            masterLabel.text = "Semua clip utama  ${(mainVideoMasterVolume * 100f).toInt()}%"
            activeVideoClip()?.let { active ->
                videoGainProcessor?.gain = (active.volume * mainVideoMasterVolume).coerceIn(0f, 4f)
            }
            saveCurrentProject()
        }
        clipSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) applyClipVolume(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        masterSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) applyMasterVolume(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        dialog.setContentView(content)
        dialog.setOnDismissListener { saveCurrentProject() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -2)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(94) }
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.12f)
        }
    }

    private fun showVideoClipSpeed(clip: VideoClip) {
        val accent = 0xFFE5674E.toInt()
        val panelBackground = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.rgb(15, 15, 15))
            setStroke(dp(1), Color.rgb(55, 55, 55))
            cornerRadius = dp(12).toFloat()
        }
        val label = TextView(this).apply {
            text = String.format(Locale.US, "%.2fx", clip.speed)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val seek = SeekBar(this).apply {
            max = 375 // 0.25x hingga 4.00x, dengan ketelitian 0.01x
            progress = ((clip.speed.coerceIn(0.25f, 4f) - 0.25f) * 100f).toInt().coerceIn(0, max)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        fun updateSpeedLabel() {
            label.text = String.format(Locale.US, "%.2fx", 0.25f + seek.progress / 100f)
        }
        val presets = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        presets.forEach { speed ->
            val button = TextView(this).apply {
                text = if (speed == 1f) "1x" else String.format(Locale.US, "%.2gx", speed)
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(if (kotlin.math.abs(clip.speed - speed) < 0.01f) accent else Color.LTGRAY)
                setPadding(dp(5), dp(8), dp(5), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(29, 29, 29))
                    setStroke(dp(1), if (kotlin.math.abs(clip.speed - speed) < 0.01f) accent else Color.rgb(65, 65, 65))
                    cornerRadius = dp(5).toFloat()
                }
                setOnClickListener {
                    seek.progress = ((speed - 0.25f) * 100f).toInt().coerceIn(0, seek.max)
                    updateSpeedLabel()
                }
            }
            presetRow.addView(button, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                updateSpeedLabel()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            setBackground(panelBackground)
            addView(label, LinearLayout.LayoutParams(-1, dp(42)))
            addView(seek, LinearLayout.LayoutParams(-1, dp(48)))
            addView(presetRow, LinearLayout.LayoutParams(-1, dp(42)))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Kecepatan klip")
            .setView(content)
            .setNegativeButton("Reset", null)
            .setPositiveButton("Terapkan", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            )
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                seek.progress = 75 // 1.00x
                updateSpeedLabel()
            }
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val oldSpeed = clip.speed.coerceIn(0.25f, 4f)
                val oldDuration = clip.timelineDurationMs
                val oldStart = clip.timelineStartMs
                val oldPosition = currentTimelinePosition()
                val sourceOffset = ((oldPosition - oldStart).coerceAtLeast(0L) * oldSpeed)
                    .toLong().coerceAtMost(clip.durationMs)
                pushUndoSnapshot()
                clip.speed = (0.25f + seek.progress / 100f).coerceIn(0.25f, 4f)
                videoClipManager.recalculateTimeline()
                val newPosition = when {
                    oldPosition < oldStart -> oldPosition
                    oldPosition <= oldStart + oldDuration ->
                        clip.timelineStartMs + (sourceOffset / clip.speed).toLong()
                    else -> oldPosition + clip.timelineDurationMs - oldDuration
                }.coerceIn(0L, projectDurationMs())
                timeline.setDuration(projectDurationMs(), newPosition)
                refreshEditedPreview(newPosition)
                syncVideoClipProperties()
                saveCurrentProject()
                dialog.dismiss()
            }
        }
        dialog.show()
    }




    private fun showVideoClipOpacity(clip: VideoClip) {
        // Tampilkan klip yang sedang diatur agar perubahan langsung terlihat di preview.
        seekTimelinePosition(clip.timelineStartMs)
        updateTime()
        val originalOpacity = clip.opacity
        var opacitySnapshotSaved = false
        val seek = SeekBar(this).apply {
            max = 100
            progress = (clip.opacity * 100f).toInt().coerceIn(0, 100)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                clip.opacity = value / 100f
                playerView.videoSurfaceView?.alpha = clip.opacity
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {
                if (!opacitySnapshotSaved) {
                    pushUndoSnapshot()
                    opacitySnapshotSaved = true
                }
            }
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Opasitas klip")
            .setMessage("Geser untuk melihat perubahan transparansi secara langsung.")
            .setView(seek)
            .setNegativeButton("Batal") { _, _ ->
                clip.opacity = originalOpacity
                playerView.videoSurfaceView?.alpha = originalOpacity
            }
            .setPositiveButton("Terapkan") { _, _ ->
                clip.opacity = seek.progress / 100f
                playerView.videoSurfaceView?.alpha = clip.opacity
                saveCurrentProject()
                playerView.invalidate()
            }
            .setOnCancelListener {
                clip.opacity = originalOpacity
                playerView.videoSurfaceView?.alpha = originalOpacity
            }
            .show()
    }

    private fun normalizeAllAudioClips() {
        val clips = audioClipManager.clips.toList()
        if (clips.isEmpty()) {
            showMessage("Belum ada clip audio untuk dinormalisasi.")
            return
        }
        val prefs = getSharedPreferences("AUDIO_NORMALIZATION", MODE_PRIVATE)
        val projectSettingsKey = currentProject?.id?.toString() ?: "default"
        val targetKey = "targetRms_$projectSettingsKey"
        val peakKey = "peakCeiling_$projectSettingsKey"
        val gainKey = "maxGain_$projectSettingsKey"
        val presetKey = "preset_$projectSettingsKey"
        val presets = listOf("Lembut", "Sedang", "Kuat", "Kustom")
        val values = arrayOf(
            AudioLoudnessAnalyzer.Settings(0.11, 0.85, 2.0),
            AudioLoudnessAnalyzer.Settings(0.14, 0.89, 3.0),
            AudioLoudnessAnalyzer.Settings(0.18, 0.94, 4.5),
            AudioLoudnessAnalyzer.Settings(
                prefs.getFloat(targetKey, 0.14f).toDouble(),
                prefs.getFloat(peakKey, 0.89f).toDouble(),
                prefs.getFloat(gainKey, 3f).toDouble()
            )
        )
        val savedPreset = prefs.getInt(presetKey, 1).coerceIn(0, 3)
        val panelBackground = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.rgb(17, 17, 17))
            setStroke(dp(1), Color.rgb(55, 55, 55))
            cornerRadius = dp(16).toFloat()
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            background = panelBackground
        }
        root.addView(TextView(this).apply {
            text = "NORMALISASI AUDIO"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(4))
        })
        root.addView(TextView(this).apply {
            text = "Atur karakter dan batas penguatan volume"
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(12))
        })
        val presetGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
        }
        val radios = presets.mapIndexed { index, label ->
            android.widget.RadioButton(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
                id = View.generateViewId()
                isChecked = index == savedPreset
                presetGroup.addView(this, android.widget.RadioGroup.LayoutParams(-1, dp(38)))
            }
        }
        val targetLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD }
        val peakLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD }
        val gainLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD }
        fun styledSeekBar(maximum: Int) = SeekBar(this).apply {
            max = maximum
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            thumbTintList = android.content.res.ColorStateList.valueOf(green)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(70, 70, 70))
        }
        val targetSeek = styledSeekBar(250).apply {
            progress = ((values[savedPreset].targetRms - 0.05) / 0.25 * 250).toInt().coerceIn(0, 250)
        }
        val peakSeek = styledSeekBar(140).apply {
            progress = ((values[savedPreset].peakCeiling - 0.70) / 0.28 * 140).toInt().coerceIn(0, 140)
        }
        val gainSeek = styledSeekBar(40).apply {
            progress = ((values[savedPreset].maxGain - 1.0) / 4.0 * 40).toInt().coerceIn(0, 40)
        }
        fun currentSettings() = AudioLoudnessAnalyzer.Settings(
            0.05 + targetSeek.progress / 1000.0,
            0.70 + peakSeek.progress * 0.002,
            1.0 + gainSeek.progress * 0.1
        ).safe()
        fun updateLabels() {
            val s = currentSettings()
            targetLabel.text = "TARGET RMS       %.3f".format(java.util.Locale.US, s.targetRms)
            peakLabel.text = "PEAK CEILING     %.2f".format(java.util.Locale.US, s.peakCeiling)
            gainLabel.text = "MAXIMUM GAIN     %.1fx".format(java.util.Locale.US, s.maxGain)
        }
        fun addParameter(label: TextView, seek: SeekBar) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(5))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(29, 29, 29))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(9).toFloat()
                }
                addView(label, LinearLayout.LayoutParams(-1, dp(22)))
                addView(seek, LinearLayout.LayoutParams(-1, dp(38)))
            }
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(7)
            })
        }
        root.addView(TextView(this).apply {
            text = "PRESET NORMALISASI"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(green)
            setPadding(0, 0, 0, dp(3))
        })
        root.addView(presetGroup)
        addParameter(targetLabel, targetSeek)
        addParameter(peakLabel, peakSeek)
        addParameter(gainLabel, gainSeek)
        fun setSliders(s: AudioLoudnessAnalyzer.Settings) {
            targetSeek.progress = ((s.targetRms - 0.05) * 1000).toInt().coerceIn(0, 250)
            peakSeek.progress = ((s.peakCeiling - 0.70) / 0.002).toInt().coerceIn(0, 140)
            gainSeek.progress = ((s.maxGain - 1.0) * 10).toInt().coerceIn(0, 40)
            updateLabels()
        }
        setSliders(values[savedPreset])
        var activePreset = savedPreset
        presetGroup.setOnCheckedChangeListener { _, checkedId ->
            activePreset = radios.indexOfFirst { it.id == checkedId }.coerceAtLeast(0)
            if (activePreset < 3) setSliders(values[activePreset])
        }
        val customListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    activePreset = 3
                    radios[3].isChecked = true
                }
                updateLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        targetSeek.setOnSeekBarChangeListener(customListener)
        peakSeek.setOnSeekBarChangeListener(customListener)
        gainSeek.setOnSeekBarChangeListener(customListener)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(root)
            .setNegativeButton("Batal", null)
            .setNeutralButton("Reset Normalisasi") { _, _ ->
                pushUndoSnapshot()
                audioClipManager.clips.forEach { clip ->
                    clip.normalizationGain = 1f
                    audioGainProcessors[clip.id]?.gain = clip.volume.coerceIn(0f, 3f)
                }
                saveCurrentProject(); syncAudioPlayback()
                Toast.makeText(this, "Normalisasi semua clip audio direset.", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Terapkan", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.90f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.LTGRAY)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setTextColor(0xFFE5674E.toInt())
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.apply {
                setTextColor(green)
                setOnClickListener {
                    val settings = currentSettings()
                    prefs.edit()
                        .putInt(presetKey, activePreset)
                        .putFloat(targetKey, settings.targetRms.toFloat())
                        .putFloat(peakKey, settings.peakCeiling.toFloat())
                        .putFloat(gainKey, settings.maxGain.toFloat()).apply()
                    val button = toolsContainer.findViewWithTag<View>("tool:Normalisasi")
                    button?.isEnabled = false; button?.alpha = 0.55f
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "Menganalisis ${clips.size} clip audio…", Toast.LENGTH_SHORT).show()
                    audioLibraryExecutor.execute {
                        val results = clips.map { clip -> clip.id to AudioLoudnessAnalyzer.analyze(this@MainActivity, clip, settings) }
                        runOnUiThread {
                            val stillPresent = audioClipManager.clips.associateBy { it.id }
                            val applicable = results.filter { (id, gain) -> gain != null && stillPresent.containsKey(id) }
                            if (applicable.isNotEmpty()) pushUndoSnapshot()
                            var applied = 0
                            applicable.forEach { (id, gain) ->
                                val clip = stillPresent[id] ?: return@forEach
                                clip.normalizationGain = gain!!.coerceIn(0.25f, 5f)
                                audioGainProcessors[id]?.gain = (clip.volume * clip.normalizationGain).coerceIn(0f, 5f)
                                applied++
                            }
                            button?.isEnabled = true; button?.alpha = 1f
                            if (applied > 0) {
                                saveCurrentProject(); syncAudioPlayback()
                                Toast.makeText(this@MainActivity, "$applied clip audio berhasil dinormalisasi.", Toast.LENGTH_LONG).show()
                            } else Toast.makeText(this@MainActivity, "Audio tidak dapat dianalisis. Periksa file sumbernya.", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun syncAudioPlayback() {
        if (!::player.isInitialized) return

        // Siapkan decoder sebelum playhead tiba. Pemanasan hanya aktif ketika
        // timeline benar-benar diputar dan hanya untuk clip dalam 5 detik ke depan.
        val timelinePosition = currentTimelinePosition()
        val videoIsPlaying = player.isPlaying
        val preRollWindowMs = 5_000L

        audioClipManager.clips.forEach { clip ->
            val clipDistanceMs = clip.startTimeMs - timelinePosition
            val isInsideClip = timelinePosition >= clip.startTimeMs &&
                timelinePosition < clip.endTimeMs
            val shouldPrepare = videoIsPlaying &&
                (isInsideClip || clipDistanceMs in 0L..preRollWindowMs)

            var instance = audioPlayers[clip.id]
            if (!shouldPrepare) {
                instance?.let { prepared ->
                    prepared.volume = 0f
                    if (prepared.playWhenReady || prepared.isPlaying) prepared.pause()
                }
                return@forEach
            }

            val gainProcessor = audioGainProcessors[clip.id]
                ?: GainAudioProcessor().also { audioGainProcessors[clip.id] = it }
            gainProcessor.gain = (clip.volume * clip.normalizationGain).coerceIn(0f, 5f)

            if (instance == null) {
                val factory = createGainRenderersFactory(gainProcessor)
                instance = ExoPlayer.Builder(this, factory).build().also { created ->
                    created.setAudioAttributes(
                        androidx.media3.common.AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                            .build(),
                        false
                    )
                    created.volume = 0f
                    val audioItem = MediaItem.Builder()
                        .setUri(Uri.parse(clip.filePath))
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(clip.sourceStartMs.coerceAtLeast(0L))
                                .setEndPositionMs((clip.sourceStartMs +
                                    (clip.durationMs * clip.speed.coerceIn(0.25f, 4f)).toLong())
                                    .coerceAtLeast(clip.sourceStartMs + 1L))
                                .build()
                        )
                        .build()
                    created.setMediaItem(audioItem)
                    // Prepare tanpa suara; output baru dibuka saat clip aktif.
                    created.playWhenReady = false
                    audioPlayers[clip.id] = created
                    created.prepare()
                }
            }

            val clipTimelinePosition = (timelinePosition - clip.startTimeMs).coerceAtLeast(0L)
            instance.playbackParameters = PlaybackParameters(clip.speed.coerceIn(0.25f, 3.25f))

            if (!isInsideClip) {
                instance.volume = 0f
                if (instance.playWhenReady || instance.isPlaying) instance.pause()
                return@forEach
            }

            val desiredPosition = (clipTimelinePosition * clip.speed).toLong().coerceAtLeast(0L)
            instance.volume = AudioFadeEnvelope.gain(
                clipTimelinePosition, clip.durationMs, clip.fadeInMs, clip.fadeOutMs
            )

            // playWhenReady boleh aktif saat BUFFERING: ExoPlayer mulai otomatis
            // segera setelah READY, tanpa menunggu siklus polling selanjutnya.
            if (instance.playbackState == Player.STATE_ENDED || !instance.playWhenReady) {
                instance.seekTo(desiredPosition)
                instance.playWhenReady = true
            } else if (instance.playbackState == Player.STATE_READY &&
                kotlin.math.abs(instance.currentPosition - desiredPosition) > 350L
            ) {
                instance.seekTo(desiredPosition)
            }
        }

        val activeIds = audioClipManager.clips.map { it.id }.toSet()
        val removedIds = audioPlayers.keys.filter { it !in activeIds }
        removedIds.forEach { id ->
            audioPlayers.remove(id)?.release()
            audioGainProcessors.remove(id)
        }
    }

    private fun createToolItem(
        icon: String,
        label: String
    ): LinearLayout {

        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }

        val iconView: View = if (label == "Volume" || ((label == "Sesuaikan" || label == "Custom Filter") && videoSelected)) {
            ImageView(this).apply {
                setImageResource(
                    if (label == "Volume") R.drawable.ic_volume_speaker
                    else R.drawable.ic_adjust_palette
                )
                imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(dp(5), dp(4), dp(5), dp(4))
            }
        } else {
            TextView(this).apply {
                text = icon
                textSize = if (label == "POSISI") 22f else 27f
                typeface = if (label == "POSISI") Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
        }

        val labelView = TextView(this).apply {
            text = label
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            maxLines = 2
        }

        item.addView(
            iconView,
            LinearLayout.LayoutParams(-1, dp(42))
        )

        item.addView(
            labelView,
            LinearLayout.LayoutParams(-1, dp(30))
        )

        return item
    }

    // =====================================
    // SAVE CURRENT PROJECT
    // =====================================

    private fun pushUndoSnapshot() {
        undoStack.addLast(
            Triple(
                TimelineStateCodec.encodeVideo(videoClipManager),
                TimelineStateCodec.encodeAudio(audioClipManager),
                encodeTextAndEffects()
            )
        )
        while (undoStack.size > 25) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun restoreTimelineSnapshot(snapshot: Triple<String, String, String>) {
        // Undo/redo effect-only tidak boleh mengganti playlist video atau
        // menyiapkan ulang decoder. Bandingkan state video/audio sebelum restore.
        val previousVideoState = TimelineStateCodec.encodeVideo(videoClipManager)
        val previousAudioState = TimelineStateCodec.encodeAudio(audioClipManager)
        TimelineStateCodec.restoreVideo(snapshot.first, videoClipManager)
        TimelineStateCodec.restoreAudio(snapshot.second, audioClipManager)
        restoreTextAndEffects(snapshot.third)
        val videoChanged = previousVideoState != snapshot.first
        val audioChanged = previousAudioState != snapshot.second

        selectedVideoClipId = videoClipManager.clips.firstOrNull()?.id
        selectedAudioClipId = null
        videoSelected = false
        refreshAudioTracks()
        refreshTextTracks()
        refreshEffectTracks()
        refreshOverlayVideoTracks()

        val safePosition = timelineController.positionMs.coerceIn(0L, projectDurationMs())
        timelineController.setDuration(projectDurationMs())
        timelineController.setPosition(safePosition)
        if (::timeline.isInitialized) {
            timeline.selectClip(selectedVideoClipId)
            // setDuration mempertahankan tingkat zoom yang sedang dipakai.
            timeline.setDuration(projectDurationMs(), safePosition)
        }

        if (videoChanged) {
            refreshEditedPreview(safePosition)
        } else {
            // Filter/text/overlay/audio tidak mengubah sumber video utama.
            // Hindari setMediaItems()+prepare() yang sebelumnya membuat preview
            // berhenti sementara setiap kali undo/redo perubahan layer.
            if (audioChanged) syncAudioPlayback()
            updateTime()
        }
        saveCurrentProject()
        updateToolMenu()
    }

    private fun undoTimelineEdit() {
        if (undoStack.isEmpty()) {
            showMessage("Belum ada perubahan yang bisa dibatalkan.")
            return
        }
        redoStack.addLast(
            Triple(
                TimelineStateCodec.encodeVideo(videoClipManager),
                TimelineStateCodec.encodeAudio(audioClipManager),
                encodeTextAndEffects()
            )
        )
        restoreTimelineSnapshot(undoStack.removeLast())
    }

    private fun redoTimelineEdit() {
        if (redoStack.isEmpty()) {
            showMessage("Belum ada perubahan yang bisa diulang.")
            return
        }
        undoStack.addLast(
            Triple(
                TimelineStateCodec.encodeVideo(videoClipManager),
                TimelineStateCodec.encodeAudio(audioClipManager),
                encodeTextAndEffects()
            )
        )
        restoreTimelineSnapshot(redoStack.removeLast())
    }

    private fun saveCurrentProject() {

        currentProject?.let {

            it.position = if (::timelineController.isInitialized) {
                timelineController.positionMs
            } else {
                player.currentPosition
            }
            it.muted = muteAudio

            prefs.edit()
                .putFloat("main_video_volume_${it.id}", mainVideoMasterVolume.coerceIn(0f, 2f))
                .putString(
                    "video_timeline_${it.id}",
                    TimelineStateCodec.encodeVideo(videoClipManager)
                )
                .putString(
                    "audio_timeline_${it.id}",
                    TimelineStateCodec.encodeAudio(audioClipManager)
                )
                .putString("text_timeline_${it.id}", encodeTextClips())
                .putString("effect_timeline_${it.id}", encodeEffectClips())
                .putString("overlay_video_timeline_${it.id}", OverlayVideoCodec.encode(overlayVideoClips))
                .putString("visual_layer_order_${it.id}", visualLayerOrder.joinToString(","))
                .putString("timeline_layer_locks_${it.id}", lockedTimelineLayers.joinToString(","))
                .apply()
        }

        saveProjects()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (editorOpen) {
            saveCurrentProject()
            player.pause()
            showHome()
        } else {
            super.onBackPressed()
        }
    }

    override fun onPause() {
        activityIsResumed = false
        scrubRendererBridge?.setActivityResumed(false)
        pauseAutomaticScrubProxy("app-background")
        glTransitionPreviewSession?.suspend()
        glTransitionPreviewView?.onPause()
        setGlTransitionPreviewVisibility(false)
        recordPlaybackDiagnostic("APP_ON_PAUSE isPlaying=${player.isPlaying} state=${player.playbackState} position=${player.currentPosition}ms")
        overlayPreviewSessions.values.forEach { it.player.pause() }
        saveCurrentProject()

        super.onPause()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            // Interaksi timeline tidak menghentikan pembuatan proxy. Jika chunk
            // selesai ketika gesture berlangsung, requestScrubSeek akan
            // mengaktifkan decoder proxy secara langsung.
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (proxyGenerationIsAutomatic || proxyAutoPaused) {
                    scheduleAutomaticScrubProxyResume("user-idle")
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        activityIsResumed = true
        scrubRendererBridge?.setActivityResumed(true)
        if (proxyGenerationIsAutomatic || proxyAutoPaused) {
            scheduleAutomaticScrubProxyResume("app-resume")
        }
        glTransitionPreviewView?.onResume()
        if (::player.isInitialized) {
            recordPlaybackDiagnostic("APP_ON_RESUME isPlaying=${player.isPlaying} state=${player.playbackState} position=${player.currentPosition}ms")
        }
    }

    // =====================================
    // TIME
    // =====================================

    private fun updateTime() {

        if (!::timeLabel.isInitialized) return

        // Layer dapat diperpanjang setelah durasi video utama ditetapkan.
        // Sinkronkan batas controller sebelum membaca/menampilkan posisi playhead.
        timelineController.setDuration(projectDurationMs())
        // Ketika player utama sedang playback, clock playback harus selalu menjadi
        // sumber posisi. Flag drag/trim yang tertinggal tidak boleh membekukan playhead.
        // STATE_ENDED dapat mempertahankan playWhenReady=true. Setelah akhir,
        // jangan biarkan clock playback terus memusatkan playhead dan melawan gesture pan.
        val playbackActive = player.isPlaying ||
            (player.playWhenReady && player.playbackState != Player.STATE_ENDED)
        val position = if (playbackActive) {
            currentTimelinePosition().coerceIn(0L, projectDurationMs())
        } else if (frameStepPreviewActive) {
            // Jangan membaca currentTimelinePosition() dari player utama:
            // player sengaja pause dan masih berada di frame sebelum frame-step.
            frameStepPositionMs.coerceIn(0L, projectDurationMs())
        } else if (timelineController.shouldHoldPlayheadForLayerDrag()) {
            timelineController.positionMs.coerceIn(0L, projectDurationMs())
        } else if (isRefreshingEditedPreview || dedicatedScrubProxyActive) {
            // Saat paused, playhead mengikuti posisi proxy, bukan player utama.
            timelineController.positionMs.coerceIn(0L, projectDurationMs())
        } else if (isTimelineScrubbing) {
            pendingScrubPositionMs.coerceIn(0L, projectDurationMs())
        } else {
            currentTimelinePosition().coerceIn(0L, projectDurationMs())
        }
        val duration = projectDurationMs().coerceAtLeast(
            if (videoClipManager.clips.isEmpty()) player.duration.coerceAtLeast(0L) else 0L
        )

        timeLabel.text =
            "${format(position)} / ${format(duration)}"

        if (::timeline.isInitialized) {
            if (frameStepPreviewActive) {
                // Jangan lewat updatePositionFromPlayer(): callback itu membaca clock player lama
                // dan dapat memusatkan playhead kembali ke frame sebelum frame-step.
                timelineController.setPosition(position)
                timeline.invalidate()
            } else if (playbackActive) {
                // Playback mengambil alih penuh dari gesture/trim sebelumnya.
                timeline.updatePositionFromPlayback(position)
            } else {
                timeline.updatePositionFromPlayer(position)
            }
            updateTimelineLayerLockPositions()
        }
        // Audio track memakai controller waktu yang sama; gambar ulang setiap frame
        // agar klip tetap melekat pada waktunya saat playhead bergerak.
        audioTrackViews.values.forEach { it.postInvalidateOnAnimation() }
        invalidateTextTrackViews()
        // Effect clips juga harus mengikuti playhead pada setiap frame playback.
        invalidateEffectTrackViews()
        overlayVideoTracksContainer.postInvalidateOnAnimation()
        // Sinkronkan transformasi dan gambar utama dengan klip di bawah playhead.
        applyPreviewTransform()
        syncMainTimelineImagePreview(position)
        updateDreamyPreviewOverlay()
        syncOverlayVideoPreview()
        updateTextPreview(force = false)

        currentProject?.position = position
    }

    // =====================================
    // EXPORT
    // =====================================


    /**
     * Membaca karakteristik sumber asli, bukan karakteristik clip hasil trim/split.
     * Dua file berbeda tetap satu kelompok jika FPS dan resolusinya sama.
     */
    private fun inspectExportSource(uriString: String): ExportSourceProfile? {
        val uri = Uri.parse(uriString)
        var width = 0
        var height = 0
        var frameRate = 0f
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(this, uri, null)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                if (format.containsKey(MediaFormat.KEY_WIDTH)) width = format.getInteger(MediaFormat.KEY_WIDTH)
                if (format.containsKey(MediaFormat.KEY_HEIGHT)) height = format.getInteger(MediaFormat.KEY_HEIGHT)
                if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    frameRate = format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                }
                break
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }

        if (width <= 0 || height <= 0 || frameRate <= 0f) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this, uri)
                if (width <= 0) width = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                )?.toIntOrNull() ?: 0
                if (height <= 0) height = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                )?.toIntOrNull() ?: 0
                if (frameRate <= 0f) frameRate = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE
                )?.toFloatOrNull() ?: 0f
            } catch (_: Exception) {
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }
        if (width <= 0 || height <= 0) return null

        // MediaExtractor melaporkan dimensi encoded mentah. Video portrait dari
        // banyak kamera disimpan sebagai landscape + metadata rotasi 90/270 derajat.
        // Normalisasikan dimensi ke orientasi tampilan agar opsi "Sumber Video"
        // tidak keliru menawarkan resolusi landscape untuk video portrait.
        var rotationDegrees = 0
        val orientationRetriever = MediaMetadataRetriever()
        try {
            orientationRetriever.setDataSource(this, uri)
            rotationDegrees = orientationRetriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
        } catch (_: Exception) {
        } finally {
            try { orientationRetriever.release() } catch (_: Exception) {}
        }
        if (rotationDegrees % 180 != 0) {
            val rawWidth = width
            width = height
            height = rawWidth
        }

        return ExportSourceProfile(uriString, width, height, frameRate)
    }

    private fun analyzeExportSources(onComplete: (List<ExportSourceProfile>) -> Unit) {
        // Pilihan "Sumber Video" dan analisis resolusi/FPS hanya berasal
        // dari klip utama. Overlay tidak boleh menentukan resolusi export.
        val sourceUris = videoClipManager.clips.filterNot { it.isImage }.map { it.sourceUri }.distinct()
        Thread {
            val profiles = sourceUris.mapNotNull { inspectExportSource(it) }.toMutableList()
            // Project yang seluruhnya berisi gambar tetap dapat diekspor.
            // Dimensi gambar menjadi rasio sumber, sementara FPS mengikuti pilihan export.
            if (profiles.isEmpty()) {
                val imageUri = videoClipManager.clips.firstOrNull { it.isImage }?.sourceUri
                if (imageUri != null) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    try {
                        contentResolver.openInputStream(Uri.parse(imageUri))?.use { input ->
                            BitmapFactory.decodeStream(input, null, bounds)
                        }
                    } catch (_: Exception) {}
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        profiles.add(ExportSourceProfile(imageUri, bounds.outWidth, bounds.outHeight, 0f))
                    }
                }
            }
            // Proyek tanpa video utama tetap dapat diekspor sebagai kanvas hitam.
            // Ukuran preview dipakai sebagai rasio awal; pilihan resolusi/FPS tetap
            // disediakan seperti ekspor biasa.
            if (profiles.isEmpty() && videoClipManager.clips.isEmpty()) {
                val canvasWidth = previewFrameContainer.width.takeIf { it > 0 } ?: 1080
                val canvasHeight = previewFrameContainer.height.takeIf { it > 0 } ?: 1920
                profiles.add(
                    ExportSourceProfile("black-background", canvasWidth, canvasHeight, 0f)
                )
            }
            runOnUiThread { onComplete(profiles) }
        }.start()
    }

    private fun showExportSourceAnalysis(profiles: List<ExportSourceProfile>) {
        if (profiles.isEmpty()) {
            showMessage("Tidak dapat membaca informasi FPS dan resolusi video sumber.")
            return
        }

        // Siapkan data pilihan terlebih dahulu; pembuatan komponen UI dilakukan
        // bertahap setelah dialog tampil agar tombol EXPORT tidak terasa macet.
        val sourceFps = profiles.map { it.frameRate }.filter { it > 0f }.sorted()
        val fpsOptions = mutableListOf<Float>()
        listOf(30f, 60f).forEach { fpsOptions.add(it) }
        sourceFps.forEach { fps ->
            if (fpsOptions.none { kotlin.math.abs(it - fps) < 0.5f }) fpsOptions.add(fps)
        }

        data class ResolutionChoice(
            val width: Int,
            val height: Int,
            val label: String,
            val sourceVideo: Boolean = false,
            val sourceRatio: Boolean = false
        )

        val ratio = selectedPreviewRatio.split(":").let { parts ->
            if (parts.size == 2) {
                (parts[0].toFloatOrNull() ?: 0f) /
                    (parts[1].toFloatOrNull() ?: 1f)
            } else 0f
        }.takeIf { it > 0f } ?: profiles.first().width.toFloat() /
            profiles.first().height.toFloat().coerceAtLeast(1f)

        fun even(value: Float): Int =
            ((value.toInt() / 2) * 2).coerceAtLeast(2)

        fun dimensionsForHeight(height: Int): Pair<Int, Int> {
            val width = even(height * ratio)
            return width to height
        }

        val resolutionOptions = mutableListOf<ResolutionChoice>()
        listOf(1080, 720).forEach { height ->
            val (width, actualHeight) = dimensionsForHeight(height)
            resolutionOptions.add(
                ResolutionChoice(width, actualHeight, "${height}p • ${width}×${actualHeight}")
            )
        }

        if (videoClipManager.clips.isNotEmpty()) {
            profiles.distinctBy { it.width to it.height }
                .sortedWith(compareBy<ExportSourceProfile> { it.width * it.height }
                    .thenBy { it.width })
                .forEach { profile ->
                    resolutionOptions.add(
                        ResolutionChoice(
                            profile.width,
                            profile.height,
                            "Sumber Video • ${profile.resolutionLabel}",
                            sourceVideo = true
                        )
                    )
                }
        }

        val sourceRatioDimensions = profiles.mapNotNull { profile ->
            val sourceAspect = profile.width.toFloat() /
                profile.height.toFloat().coerceAtLeast(1f)
            val width: Int
            val height: Int
            if (ratio >= sourceAspect) {
                width = even(profile.width.toFloat())
                height = even(width / ratio)
            } else {
                height = even(profile.height.toFloat())
                width = even(height * ratio)
            }
            if (width > 0 && height > 0) width to height else null
        }.maxByOrNull { it.first.toLong() * it.second.toLong() }
            ?: (even(profiles.first().height * ratio) to profiles.first().height)

        resolutionOptions.add(
            ResolutionChoice(
                sourceRatioDimensions.first,
                sourceRatioDimensions.second,
                (if (videoClipManager.clips.isEmpty()) "Rasio Kanvas" else "Sumber Rasio") +
                    " • ${sourceRatioDimensions.first}×${sourceRatioDimensions.second}",
                sourceRatio = true
            )
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(Color.BLACK)
        }
        val loading = TextView(this).apply {
            text = "Menyiapkan pilihan export…"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(28), 0, dp(28))
        }
        content.addView(loading, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(content, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        val titleView = TextView(this).apply {
            text = "PENGATURAN EXPORT"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(titleView)
            .setView(scroll)
            .setNegativeButton("BATAL", null)
            .setPositiveButton("EXPORT", null)
            .create()

        val fpsGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val resolutionGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        var selectedFpsId = -1
        var selectedResolutionId = -1
        var optionsReady = false

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(15, 15, 15))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(12).toFloat()
                }
            )
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.90f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.apply {
                setTextColor(green)
                isEnabled = false
                setOnClickListener {
                    if (!optionsReady) return@setOnClickListener
                    val fpsIndex = if (selectedFpsId == -1) -1 else
                        fpsGroup.indexOfChild(fpsGroup.findViewById<View>(selectedFpsId))
                    val resolutionIndex = if (selectedResolutionId == -1) -1 else
                        resolutionGroup.indexOfChild(
                            resolutionGroup.findViewById<View>(selectedResolutionId)
                        )
                    val selectedFps = fpsOptions.getOrNull(fpsIndex)
                    val selectedResolution = resolutionOptions.getOrNull(resolutionIndex)
                    dialog.dismiss()
                    val exportCanvasAspect = selectedResolution?.let {
                        it.width.toFloat() / it.height.toFloat().coerceAtLeast(1f)
                    } ?: if (selectedPreviewRatio.isBlank()) {
                        profiles.first().width.toFloat() /
                            profiles.first().height.toFloat().coerceAtLeast(1f)
                    } else {
                        ratio
                    }
                    startExportVideo(
                        selectedFps,
                        selectedResolution?.width,
                        selectedResolution?.height,
                        exportCanvasAspect
                    )
                }
            }
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                ?.setTextColor(Color.LTGRAY)
        }

        dialog.setCanceledOnTouchOutside(true)
        dialog.show()

        fun addSectionTitle(label: String) {
            content.addView(TextView(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(green)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(12), dp(4), dp(6))
            }, LinearLayout.LayoutParams(-1, dp(34)))
        }

        fun addOption(
            group: RadioGroup,
            label: String,
            enabled: Boolean = true,
            onSelectionChanged: (Int) -> Unit
        ) {
            val radio = RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 14f
                setTextColor(Color.WHITE)
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.38f
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
                setPadding(dp(10), dp(2), dp(10), dp(2))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(29, 29, 29))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(7).toFloat()
                }
            }
            group.addView(radio, RadioGroup.LayoutParams(-1, dp(42)).apply {
                bottomMargin = dp(6)
            })
            radio.setOnClickListener { onSelectionChanged(radio.id) }
        }

        // Maksimal empat baris dibuat per frame. Ini mencegah satu proses
        // inflate/layout panjang menghambat animasi saat panel pertama dibuka.
        loading.visibility = View.GONE
        addSectionTitle("FPS VIDEO")
        content.addView(fpsGroup)
        addSectionTitle("RESOLUSI VIDEO")
        content.addView(resolutionGroup)

        val tasks = mutableListOf<() -> Unit>()
        fpsOptions.forEach { fps ->
            val label = if (kotlin.math.abs(fps - fps.toInt()) < 0.05f) {
                "${fps.toInt()} FPS"
            } else {
                String.format(Locale.US, "%.2f FPS", fps)
            }
            tasks.add {
                addOption(fpsGroup, label) { tappedId ->
                    if (selectedFpsId == tappedId) {
                        fpsGroup.clearCheck()
                        selectedFpsId = -1
                    } else {
                        fpsGroup.check(tappedId)
                        selectedFpsId = tappedId
                    }
                }
            }
        }
        resolutionOptions.forEach { option ->
            tasks.add {
                // Source resolution is always a valid export-canvas choice,
                // even when the preview currently uses a different aspect ratio.
                val optionEnabled = when {
                    option.sourceVideo -> true
                    option.sourceRatio -> selectedPreviewRatio.isNotBlank()
                    else -> true
                }
                addOption(resolutionGroup, option.label, enabled = optionEnabled) { tappedId ->
                    if (selectedResolutionId == tappedId) {
                        resolutionGroup.clearCheck()
                        selectedResolutionId = -1
                    } else {
                        resolutionGroup.check(tappedId)
                        selectedResolutionId = tappedId
                    }
                }
            }
        }

        var taskIndex = 0
        lateinit var addNextBatch: Runnable
        addNextBatch = Runnable {
            if (!dialog.isShowing) return@Runnable
            val endIndex = (taskIndex + 4).coerceAtMost(tasks.size)
            while (taskIndex < endIndex) {
                tasks[taskIndex++]()
            }
            if (taskIndex < tasks.size) {
                handler.postDelayed(addNextBatch, 16L)
            } else {
                optionsReady = true
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                    ?.isEnabled = true
                scroll.post { scroll.scrollTo(0, 0) }
            }
        }
        handler.post(addNextBatch)
    }

    private fun exportVideo() {
        if (exportTransformer != null || glTransitionRenderQueue != null) {
            showMessage("Ekspor sedang berjalan.")
            return
        }
        if (projectDurationMs() <= 0L) {
            showMessage("Tidak ada klip atau layer untuk diekspor.")
            return
        }
        analyzeExportSources(::showExportSourceAnalysis)
    }

    private fun startExportVideo(
        outputFps: Float?,
        outputWidth: Int?,
        outputHeight: Int?,
        exportCanvasAspect: Float
    ) {
        // Lepaskan output preview utama dan decoder overlay sebelum pipeline export dibuat.
        suspendMainPreviewForExport()
        // Dimensi encoder wajib minimal 2 px dan genap agar sesuai batasan codec hardware.
        val exportWidth = outputWidth?.let { (it / 2 * 2).coerceAtLeast(2) }
        val exportHeight = outputHeight?.let { (it / 2 * 2).coerceAtLeast(2) }
        recordPlaybackDiagnostic(
            "EXPORT_CONFIG mime=video/avc width=${exportWidth ?: "source"} " +
                "height=${exportHeight ?: "source"} fps=${outputFps ?: "source"}"
        )

        // Validate GL edits before rendering intermediates or constructing the
        // production composition. The stable non-GL export path remains unchanged.
        val glProductionEdits = GlTransitionProductionExportPlanner.plan(
            videoClipManager.clips.toList(),
            videoClipManager.transitions.toList()
        )
        if (glProductionEdits == null) {
            restoreMainPreviewAfterExport()
            showMessage(
                "Ekspor GL Transition belum dapat diproses: periksa urutan klip, durasi transisi, dan pastikan area sumber transisi yang berurutan tidak saling bertumpuk."
            )
            return
        }

        var glProductionPreflight: GlTransitionProductionExportPlan? = null
        var glAssemblyPlan: GlTransitionProductionAssemblyPlan? = null
        if (glProductionEdits.isNotEmpty()) {
            val previewCoordinateWidth = playerView.width.coerceAtLeast(1)
            val previewCoordinateHeight = playerView.height.coerceAtLeast(1)
            val geometryOutputWidth = (exportWidth
                ?: player.videoSize.width.takeIf { it > 0 }
                ?: previewFrameContainer.width).coerceAtLeast(2)
            val geometryOutputHeight = (exportHeight
                ?: player.videoSize.height.takeIf { it > 0 }
                ?: previewFrameContainer.height).coerceAtLeast(2)
            // Transition inputs are normalized to the selected export canvas
            // before this geometry is applied. Build the matrix in that same
            // coordinate space, not in PlayerView's preview aspect ratio.
            val geometryByClipId = videoClipManager.clips.associate { clip ->
                clip.id to GlTransitionClipGeometry.build(
                    clip = clip,
                    frameWidth = geometryOutputWidth,
                    frameHeight = geometryOutputHeight,
                    outputAspect = exportCanvasAspect,
                    previewScale = previewScale,
                    previewRotation = previewRotation,
                    previewTranslateX = previewTranslateX,
                    previewTranslateY = previewTranslateY,
                    previewCoordinateWidth = previewCoordinateWidth,
                    previewCoordinateHeight = previewCoordinateHeight,
                    includePreviewTransform = selectedPreviewRatio.isNotBlank()
                )
            }.filterValues { it != null }.mapValues { requireNotNull(it.value) }

            glProductionPreflight = GlTransitionProductionExportPreflight.plan(
                clips = videoClipManager.clips.toList(),
                edits = glProductionEdits,
                effects = effectClipManager.clips.toList(),
                outputWidth = geometryOutputWidth,
                outputHeight = geometryOutputHeight,
                geometryByClipId = geometryByClipId
            )
            if (glProductionPreflight == null ||
                geometryByClipId.size != videoClipManager.clips.size
            ) {
            restoreMainPreviewAfterExport()
                recordPlaybackDiagnostic("EXPORT_BLOCKED reason=GL_PRODUCTION_PREFLIGHT_INVALID")
                showMessage(
                    "Persiapan ekspor GL gagal: data timeline, geometri, efek, atau audio tidak konsisten."
                )
                return
            }

            val readyAssets = glTransitionReadyAssets
            if (readyAssets == null) {
                recordPlaybackDiagnostic(
                    "GL_TRANSITION_RENDER_START requests=${glProductionPreflight.renderRequests.size} " +
                        "durationMs=${glProductionPreflight.timeline.durationMs}"
                )
                showMessage("Merender GL Transition…")
                val renderProgress = ProgressBar(
                    this,
                    null,
                    android.R.attr.progressBarStyleHorizontal
                ).apply {
                    max = glProductionPreflight.renderRequests.size.coerceAtLeast(1)
                    progress = 0
                }
                val renderStatus = TextView(this).apply {
                    text = "Menyiapkan 0 dari ${glProductionPreflight.renderRequests.size} transisi…"
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(14), dp(12), dp(10))
                }
                val renderContent = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(10), dp(16), dp(12))
                    setBackgroundColor(Color.BLACK)
                    addView(renderStatus, LinearLayout.LayoutParams(-1, dp(42)))
                    addView(renderProgress, LinearLayout.LayoutParams(-1, dp(16)))
                }
                val renderTitle = TextView(this).apply {
                    text = "MENYIAPKAN GL TRANSITION"
                    textSize = 17f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(dp(20), dp(16), dp(20), dp(8))
                }
                glTransitionRenderDialog = androidx.appcompat.app.AlertDialog.Builder(this)
                    .setCustomTitle(renderTitle)
                    .setView(renderContent)
                    .setNegativeButton("Batal") { _, _ ->
                        glTransitionRenderQueue?.cancel()
                        glTransitionRenderQueue = null
                        clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
                        glTransitionRenderDialog = null
                    }
                    .setCancelable(false)
                    .create()
                glTransitionRenderDialog?.setOnShowListener {
                    glTransitionRenderDialog?.window?.setBackgroundDrawable(
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(Color.rgb(15, 15, 15))
                            setStroke(dp(1), Color.rgb(55, 55, 55))
                            cornerRadius = dp(12).toFloat()
                        }
                    )
                    glTransitionRenderDialog?.window?.setLayout(
                        (resources.displayMetrics.widthPixels * 0.94f).toInt(),
                        android.view.WindowManager.LayoutParams.WRAP_CONTENT
                    )
                    glTransitionRenderDialog?.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                        ?.setTextColor(Color.LTGRAY)
                }
                glTransitionRenderDialog?.show()
                val queue = GlTransitionProductionRenderQueue(
                    context = this,
                    requests = glProductionPreflight.renderRequests,
                    outputDirectory = File(cacheDir, "gl_transition_export"),
                    onProgress = { completed, total ->
                        recordPlaybackDiagnostic("GL_TRANSITION_RENDER_PROGRESS $completed/$total")
                        handler.post {
                            renderProgress.max = total.coerceAtLeast(1)
                            renderProgress.progress = completed
                            renderStatus.text = "Merender transisi $completed dari $total…"
                        }
                    },
                    onCompleted = { assets ->
                        handler.post {
                            glTransitionRenderQueue = null
                            glTransitionRenderDialog?.dismiss()
                            glTransitionRenderDialog = null
                            if (isFinishing || isDestroyed) {
                                assets.values.forEach { it.delete() }
                                return@post
                            }
                            glTransitionReadyAssets = assets
                            recordPlaybackDiagnostic(
                                "GL_TRANSITION_RENDER_COMPLETED assets=${assets.size}"
                            )
                            startExportVideo(outputFps, outputWidth, outputHeight, exportCanvasAspect)
                        }
                    },
                    onFailed = { error ->
                        handler.post {
                            glTransitionRenderQueue = null
                            glTransitionRenderDialog?.dismiss()
                            glTransitionRenderDialog = null
                            clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
                            val rootCause = error.cause
                            val detail = buildString {
                                append(error.message ?: "kesalahan tidak diketahui")
                                if (rootCause != null) {
                                    append("\\nPenyebab: ")
                                    append(rootCause.javaClass.simpleName)
                                    rootCause.message?.let { append(": ").append(it) }
                                    rootCause.cause?.message?.let { append("\\nDetail: ").append(it) }
                                }
                            }
                            recordPlaybackDiagnostic(
                                "GL_TRANSITION_RENDER_FAILED ${error.javaClass.simpleName}: $detail"
                            )
                            showMessage("Render GL Transition gagal: $detail")
                        }
                    }
                )
                glTransitionRenderQueue = queue
                queue.start()
                return
            }

            glAssemblyPlan = GlTransitionProductionAssemblyPlanner.plan(
                timeline = glProductionPreflight.timeline,
                requests = glProductionPreflight.renderRequests,
                completedAssetKeys = readyAssets.keys
            )
            if (glAssemblyPlan == null) {
                clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
                recordPlaybackDiagnostic("EXPORT_BLOCKED reason=GL_ASSEMBLY_PLAN_INVALID")
                showMessage("Penyusunan hasil GL Transition tidak valid. Silakan coba ekspor kembali.")
                return
            }
            recordPlaybackDiagnostic(
                "GL_TRANSITION_ASSEMBLY_READY parts=${glAssemblyPlan.parts.size} " +
                    "durationMs=${glAssemblyPlan.durationMs}"
            )
        }

        var textOverlayImageFile: File? = null
        val glSourceParts = glAssemblyPlan?.parts
            ?.filterIsInstance<GlTransitionProductionAssemblyPart.Source>()
        val exportClipEntries: List<Pair<GlTransitionProductionAssemblyPart.Source?, VideoClip>> =
            glSourceParts?.map { it to it.exportClip }
                ?: videoClipManager.clips.map { null to it }
        val editedItems = try {
            exportClipEntries.map { (glSourcePart, clip) ->
                val exportSourceUri = Uri.parse(clip.sourceUri)
                val exportSourceStart = clip.sourceStartMs
                val exportSourceEnd = clip.sourceStartMs + clip.durationMs
                val mediaItemBuilder = MediaItem.Builder().setUri(exportSourceUri)
                if (clip.isImage) {
                    mediaItemBuilder.setImageDurationMs(clip.durationMs.coerceAtLeast(1L))
                } else {
                    mediaItemBuilder.setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(exportSourceStart.coerceAtLeast(0L))
                            .setEndPositionMs(exportSourceEnd.coerceAtLeast(exportSourceStart + 1L))
                            .build()
                    )
                }
                val mediaItem = mediaItemBuilder.build()
                // Kecepatan video dan audio asli disinkronkan dengan nilai speed clip.
                // setSpeed pada EditedMediaItem mengatur kecepatan video dan audio sumber.
                // Di sini hanya volume yang perlu diproses manual.
                val audioProcessors = buildList<AudioProcessor> {
                    if (abs(clip.volume - 1f) > 0.001f) {
                        val mixer = ChannelMixingAudioProcessor()
                        for (channelCount in 1..6) {
                            mixer.putChannelMixingMatrix(
                                ChannelMixingMatrix.createForConstantPower(
                                    channelCount,
                                    channelCount
                                ).scaleBy((clip.volume * mainVideoMasterVolume).coerceIn(0f, 4f))
                            )
                        }
                        add(mixer)
                    }
                }
                val editedBuilder = EditedMediaItem.Builder(mediaItem)
                    .setRemoveAudio(muteAudio || glAssemblyPlan != null)
                    .setSpeed(object : SpeedProvider {
                        override fun getSpeed(timeUs: Long): Float =
                            clip.speed.coerceIn(0.25f, 4f)

                        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long =
                            C.TIME_UNSET
                    })
                // ImageAssetLoader membutuhkan cadence eksplisit. Konversi output
                // tetap dilakukan oleh aggregator global; video tidak diberi batas FPS per-item.
                if (clip.isImage) {
                    editedBuilder.setFrameRate((outputFps?.toInt() ?: 30).coerceIn(1, 120))
                }
                // Jangan melakukan frame-rate conversion per klip video di sini.
                // Semua sumber harus masuk ke satu frame aggregator global agar
                // video 30/60 FPS dapat diselaraskan tanpa konversi ganda.
                editedBuilder.setEffects(
                        Effects(
                            audioProcessors,
                            buildList {
                                // Samakan geometri export dengan preview:
                                // 1) sumber di-FIT ke seluruh area PlayerView,
                                // 2) zoom/rotasi/pergeseran diterapkan pada GAMBAR,
                                // 3) baru dipotong oleh batas rasio yang tetap.
                                val frameW = playerView.width.coerceAtLeast(1).toFloat()
                                val frameH = playerView.height.coerceAtLeast(1).toFloat()
                                val frameAspect = frameW / frameH
                                val hasPreviewCanvasRatio = selectedPreviewRatio.isNotBlank()
                                // Export canvas is selected independently from the preview canvas.
                                // Never let a 1:1 preview setting silently force a 1:1 export.
                                val outputAspect = exportCanvasAspect.takeIf {
                                    it.isFinite() && it > 0f
                                } ?: frameAspect
                                val hasCanvasRatio = hasPreviewCanvasRatio ||
                                    abs(outputAspect - frameAspect) > 0.001f
                                val hasClipRotation = abs(clip.rotationDegrees) > 0.001f
                                if (hasCanvasRatio || hasClipRotation) {

                                    // Rasio kanvas dan transformasi proyek tetap global.
                                    // Rotasi clip ditambahkan secara individual untuk setiap segmen.
                                    if (hasCanvasRatio) {
                                        add(
                                            Presentation.createForAspectRatio(
                                                frameAspect,
                                                Presentation.LAYOUT_SCALE_TO_FIT
                                            )
                                        )
                                    }

                                    val scale = if (hasPreviewCanvasRatio) (previewScale * clip.transformScale).coerceIn(0.35f, 5f) else clip.transformScale
                                    val rotation = (if (hasPreviewCanvasRatio) previewRotation else 0f) + clip.rotationDegrees
                                    val radians = Math.toRadians(rotation.toDouble())
                                    val cosA = kotlin.math.cos(radians).toFloat()
                                    val sinA = kotlin.math.sin(radians).toFloat()
                                    val aspect = frameAspect.coerceAtLeast(0.0001f)
                                    val tx = 2f * (previewTranslateX + clip.transformX) / frameW
                                    val ty = -2f * (previewTranslateY + clip.transformY) / frameH

                                    val transformMatrix = Matrix().apply {
                                        setValues(
                                            floatArrayOf(
                                                scale * cosA,
                                                scale * sinA / aspect,
                                                tx,
                                                -scale * sinA * aspect,
                                                scale * cosA,
                                                ty,
                                                0f, 0f, 1f
                                            )
                                        )
                                    }
                                    add(
                                        androidx.media3.effect.MatrixTransformation { _ ->
                                            Matrix(transformMatrix)
                                        }
                                    )

                                    // Crop hanya dipakai ketika pengguna memilih rasio kanvas.
                                    if (hasCanvasRatio) {
                                        val halfX: Float
                                        val halfY: Float
                                        if (outputAspect < frameAspect) {
                                            halfX = (outputAspect / frameAspect).coerceIn(0.001f, 1f)
                                            halfY = 1f
                                        } else {
                                            halfX = 1f
                                            halfY = (frameAspect / outputAspect).coerceIn(0.001f, 1f)
                                        }
                                        add(Crop(-halfX, halfX, -halfY, halfY))
                                    }
                                }

                                if (clip.zoomInDurationMs > 0L || clip.zoomOutDurationMs > 0L) {
                                    // Transformer mengirim presentationTimeUs pada clock timeline gabungan,
                                    // bukan clock lokal tiap EditedMediaItem. Offset wajib mengikuti posisi klip,
                                    // agar animasi klip kedua dan seterusnya tidak mewarisi skala klip pertama.
                                    val clipStartUs = clip.timelineStartMs * 1000L
                                    val clipEndUs = clip.timelineEndMs * 1000L
                                    val inUs = clip.zoomInDurationMs.coerceAtMost(clip.timelineDurationMs) * 1000L
                                    val outUs = clip.zoomOutDurationMs.coerceAtMost(clip.timelineDurationMs) * 1000L
                                    add(DreamyGlEffect(
                                        intensity = 0f, glowSpread = 0.35f, warmth = 0.5f,
                                        zoomInStartUs = clipStartUs,
                                        zoomInEndUs = if (inUs > 0L) clipStartUs + inUs else -1L,
                                        zoomOutStartUs = if (outUs > 0L) clipEndUs - outUs else -1L,
                                        zoomOutEndUs = if (outUs > 0L) clipEndUs else -1L,
                                        zoomInMode = clip.zoomInMode,
                                        zoomOutMode = clip.zoomOutMode
                                    ))
                                }

                                if (dreamyIntensity > 0.001f) add(buildDreamyColorMatrix(dreamyIntensity))

                                // Color grading per-klip diproses pada GPU, sama seperti preview.
                                if (!clip.colorGrading.isDefault) {
                                    add(
                                        DreamyGlEffect(
                                            intensity = 0f,
                                            glowSpread = 0.35f,
                                            warmth = 0.5f,
                                            colorGrading = clip.colorGrading
                                        )
                                    )
                                }

                                // Adjustment Layer memakai clock timeline global, sehingga tetap aktif
                                // hanya pada rentang layer walau video utama terdiri dari banyak klip.
                                effectClipManager.clips.filter { it.colorGrading != null || it.effectName == "Sesuaikan" }
                                    .forEach { adjustment ->
                                        val grade = adjustment.colorGrading ?: return@forEach
                                        if (!grade.isDefault) add(DreamyGlEffect(
                                            intensity = 0f, glowSpread = 0.35f, warmth = 0.5f,
                                            colorGrading = grade,
                                            startTimeUs = adjustment.startTimeMs * 1000L,
                                            endTimeUs = adjustment.endTimeMs * 1000L
                                        ))
                                    }

                                // Untuk GL-spliced source segment gunakan hasil pemetaan
                                // planner. Timestamp lokal sudah dihitung terhadap source
                                // window yang dipertahankan, bukan posisi klip hasil splice.
                                if (glSourcePart != null) {
                                    glSourcePart.mappedEffects.forEach { mapped ->
                                        val effectClip = mapped.sourceEffect
                                        if (effectClip.effectName in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar")) {
                                            add(
                                                DreamyGlEffect(
                                                    intensity = effectClip.intensity * effectClip.opacity,
                                                    glowSpread = effectClip.glowSpread,
                                                    warmth = effectClip.warmth,
                                                    startTimeUs = mapped.localStartMs * 1000L,
                                                    endTimeUs = mapped.localEndMs * 1000L,
                                                    effectMode = when (effectClip.effectName) {
                    "Black & White" -> 1f
                    "Cahaya Lembut" -> 2f
                    "Guncang" -> 3f
                    "Chrome Blur" -> 4f
                    "Jantung Bergetar" -> 5f
                    else -> 0f
                },
                                                    softFocus = effectClip.softFocus
                                                )
                                            )
                                        }
                                    }
                                } else {
                                    // Jalur ekspor normal dipertahankan tanpa perubahan.
                                    val effectTimelineStartMs = clip.timelineStartMs
                                    val effectTimelineEndMs =
                                        effectTimelineStartMs + clip.timelineDurationMs
                                    effectClipManager.clips
                                        .filter {
                                            it.effectName in setOf("Black & White", "Cahaya Lembut", "Guncang", "Chrome Blur", "Jantung Bergetar") &&
                                                it.intensity * it.opacity > 0.001f
                                        }
                                        .forEach { effectClip ->
                                            val overlapStart = maxOf(effectClip.startTimeMs, effectTimelineStartMs)
                                            val overlapEnd = minOf(effectClip.endTimeMs, effectTimelineEndMs)
                                            if (overlapEnd > overlapStart) {
                                                val speed = clip.speed.coerceIn(0.25f, 4f)
                                                val localStartUs = (((overlapStart - effectTimelineStartMs) / speed) * 1000.0).toLong()
                                                val localEndUs = (((overlapEnd - effectTimelineStartMs) / speed) * 1000.0).toLong()
                                                add(
                                                    DreamyGlEffect(
                                                        intensity = effectClip.intensity * effectClip.opacity,
                                                        glowSpread = effectClip.glowSpread,
                                                        warmth = effectClip.warmth,
                                                        startTimeUs = localStartUs,
                                                        endTimeUs = localEndUs,
                                                        effectMode = when (effectClip.effectName) {
                                                            "Black & White" -> 1f
                                                            "Cahaya Lembut" -> 2f
                                                            "Guncang" -> 3f
                                                            "Chrome Blur" -> 4f
                    "Jantung Bergetar" -> 5f
                                                            else -> 0f
                                                        },
                                                        softFocus = effectClip.softFocus
                                                    )
                                                )
                                            }
                                        }
                                }

                                // Timestamp Transformer berada pada timeline sequence (global),
                                // bukan selalu dimulai dari nol untuk setiap item.
                                // Sisi keluar: zoom hingga 2x + fade ke hitam di ujung klip kiri.
                                val pullInOutgoing = videoClipManager.transitions.firstOrNull {
                                    it.leftClipId == clip.id && it.type == VideoTransition.Type.PULL_IN
                                }
                                if (pullInOutgoing != null) {
                                    val transitionUs = (pullInOutgoing.durationMs * 1000L)
                                        .coerceIn(1L, clip.timelineDurationMs.coerceAtLeast(1L) * 1000L)
                                    val clipEndUs = clip.timelineEndMs * 1000L
                                    add(
                                        DreamyGlEffect(
                                            intensity = 0f,
                                            glowSpread = 0.35f,
                                            warmth = 0.5f,
                                            pullInStartUs = (clipEndUs - transitionUs).coerceAtLeast(0L),
                                            pullInEndUs = clipEndUs
                                        )
                                    )
                                }

                                // Sisi masuk: gunakan timestamp global awal klip kanan,
                                // agar fade-in tetap aktif meski klip bukan item pertama sequence.
                                val pullInIncoming = videoClipManager.transitions.firstOrNull {
                                    it.rightClipId == clip.id && it.type == VideoTransition.Type.PULL_IN
                                }
                                if (pullInIncoming != null) {
                                    val transitionUs = (pullInIncoming.durationMs * 1000L)
                                        .coerceIn(1L, clip.timelineDurationMs.coerceAtLeast(1L) * 1000L)
                                    val clipStartUs = clip.timelineStartMs * 1000L
                                    add(
                                        DreamyGlEffect(
                                            intensity = 0f,
                                            glowSpread = 0.35f,
                                            warmth = 0.5f,
                                            pullInStartUs = clipStartUs,
                                            pullInEndUs = clipStartUs + transitionUs,
                                            pullInFadeIn = true
                                        )
                                    )
                                }

                                // Rotasi sudah diterapkan tepat satu kali pada matriks NDC di atas.
                                // Jangan tambahkan ScaleAndRotateTransformation kedua karena akan
                                // memutar ulang frame/canvas dan menyebabkan orientasi ganda.

                                // Snapshot data teks dibuat sebelum Transformer berjalan.
                                // CanvasOverlay dipanggil di thread pemrosesan frame; callback tidak
                                // boleh membaca View, Player, filesystem, atau daftar clip yang berubah.
                                // Teks dirender pada sequence transparan terpisah.

                                // Resolusi opsional diterapkan setelah semua efek kanvas dan teks.
                                if (exportWidth != null && exportHeight != null) {
                                    add(
                                        Presentation.createForWidthAndHeight(
                                            exportWidth,
                                            exportHeight,
                                            Presentation.LAYOUT_SCALE_TO_FIT
                                        )
                                    )
                                }

                                // Pengaturan FPS dilakukan satu kali oleh frame aggregator
                                // komposisi, bukan oleh efek per klip.
                            }
                        )
                    )
                    .build()
            }
        } catch (error: Exception) {
            clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
            showMessage("Tidak dapat menyiapkan klip ekspor: ${error.message}")
            return
        }

        val output = File(cacheDir, "CAPCAKE_${System.currentTimeMillis()}.mp4")
        val progressContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            setBackgroundColor(Color.BLACK)
        }
        exportProgressText = TextView(this).apply {
            text = "Menyiapkan ekspor…"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 14f
        }
        exportProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        progressContent.addView(exportProgressText, LinearLayout.LayoutParams(-1, dp(38)))
        progressContent.addView(exportProgressBar, LinearLayout.LayoutParams(-1, dp(18)))
        val exportProgressTitle = TextView(this).apply {
            text = "EXPORT CAPCAKE"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        exportDialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(exportProgressTitle)
            .setView(progressContent)
            .setCancelable(false)
            .setNegativeButton("Batal") { _, _ ->
                exportTransformer?.cancel()
                exportTransformer = null
                glTransitionRenderQueue?.cancel()
                glTransitionRenderQueue = null
                glTransitionRenderDialog?.dismiss()
                glTransitionRenderDialog = null
                clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
                handler.removeCallbacks(exportProgressRunnable)
                output.delete()
            }
            .create()
        exportDialog?.setOnShowListener {
            exportDialog?.window?.setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(15, 15, 15))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(12).toFloat()
                }
            )
            exportDialog?.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.94f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            exportDialog?.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                ?.setTextColor(Color.LTGRAY)
        }
        exportDialog?.show()

        val listener = object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                exportTransformer = null
                clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
                handler.removeCallbacks(exportProgressRunnable)
                exportProgressBar?.progress = 100
                exportProgressText?.text = "Menyiapkan hasil export…"

                // Copy file ke MediaStore dan pembacaan metadata dapat memakan waktu,
                // terutama untuk video besar. Jalankan di worker agar animasi UI
                // dan dialog hasil tidak tersendat oleh pekerjaan I/O.
                exportFinalizeExecutor.execute {
                    var completedInfo: Triple<String, Long, Pair<Pair<Int, Int>?, Float?>>? = null
                    var failureMessage: String? = null
                    try {
                        val outputName = saveVideo(output)
                        val outputSize = output.length()
                        val actualFps = readExportedVideoFps(output)
                        val actualResolution = readExportedVideoResolution(output)
                        completedInfo = Triple(
                            outputName,
                            outputSize,
                            actualResolution to actualFps
                        )
                    } catch (error: Exception) {
                        failureMessage = "Gagal menyimpan video: ${error.message}"
                    } finally {
                        output.delete()
                    }

                    handler.post {
                        // Tutup progress dialog di UI thread, lalu tampilkan hasil
                        // setelah satu frame agar kedua dialog tidak bertumpuk.
                        exportDialog?.dismiss()
                        exportDialog = null
                        exportProgressBar = null
                        exportProgressText = null

                        if (isFinishing || isDestroyed) return@post
                        failureMessage?.let {
                            showMessage(it)
                            return@post
                        }
                        completedInfo?.let { info ->
                            handler.post {
                                if (!isFinishing && !isDestroyed) {
                                    showExportCompletedDialog(
                                        info.first,
                                        info.second,
                                        info.third.first,
                                        info.third.second
                                    )
                                }
                            }
                        }
                    }
                }
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException
            ) {
                exportTransformer = null
                clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
                handler.removeCallbacks(exportProgressRunnable)
                output.delete()
                exportDialog?.dismiss()
                exportDialog = null
                exportProgressBar = null
                exportProgressText = null
                val causeDetails = generateSequence<Throwable>(exportException) { it.cause }
                    .take(8)
                    .joinToString(" <- ") { cause ->
                        "${cause.javaClass.name}: ${cause.message ?: "tanpa pesan"}"
                    }
                // Media3 menyimpan informasi codec pada ExportException.CodecInfo.
                // Ambil secara reflektif agar diagnostik tetap kompatibel dengan
                // beberapa versi Media3 tanpa mengunci tipe internal tertentu.
                val codecDetails = runCatching {
                    exportException.javaClass.methods
                        .firstOrNull { it.name == "getCodecInfo" && it.parameterCount == 0 }
                        ?.invoke(exportException)?.toString()
                }.getOrNull() ?: "tidak tersedia"
                val exportResultDetails = runCatching {
                    exportResult.toString()
                }.getOrDefault("tidak tersedia")
                val stackDetails = Log.getStackTraceString(exportException).take(7000)
                recordPlaybackDiagnostic(
                    "EXPORT_FAILED code=${exportException.errorCode} " +
                        "exception=${exportException.javaClass.name} " +
                        "codecInfo=$codecDetails result=$exportResultDetails " +
                        "causes=$causeDetails stack=$stackDetails"
                )
                Log.e(
                    "CAPCAKE_EXPORT",
                    "Export gagal: code=${exportException.errorCode} codecInfo=$codecDetails " +
                        "result=$exportResultDetails causes=$causeDetails",
                    exportException
                )
                showMessage(
                    "Ekspor gagal (kode ${exportException.errorCode}): " +
                        (exportException.cause?.message ?: exportException.message ?: "Kesalahan tidak diketahui")
                )
            }
        }

        try {
            // Sequence overlay ditambahkan lebih dahulu agar berada di lapisan depan.
            // Pada Media3, input sequence dengan inputId lebih kecil digambar di atas
            // sequence berikutnya. Video utama harus menjadi sequence video terakhir.
            val sequences = mutableListOf<EditedMediaItemSequence>()
            // Simpan sequence audio overlay terpisah. VideoCompositor memberi inputId
            // berdasarkan urutan sequence video; menyisipkan sequence audio di antara
            // sequence video dapat menggeser pemetaan layer compositor. Semua sequence
            // video harus berurutan, baru sequence audio ditambahkan setelah video utama.
            val overlayAudioSequences = mutableListOf<EditedMediaItemSequence>()


            // Snapshot teks dibuat sekali dan dirender pada input transparan terpisah.
            // Ini memungkinkan urutan TEXT relatif terhadap OVERLAY diatur compositor.
            val textOverlayEffect: OverlayEffect? = if (textClipManager.clips.isNotEmpty()) {
                val exportTextSnapshot = textClipManager.clips.map { text ->
                ExportTextSnapshot(
                startTimeMs = text.startTimeMs,
                endTimeMs = text.endTimeMs,
                text = text.text,
                typeface = getLibraryTypeface(text.fontName, text.bold),
                color = text.color,
                opacity = text.opacity,
                scale = text.scale,
                positionX = text.positionX,
                positionY = text.positionY,
                rotation = text.rotation,
                zoomInDurationMs = text.zoomInDurationMs,
                zoomOutDurationMs = text.zoomOutDurationMs,
                zoomInMode = text.zoomInMode,
                zoomOutMode = text.zoomOutMode,
                autoCaptionSegment = text.autoCaptionSegment
                )
                }
                if (exportTextSnapshot.isNotEmpty()) {
                val previewW = fontPickerAnchorView.width.coerceAtLeast(1).toFloat()
                val previewH = fontPickerAnchorView.height.coerceAtLeast(1).toFloat()
                val previewTextSize = previewTextOverlay.textSize
                
                
                val overlay = object : CanvasOverlay(true) {
                private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                style = Paint.Style.FILL
                }
                
                override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
                try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                // Timestamp dari frame processor sudah berada pada garis waktu sequence.
                // Jangan menambahkan timelineStartMs lagi: itu menggandakan offset
                // setiap clip setelah clip pertama.
                val globalMs = presentationTimeUs / 1000L
                // Gunakan rasio frame yang benar-benar sedang diproses.
                // Pada proyek gabungan, tiap sumber video bisa memiliki
                // rasio berbeda; player.videoSize hanya mewakili satu sumber.
                val frameAspect = canvas.width.toFloat() /
                canvas.height.toFloat().coerceAtLeast(1f)
                val previewAspect = previewW / previewH
                val previewContentW: Float
                val previewContentH: Float
                if (frameAspect >= previewAspect) {
                previewContentW = previewW
                previewContentH = previewW / frameAspect
                } else {
                previewContentH = previewH
                previewContentW = previewH * frameAspect
                }
                val sx = canvas.width / previewContentW.coerceAtLeast(1f)
                val sy = canvas.height / previewContentH.coerceAtLeast(1f)
                val fontScale = (sx + sy) / 2f
                
                exportTextSnapshot.forEach { textClip ->
                if (globalMs < textClip.startTimeMs ||
                globalMs >= textClip.endTimeMs) return@forEach
                
                textPaint.color = visualEffectTextColor(textClip.color, globalMs)
                textPaint.alpha = (Color.alpha(textClip.color) *
                textClip.opacity.coerceIn(0f, 1f)).toInt()
                textPaint.typeface = textClip.typeface
                val textZoom = clipZoomScale(
                globalMs - textClip.startTimeMs,
                textClip.endTimeMs - textClip.startTimeMs,
                textClip.zoomInDurationMs,
                textClip.zoomOutDurationMs,
                textClip.zoomInMode,
                textClip.zoomOutMode
                )
                textPaint.textSize = previewTextSize *
                fontScale * textClip.scale.coerceIn(0.2f, 6f) * textZoom
                val textGlow = visualEffectTextGlow(globalMs, fontScale)
                if (textGlow != null) {
                textPaint.setShadowLayer(textGlow.first, 0f, 0f, textGlow.second)
                } else {
                textPaint.setShadowLayer(
                3f * fontScale, 1f * fontScale,
                2f * fontScale, Color.BLACK
                )
                }
                
                val centerX = canvas.width / 2f + textClip.positionX * sx
                val centerY = canvas.height / 2f + textClip.positionY * sy
                canvas.save()
                canvas.rotate(textClip.rotation, centerX, centerY)
                if (textClip.autoCaptionSegment) {
                    val maxTextWidth = (canvas.width * 0.80f).toInt().coerceAtLeast(1)
                    val layoutPaint = android.text.TextPaint(textPaint).apply {
                        textAlign = Paint.Align.LEFT
                    }
                    val textLayout = android.text.StaticLayout.Builder
                        .obtain(textClip.text, 0, textClip.text.length, layoutPaint, maxTextWidth)
                        .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                        .setIncludePad(false)
                        .setMaxLines(2)
                        .setBreakStrategy(android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY)
                        .build()
                    val bottomY = canvas.height * 0.85f
                    canvas.translate(centerX - textLayout.width / 2f, bottomY - textLayout.height)
                    textLayout.draw(canvas)
                } else {
                    val lines = textClip.text.split('\n')
                    val lineHeight = textPaint.fontSpacing
                    val firstBaseline = centerY -
                        ((lines.size - 1) * lineHeight / 2f) -
                        (textPaint.ascent() + textPaint.descent()) / 2f
                    lines.forEachIndexed { index, line ->
                        canvas.drawText(line, centerX, firstBaseline + index * lineHeight, textPaint)
                    }
                }
                canvas.restore()
                textPaint.clearShadowLayer()
                }
                } catch (_: Exception) {
                // Error gambar satu frame tidak boleh menghentikan ekspor.
                }
                }
                }
                OverlayEffect(listOf(overlay))
                } else null
            } else null

            // Input compositor dengan inputId lebih kecil digambar paling depan.
            // Preview memakai elevation yang meningkat mengikuti trackIndex, sehingga
            // export harus mengurutkan lane tertinggi lebih dahulu agar tumpukan overlay
            // identik antara preview dan hasil akhir. sortedByDescending stabil untuk
            // mempertahankan urutan klip yang berada pada lane yang sama.
            val exportOverlayClips = overlayVideoClips
                .filter { it.durationMs > 0L }
                .sortedByDescending { it.trackIndex }


            val projectEndForTextMs = projectDurationMs().coerceAtLeast(1L)
            val textCompositorLayer = OverlayCompositorLayer(
                scaleX = 1f,
                scaleY = 1f,
                rotationDegrees = 0f,
                backgroundAnchorX = 0f,
                backgroundAnchorY = 0f,
                activeStartTimeUs = 0L,
                activeEndTimeUs = projectEndForTextMs * 1_000L,
                opacity = 1f
            )
            val textSequence = if (textOverlayEffect != null) {
                val blankWidth = (exportWidth ?: player.videoSize.width.takeIf { it > 0 }
                    ?: previewFrameContainer.width).coerceAtLeast(2)
                val blankHeight = (exportHeight ?: player.videoSize.height.takeIf { it > 0 }
                    ?: previewFrameContainer.height).coerceAtLeast(2)
                val blankBitmap = Bitmap.createBitmap(blankWidth, blankHeight, Bitmap.Config.ARGB_8888)
                blankBitmap.eraseColor(Color.TRANSPARENT)
                val blankFile = File(cacheDir, "CAPCAKE_TEXT_${System.currentTimeMillis()}.png")
                try {
                    java.io.FileOutputStream(blankFile).use { stream ->
                        blankBitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                    }
                } finally {
                    blankBitmap.recycle()
                }
                textOverlayImageFile = blankFile
                val frameRate = (outputFps?.toInt() ?: 30).coerceIn(1, 120)
                val textImage = MediaItem.Builder()
                    .setUri(Uri.fromFile(blankFile))
                    .setImageDurationMs(projectEndForTextMs)
                    .build()
                val textEdited = EditedMediaItem.Builder(textImage)
                    .setFrameRate(frameRate)
                    .setEffects(Effects(emptyList(), listOf(
                        Presentation.createForWidthAndHeight(
                            blankWidth, blankHeight, Presentation.LAYOUT_SCALE_TO_FIT
                        ),
                        textOverlayEffect
                    )))
                    .build()
                EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    .addItem(textEdited)
                    .build()
            } else null

            // InputId lebih kecil berada di depan. TEXT disisipkan sesuai urutan panel.
            val textAboveOverlay = visualLayerOrder.indexOf("TEXT") >= 0 &&
                visualLayerOrder.indexOf("OVERLAY") >= 0 &&
                visualLayerOrder.indexOf("TEXT") < visualLayerOrder.indexOf("OVERLAY")
            if (textSequence != null && textAboveOverlay) {
                sequences.add(textSequence)
            }

            // Setiap klip overlay video menjadi sequence video paralel.
            exportOverlayClips.forEach { overlayClip ->
                val overlayStart = overlayClip.startTimeMs.coerceAtLeast(0L)
                val overlayUri = Uri.parse(overlayClip.sourceUri)
                // Verifikasi ulang dari URI saat ekspor, karena proyek lama dapat
                // menyimpan isImage=false untuk PNG/WebP hasil impor dari provider.
                val overlayIsImage = overlayClip.isImage || isOverlayImageUri(overlayUri)
                recordPlaybackDiagnostic(
                    "EXPORT_OVERLAY_ASSET id=${overlayClip.id.take(8)} image=$overlayIsImage " +
                        "storedImage=${overlayClip.isImage} durationMs=${overlayClip.durationMs} " +
                        "mime=${contentResolver.getType(overlayUri)} uri=${overlayClip.sourceUri.take(120)}"
                )
                val overlayItemBuilder = MediaItem.Builder().setUri(overlayUri)
                if (overlayIsImage) {
                    overlayItemBuilder.setImageDurationMs(overlayClip.durationMs.coerceAtLeast(1L))
                } else {
                    overlayItemBuilder.setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(overlayClip.sourceStartMs.coerceAtLeast(0L))
                            .setEndPositionMs((overlayClip.sourceStartMs + overlayClip.durationMs)
                                .coerceAtLeast(overlayClip.sourceStartMs + 1L))
                            .build()
                    )
                }
                val overlayItem = overlayItemBuilder.build()
                val overlayEffects = buildList {
                    // Pertahankan skala visual relatif terhadap area preview.
                    // Preview overlay memakai frame preview (sering 1:1), bukan
                    // mengecilkan sumber agar seluruhnya muat pada rasio export.
                    // FIT mempertahankan seluruh frame sumber overlay tanpa memotong
                    // bagian atas/bawah hanya karena rasio kanvas ekspor berbeda.
                    // Batas area video ditangani terpisah oleh compositor, bukan
                    // dengan memangkas tekstur sumber pada tahap Presentation.
                    val frameW = previewFrameContainer.width.coerceAtLeast(1).toFloat()
                    val frameH = previewFrameContainer.height.coerceAtLeast(1).toFloat()
                    // Input overlay harus dirender pada ukuran kanvas yang sama dengan
                    // input video utama di compositor. Saat pilihan ekspor = Original,
                    // exportWidth/exportHeight null; memakai ukuran preview di sini membuat
                    // frame overlay jauh lebih kecil daripada background (mis. 500x500
                    // dibanding 1920x1080). Gunakan ukuran video utama sebagai target.
                    val canvasWidth = (exportWidth
                        ?: player.videoSize.width.takeIf { it > 0 }
                        ?: frameW.toInt()).coerceAtLeast(2)
                    val canvasHeight = (exportHeight
                        ?: player.videoSize.height.takeIf { it > 0 }
                        ?: frameH.toInt()).coerceAtLeast(2)
                    // Render overlay pada bidang referensi berasio Preview.
                    // Compositor tetap menghasilkan canvas ekspor yang dipilih dan
                    // memotong hanya bagian yang benar-benar berada di luar canvas.
                    val overlayReferenceSize = OverlayExportCoordinateSpace.referenceFrameSize(
                        canvasWidth, canvasHeight
                    )
                    add(
                        Presentation.createForWidthAndHeight(
                            overlayReferenceSize.width,
                            overlayReferenceSize.height,
                            Presentation.LAYOUT_SCALE_TO_FIT
                        )
                    )
                    val geometry = calculateOverlayExportGeometry(
                        overlayClip, canvasWidth, canvasHeight
                    )
                    val tx = geometry.anchorX
                    val ty = geometry.anchorY
                    recordPlaybackDiagnostic(
                        "EXPORT_OVERLAY id=${overlayClip.id.take(8)} " +
                            "scale=${overlayClip.transformScale} exportScale=${geometry.scale} " +
                            "rotation=${overlayClip.rotationDegrees} x=${overlayClip.transformX} y=${overlayClip.transformY} " +
                            "previewFrame=${frameW.toInt()}x${frameH.toInt()} " +
                        "reference=${overlayReferenceSize.width}x${overlayReferenceSize.height} " +
                        "canvas=${canvasWidth}x${canvasHeight} " +
                            "compositorAnchor=$tx,$ty"
                    )
                    // Transformasi dipindahkan ke compositor. Ini menghindari satu
                    // tahap MatrixTransformation/GL texture tambahan per overlay.
                    // Gunakan satu shader yang sama dengan preview untuk seluruh
                    // proses warna: chroma key terlebih dahulu, lalu saturasi,
                    // kontras, dan kecerahan pada foreground. Jangan pisahkan
                    // ColorMatrix setelah shader karena RGB hasil chroma sudah
                    // premultiplied-alpha; offset matrix dapat mengubah transparansi
                    // menjadi warna hitam/hijau pada hasil ekspor.
                    // Jangan jalankan shader chroma/color pada overlay netral.
                    // Shader ini diperlukan hanya saat chroma key atau penyesuaian warna
                    // benar-benar aktif. Melewati pass GL yang tidak melakukan perubahan
                    // menghindari artefak titik hitam di output compositor, sekaligus
                    // mempertahankan urutan shader yang sama saat fitur dipakai.
                    val overlayColorProcessingActive =
                        overlayClip.chromaKeyEnabled ||
                        kotlin.math.abs(overlayClip.brightness) > 0.0001f ||
                        kotlin.math.abs(overlayClip.contrast - 1f) > 0.0001f ||
                        kotlin.math.abs(overlayClip.saturation - 1f) > 0.0001f
                    if (overlayColorProcessingActive) {
                        add(
                            ChromaKeyGlEffect(
                                overlayClip.chromaKeyColor,
                                overlayClip.chromaKeyThreshold,
                                overlayClip.chromaKeySoftness,
                                overlayClip.chromaKeyEnabled,
                                overlayClip.brightness,
                                overlayClip.contrast,
                                overlayClip.saturation
                            )
                        )
                    }
                    // Keep export consistent with preview: effects reach overlay
                    // pixels only when EFFECT is above OVERLAY in the group order.
                    // Overlay sequence diawali addGap(overlayStart), sehingga timestamp
                    // yang diterima DreamyGlEffect pada jalur Transformer adalah waktu
                    // komposisi/global, sama seperti jalur ekspor video utama.
                    // Preview tetap memakai clock lokal player overlay melalui pemanggilan
                    // buildOverlayPreviewEffects() yang mengurangi clip.startTimeMs.
                    // Jangan kurangi overlayStart di sini: itu membuat efek bergeser
                    // dan terpotong pada overlay yang dimulai setelah awal timeline.
                    addAll(buildEffectsForOverlayLayer(overlayClip, 0L))
                    if (overlayClip.cropLeft > 0f || overlayClip.cropTop > 0f ||
                        overlayClip.cropRight > 0f || overlayClip.cropBottom > 0f
                    ) {
                        // Presentation FIT menambahkan ruang kosong (letterbox) bila
                        // rasio sumber berbeda dari kanvas. Crop harus dihitung hanya
                        // di dalam kotak gambar sumber, bukan terhadap seluruh kanvas.
                        val sourceAspect = if (overlayClip.videoWidth > 0 && overlayClip.videoHeight > 0) {
                            overlayClip.videoWidth.toFloat() / overlayClip.videoHeight.toFloat()
                        } else frameW / frameH
                        val outputAspect = overlayReferenceSize.width.toFloat() /
                            overlayReferenceSize.height.toFloat()
                        val contentHalfX = if (sourceAspect < outputAspect) {
                            (sourceAspect / outputAspect).coerceIn(0.001f, 1f)
                        } else 1f
                        val contentHalfY = if (sourceAspect > outputAspect) {
                            (outputAspect / sourceAspect).coerceIn(0.001f, 1f)
                        } else 1f
                        val cropLeft = -contentHalfX +
                            2f * contentHalfX * overlayClip.cropLeft.coerceIn(0f, 0.97f)
                        val cropRight = contentHalfX -
                            2f * contentHalfX * overlayClip.cropRight.coerceIn(0f, 0.97f)
                        val cropBottom = -contentHalfY +
                            2f * contentHalfY * overlayClip.cropBottom.coerceIn(0f, 0.97f)
                        val cropTop = contentHalfY -
                            2f * contentHalfY * overlayClip.cropTop.coerceIn(0f, 0.97f)
                        if (cropLeft < cropRight && cropBottom < cropTop) {
                            add(Crop(cropLeft, cropRight, cropBottom, cropTop))
                            recordPlaybackDiagnostic(
                                "EXPORT_OVERLAY_CROP id=${overlayClip.id.take(8)} " +
                                    "bounds=${cropLeft},${cropRight},${cropBottom},${cropTop} " +
                                    "sourceAspect=$sourceAspect outputAspect=$outputAspect"
                            )
                        }
                    }
                    if (overlayClip.zoomInDurationMs > 0L || overlayClip.zoomOutDurationMs > 0L) {
                        // Sequence overlay berjalan pada clock komposisi global.
                        // Gunakan posisi overlay di timeline, bukan nol lokal, agar
                        // animasi tetap tepat saat overlay mulai setelah awal project.
                        val startUs = overlayStart * 1000L
                        val endUs = (overlayStart + overlayClip.durationMs) * 1000L
                        val inUs = overlayClip.zoomInDurationMs.coerceAtMost(overlayClip.durationMs) * 1000L
                        val outUs = overlayClip.zoomOutDurationMs.coerceAtMost(overlayClip.durationMs) * 1000L
                        add(DreamyGlEffect(
                            intensity = 0f, glowSpread = 0.35f, warmth = 0.5f,
                            zoomInStartUs = startUs,
                            zoomInEndUs = if (inUs > 0L) startUs + inUs else -1L,
                            zoomOutStartUs = if (outUs > 0L) endUs - outUs else -1L,
                            zoomOutEndUs = if (outUs > 0L) endUs else -1L,
                            zoomInMode = overlayClip.zoomInMode,
                            zoomOutMode = overlayClip.zoomOutMode
                        ))
                    }
                    // Jangan paksa layer overlay melewati Presentation output kedua.
                    // Ukuran kanvas akhir sudah ditentukan oleh video utama pada compositor.
                    // Resize kedua dengan SCALE_TO_FIT membuat isi overlay mengecil lagi.
                }
                val overlayEditedBuilder = EditedMediaItem.Builder(overlayItem)
                    .setRemoveAudio(true)
                    .setEffects(Effects(emptyList(), overlayEffects))
                // Media3 ImageAssetLoader juga membutuhkan frame rate eksplisit
                // pada EditedMediaItem gambar. Tanpanya, ImageAssetLoader gagal
                // saat konstruksi (IllegalStateException di ImageAssetLoader).
                // Frame rate ini hanya cadence sumber gambar; output tetap disinkronkan
                // oleh aggregator global komposisi seperti sebelumnya.
                if (overlayIsImage) {
                    val imageSourceFps = (outputFps?.toInt() ?: 30).coerceIn(1, 120)
                    overlayEditedBuilder.setFrameRate(imageSourceFps)
                    recordPlaybackDiagnostic(
                        "EXPORT_IMAGE_FRAME_RATE id=" + overlayClip.id.take(8) + " fps=" + imageSourceFps
                    )
                }
                // Cadence overlay video ditangani bersama video utama oleh aggregator global.
                // Jangan membatasi FPS video per-item karena dapat membuang frame dua kali.
                val overlayEdited = overlayEditedBuilder.build()
                val overlaySequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                if (overlayStart > 0L) overlaySequence.addGap(overlayStart * 1000L)
                overlaySequence.addItem(overlayEdited)
                val overlayEndMs = overlayStart + overlayClip.durationMs
                val projectEndMs = maxOf(projectDurationMs(), overlayEndMs)
                val trailingGapMs = (projectEndMs - overlayEndMs).coerceAtLeast(0L)
                if (trailingGapMs > 0L) overlaySequence.addGap(trailingGapMs * 1000L)
                sequences.add(overlaySequence.build())

                // Audio overlay dipisah dari input video compositor agar suara ikut timeline.
                if (!overlayIsImage && overlayClip.volume > 0f) {
                    val overlayAudioSequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                    if (overlayStart > 0L) overlayAudioSequence.addGap(overlayStart * 1000L)
                    val overlayAudioItem = EditedMediaItem.Builder(overlayItem)
                        .setRemoveVideo(true)
                        .setEffects(
                            Effects(
                                buildList<AudioProcessor> {
                                    if (abs(overlayClip.volume - 1f) > 0.001f) {
                                        val mixer = ChannelMixingAudioProcessor()
                                        for (channelCount in 1..6) {
                                            mixer.putChannelMixingMatrix(
                                                ChannelMixingMatrix.createForConstantPower(
                                                    channelCount, channelCount
                                                ).scaleBy(overlayClip.volume.coerceIn(0f, 2f))
                                            )
                                        }
                                        add(mixer)
                                    }
                                },
                                emptyList()
                            )
                        )
                        .build()
                    overlayAudioSequence.addItem(overlayAudioItem)
                    if (trailingGapMs > 0L) overlayAudioSequence.addGap(trailingGapMs * 1000L)
                    overlayAudioSequences.add(overlayAudioSequence.build())
                }
            }

            if (textSequence != null && !textAboveOverlay) {
                sequences.add(textSequence)
            }

            // Video utama menjadi background compositor. Penempatannya setelah seluruh
            // overlay penting: sebelumnya video utama berada di inputId 0 dan menutupi
            // semua overlay yang berada di sequence berikutnya.
            // Sequence utama juga diperpanjang sampai durasi global project.
            // addGap pada sequence video menghasilkan frame hitam, sehingga area
            // setelah video utama berakhir tetap memiliki background saat layer lain
            // (overlay/text/audio/effect) masih berjalan.
            val mainTrailingGapMs = (projectDurationMs() -
                (glAssemblyPlan?.durationMs ?: videoClipManager.durationMs)).coerceAtLeast(0L)
            if (glAssemblyPlan != null) {
                val sourceItemsByPart = glSourceParts.orEmpty()
                    .zip(editedItems)
                    .toMap()
                val glMainVideoSequence = GlTransitionProductionVideoSequenceBuilder.build(
                    plan = glAssemblyPlan,
                    transitionAssets = glTransitionReadyAssets.orEmpty(),
                    trailingGapMs = mainTrailingGapMs
                ) { sourcePart ->
                    sourceItemsByPart[sourcePart]
                        ?: throw IllegalStateException("Source segment GL tidak memiliki EditedMediaItem")
                } ?: throw IllegalStateException("Tidak dapat membangun sequence video GL Transition")
                sequences.add(glMainVideoSequence)

                if (!muteAudio) {
                    val glMainAudioSequence = GlTransitionProductionAudioSequenceBuilder.build(
                        glProductionPreflight?.audioParts.orEmpty(),
                        trailingGapMs = mainTrailingGapMs,
                        masterVolume = mainVideoMasterVolume
                    ) ?: throw IllegalStateException("Tidak dapat membangun sequence audio GL Transition")
                    sequences.add(glMainAudioSequence)
                }
            } else {
                val mainVideoSequence = EditedMediaItemSequence.Builder(
                    setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO)
                )
                editedItems.forEach { item -> mainVideoSequence.addItem(item) }
                if (mainTrailingGapMs > 0L) {
                    mainVideoSequence.addGap(mainTrailingGapMs * 1000L)
                }
                sequences.add(mainVideoSequence.build())
            }

            // Tambahkan audio overlay setelah seluruh sequence video agar inputId
            // VideoCompositor tetap sejajar dengan exportOverlayClips/compositorLayers.
            sequences.addAll(overlayAudioSequences)

            // Setiap layer audio menjadi sequence terpisah agar beberapa layer dapat
            // bercampur bersamaan, sementara addGap menjaga posisi klip di timeline.
            audioClipManager.lanes.forEach { lane ->
                val laneClips = lane.clips
                    .filter { it.durationMs > 0L && it.filePath.isNotBlank() }
                    .sortedBy { it.startTimeMs }
                if (laneClips.isNotEmpty()) {
                    val audioSequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                    var cursorMs = 0L

                    laneClips.forEach { clip ->
                        val clipStartMs = clip.startTimeMs.coerceAtLeast(0L)
                        val gapMs = (clipStartMs - cursorMs).coerceAtLeast(0L)
                        if (gapMs > 0L) {
                            audioSequence.addGap(gapMs * 1000L)
                        }

                        val audioMediaItem = MediaItem.Builder()
                            .setUri(Uri.parse(clip.filePath))
                            .setClippingConfiguration(
                                MediaItem.ClippingConfiguration.Builder()
                                    .setStartPositionMs(clip.sourceStartMs.coerceAtLeast(0L))
                                    .setEndPositionMs(
                                        (clip.sourceStartMs +
                                            (clip.durationMs * clip.speed.coerceIn(0.25f, 4f)).toLong())
                                            .coerceAtLeast(clip.sourceStartMs + 1L)
                                    )
                                    .build()
                            )
                            .build()

                        val audioProcessors = buildList<AudioProcessor> {
                            add(SonicAudioProcessor().apply {
                                setSpeed(clip.speed.coerceIn(0.25f, 4f))
                            })
                            val effectiveAudioGain = (clip.volume * clip.normalizationGain).coerceIn(0f, 5f)
                            if (abs(effectiveAudioGain - 1f) > 0.001f) {
                                val mixer = ChannelMixingAudioProcessor()
                                for (channelCount in 1..6) {
                                    mixer.putChannelMixingMatrix(
                                        ChannelMixingMatrix.createForConstantPower(
                                            channelCount,
                                            channelCount
                                        ).scaleBy(effectiveAudioGain)
                                    )
                                }
                                add(mixer)
                            }
                            if (clip.fadeInMs > 0L || clip.fadeOutMs > 0L) {
                                add(AudioFadeProcessor(
                                    durationMs = clip.durationMs,
                                    fadeInMs = clip.fadeInMs,
                                    fadeOutMs = clip.fadeOutMs,
                                    speed = clip.speed
                                ))
                            }
                        }

                        val audioEditedItem = EditedMediaItem.Builder(audioMediaItem)
                            .setRemoveVideo(true)
                            .setEffects(Effects(audioProcessors, emptyList()))
                            .build()

                        audioSequence.addItem(audioEditedItem)
                        cursorMs = maxOf(cursorMs, clipStartMs + clip.durationMs)
                    }

                    sequences.add(audioSequence.build())
                }
            }

            // SingleInputVideoGraph tidak memakai VideoCompositor. Karena itu,
            // VideoCompositorSettings hanya boleh dipasang jika ada video overlay
            // sehingga komposisi benar-benar memiliki beberapa input video.
            val compositionBuilder = Composition.Builder(sequences)
            if (exportOverlayClips.isNotEmpty() || textSequence != null) {
                val frameW = previewFrameContainer.width.coerceAtLeast(1).toFloat()
                val frameH = previewFrameContainer.height.coerceAtLeast(1).toFloat()
                // Gunakan koordinat kanvas yang sama dengan frame input overlay.
                // Saat ekspor Original/rasio tanpa resolusi eksplisit, ukuran compositor
                // harus mengikuti video utama, bukan ukuran jendela preview (sering 1:1).
                // Jika berbeda, compositor menafsirkan skala overlay pada kanvas yang
                // berbeda dari kanvas tempat Presentation overlay dirender.
                val canvasWidth = (exportWidth
                    ?: player.videoSize.width.takeIf { it > 0 }
                    ?: frameW.toInt()).coerceAtLeast(2)
                val canvasHeight = (exportHeight
                    ?: player.videoSize.height.takeIf { it > 0 }
                    ?: frameH.toInt()).coerceAtLeast(2)
                val overlayCompositorLayers = exportOverlayClips.map { overlayClip ->
                    val geometry = calculateOverlayExportGeometry(
                        overlayClip, canvasWidth, canvasHeight
                    )
                    OverlayCompositorLayer(
                        scaleX = geometry.scale,
                        scaleY = geometry.scale,
                        rotationDegrees = -overlayClip.rotationDegrees,
                        backgroundAnchorX = geometry.anchorX,
                        backgroundAnchorY = geometry.anchorY,
                        activeStartTimeUs = overlayClip.startTimeMs.coerceAtLeast(0L) * 1_000L,
                        activeEndTimeUs = (overlayClip.startTimeMs.coerceAtLeast(0L) +
                            overlayClip.durationMs.coerceAtLeast(0L)) * 1_000L,
                        opacity = overlayClip.opacity.coerceIn(0f, 1f)
                    )
                }

                // Keep the visual input order identical to the sequence order:
                // input 0 is topmost and the main/transition background is appended last.
                val visualLayerPlan = GlTransitionVisualLayerPlan.create(
                    hasText = textSequence != null,
                    overlayCount = overlayCompositorLayers.size,
                    textAboveOverlay = textAboveOverlay
                )
                var overlayLayerIndex = 0
                val compositorLayers = visualLayerPlan.compositorLayers.map { layer ->
                    when (layer) {
                        GlTransitionVisualLayerPlan.Layer.TEXT -> textCompositorLayer
                        GlTransitionVisualLayerPlan.Layer.OVERLAY ->
                            overlayCompositorLayers[overlayLayerIndex++]
                    }
                }
                compositionBuilder.setVideoCompositorSettings(
                    CapcakeVideoCompositorSettings(
                        canvasWidth,
                        canvasHeight,
                        compositorLayers
                    )
                )
            }
            // Satu master clock untuk SELURUH video: timeline utama, overlay,
            // dan gambar. Jangan campur konversi FPS per-item dengan aggregator.
            // Aggregator mengulang frame sumber lambat dan membuang frame sumber cepat.
            if (outputFps != null && outputFps > 0f) {
                val aggregationFps = outputFps.toInt().coerceAtLeast(1)
                compositionBuilder.setVideoFrameAggregationParameters(
                    VideoFrameAggregationParameters.Builder()
                        .setFrameRate(Rational(aggregationFps, 1))
                        .build()
                )
                recordPlaybackDiagnostic(
                    "FRAME_AGGREGATION enabled=true targetFps=$aggregationFps " +
                        "videoSequences=${exportOverlayClips.size + 1} mode=composition_global"
                )
            }
            val composition = compositionBuilder.build()
            // Encode portrait frames in portrait dimensions instead of relying
            // only on a 90-degree rotation flag in MP4 metadata.
            val defaultEncoderFactory = DefaultEncoderFactory.Builder(this)
                // Izinkan Media3 memilih konfigurasi encoder yang didukung perangkat,
                // termasuk penyesuaian resolusi bila ukuran yang diminta tidak tersedia.
                .setEnableFallback(true)
                .build()
            // Media3 dapat menerima Format encoder tanpa frameRate eksplisit dan
            // DefaultEncoderFactory kemudian memakai fallback internal 30 FPS.
            // Teruskan target FPS proyek langsung ke format encoder agar konfigurasi
            // MediaCodec tidak diam-diam kembali ke 30 FPS.
            val encoderFactory = object : Codec.EncoderFactory {
                override fun createForAudioEncoding(
                    format: Format,
                    logSessionId: LogSessionId?
                ): Codec = defaultEncoderFactory.createForAudioEncoding(format, logSessionId)

                override fun createForVideoEncoding(
                    format: Format,
                    logSessionId: LogSessionId?
                ): Codec {
                    val requestedFormat = if (outputFps != null && outputFps > 0f) {
                        format.buildUpon().setFrameRate(outputFps).build()
                    } else {
                        format
                    }
                    recordPlaybackDiagnostic(
                        "ENCODER_REQUEST mime=${requestedFormat.sampleMimeType} " +
                            "size=${requestedFormat.width}x${requestedFormat.height} " +
                            "fps=${requestedFormat.frameRate}"
                    )
                    val codec = defaultEncoderFactory.createForVideoEncoding(
                        requestedFormat,
                        logSessionId
                    )
                    recordPlaybackDiagnostic(
                        "ENCODER_CONFIG input=${codec.inputFormat} " +
                            "configuration=${codec.configurationFormat}"
                    )
                    return codec
                }

                override fun audioNeedsEncoding(): Boolean =
                    defaultEncoderFactory.audioNeedsEncoding()

                override fun videoNeedsEncoding(): Boolean =
                    defaultEncoderFactory.videoNeedsEncoding()

            }
            val transformerBuilder = Transformer.Builder(this)
                .setEncoderFactory(encoderFactory)
                .setVideoMimeType("video/avc")
            // Frame aggregation hanya aktif bila FrameProcessor dipasang.
            // Aktifkan untuk semua ekspor dengan FPS pilihan, termasuk tanpa overlay.
            if (outputFps != null && outputFps > 0f) {
                transformerBuilder.setFrameProcessorFactory(
                    DefaultGlFrameProcessor.Factory.Builder(this).build()
                )
            }
            val transformer = transformerBuilder
                .setPortraitEncodingEnabled(true)
                .addListener(listener)
                .build()
            exportTransformer = transformer
            transformer.start(composition, output.absolutePath)
            handler.post(exportProgressRunnable)
        } catch (error: Exception) {
            exportTransformer = null
            clearGlTransitionReadyAssets()
            restoreMainPreviewAfterExport()
            handler.removeCallbacks(exportProgressRunnable)
            output.delete()
            exportDialog?.dismiss()
            exportDialog = null
            showMessage("Tidak dapat memulai ekspor: ${error.message}")
        }
    }

    private fun clearGlTransitionReadyAssets() {
        glTransitionReadyAssets?.values?.forEach { asset ->
            runCatching { if (asset.exists()) asset.delete() }
        }
        glTransitionReadyAssets = null
    }

    private fun readExportedVideoResolution(file: File): Pair<Int, Int>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") &&
                    format.containsKey(MediaFormat.KEY_WIDTH) &&
                    format.containsKey(MediaFormat.KEY_HEIGHT)
                ) {
                    val width = format.getInteger(MediaFormat.KEY_WIDTH)
                    val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    if (width > 0 && height > 0) return width to height
                }
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            if (width > 0 && height > 0) width to height else null
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun formatExportFileSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.2f MB", mb)
        }
    }

    private fun showExportCompletedDialog(
        fileName: String,
        fileSize: Long,
        resolution: Pair<Int, Int>?,
        fps: Float?
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(8))
            setBackgroundColor(Color.rgb(15, 15, 15))
        }

        fun addInfoRow(label: String, value: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(29, 29, 29))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(8).toFloat()
                }
            }
            row.addView(TextView(this).apply {
                text = label.uppercase(Locale.ROOT)
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(green)
            })
            row.addView(TextView(this).apply {
                text = value
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(0, dp(3), 0, 0)
            })
            content.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(8)
            })
        }

        addInfoRow("Nama File", fileName)
        addInfoRow("Size", formatExportFileSize(fileSize))
        addInfoRow(
            "Resolusi",
            resolution?.let { "${it.first} × ${it.second}" } ?: "Tidak terbaca"
        )
        addInfoRow(
            "FPS",
            fps?.let { String.format(Locale.US, "%.2f FPS", it) } ?: "Tidak terbaca"
        )

        val title = TextView(this).apply {
            text = "EXPORT SELESAI"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(green)
            setPadding(dp(20), dp(18), dp(20), dp(8))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(title)
            .setView(content)
            .setPositiveButton("TUTUP", null)
            .create()

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(15, 15, 15))
                    setStroke(dp(1), Color.rgb(55, 55, 55))
                    cornerRadius = dp(12).toFloat()
                }
            )
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                ?.setTextColor(green)
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
            dialog.setCanceledOnTouchOutside(true)
        }
        dialog.show()
    }

    private fun readExportedVideoFps(file: File): Float? {
        // KEY_FRAME_RATE pada MP4 hanya metadata/hint encoder dan sering bernilai
        // 30 walaupun timestamp sampel sebenarnya 60 FPS. Ukur dari PTS setiap frame.
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = index
                    break
                }
            }
            if (videoTrack < 0) return null

            extractor.selectTrack(videoTrack)
            var sampleCount = 0L
            var firstPtsUs = -1L
            var lastPtsUs = -1L
            while (true) {
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0L) break
                if (firstPtsUs < 0L) firstPtsUs = ptsUs
                lastPtsUs = ptsUs
                sampleCount++
                if (!extractor.advance()) break
            }

            val spanUs = lastPtsUs - firstPtsUs
            if (sampleCount >= 2L && spanUs > 0L) {
                val measuredFps = (sampleCount - 1L) * 1_000_000f / spanUs.toFloat()
                Log.i(
                    "CAPCAKE_EXPORT",
                    "OUTPUT_FPS_MEASURED samples=$sampleCount firstPtsUs=$firstPtsUs " +
                        "lastPtsUs=$lastPtsUs spanUs=$spanUs fps=$measuredFps"
                )
                return measuredFps.takeIf { it.isFinite() && it > 0f }
            }
        } catch (error: Exception) {
            Log.w("CAPCAKE_EXPORT", "Gagal mengukur FPS dari timestamp sampel", error)
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
        return null
    }

    private fun saveVideo(file: File): String {
        val outputName = "CAPCAKE_${System.currentTimeMillis()}.mp4"

        val values = ContentValues().apply {

            put(
                MediaStore.Video.Media.DISPLAY_NAME,
                outputName
            )

            put(
                MediaStore.Video.Media.MIME_TYPE,
                "video/mp4"
            )

            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/CAPCAKE"
            )

            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(
            MediaStore.Video.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            ),
            values
        ) ?: throw Exception("Gagal membuat file")

        contentResolver.openOutputStream(uri)?.use { output ->

            file.inputStream().use { input ->
                input.copyTo(output)
            }
        }

        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)

        contentResolver.update(uri, values, null, null)
        return outputName
    }

    // =====================================
    // UTILITIES
    // =====================================

    private fun format(ms: Long): String {

        val seconds = (ms / 1000).coerceAtLeast(0)

        return String.format(
            Locale.US,
            "%02d:%02d",
            seconds / 60,
            seconds % 60
        )
    }

    private fun button(value: String): TextView {

        return TextView(this).apply {
            text = value
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
    }

    private fun showMessage(message: String) {

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun dp(value: Int): Int {

        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onDestroy() {

        saveCurrentProject()
        releaseScrubEngineLifecycleBridge()

        handler.removeCallbacksAndMessages(null)
        exportFinalizeExecutor.shutdown()
        mainStillImageRequestId++
        requestedMainStillImageUri = null
        mainStillImageExecutor.shutdownNow()
        mainStillImageView?.setImageDrawable(null)
        mainStillImageView = null
        mainStillImageCache.evictAll()
        scrubPreviewRequestId++
        scrubPreviewImageView?.setImageDrawable(null)
        scrubPreviewImageView = null
        scrubPreviewCacheIfCreated?.close()
        frameStepReader?.close()
        frameStepReader = null
        reverseFrameStepReader?.close()
        reverseFrameStepReader = null
        dedicatedScrubPlayer?.release()
        dedicatedScrubPlayer = null

        playbackListener?.let {
            player.removeListener(it)
        }

        audioPlayers.values.forEach { it.release() }
        audioPlayers.clear()
        clearOverlayPreviewSessions()
        glTransitionPreviewSession?.release()
        glTransitionPreviewSession = null
        glTransitionPreviewView = null
        player.release()

        super.onDestroy()
    }
}


// ========================================
// VIDEO TIMELINE
// ========================================

class TimelineView(
    context: android.content.Context,
    private val controller: SharedTimelineController,
    private val videoClips: VideoClipManager,
    private val thumbnailProjectId: String,
    private val onTransitionClick: (VideoTransition) -> Unit,
    private val onChange: (Long) -> Unit,
    private val onTap: (VideoClip?) -> Unit,
    private val onViewportChanged: () -> Unit,
    private val onPreviewMoveClip: (String, Long) -> Unit,
    private val onMoveClip: (String, Long) -> Unit,
    private val onNavigateToPosition: (Long) -> Unit,
    private val onTrimClip: (String, Long, Long) -> Unit,
    private val onFlingPreview: (Long, ScrubMode) -> Unit = { position, _ -> onChange(position) },
    private val onFlingSettled: (Long) -> Unit = onChange
) : View(context) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    // RectF dipakai ulang agar onDraw tidak membuat banyak objek sementara.
    private val clipFillRect = RectF()
    private val thumbnailDestinationRect = RectF()
    private val clipBorderRect = RectF()
    private val leftHandleRect = RectF()
    private val rightHandleRect = RectF()

    private var duration: Long
        get() = controller.durationMs
        set(value) {
            controller.durationMs = value
        }

    private var position: Long
        get() = controller.positionMs
        set(value) {
            controller.positionMs = value
        }

    private var pixelsPerMs: Float
        get() = controller.pixelsPerMs
        set(value) {
            controller.pixelsPerMs = value
        }

    private var offset: Float
        get() = controller.offsetPx
        set(value) {
            controller.offsetPx = value
        }

    private var initialized = false
    private var navigationAnimator: android.animation.ValueAnimator? = null
    private var isNavigatingToClip = false

    /**
     * True jika playhead saat ini berada di rentang klip yang dipilih.
     * Pemilihan klip yang sedang diputar tidak boleh menggeser timeline.
     */
    fun isPlayheadInsideClip(clip: VideoClip): Boolean {
        val currentPosition = controller.positionMs
        return currentPosition >= clip.timelineStartMs &&
            currentPosition < clip.timelineEndMs
    }

    /**
     * Navigasi seleksi dibuat simetris:
     * - Klip terpilih berada di kanan playhead: berhenti di awal klip.
     * - Klip terpilih berada di kiri playhead: berhenti di akhir klip.
     * Dengan begitu batas klip yang menghadap playhead menyentuh garis playhead.
     */
    fun navigateToClipBoundary(clip: VideoClip) {
        if (videoClips.find(clip.id) == null) return
        navigateToTimeRange(clip.timelineStartMs, clip.timelineEndMs)
    }

    /**
     * Memusatkan playhead pada batas clip dari video utama maupun layer tambahan.
     * Semua layer membaca offset controller yang sama sehingga bergerak serempak.
     */
    fun navigateToTimeRange(startTimeMs: Long, endTimeMs: Long) {
        if (width <= 0 || endTimeMs <= startTimeMs) return

        // Batalkan navigasi sebelumnya sebelum mengevaluasi clip baru.
        navigationAnimator?.cancel()
        navigationAnimator = null
        isNavigatingToClip = false

        val currentPosition = controller.positionMs
        val targetPosition = when {
            currentPosition < startTimeMs -> startTimeMs
            currentPosition >= endTimeMs ->
                (endTimeMs - 1L).coerceAtLeast(startTimeMs)
            else -> return
        }
        val startPosition = currentPosition.toFloat()
        val endPosition = targetPosition.toFloat()
        val startOffset = controller.offsetPx
        val endOffset = (targetPosition * pixelsPerMs -
            controller.viewportWidthPx / 2f)
        isNavigatingToClip = true
        navigationAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { animator ->
                val fraction = animator.animatedValue as Float
                controller.positionMs = (startPosition +
                    (endPosition - startPosition) * fraction).toLong()
                controller.offsetPx = startOffset + (endOffset - startOffset) * fraction
                controller.clampOffset()
                postInvalidateOnAnimation()
                // Seluruh layer harus menggambar ulang karena offset controller berubah.
                onViewportChanged()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // Jangan biarkan animasi yang dibatalkan menimpa tujuan navigasi terbaru.
                    if (!isNavigatingToClip) return
                    controller.positionMs = targetPosition
                    controller.offsetPx = endOffset
                    controller.clampOffset()
                    isNavigatingToClip = false
                    navigationAnimator = null
                    invalidate()
                    onViewportChanged()
                    // Satu seek akhir saja; jangan seek setiap frame animasi.
                    onNavigateToPosition(targetPosition)
                }

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    isNavigatingToClip = false
                }
            })
            start()
        }
    }

    private var lastX = 0f
    private var downX = 0f
    private var downY = 0f

    // Momentum khusus swipe timeline utama. UI bergerak mandiri; permintaan preview
    // dibatasi agar decoder tidak dipaksa mengejar setiap frame animasi.
    private var scrubVelocityTracker: VelocityTracker? = null
    private var scrubFlingScroller: android.widget.OverScroller? = null
    private var scrubFlingLastX = 0
    private var scrubFlingFinalX = 0
    private var scrubFlingLastDisplayX = 0
    private var scrubFlingSampleIndex = 0
    private var scrubFlingPreviewCount = 0
    // Pola Fast Swipe identik dengan standalone #450:
    // empat waypoint awal, lalu tail preview 100/66/50ms menjelang landing.
    private val scrubFlingSampleFractions = floatArrayOf(0.10f, 0.30f, 0.52f, 0.68f)
    private var scrubFlingStartedAtMs = 0L
    private var scrubFlingEstimatedDurationMs = 0L
    private var scrubFlingLastLandingPreviewAtMs = 0L
    private var scrubFlingLastPreviewMs = Long.MIN_VALUE
    private val scrubFlingRunnable = object : Runnable {
        override fun run() {
            val scroller = scrubFlingScroller ?: return
            if (scroller.computeScrollOffset()) {
                val rawX = scroller.currX
                // Jaga lintasan visual tetap monoton seperti standalone #450.
                val displayX = when {
                    scrubFlingFinalX > scrubFlingLastX -> maxOf(rawX, scrubFlingLastDisplayX)
                    scrubFlingFinalX < scrubFlingLastX -> minOf(rawX, scrubFlingLastDisplayX)
                    else -> rawX
                }
                scrubFlingLastDisplayX = displayX
                controller.offsetPx = displayX.toFloat() - width / 2f
                controller.clampOffset()
                controller.positionMs = centerTime().coerceIn(0L, duration)

                val totalDistance = kotlin.math.abs(scrubFlingFinalX - scrubFlingLastX)
                val travelled = kotlin.math.abs(rawX - scrubFlingLastX)
                val progress = if (totalDistance > 0) {
                    (travelled.toFloat() / totalDistance.toFloat()).coerceIn(0f, 1f)
                } else 1f

                // Waypoint awal berdasarkan persentase jarak; semuanya tetap FAST_SWIPE.
                var selectedIndex = -1
                while (scrubFlingSampleIndex < scrubFlingSampleFractions.size &&
                    progress >= scrubFlingSampleFractions[scrubFlingSampleIndex]
                ) {
                    selectedIndex = scrubFlingSampleIndex
                    scrubFlingSampleIndex++
                }
                if (selectedIndex >= 0) {
                    val fraction = scrubFlingSampleFractions[selectedIndex]
                    val candidateX = scrubFlingLastX +
                        ((scrubFlingFinalX - scrubFlingLastX) * fraction).roundToInt()
                    val candidateMs = (candidateX / pixelsPerMs.coerceAtLeast(0.000001f))
                        .roundToLong().coerceIn(0L, duration)
                    if (candidateMs != scrubFlingLastPreviewMs) {
                        scrubFlingLastPreviewMs = candidateMs
                        onFlingPreview(candidateMs, ScrubMode.FAST_SWIPE)
                        scrubFlingPreviewCount++
                    }
                }

                // Mulai memperpadat preview lebih awal dan ikuti kemampuan decoder.
                // Di ekor landing, interval 33ms cukup rapat tanpa membanjiri antrean.
                val elapsedMs = (android.os.SystemClock.uptimeMillis() - scrubFlingStartedAtMs)
                    .coerceAtLeast(0L)
                val remainingMs = (scrubFlingEstimatedDurationMs - elapsedMs).coerceAtLeast(0L)
                if (remainingMs <= 3_500L) {
                    val now = android.os.SystemClock.uptimeMillis()
                    val intervalMs = when {
                        remainingMs <= 500L -> 24L
                        remainingMs <= 1_000L -> 33L
                        else -> 50L
                    }
                    if (scrubFlingLastLandingPreviewAtMs == 0L ||
                        now - scrubFlingLastLandingPreviewAtMs >= intervalMs
                    ) {
                        scrubFlingLastLandingPreviewAtMs = now
                        val candidateMs = (displayX / pixelsPerMs.coerceAtLeast(0.000001f))
                            .roundToLong().coerceIn(0L, duration)
                        if (candidateMs != scrubFlingLastPreviewMs) {
                            scrubFlingLastPreviewMs = candidateMs
                            onFlingPreview(candidateMs, ScrubMode.FAST_SWIPE)
                            scrubFlingPreviewCount++
                        }
                    }
                }

                invalidate()
                onViewportChanged()
                postOnAnimation(this)
            } else {
                scrubFlingScroller = null
                // Landing final tetap memakai endpoint prediksi dan satu SETTLE_EXACT.
                controller.offsetPx = scrubFlingFinalX.toFloat() - width / 2f
                controller.clampOffset()
                controller.positionMs = centerTime().coerceIn(0L, duration)
                val finalPosition = controller.positionMs
                scrubFlingLastPreviewMs = finalPosition
                onFlingSettled(finalPosition)
                removeCallbacks(scrubSettleRunnable)
                postDelayed(scrubSettleRunnable, 140L)
                scrubFlingLastLandingPreviewAtMs = 0L
            }
        }
    }

    /** Momentum masih aktif sampai OverScroller benar-benar selesai. */
    fun isScrubFlingActive(): Boolean = scrubFlingScroller?.isFinished == false

    /**
     * Sentuhan pada ruang kosong saat momentum berjalan berfungsi sebagai rem.
     * Klip dan tombol transisi tetap mempertahankan fungsi sentuh normalnya.
     */
    private fun shouldBrakeScrubFlingAt(x: Float, y: Float): Boolean {
        if (!isScrubFlingActive()) return false

        val trackTop = 27f * density
        val trackBottom = 92f * density
        if (y in trackTop..trackBottom) {
            val tappedTime = controller.xToTime(x)
            val hitClip = videoClips.clips.firstOrNull {
                tappedTime >= it.timelineStartMs && tappedTime < it.timelineEndMs
            }
            if (hitClip != null) return false

            // Jangan mengambil alih tombol transisi di antara dua klip.
            val clipsOnScreen = displayedClipPositions()
            for (index in 0 until (clipsOnScreen.size - 1).coerceAtLeast(0)) {
                val (leftClip, leftStart) = clipsOnScreen[index]
                val seamX = timeToX(leftStart + leftClip.timelineDurationMs)
                if (kotlin.math.abs(x - seamX) <= 12f * density) return false
            }
        }
        return true
    }

    /**
     * Ketukan pada area kosong di bawah layer menghentikan momentum timeline
     * tepat pada frame yang sedang terlihat, tanpa menjalankan landing lama.
     */
    fun brakeScrubFlingFromEmptyArea(): Boolean {
        if (!isScrubFlingActive()) return false
        scrubFlingScroller?.forceFinished(true)
        scrubFlingScroller = null
        removeCallbacks(scrubFlingRunnable)
        removeCallbacks(scrubSettleRunnable)
        scrubVelocityTracker?.recycle()
        scrubVelocityTracker = null
        isScrubbingTimeline = false
        invalidate()
        Log.i(
            "SCRUB_ENGINE",
            "FLING_BRAKED source=EMPTY_AREA positionMs=" + controller.positionMs +
                " offsetPx=" + controller.offsetPx
        )
        return true
    }

    /** Hentikan momentum/settle timeline sebelum frame-step mengambil alih. */
    fun cancelScrubMotionForFrameStep() {
        scrubFlingScroller?.forceFinished(true)
        scrubFlingScroller = null
        removeCallbacks(scrubFlingRunnable)
        removeCallbacks(scrubSettleRunnable)
        scrubVelocityTracker?.recycle()
        scrubVelocityTracker = null
    }

    private fun startTimelineFling(velocityX: Float) {
        // Aktifkan momentum juga pada swipe sedang. Ambang 420 dp/s
        // membuat banyak pelepasan jari langsung berhenti tanpa inersia.
        val densityScale = density.coerceAtLeast(0.1f)
        val velocityDp = kotlin.math.abs(velocityX) / densityScale
        if (velocityDp < 120f) {
            Log.i(
                "SCRUB_ENGINE",
                "FLING_REJECTED velocityPx=$velocityX velocityDp=$velocityDp thresholdDp=120"
            )
            return
        }

        // Perbandingan menunjukkan jarak momentum CUPCAKE asli sekitar 1/2
        // Scrub Engine untuk swipe setara. Travel OverScroller ~ velocity^2;
        // faktor sqrt(2) mengoreksi jarak tanpa mengubah drag langsung/landing.
        val velocityPx = velocityX * 1.41421356f
        scrubFlingScroller?.forceFinished(true)
        removeCallbacks(scrubFlingRunnable)
        // Ikuti profil standalone Scrub Engine #450: gunakan friction default
        // OverScroller Android, sehingga kurva deselerasi tidak berubah menjadi
        // gerak konstan yang lalu berhenti mendadak.
        val scroller = android.widget.OverScroller(context)
        scrubFlingScroller = scroller
        scrubFlingLastX = 0
        scrubFlingFinalX = 0
        scrubFlingLastDisplayX = 0
        scrubFlingSampleIndex = 0
        scrubFlingPreviewCount = 0
        // OverScroller works in absolute timeline pixels just like standalone
        // #450. Bounds match SharedTimelineController so it decelerates naturally
        // at the real project edges instead of being abruptly clamped by the view.
        val startScrollX = (controller.offsetPx + width / 2f)
            .roundToInt().coerceAtLeast(0)
        val maxScrollX = (duration.toDouble() * pixelsPerMs.toDouble())
            .coerceIn(0.0, Int.MAX_VALUE.toDouble()).roundToInt()
            .coerceAtLeast(startScrollX)
        scrubFlingStartedAtMs = android.os.SystemClock.uptimeMillis()
        scrubFlingLastLandingPreviewAtMs = 0L
        scrubFlingLastPreviewMs = controller.positionMs
        scrubFlingLastX = startScrollX
        scrubFlingLastDisplayX = startScrollX
        scroller.fling(
            startScrollX, 0,
            -velocityPx.toInt(), 0,
            0, maxScrollX,
            0, 0
        )
        scrubFlingFinalX = scroller.finalX
        Log.i(
            "SCRUB_ENGINE",
            "FLING_PROFILE rawVelocityPx=$velocityX adjustedVelocityPx=$velocityPx " +
                "velocityDp=$velocityDp startX=$startScrollX finalX=${scroller.finalX} " +
                "travelPx=${kotlin.math.abs(scroller.finalX - startScrollX)} " +
                "friction=ANDROID_DEFAULT"
        )
        // Estimasi durasi deceleration dari jarak prediksi dan velocity awal,
        // sama seperti perhitungan standalone #450.
        // Estimate duration from fling travel distance, not absolute finalX.
        // Absolute timeline coordinates would inflate the estimate and delay
        // the adaptive landing-tail previews on projects with a large offset.
        scrubFlingEstimatedDurationMs = if (kotlin.math.abs(velocityPx) > 0f) {
            (kotlin.math.abs(scroller.finalX - startScrollX).toDouble() * 2_000.0 /
                kotlin.math.abs(velocityPx).toDouble()).toLong().coerceAtLeast(1L)
        } else 0L
        postOnAnimation(scrubFlingRunnable)
    }

    /** Gunakan profil fling timeline utama dari gesture area timeline lainnya. */
    fun startExternalTimelineFling(velocityX: Float) {
        startTimelineFling(velocityX)
    }

    private var moved = false
    // Menandai sentuhan yang dipakai untuk menghentikan momentum, bukan memilih klip.
    private var scrubBrakeGesture = false
    private var isSelected = false
    private var selectedClipId: String? = null

    // Drag klip memakai long-press; toleransi gerak kecil mencegah sentuhan HP
    // membatalkan long-press terlalu dini.
    private var pressedClip: VideoClip? = null
    private var pointerDown = false
    // Setelah pinch zoom dimulai, gerakan satu jari yang tersisa tidak boleh dianggap scrub.
    private var isPinchGesture = false
    private var isDraggingClip = false
    private var isScrubbingTimeline = false
    // Tahan sinkronisasi dari player sebentar setelah jari dilepas.
    // Seek lama dari Media3 tidak boleh mengembalikan viewport ke posisi sebelumnya.
    private val scrubSettleRunnable = Runnable {
        isScrubbingTimeline = false
        invalidate()
    }
    // Posisi awal jari dan klip dikunci saat sentuhan dimulai.
    // Target drag dihitung dari selisih gerakan jari, bukan xToTime(),
    // agar perubahan offset/playhead tidak menarik klip kembali.
    private var dragDownX = 0f
    private var dragInitialStartMs = 0L
    private var dragTargetStartMs = 0L
    private var lastDragPreviewAt = 0L
    private var lastDragPreviewTargetMs = Long.MIN_VALUE
    private var dragSnapTargetMs: Long? = null
    private var trimClipId: String? = null
    private var trimEdge: Int = 0 // -1 = kiri, +1 = kanan
    private var trimDeltaMs: Long = 0L
    private var trimDownX: Float = 0f
    private var trimOriginOffsetPx = 0f
    private var lastTrimDrawDiagnosticMs = 0L
    private val trimAutoScroller = TimelineEdgeAutoScroller(this, controller, onScrolled = { fingerX ->
        trimDeltaMs = ((fingerX - trimDownX + controller.offsetPx - trimOriginOffsetPx) /
            pixelsPerMs.coerceAtLeast(0.000001f)).toLong()
        controller.onDiagnostic?.invoke(
            "TRIM_VIEWPORT_UPDATE fingerX=$fingerX offset=${controller.offsetPx} " +
                "deltaMs=$trimDeltaMs width=$width shown=$isShown visibility=$visibility"
        )
        invalidate()
        onViewportChanged()
    })
    private val dragLongPress = Runnable {
        if (pointerDown && pressedClip != null) {
            isDraggingClip = true
            moved = true
            dragTargetStartMs = pressedClip!!.timelineStartMs
            invalidate()
        }
    }

    private data class ThumbnailSet(val frames: List<Bitmap>, val durationMs: Long)
    private val thumbnailSets = mutableMapOf<String, ThumbnailSet>()

    // Video frames are requested only for tiles currently drawn in the viewport.
    private data class ThumbnailRequest(
        val clipId: String,
        val uri: Uri,
        val timeMs: Long,
        val key: String,
        val prioritize: Boolean,
        val viewportGeneration: Long
    )
    private val thumbnailFrameCache = object : java.util.LinkedHashMap<String, Bitmap>(256, 0.75f, true) {}
    private val thumbnailDurations = mutableMapOf<String, Long>()
    private val persistentThumbnailDirectory = File(
        context.filesDir,
        "timeline_thumbnails/${thumbnailProjectId}"
    )
    private val thumbnailRequestLock = Any()
    private val thumbnailRequests = java.util.ArrayDeque<ThumbnailRequest>()
    private val thumbnailPendingKeys = mutableSetOf<String>()
    private val deletedThumbnailClipIds = mutableSetOf<String>()
    private var thumbnailWorkerScheduled = false
    private var thumbnailViewportGeneration = 0L
    private var lastThumbnailViewportSignature = ""
    private val maxCachedVideoThumbnails = 240
    private val maxPendingPreloadThumbnails = 48

    private val transitionHitBoxes = mutableListOf<Pair<RectF, VideoTransition>>()
    private var pressedTransition: VideoTransition? = null
    // Kotak tombol transisi dipakai ulang setiap onDraw agar tidak membuat RectF baru.
    private val transitionRectPool = mutableListOf<RectF>()

    private val green = Color.rgb(24, 213, 138)

    private val executor = Executors.newSingleThreadExecutor()
    // =====================================
    // PINCH ZOOM
    // =====================================

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {

            override fun onScaleBegin(
                detector: ScaleGestureDetector
            ): Boolean {
                return true
            }

            override fun onScale(
                detector: ScaleGestureDetector
            ): Boolean {

                controller.zoomAroundPlayhead(detector.scaleFactor)

                invalidate()
                onViewportChanged()

                return true
            }
        }
    )

    init {
        setBackgroundColor(Color.rgb(27, 27, 27))
    }

    // =====================================
    // SELECTION
    // =====================================

    fun updateSelection(selected: Boolean) {
        isSelected = selected
        invalidate()
    }

    fun selectClip(clipId: String?) {
        selectedClipId = clipId
        invalidate()
    }

    // =====================================
    // DURATION
    // =====================================

    fun setDuration(
        duration: Long,
        startPosition: Long
    ) {

        controller.setDuration(duration)

        position = startPosition.coerceIn(
            0L,
            duration.coerceAtLeast(0L)
        )
        // TimelineView menyimpan posisi lokal, sedangkan semua track membaca
        // posisi dari SharedTimelineController. Sinkronkan keduanya setiap kali
        // durasi/posisi proyek berubah (termasuk saat membuat proyek baru).
        // Jangan memanggil setPosition() di sini karena fungsi itu langsung
        // menggeser viewport dan dapat mengganggu auto-scroll saat trim.
        controller.positionMs = position

        if (width > 0 && duration > 0) {
            // Jangan reset zoom ketika undo/redo atau durasi klip berubah.
            if (!initialized) initializeScale()
            // Selama trim, perubahan durasi harus mempertahankan offset yang
            // sedang digerakkan auto-scroll; centerPlayhead akan menariknya
            // kembali ke posisi playhead dan membuat timeline tampak bergetar.
            if (!controller.trimAutoScrollActive) {
                controller.centerPlayhead()
            }
        }

        invalidate()
        onViewportChanged()
    }

    private fun initializeScale() {

        if (width <= 0 || duration <= 0) return

        // Default: 15 detik memenuhi lebar layar.
        pixelsPerMs = width.toFloat() / 15_000f

        initialized = true
    }

    // =====================================
    // VIEW SIZE
    // =====================================

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int
    ) {

        super.onSizeChanged(w, h, oldw, oldh)

        val oldScale = pixelsPerMs

        val currentTime =
            if (oldw > 0 && oldScale > 0f) {
                (offset + oldw / 2f) / oldScale
            } else {
                position.toFloat()
            }

        controller.viewportWidthPx = w.toFloat()

        if (duration > 0) {

            if (!initialized || oldw == 0) {

                initializeScale()

                controller.centerPlayhead()

            } else {

                offset =
                    currentTime * pixelsPerMs - w / 2f

                clampOffset()
            }
        }

        invalidate()
        onViewportChanged()
    }

    // =====================================
    // THUMBNAILS
    // =====================================

    fun loadImageThumbnail(uri: Uri) {
        executor.execute {
            val thumbnailWidth = dp(160).coerceAtLeast(1)
            val thumbnailHeight = dp(96).coerceAtLeast(1)
            val bitmap = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= thumbnailWidth &&
                    bounds.outHeight / (sample * 2) >= thumbnailHeight) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                }?.let { decoded ->
                    Bitmap.createScaledBitmap(decoded, thumbnailWidth, thumbnailHeight, true)
                        .also { if (it !== decoded && !decoded.isRecycled) decoded.recycle() }
                }
            }.getOrNull()
            post {
                val frames = bitmap?.let { listOf(it) }.orEmpty()
                thumbnailSets.put(uri.toString(), ThumbnailSet(frames, 5_000L))
                    ?.frames?.forEach { old -> if (!old.isRecycled) old.recycle() }
                invalidate()
            }
        }
    }

    private fun thumbnailFileFor(clipId: String, sourceTimeMs: Long): File {
        val safeClipId = clipId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(File(persistentThumbnailDirectory, safeClipId), "${sourceTimeMs.coerceAtLeast(0L)}.jpg")
    }

    /** Remove only the persistent and in-memory thumbnails belonging to a deleted clip. */
    fun deleteClipThumbnailCache(clipId: String?) {
        if (clipId.isNullOrBlank()) return
        synchronized(thumbnailRequestLock) {
            deletedThumbnailClipIds.add(clipId)
            val iterator = thumbnailRequests.iterator()
            while (iterator.hasNext()) {
                val request = iterator.next()
                if (request.clipId == clipId) {
                    iterator.remove()
                    thumbnailPendingKeys.remove(request.key)
                }
            }
        }
        File(persistentThumbnailDirectory, clipId.replace(Regex("[^A-Za-z0-9_-]"), "_"))
            .deleteRecursively()
        val prefix = "$clipId#"
        val iterator = thumbnailFrameCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.startsWith(prefix)) {
                if (!entry.value.isRecycled) entry.value.recycle()
                iterator.remove()
            }
        }
    }

    /** Register duration; video frames are extracted on demand from visible tiles. */
    fun loadThumbnails(uri: Uri, videoDuration: Long) {
        post {
            thumbnailDurations[uri.toString()] = videoDuration.coerceAtLeast(1L)
            invalidate()
        }
    }

    private fun updateThumbnailViewportGeneration(
        visibleStartMs: Long,
        visibleEndMs: Long,
        tileDurationMs: Long
    ) {
        val safeTile = tileDurationMs.coerceAtLeast(1L)
        val signature = "${visibleStartMs.coerceAtLeast(0L) / safeTile}:" +
            "${visibleEndMs.coerceAtLeast(0L) / safeTile}:$safeTile"
        if (signature == lastThumbnailViewportSignature) return
        lastThumbnailViewportSignature = signature
        synchronized(thumbnailRequestLock) {
            thumbnailViewportGeneration++
            val iterator = thumbnailRequests.iterator()
            while (iterator.hasNext()) {
                val request = iterator.next()
                if (!request.prioritize) {
                    iterator.remove()
                    thumbnailPendingKeys.remove(request.key)
                }
            }
        }
    }

    private fun requestVideoThumbnail(
        clipId: String,
        uri: Uri,
        sourceTimeMs: Long,
        prioritize: Boolean = true
    ) {
        val safeTimeMs = sourceTimeMs.coerceAtLeast(0L)
        // Identitas cache mengikuti project + clip, bukan URI sumber.
        val key = "$clipId#$safeTimeMs"
        if (clipId in deletedThumbnailClipIds || thumbnailFrameCache.containsKey(key)) return

        var startWorker = false
        synchronized(thumbnailRequestLock) {
            if (key in thumbnailPendingKeys || clipId in deletedThumbnailClipIds) return
            if (!prioritize &&
                thumbnailRequests.count { !it.prioritize } >= maxPendingPreloadThumbnails
            ) return
            thumbnailPendingKeys.add(key)
            val request = ThumbnailRequest(
                clipId, uri, safeTimeMs, key, prioritize, thumbnailViewportGeneration
            )
            // Thumbnail viewport selalu mendahului pekerjaan preload di luar layar.
            if (prioritize) thumbnailRequests.addFirst(request)
            else thumbnailRequests.addLast(request)
            if (!thumbnailWorkerScheduled) {
                thumbnailWorkerScheduled = true
                startWorker = true
            }
        }
        if (startWorker) executor.execute { processVideoThumbnailRequests() }
    }

    /**
     * Siapkan thumbnail di luar viewport. Jarak preload adalah dua kali durasi
     * layar pada setiap sisi, sehingga saat timeline digeser area berikutnya
     * biasanya sudah memiliki frame. Sampling memakai skala zoom yang aktif.
     */
    private fun preloadThumbnailRange(
        clip: VideoClip,
        clipStartMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        tileDurationMs: Long,
        sourceDurationMs: Long,
        sourceUri: Uri
    ) {
        val clipEndMs = clipStartMs + clip.timelineDurationMs
        var tileTime = maxOf(rangeStartMs, clipStartMs)
        val end = minOf(rangeEndMs, clipEndMs)
        if (tileTime >= end) return

        // Selaraskan grid ke awal klip agar cache tetap dapat dipakai saat viewport bergerak.
        val relative = (tileTime - clipStartMs).coerceAtLeast(0L)
        tileTime = clipStartMs + (relative / tileDurationMs) * tileDurationMs
        while (tileTime < end) {
            val sampleTime = minOf(clipEndMs - 1L, tileTime + tileDurationMs / 2L)
            val sourceTime = clip.sourceStartMs +
                ((sampleTime - clipStartMs).coerceAtLeast(0L) *
                    clip.speed.coerceIn(0.25f, 4f)).toLong()
            val cacheStepMs = minOf(500L, maxOf(100L, tileDurationMs / 2L))
            val cacheTime = ((sourceTime.coerceAtLeast(0L) + cacheStepMs / 2L) /
                cacheStepMs) * cacheStepMs
            if (sourceDurationMs > 0L && sourceTime < sourceDurationMs) {
                requestVideoThumbnail(
                    clip.id,
                    sourceUri,
                    cacheTime.coerceAtMost(sourceDurationMs - 1L),
                    prioritize = false
                )
            }
            tileTime += tileDurationMs
        }
    }

    /** Reuse retrievers per URI while draining the background request queue. */
    private fun processVideoThumbnailRequests() {
        val retrievers = mutableMapOf<String, MediaMetadataRetriever>()
        try {
            while (true) {
                val request = synchronized(thumbnailRequestLock) {
                    if (thumbnailRequests.isEmpty()) {
                        thumbnailWorkerScheduled = false
                        null
                    } else thumbnailRequests.removeFirst()
                } ?: break

                val requestIsCurrent = synchronized(thumbnailRequestLock) {
                    request.clipId !in deletedThumbnailClipIds &&
                        (request.prioritize || request.viewportGeneration == thumbnailViewportGeneration)
                }
                if (!requestIsCurrent) {
                    synchronized(thumbnailRequestLock) { thumbnailPendingKeys.remove(request.key) }
                    continue
                }

                var resultBitmap: Bitmap? = null
                try {
                    val thumbW = dp(80).coerceAtLeast(1)
                    val thumbH = dp(48).coerceAtLeast(1)
                    val diskFile = thumbnailFileFor(request.clipId, request.timeMs)
                    // Selalu coba cache disk lebih dahulu; ekstraksi hanya jika belum ada.
                    val cachedBitmap = if (diskFile.isFile && diskFile.length() > 0L) {
                        BitmapFactory.decodeFile(diskFile.absolutePath)
                    } else null
                    if (cachedBitmap != null) {
                        resultBitmap = cachedBitmap
                    } else {
                        val uriKey = request.uri.toString()
                        val retriever = retrievers.getOrPut(uriKey) {
                            MediaMetadataRetriever().apply { setDataSource(context, request.uri) }
                        }
                        val extracted = if (android.os.Build.VERSION.SDK_INT >= 27) {
                            retriever.getScaledFrameAtTime(
                                request.timeMs * 1000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                thumbW, thumbH
                            )
                        } else {
                            retriever.getFrameAtTime(
                                request.timeMs * 1000L,
                                MediaMetadataRetriever.OPTION_CLOSEST
                            )
                        }
                        if (extracted != null) {
                            resultBitmap = if (extracted.width != thumbW || extracted.height != thumbH) {
                                Bitmap.createScaledBitmap(extracted, thumbW, thumbH, true).also {
                                    if (it !== extracted && !extracted.isRecycled) extracted.recycle()
                                }
                            } else extracted
                            // Simpan frame agar tetap tersedia setelah aplikasi ditutup.
                            resultBitmap?.let { bitmap ->
                                synchronized(thumbnailRequestLock) {
                                    if (request.clipId !in deletedThumbnailClipIds) {
                                        runCatching {
                                            diskFile.parentFile?.mkdirs()
                                            diskFile.outputStream().use { output ->
                                                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // One bad frame must not stop other viewport requests.
                }

                val completedBitmap = resultBitmap
                post {
                    val clipWasDeleted = synchronized(thumbnailRequestLock) {
                        thumbnailPendingKeys.remove(request.key)
                        request.clipId in deletedThumbnailClipIds
                    }
                    if (clipWasDeleted) {
                        completedBitmap?.let { if (!it.isRecycled) it.recycle() }
                        return@post
                    }
                    if (completedBitmap != null && !completedBitmap.isRecycled) {
                        thumbnailFrameCache[request.key] = completedBitmap
                        while (thumbnailFrameCache.size > maxCachedVideoThumbnails) {
                            val oldestKey = thumbnailFrameCache.entries.iterator().next().key
                            val removed = thumbnailFrameCache.remove(oldestKey)
                            if (removed != null && !removed.isRecycled) removed.recycle()
                        }
                    }
                    invalidate()
                }
            }
        } finally {
            retrievers.values.forEach { try { it.release() } catch (_: Exception) {} }
            val restart = synchronized(thumbnailRequestLock) {
                if (thumbnailRequests.isNotEmpty() && !thumbnailWorkerScheduled) {
                    thumbnailWorkerScheduled = true
                    true
                } else {
                    if (thumbnailRequests.isEmpty()) thumbnailWorkerScheduled = false
                    false
                }
            }
            if (restart) executor.execute { processVideoThumbnailRequests() }
        }
    }

    override fun onDetachedFromWindow() {
        // View bisa terlepas sementara dari parent ketika layout/editor diperbarui.
        // Jangan matikan executor atau hapus cache thumbnail di sini: TimelineView
        // masih dapat dipakai lagi dan harus tetap menerima hasil ekstraksi berikutnya.
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int): Int {
        return (value * density).toInt()
    }

    // =====================================
    // SCROLL LIMIT
    // =====================================

    private fun clampOffset() {
        controller.clampOffset()
    }

    // =====================================
    // PLAYER POSITION
    // =====================================

    fun updatePositionFromPlayer(value: Long) {

        // Saat pengguna menggeser timeline, posisi yang benar berasal dari
        // jari (onChange). Callback player bisa datang terlambat dari seek
        // sebelumnya; jika diterapkan, controller.centerPlayhead() akan
        // mengembalikan offset ke waktu lama dan timeline tampak meloncat.
        if (isDraggingClip || isScrubbingTimeline || isNavigatingToClip ||
            trimClipId != null || controller.trimAutoScrollActive ||
            controller.shouldHoldPlayheadForLayerDrag()
        ) return

        controller.setPosition(value)

        // Jadwalkan gambar pada frame layar berikutnya agar gerakan playhead
        // mengikuti VSYNC dan tidak menumpuk invalidate di main thread.
        postInvalidateOnAnimation()
    }

    /**
     * Jalur khusus playback. Gesture aktif tetap memegang viewport, tetapi flag
     * scrub/trim lama setelah ACTION_UP tidak boleh menghentikan auto-scroll.
     */
    fun updatePositionFromPlayback(value: Long) {
        // Playback adalah pemilik tunggal playhead selama player berjalan.
        // Abaikan flag pointer/trim/navigasi yang mungkin tertinggal dari gesture
        // sebelumnya; flag tersebut hanya relevan ketika playback sedang berhenti.
        controller.setPosition(value)
        postInvalidateOnAnimation()
    }

    private fun timeToX(time: Long): Float {
        return controller.timeToX(time)
    }

    /**
     * Saat drag berlangsung, hitung susunan magnetic secara langsung tanpa
     * mengubah data project sampai jari dilepas.
     */
    // Cache posisi dasar klip. Nilai hanya dihitung ulang ketika susunan,
    // durasi, atau posisi timeline klip benar-benar berubah.
    private var cachedClipPositions = emptyList<Pair<VideoClip, Long>>()
    private var cachedClipPositionsKey = Long.MIN_VALUE

    private fun clipPositionsKey(): Long {
        var key = 17L
        videoClips.clips.forEach { clip ->
            key = key * 31L + clip.id.hashCode()
            key = key * 31L + clip.timelineStartMs
            key = key * 31L + clip.timelineDurationMs
        }
        return key * 31L + videoClips.clips.size
    }

    private fun displayedClipPositions(): List<Pair<VideoClip, Long>> {
        if (!isDraggingClip || pressedClip == null) {
            val key = clipPositionsKey()
            if (key != cachedClipPositionsKey) {
                cachedClipPositions = videoClips.clips.map { it to it.timelineStartMs }
                cachedClipPositionsKey = key
            }
            return cachedClipPositions
        }

        // Saat drag, susunan sementara tetap dihitung langsung agar magnetic
        // snapping dan preview posisi klip selalu mengikuti jari.
        val moving = pressedClip!!
        val remaining = videoClips.clips.filter { it.id != moving.id }
        var cursor = 0L
        val compacted = remaining.map { clip ->
            val item = clip to cursor
            cursor += clip.timelineDurationMs
            item
        }
        // Gunakan batas sisip terdekat yang sama dengan proses commit ripple.
        // Dengan begitu posisi sementara tidak melompat ke urutan berbeda.
        val target = dragTargetStartMs.coerceAtLeast(0L)
        var cursorAtBoundary = 0L
        var insertIndex = 0
        var nearestDistance = Long.MAX_VALUE
        for (index in 0..compacted.size) {
            val distance = kotlin.math.abs(cursorAtBoundary - target)
            if (distance < nearestDistance) {
                nearestDistance = distance
                insertIndex = index
            }
            if (index < compacted.size) cursorAtBoundary += compacted[index].first.timelineDurationMs
        }

        val ordered = compacted.map { it.first }.toMutableList()
        ordered.add(insertIndex, moving)

        cursor = 0L
        return ordered.map { clip ->
            val item = clip to cursor
            cursor += clip.timelineDurationMs
            item
        }
    }

    /** Gambar thumbnail berdasarkan waktu sumber klip, bukan berdasarkan posisi layar. */
    private fun drawClipThumbnails(
        canvas: Canvas,
        clip: VideoClip,
        clipStartMs: Long,
        trackTop: Float,
        trackBottom: Float,
        alpha: Int = 255
    ) {
        val clipEndMs = clipStartMs + clip.timelineDurationMs
        val clipLeft = timeToX(clipStartMs)
        val clipRight = timeToX(clipEndMs)

        canvas.save()
        canvas.clipRect(clipLeft, trackTop, clipRight, trackBottom)

        paint.style = Paint.Style.FILL
        paint.alpha = alpha
        paint.color = Color.rgb(43, 105, 85)
        clipFillRect.set(clipLeft, trackTop, clipRight, trackBottom)
        canvas.drawRoundRect(
            clipFillRect,
            5f * density, 5f * density, paint
        )

        val tileWidth = dp(70).toFloat().coerceAtLeast(1f)
        // Tile interval follows pixelsPerMs: zooming in requests denser samples.
        val tileDurationMs = (tileWidth / pixelsPerMs.coerceAtLeast(0.000001f))
            .toLong().coerceAtLeast(1L)
        val visibleStart = controller.xToTime(0f)
        val visibleEnd = controller.xToTime(width.toFloat())
        val localVisibleStart = (visibleStart - clipStartMs).coerceAtLeast(0L)
        val firstTile = localVisibleStart / tileDurationMs
        var tileTime = clipStartMs + firstTile * tileDurationMs
        if (tileTime + tileDurationMs <= visibleStart) tileTime += tileDurationMs

        updateThumbnailViewportGeneration(visibleStart, visibleEnd, tileDurationMs)

        val imageSet = thumbnailSets[clip.sourceUri]
        // Preload di luar viewport mengikuti area yang sedang terlihat.
        // Ini membuat klip berikut/sebelumnya ikut siap sebelum benar-benar masuk layar.
        val viewportDurationMs = (width.toFloat() /
            pixelsPerMs.coerceAtLeast(0.000001f)).toLong().coerceAtLeast(1L)
        val preloadDistanceMs = (viewportDurationMs * 3L / 4L).coerceAtLeast(tileDurationMs)
        val preloadLeftBoundary = (visibleStart - preloadDistanceMs).coerceAtLeast(0L)
        val preloadRightBoundary = minOf(duration, visibleEnd + preloadDistanceMs)
        if (preloadRightBoundary > preloadLeftBoundary) {
            videoClips.clips.forEach { candidate ->
                if (!candidate.isImage) {
                    val candidateStart = candidate.timelineStartMs
                    val candidateEnd = candidateStart + candidate.timelineDurationMs
                    val preloadSourceDuration = thumbnailDurations[candidate.sourceUri]
                        ?: candidate.sourceDurationMs
                    if (preloadSourceDuration > 0L &&
                        candidateEnd > preloadLeftBoundary && candidateStart < preloadRightBoundary
                    ) {
                        preloadThumbnailRange(
                            candidate,
                            candidateStart,
                            maxOf(preloadLeftBoundary, candidateStart),
                            minOf(visibleStart, candidateEnd),
                            tileDurationMs,
                            preloadSourceDuration,
                            Uri.parse(candidate.sourceUri)
                        )
                        preloadThumbnailRange(
                            candidate,
                            candidateStart,
                            maxOf(visibleEnd, candidateStart),
                            minOf(preloadRightBoundary, candidateEnd),
                            tileDurationMs,
                            preloadSourceDuration,
                            Uri.parse(candidate.sourceUri)
                        )
                    }
                }
            }
        }

        // Durasi metadata bisa belum terdaftar untuk clip selain sumber awal.
        // sourceDurationMs pada model clip menjadi fallback agar permintaan tidak terblokir.
        val sourceDuration = thumbnailDurations[clip.sourceUri]
            ?: imageSet?.durationMs
            ?: clip.sourceDurationMs
        val sourceUri = Uri.parse(clip.sourceUri)

        while (tileTime < clipEndMs && tileTime <= visibleEnd) {
            val sampleTime = minOf(clipEndMs - 1L, tileTime + tileDurationMs / 2L)
            val sourceTime = clip.sourceStartMs +
                ((sampleTime - clipStartMs).coerceAtLeast(0L) *
                    clip.speed.coerceIn(0.25f, 4f)).toLong()
            // Sampling time dibulatkan ke bucket 500 ms. Zoom yang berubah-ubah
            // tidak membuat key cache baru untuk setiap selisih beberapa milidetik.
            val cacheStepMs = minOf(500L, maxOf(100L, tileDurationMs / 2L))
            val cacheTime = ((sourceTime.coerceAtLeast(0L) + cacheStepMs / 2L) /
                cacheStepMs) * cacheStepMs
            val tileEnd = minOf(clipEndMs, tileTime + tileDurationMs)
            thumbnailDestinationRect.set(timeToX(tileTime), trackTop, timeToX(tileEnd), trackBottom)
            paint.alpha = alpha

            val imageFrames = imageSet?.frames.orEmpty()
            val bitmap = if (imageFrames.isNotEmpty()) {
                val imageDuration = imageSet?.durationMs?.coerceAtLeast(1L) ?: 1L
                val index = (sourceTime.coerceAtLeast(0L) * imageFrames.size / imageDuration)
                    .toInt().coerceIn(0, imageFrames.lastIndex)
                imageFrames[index]
            } else {
                val frameKey = "${clip.id}#${cacheTime}"
                thumbnailFrameCache[frameKey] ?: run {
                    if (sourceDuration > 0L && sourceTime < sourceDuration) {
                        requestVideoThumbnail(clip.id, sourceUri, cacheTime.coerceAtMost(sourceDuration - 1L))
                    }
                    null
                }
            }
            if (bitmap != null && !bitmap.isRecycled) {
                canvas.drawBitmap(bitmap, null, thumbnailDestinationRect, paint)
            }
            tileTime += tileDurationMs
        }

        paint.alpha = 255
        canvas.restore()
    }

    private fun centerTime(): Long {
        return controller.xToTime(width / 2f)
    }

    // =====================================
    // DRAW
    // =====================================

    override fun onDraw(canvas: Canvas) {

        super.onDraw(canvas)

        // Diagnosis: pastikan offset auto-scroll benar-benar sampai ke View
        // timeline utama dan dipakai saat menggambar, bukan hanya berubah di controller.
        val diagnosticNow = android.os.SystemClock.uptimeMillis()
        if (controller.trimAutoScrollActive && diagnosticNow - lastTrimDrawDiagnosticMs >= 250L) {
            lastTrimDrawDiagnosticMs = diagnosticNow
            val activeTrimClip = videoClips.clips.firstOrNull { it.id == trimClipId }
            val clipStart = activeTrimClip?.timelineStartMs ?: -1L
            val clipEnd = if (activeTrimClip != null) activeTrimClip.timelineEndMs else -1L
            controller.onDiagnostic?.invoke(
                "TRIM_VIEWPORT_DRAW offset=${controller.offsetPx} pps=$pixelsPerMs " +
                    "width=$width height=$height shown=$isShown visibility=$visibility " +
                    "scrollX=$scrollX translationX=$translationX duration=$duration " +
                    "clipStart=$clipStart clipEnd=$clipEnd clipLeft=${if (clipStart >= 0L) timeToX(clipStart) else -1f} " +
                    "clipRight=${if (clipEnd >= 0L) timeToX(clipEnd) else -1f}"
            )
        }

        if (duration <= 0) {

            paint.color = Color.GRAY
            paint.textSize = 12f * density

            canvas.drawText(
                "Pilih video",
                10f,
                height / 2f,
                paint
            )

            return
        }

        // TIME RULER

        paint.color = Color.LTGRAY
        paint.textSize = 10f * density
        paint.strokeWidth = 1f * density

        val visibleStart = controller.xToTime(0f)

        // Jarak label mengikuti lebar layar, bukan angka tetap yang bisa
        // membuat hanya label 00:00 terlihat saat timeline sedang zoom-out.
        val targetLabelSpacingPx = 72f * density
        val rawIntervalMs = (targetLabelSpacingPx /
            pixelsPerMs.coerceAtLeast(0.000001f)).toLong().coerceAtLeast(1000L)
        val intervalUnit = when {
            rawIntervalMs <= 1_000L -> 1_000L
            rawIntervalMs <= 2_000L -> 2_000L
            rawIntervalMs <= 5_000L -> 5_000L
            rawIntervalMs <= 10_000L -> 10_000L
            rawIntervalMs <= 15_000L -> 15_000L
            rawIntervalMs <= 30_000L -> 30_000L
            rawIntervalMs <= 60_000L -> 60_000L
            else -> 60_000L * kotlin.math.ceil(rawIntervalMs / 60_000.0).toLong()
        }

        var time =
            (visibleStart / intervalUnit) * intervalUnit

        while (time <= duration) {

            val x = timeToX(time)

            if (x >= 0 && x <= width) {

                canvas.drawLine(
                    x,
                    5f * density,
                    x,
                    17f * density,
                    paint
                )

                canvas.drawText(
                    formatTime(time),
                    x + 3f,
                    12f * density,
                    paint
                )
            }

            time += intervalUnit
        }

        // VIDEO TRACK

        val trackTop = 27f * density
        val trackBottom = 92f * density
        val left = max(0f, timeToX(0))
        val right = min(width.toFloat(), timeToX(duration))

        paint.color = Color.rgb(43, 43, 43)

        canvas.drawRect(
            0f,
            trackTop,
            width.toFloat(),
            trackBottom,
            paint
        )

        // GAMBAR KLIP: thumbnail melekat pada waktu klip, sehingga ikut bergerak
        // ketika playhead berjalan dan tidak lagi diam di koordinat layar.
        transitionHitBoxes.clear()
        val displayedClips = displayedClipPositions()
        displayedClips.forEachIndexed { index, (videoClip, clipStartMs) ->
            val isLiveTrimming = trimClipId == videoClip.id
            val speed = videoClip.speed.coerceIn(0.25f, 4f)
            val previewSourceDelta = if (isLiveTrimming) (trimDeltaMs * speed).toLong() else 0L
            val previewClip = if (isLiveTrimming && trimEdge < 0) {
                val left = previewSourceDelta.coerceIn(
                    -videoClip.sourceStartMs.coerceAtLeast(0L),
                    (videoClip.durationMs - 1L).coerceAtLeast(0L)
                )
                if (videoClip.isImage) {
                    videoClip.copy(durationMs = (videoClip.durationMs - left).coerceAtLeast(1L))
                } else {
                    videoClip.copy(
                        sourceStartMs = (videoClip.sourceStartMs + left).coerceAtLeast(0L),
                        durationMs = (videoClip.durationMs - left).coerceAtLeast(1L)
                    )
                }
            } else if (isLiveTrimming && trimEdge > 0) {
                if (videoClip.isImage) {
                    // Gambar adalah sumber statis; tepi kanan boleh diperpanjang
                    // melewati durasi default 5 detik tanpa batas durasi sumber.
                    videoClip.copy(durationMs = (videoClip.durationMs + previewSourceDelta).coerceAtLeast(1L))
                } else {
                    val maxDuration = (videoClip.sourceDurationMs - videoClip.sourceStartMs).coerceAtLeast(1L)
                    val newDuration = (videoClip.durationMs + previewSourceDelta)
                        .coerceIn(1L, maxDuration)
                    videoClip.copy(durationMs = newDuration)
                }
            } else videoClip
            // Sisi kanan clip tetap menjadi jangkar saat handle kiri digerakkan.
            // Memperlebar clip menarik tepi kiri ke kiri; memangkas menariknya ke kanan.
            val previewClipStartMs = if (isLiveTrimming && trimEdge < 0) {
                clipStartMs + (videoClip.timelineDurationMs - previewClip.timelineDurationMs)
            } else clipStartMs
            val clipEndMs = previewClipStartMs + previewClip.timelineDurationMs
            val clipLeft = timeToX(previewClipStartMs)
            val clipRight = timeToX(clipEndMs)
            val isMoving = isDraggingClip && videoClip.id == pressedClip?.id

            // Lewati seluruh proses thumbnail dan dekorasi untuk klip yang
            // benar-benar berada di luar viewport. Margin menjaga handle/tepi
            // klip tetap tergambar ketika baru masuk atau keluar layar.
            val visibleMargin = 24f * density
            if (clipRight < -visibleMargin || clipLeft > width + visibleMargin) {
                return@forEachIndexed
            }

            // Thumbnail dan batas clip memakai salinan sementara agar pemendekan
            // maupun pemulihan durasi terlihat mengikuti jari sebelum dilepas.
            drawClipThumbnails(
                canvas,
                previewClip,
                previewClipStartMs,
                trackTop,
                trackBottom,
                if (isMoving) 220 else 255
            )

            paint.alpha = if (isMoving) 230 else 255
            paint.color = if (isMoving || videoClip.id == selectedClipId) green else Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (videoClip.id == selectedClipId || isMoving) {
                3f * density
            } else {
                1f * density
            }
            clipBorderRect.set(clipLeft, trackTop, clipRight, trackBottom)
            canvas.drawRoundRect(
                clipBorderRect,
                4f * density, 4f * density, paint
            )
            paint.alpha = 255
            paint.style = Paint.Style.FILL

            // Handle trim putih pada klip terpilih (non-drag).
            if (videoClip.id == selectedClipId && !isDraggingClip) {
                val handleWidth = 9f * density
                paint.color = Color.WHITE
                leftHandleRect.set(
                    clipLeft, trackTop + 3f * density,
                    clipLeft + handleWidth, trackBottom - 3f * density
                )
                rightHandleRect.set(
                    clipRight - handleWidth, trackTop + 3f * density,
                    clipRight, trackBottom - 3f * density
                )
                canvas.drawRoundRect(leftHandleRect, 2f * density, 2f * density, paint)
                canvas.drawRoundRect(rightHandleRect, 2f * density, 2f * density, paint)
            }

        }

        // Gambar tombol transisi paling akhir agar tidak tertutup clip di sebelah kanan.
        displayedClips.forEachIndexed { index, (videoClip, clipStartMs) ->
            if (index < displayedClips.lastIndex) {
                val next = displayedClips[index + 1].first
                val transition = videoClips.transitionBetween(videoClip.id, next.id)
                    ?: VideoTransition(leftClipId = videoClip.id, rightClipId = next.id)
                val x = timeToX(clipStartMs + videoClip.timelineDurationMs)
                val halfSize = 10.8f * density // 20% lebih besar dari ukuran sebelumnya.
                // Tombol transisi di luar layar tidak perlu digambar atau
                // dimasukkan ke daftar hit-test sampai masuk viewport.
                if (x + halfSize < 0f || x - halfSize > width.toFloat()) {
                    return@forEachIndexed
                }
                val boxIndex = transitionHitBoxes.size
                val box = if (boxIndex < transitionRectPool.size) {
                    transitionRectPool[boxIndex]
                } else {
                    RectF().also { transitionRectPool.add(it) }
                }
                box.set(
                    x - halfSize,
                    (trackTop + trackBottom) / 2f - halfSize,
                    x + halfSize,
                    (trackTop + trackBottom) / 2f + halfSize
                )
                paint.color = Color.WHITE
                canvas.drawRoundRect(box, 3.6f * density, 3.6f * density, paint)
                paint.color = Color.DKGRAY
                paint.textSize = 15.6f * density
                val plusWidth = paint.measureText("+")
                canvas.drawText(
                    "+",
                    x - plusWidth / 2f,
                    box.centerY() + paint.textSize * 0.34f,
                    paint
                )
                transitionHitBoxes.add(box to transition)
            }
        }

        // Garis kuning menandai titik snap saat klip sedang digeser.
        if (isDraggingClip) {
            dragSnapTargetMs?.let { snapTime ->
                val snapX = timeToX(snapTime)
                paint.color = Color.YELLOW
                paint.strokeWidth = 1.5f * density
                canvas.drawLine(snapX, trackTop, snapX, trackBottom, paint)
            }
        }

        // FIXED CENTER PLAYHEAD

        val center = width / 2f

        paint.color = Color.WHITE
        paint.strokeWidth = 2f * density

        canvas.drawLine(
            center,
            0f,
            center,
            height.toFloat(),
            paint
        )

        canvas.drawCircle(
            center,
            23f * density,
            4f * density,
            paint
        )
    }

    // =====================================
    // TOUCH
    // =====================================

    override fun onTouchEvent(event: MotionEvent): Boolean {

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (shouldBrakeScrubFlingAt(event.x, event.y)) {
                // Bekukan posisi yang sedang terlihat; jangan lompat ke koordinat jari.
                scrubFlingScroller?.forceFinished(true)
                scrubFlingScroller = null
                removeCallbacks(scrubFlingRunnable)
                removeCallbacks(scrubSettleRunnable)
                scrubVelocityTracker?.recycle()
                scrubVelocityTracker = VelocityTracker.obtain()
                scrubVelocityTracker?.addMovement(event)
                scrubBrakeGesture = true
                downX = event.x
                downY = event.y
                lastX = event.x
                moved = false
                pointerDown = true
                isPinchGesture = false
                isDraggingClip = false
                pressedClip = null
                pressedTransition = null
                trimClipId = null
                trimEdge = 0
                dragSnapTargetMs = null
                isScrubbingTimeline = true
                scaleDetector.onTouchEvent(event)
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                Log.i(
                    "SCRUB_ENGINE",
                    "FLING_BRAKED positionMs=${controller.positionMs} offsetPx=${controller.offsetPx}"
                )
                return true
            }
            scrubBrakeGesture = false
            scrubFlingScroller?.forceFinished(true)
            scrubFlingScroller = null
            removeCallbacks(scrubFlingRunnable)
            scrubVelocityTracker?.recycle()
            scrubVelocityTracker = VelocityTracker.obtain()
        }
        scrubVelocityTracker?.addMovement(event)
        scaleDetector.onTouchEvent(event)

        // Gesture rem tidak boleh berubah menjadi tap, pemilihan klip, trim, atau long-press.
        if (scrubBrakeGesture) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount != 1 || isPinchGesture) return true
                    if (abs(event.x - downX) > dp(3)) moved = true
                    if (moved) {
                        val dx = event.x - lastX
                        offset -= dx
                        clampOffset()
                        lastX = event.x
                        position = centerTime().coerceIn(0L, duration)
                        onChange(position)
                        invalidate()
                        onViewportChanged()
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    isPinchGesture = true
                    moved = true
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> return true
                MotionEvent.ACTION_UP -> {
                    scrubVelocityTracker?.computeCurrentVelocity(1000)
                    val swipeVelocityX = scrubVelocityTracker?.xVelocity ?: 0f
                    scrubVelocityTracker?.recycle()
                    scrubVelocityTracker = null
                    pointerDown = false
                    if (moved && !isPinchGesture) {
                        removeCallbacks(scrubSettleRunnable)
                        postDelayed(scrubSettleRunnable, 140L)
                        startTimelineFling(swipeVelocityX)
                    } else {
                        isScrubbingTimeline = false
                        removeCallbacks(scrubSettleRunnable)
                    }
                    scrubBrakeGesture = false
                    isPinchGesture = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    scrubVelocityTracker?.recycle()
                    scrubVelocityTracker = null
                    pointerDown = false
                    scrubBrakeGesture = false
                    isScrubbingTimeline = false
                    isPinchGesture = false
                    removeCallbacks(scrubSettleRunnable)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(scrubSettleRunnable)
                // Deteksi tombol transisi langsung saat DOWN. Jangan bergantung pada
                // hit-box hasil onDraw karena redraw bisa belum terjadi saat disentuh.
                pressedTransition = null
                // Area tombol transisi mengikuti ukuran visualnya, bukan radius lebar
                // yang sebelumnya menutupi area handle trim di kedua sisi klip.
                val transitionTouchRadius = 12f * density
                if (event.y in (27f * density)..(92f * density)) {
                    val clipsOnScreen = displayedClipPositions()
                    for (index in 0 until (clipsOnScreen.size - 1).coerceAtLeast(0)) {
                        val (leftClip, leftStart) = clipsOnScreen[index]
                        val (rightClip, _) = clipsOnScreen[index + 1]
                        val seamX = timeToX(leftStart + leftClip.timelineDurationMs)
                        if (kotlin.math.abs(event.x - seamX) <= transitionTouchRadius) {
                            pressedTransition = videoClips.transitionBetween(leftClip.id, rightClip.id)
                                ?: VideoTransition(leftClipId = leftClip.id, rightClipId = rightClip.id)
                            break
                        }
                    }
                }
                // Jangan langsung mengambil alih gesture. Sentuhan yang bergerak
                // tetap diteruskan ke sistem trim/drag; popup hanya dibuka saat tap.
                downX = event.x
                downY = event.y
                lastX = event.x
                dragDownX = event.x
                moved = false
                pointerDown = true
                isPinchGesture = false
                isDraggingClip = false
                dragSnapTargetMs = null
                trimClipId = null
                trimEdge = 0
                trimDeltaMs = 0L
                trimDownX = event.x
                trimOriginOffsetPx = controller.offsetPx

                val trackTop = 27f * density
                val trackBottom = 92f * density
                val tappedTime = controller.xToTime(event.x)
                val hitClip = if (event.y in trackTop..trackBottom) {
                    videoClips.clips.firstOrNull { tappedTime >= it.timelineStartMs && tappedTime < it.timelineEndMs }
                } else null
                // Sinkronkan identitas seleksi sejak awal sentuhan agar border,
                // handle trim, dan hit-test tidak memakai klip yang sebelumnya aktif.
                selectedClipId = hitClip?.id
                invalidate()

                // Handle trim hanya aktif setelah klip dipilih; area sentuh diperlebar agar mudah di HP.
                if (hitClip != null && hitClip.id == selectedClipId) {
                    val leftX = timeToX(hitClip.timelineStartMs)
                    val rightX = timeToX(hitClip.timelineEndMs)
                    val handleHit = 16f * density
                    if (abs(event.x - leftX) <= handleHit) {
                        trimClipId = hitClip.id
                        trimEdge = -1
                    } else if (abs(event.x - rightX) <= handleHit) {
                        trimClipId = hitClip.id
                        trimEdge = 1
                    }
                }

                if (trimClipId == null) {
                    pressedClip = hitClip
                    pressedClip?.let { clip ->
                        dragInitialStartMs = clip.timelineStartMs
                        dragTargetStartMs = clip.timelineStartMs
                        postDelayed(dragLongPress, 250L)
                    }
                } else {
                    pressedClip = null
                    removeCallbacks(dragLongPress)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Kunci gesture sebagai pinch sampai SEMUA jari terangkat.
                isPinchGesture = true
                trimAutoScroller.stop()
                removeCallbacks(dragLongPress)
                pressedClip = null
                trimClipId = null
                moved = true
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                // Jika jari bergerak dari tombol transisi, batalkan kandidat tap.
                // Gesture kemudian diproses normal sebagai trim, drag, atau scrub.
                if (pressedTransition != null &&
                    (abs(event.x - downX) > dp(6) || abs(event.y - downY) > dp(6))
                ) {
                    pressedTransition = null
                }
                // Jari yang tersisa setelah pinch tidak boleh menggeser playhead.
                if (isPinchGesture) return true
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    if (trimClipId != null) {
                        moved = true
                        trimAutoScroller.update(event.x, event.y, event.downTime)
                        val delta = ((event.x - trimDownX + controller.offsetPx - trimOriginOffsetPx) / pixelsPerMs.coerceAtLeast(0.000001f)).toLong()
                        // Trim kiri signed: geser handle ke kiri untuk memulihkan
                        // bagian awal sumber, ke kanan untuk memangkasnya.
                        trimDeltaMs = delta
                        invalidate()
                    } else {
                        if (!isDraggingClip && abs(event.x - downX) > dp(10)) {
                            removeCallbacks(dragLongPress)
                            pressedClip = null
                        }

                        if (isDraggingClip && pressedClip != null) {
                            moved = true
                            val clip = pressedClip!!
                            // Hitung perpindahan dari titik sentuh awal. Jangan memakai
                            // xToTime() di sini karena koordinat timeline bisa berubah
                            // saat playhead/viewport diperbarui selama gesture.
                            val deltaMs = ((event.x - dragDownX) /
                                pixelsPerMs.coerceAtLeast(0.000001f)).toLong()
                            val proposed = (dragInitialStartMs + deltaMs).coerceAtLeast(0L)
                            // Hitung batas sisip setelah klip yang digeser dikeluarkan.
                            // Perhitungan ini sama dengan VideoClipManager saat commit,
                            // sehingga preview sementara dan hasil akhir tidak berbeda arah.
                            val remaining = videoClips.clips.filter { it.id != clip.id }
                            var cursor = 0L
                            var nearestBoundary = 0L
                            var nearestDistance = Long.MAX_VALUE
                            for (index in 0..remaining.size) {
                                val distance = kotlin.math.abs(cursor - proposed)
                                if (distance < nearestDistance) {
                                    nearestDistance = distance
                                    nearestBoundary = cursor
                                }
                                if (index < remaining.size) cursor += remaining[index].timelineDurationMs
                            }
                            dragTargetStartMs = nearestBoundary
                            dragSnapTargetMs = nearestBoundary
                            val now = android.os.SystemClock.uptimeMillis()
                            if (dragTargetStartMs != lastDragPreviewTargetMs &&
                                now - lastDragPreviewAt >= 35L
                            ) {
                                lastDragPreviewTargetMs = dragTargetStartMs
                                lastDragPreviewAt = now
                                onPreviewMoveClip(clip.id, dragTargetStartMs)
                            }
                            invalidate()
                        } else {
                            val dx = event.x - lastX
                            if (abs(event.x - downX) > dp(3)) moved = true
                            if (moved) {
                                isScrubbingTimeline = true
                                offset -= dx
                                clampOffset()
                                lastX = event.x
                                position = centerTime()
                                onChange(position)
                                invalidate()
                                onViewportChanged()
                            }
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                removeCallbacks(dragLongPress)
                return true
            }

            MotionEvent.ACTION_UP -> {
                scrubVelocityTracker?.computeCurrentVelocity(1000)
                val swipeVelocityX = scrubVelocityTracker?.xVelocity ?: 0f
                val wasTrimGesture = trimClipId != null
                val wasClipDrag = isDraggingClip
                scrubVelocityTracker?.recycle()
                scrubVelocityTracker = null
                pointerDown = false
                val tappedTransition = pressedTransition
                pressedTransition = null
                if (tappedTransition != null) {
                    if (!moved && !isPinchGesture) onTransitionClick(tappedTransition)
                    pressedClip = null
                    trimClipId = null
                    removeCallbacks(dragLongPress)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
                // Jangan langsung melepas kunci scrub. Callback seek player dapat
                // datang terlambat dan menggeser timeline kembali setelah jari lepas.
                if (isScrubbingTimeline) {
                    removeCallbacks(scrubSettleRunnable)
                    postDelayed(scrubSettleRunnable, 140L)
                }
                removeCallbacks(dragLongPress)

                // Pinch selesai hanya saat pointer terakhir terangkat. Abaikan ACTION_UP
                // agar posisi preview tidak ikut berubah setelah zoom.
                if (isPinchGesture) {
                    isPinchGesture = false
                    pressedClip = null
                    trimClipId = null
                    isDraggingClip = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }

                trimAutoScroller.stop()
                if (trimClipId != null) {
                    val id = trimClipId!!
                    val leftDelta = if (trimEdge < 0) trimDeltaMs else 0L
                    val rightDelta = if (trimEdge > 0) trimDeltaMs else 0L
                    trimClipId = null
                    trimEdge = 0
                    if (leftDelta != 0L || rightDelta != 0L) onTrimClip(id, leftDelta, rightDelta)
                } else if (isDraggingClip && pressedClip != null) {
                    val clipId = pressedClip!!.id
                    val target = dragTargetStartMs
                    isDraggingClip = false
                    pressedClip = null
                    dragSnapTargetMs = null
                    onMoveClip(clipId, target)
                    invalidate()
                } else if (!moved && !scaleDetector.isInProgress) {
                    val transition = transitionHitBoxes.firstOrNull { (rect, _) ->
                        rect.contains(event.x, event.y)
                    }?.second
                    if (transition != null) {
                        onTransitionClick(transition)
                    } else {
                        val trackTop = 27f * density
                        val trackBottom = 92f * density
                        val tappedClip = if (event.y in trackTop..trackBottom) {
                            val tappedTime = controller.xToTime(event.x)
                            videoClips.clips.firstOrNull { clip ->
                                tappedTime >= clip.timelineStartMs && tappedTime < clip.timelineEndMs
                            }
                        } else null
                        onTap(tappedClip)
                    }
                }

                if (moved && !wasTrimGesture && !wasClipDrag && !isPinchGesture) {
                    startTimelineFling(swipeVelocityX)
                }
                isDraggingClip = false
                pressedClip = null
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                scrubVelocityTracker?.recycle()
                scrubVelocityTracker = null
                scrubFlingScroller?.forceFinished(true)
                scrubFlingScroller = null
                removeCallbacks(scrubFlingRunnable)
                pressedTransition = null
                pointerDown = false
                removeCallbacks(scrubSettleRunnable)
                isScrubbingTimeline = false
                isPinchGesture = false
                removeCallbacks(dragLongPress)
                isDraggingClip = false
                pressedClip = null
                trimAutoScroller.stop()
                trimClipId = null
                trimEdge = 0
                trimDeltaMs = 0L
                dragSnapTargetMs = null
                parent?.requestDisallowInterceptTouchEvent(false)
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

    private fun formatTime(ms: Long): String {

        val seconds = ms / 1000

        return String.format(
            Locale.US,
            "%02d:%02d",
            seconds / 60,
            seconds % 60
        )
    }
}


// ========================================
// AUDIO TRACK
// ========================================
