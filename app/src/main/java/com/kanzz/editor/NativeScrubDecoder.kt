package com.kanzz.editor

import android.view.Surface
import android.os.ParcelFileDescriptor

/**
 * Experimental, isolated MediaCodec surface decoder.
 * It is not wired into the production preview until stress-tested.
 */
object NativeScrubDecoder {
    init { System.loadLibrary("scrubengine") }

    /** Takes a duplicated fd; caller retains ownership of [file]. */
    fun create(file: ParcelFileDescriptor, surface: Surface, offset: Long = 0L, length: Long = file.statSize()): Long {
        return nativeCreate(file.fd, offset, length, surface)
    }

    external fun nativeSeek(handle: Long, positionMs: Long): Long
    external fun nativeStats(handle: Long): String
    external fun nativeRelease(handle: Long)

    private external fun nativeCreate(fd: Int, offset: Long, length: Long, surface: Surface): Long
}
