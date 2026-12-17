package com.kanzz.editor

/**
 * Native coalescing scheduler for the next-generation scrub engine.
 *
 * This first layer only versions requests and lets consumers reject stale work.
 * It deliberately does not decode video or touch the existing preview pipeline.
 */
object NativeScrubScheduler {
    init {
        System.loadLibrary("scrubengine")
    }

    /** Submit a timeline position and receive its monotonically increasing generation. */
    external fun nativeSubmit(positionMs: Long): Long

    /** True only while [generation] is still the newest submitted request. */
    external fun nativeIsCurrent(generation: Long): Boolean

    /** Invalidate every outstanding request. */
    external fun nativeCancel(): Long

    /** Diagnostic counters for native scheduler validation. */
    external fun nativeStats(): String
}
