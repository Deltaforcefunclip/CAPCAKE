package com.kanzz.editor

/**
 * Thread-safe lifecycle registry for the future multi-input Overlay EGL owner.
 *
 * This class deliberately does not create or release Android/GL resources.
 * All SurfaceTexture, Surface and OES texture operations remain the EGL
 * owner's responsibility on its single GL thread.
 *
 * A token is valid only for the exact clip/source generation that reserved it.
 * Replacing a source under the same clip ID invalidates every callback carrying
 * the previous token, preventing late frame callbacks from targeting a reused
 * input slot.
 */
internal class OverlayGpuInputRegistry(
    private val maxInputs: Int = DEFAULT_MAX_INPUTS
) {
    data class Token internal constructor(
        val clipId: String,
        val sourceIdentity: String,
        val generation: Long
    )

    data class LayerState internal constructor(
        val token: Token,
        val trackIndex: Int,
        val stableOrder: Long,
        val visible: Boolean,
        internal val registrationOrder: Long
    )

    private val lock = Any()
    private val layers = LinkedHashMap<String, LayerState>()
    private var nextGeneration = 1L
    private var nextRegistrationOrder = 1L

    init {
        require(maxInputs in 1..MAX_SUPPORTED_INPUTS) {
            "Overlay GPU input limit must be between 1 and $MAX_SUPPORTED_INPUTS"
        }
    }

    /**
     * Reserves a bounded input slot. Re-registering a clip replaces its old
     * generation, even when the source identity is unchanged.
     */
    fun reserve(
        clipId: String,
        sourceIdentity: String,
        trackIndex: Int,
        stableOrder: Long
    ): Token? = synchronized(lock) {
        if (clipId.isBlank() || sourceIdentity.isBlank()) return@synchronized null

        val replacing = layers.containsKey(clipId)
        if (!replacing && layers.size >= maxInputs) return@synchronized null

        val token = Token(
            clipId = clipId,
            sourceIdentity = sourceIdentity,
            generation = nextGeneration++
        )
        layers[clipId] = LayerState(
            token = token,
            trackIndex = trackIndex,
            stableOrder = stableOrder,
            visible = true,
            registrationOrder = nextRegistrationOrder++
        )
        token
    }

    /** Returns false for stale callbacks, replaced sources or retired clips. */
    fun isCurrent(token: Token): Boolean = synchronized(lock) {
        layers[token.clipId]?.token == token
    }

    fun updateOrder(token: Token, trackIndex: Int, stableOrder: Long): Boolean =
        synchronized(lock) {
            val current = layers[token.clipId] ?: return@synchronized false
            if (current.token != token) return@synchronized false
            layers[token.clipId] = current.copy(
                trackIndex = trackIndex,
                stableOrder = stableOrder
            )
            true
        }

    fun setVisible(token: Token, visible: Boolean): Boolean = synchronized(lock) {
        val current = layers[token.clipId] ?: return@synchronized false
        if (current.token != token) return@synchronized false
        layers[token.clipId] = current.copy(visible = visible)
        true
    }

    /**
     * Snapshot order matches production layer stacking: ascending track index,
     * then stable order, then registration order as a deterministic tie-break.
     */
    fun orderedSnapshot(visibleOnly: Boolean = true): List<LayerState> =
        synchronized(lock) {
            layers.values.asSequence()
                .filter { !visibleOnly || it.visible }
                .sortedWith(
                    compareBy<LayerState> { it.trackIndex }
                        .thenBy { it.stableOrder }
                        .thenBy { it.registrationOrder }
                )
                .toList()
        }

    /** Retires only the matching generation; stale teardown cannot remove a replacement. */
    fun retire(token: Token): Boolean = synchronized(lock) {
        val current = layers[token.clipId] ?: return@synchronized false
        if (current.token != token) return@synchronized false
        layers.remove(token.clipId)
        true
    }

    /** Invalidates every outstanding token, e.g. project reset or renderer shutdown. */
    fun clear(): List<Token> = synchronized(lock) {
        val retired = layers.values.map { it.token }
        layers.clear()
        retired
    }

    fun size(): Int = synchronized(lock) { layers.size }

    companion object {
        const val DEFAULT_MAX_INPUTS = 4
        const val MAX_SUPPORTED_INPUTS = 8
    }
}
