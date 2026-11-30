package com.kanzz.editor

import android.content.Context
import android.net.Uri
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer

/**
 * Owns the two muted decoders used only while a GL transition is visible.
 *
 * The editor's existing player remains the master clock and audio source.
 * This session never changes its playlist, audio, or export state.
 */
internal class GlTransitionPreviewPlaybackSession(
    context: Context,
    private val view: GlTransitionPreviewView
) {
    private val appContext = context.applicationContext
    private var outgoingSurface: Surface? = null
    private var incomingSurface: Surface? = null
    private var outgoingClipId: String? = null
    private var incomingClipId: String? = null
    private var outgoingUri: String? = null
    private var incomingUri: String? = null
    private var lastOutgoingSeekMs = Long.MIN_VALUE
    private var lastIncomingSeekMs = Long.MIN_VALUE
    private var active = false
    private var released = false
    @Volatile private var outgoingFrameReady = false
    @Volatile private var incomingFrameReady = false

    private val outgoingPlayer = ExoPlayer.Builder(appContext).build().apply {
        volume = 0f
        repeatMode = Player.REPEAT_MODE_OFF
        playWhenReady = false
        addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateVideoSizes()
            }
            override fun onRenderedFirstFrame() {
                outgoingFrameReady = true
            }
        })
    }
    private val incomingPlayer = ExoPlayer.Builder(appContext).build().apply {
        volume = 0f
        repeatMode = Player.REPEAT_MODE_OFF
        playWhenReady = false
        addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateVideoSizes()
            }
            override fun onRenderedFirstFrame() {
                incomingFrameReady = true
            }
        })
    }

    init {
        view.setOnSurfacesReadyListener { surfaces ->
            if (released) return@setOnSurfacesReadyListener
            outgoingSurface = surfaces.outgoing
            incomingSurface = surfaces.incoming
            outgoingFrameReady = false
            incomingFrameReady = false
            outgoingPlayer.setVideoSurface(surfaces.outgoing)
            incomingPlayer.setVideoSurface(surfaces.incoming)
            // A recreated EGL context invalidates decoder output surfaces. Re-seek
            // on the next render tick so both sources resume from the master clock.
            lastOutgoingSeekMs = Long.MIN_VALUE
            lastIncomingSeekMs = Long.MIN_VALUE
        }
    }

    fun render(
        frame: GlTransitionPreviewFrame,
        outgoing: VideoClip,
        incoming: VideoClip,
        masterIsPlaying: Boolean
    ): Boolean {
        if (released) return false
        active = true
        ensureSource(outgoingPlayer, outgoing, isOutgoing = true)
        ensureSource(incomingPlayer, incoming, isOutgoing = false)
        synchronize(outgoingPlayer, frame.outgoingSourceTimeMs, outgoing.speed, masterIsPlaying, true)
        synchronize(incomingPlayer, frame.incomingSourceTimeMs, incoming.speed, masterIsPlaying, false)
        view.setSourceTransforms(
            outgoing = GlTransitionPreviewView.SourceTransform(
                scale = outgoing.transformScale,
                rotationDegrees = outgoing.rotationDegrees,
                translationXPx = outgoing.transformX,
                translationYPx = outgoing.transformY
            ),
            incoming = GlTransitionPreviewView.SourceTransform(
                scale = incoming.transformScale,
                rotationDegrees = incoming.rotationDegrees,
                translationXPx = incoming.transformX,
                translationYPx = incoming.transformY
            )
        )
        view.setGlTransitionName(frame.transitionName)
        view.setTransitionProgress(frame.progress)
        return outgoingFrameReady && incomingFrameReady &&
            outgoingSurface != null && incomingSurface != null
    }

    fun suspend() {
        if (released) return
        active = false
        outgoingPlayer.pause()
        incomingPlayer.pause()
        view.setTransitionProgress(0f)
    }

    private fun ensureSource(player: ExoPlayer, clip: VideoClip, isOutgoing: Boolean) {
        val uri = clip.sourceUri
        val changed = if (isOutgoing) {
            val result = outgoingClipId != clip.id || outgoingUri != uri
            if (result) {
                outgoingClipId = clip.id
                outgoingUri = uri
                lastOutgoingSeekMs = Long.MIN_VALUE
            }
            result
        } else {
            val result = incomingClipId != clip.id || incomingUri != uri
            if (result) {
                incomingClipId = clip.id
                incomingUri = uri
                lastIncomingSeekMs = Long.MIN_VALUE
            }
            result
        }
        if (!changed) return
        if (isOutgoing) outgoingFrameReady = false else incomingFrameReady = false
        player.pause()
        player.setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
        player.prepare()
    }

    private fun synchronize(
        player: ExoPlayer,
        sourceTimeMs: Long,
        speed: Float,
        shouldPlay: Boolean,
        isOutgoing: Boolean
    ) {
        val target = sourceTimeMs.coerceAtLeast(0L)
        val previousSeek = if (isOutgoing) lastOutgoingSeekMs else lastIncomingSeekMs
        val drift = if (player.currentMediaItem == null) Long.MAX_VALUE
            else kotlin.math.abs(player.currentPosition - target)
        if (previousSeek == Long.MIN_VALUE || drift > SEEK_CORRECTION_THRESHOLD_MS) {
            player.seekTo(target)
            if (isOutgoing) lastOutgoingSeekMs = target else lastIncomingSeekMs = target
        }
        val safeSpeed = speed.coerceIn(0.25f, 4f)
        if (kotlin.math.abs(player.playbackParameters.speed - safeSpeed) > 0.001f) {
            player.playbackParameters = PlaybackParameters(safeSpeed)
        }
        if (shouldPlay && player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED) {
            if (!player.playWhenReady) player.play()
        } else {
            player.pause()
        }
    }

    private fun updateVideoSizes() {
        val out = outgoingPlayer.videoSize
        val into = incomingPlayer.videoSize
        if (out.width > 0 && into.width > 0) view.setSourceVideoSizes(out, into)
    }

    fun release() {
        if (released) return
        released = true
        view.setOnSurfacesReadyListener(null)
        outgoingPlayer.pause()
        incomingPlayer.pause()
        outgoingPlayer.clearVideoSurface()
        incomingPlayer.clearVideoSurface()
        outgoingPlayer.release()
        incomingPlayer.release()
        outgoingSurface = null
        incomingSurface = null
        active = false
        outgoingFrameReady = false
        incomingFrameReady = false
    }

    companion object {
        private const val SEEK_CORRECTION_THRESHOLD_MS = 120L
    }
}
