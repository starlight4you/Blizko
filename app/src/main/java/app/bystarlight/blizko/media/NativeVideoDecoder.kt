// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.media

import android.view.Surface
import app.bystarlight.blizko.protocol.MediaVideoCodec

/**
 * FFmpeg-backed HEVC/H.264 decoder rendering YUV planes directly to a Surface via OpenGL ES 3.
 * Handles HEVC Main 4:4:4 8-bit and 10-bit HDR, which Android's hardware decoders generally do not.
 */
class NativeVideoDecoder : AutoCloseable {
    private var handle: Long = nativeCreate()
    private val lock = Any()

    /** Gives the renderer a surface to draw on, or null to detach it. */
    fun setSurface(surface: Surface?) {
        synchronized(lock) {
            if (handle != 0L) nativeSetSurface(handle, surface)
        }
    }

    /**
     * Decodes one Annex B access unit. Returns the presentation timestamp of the picture the
     * decoder produced (which may be older than [pts] if the decoder buffers pictures), or -1 if
     * no picture came out.
     */
    fun decode(annexB: ByteArray, pts: Long, codec: MediaVideoCodec): Long {
        synchronized(lock) {
            if (handle == 0L) return -1
            return nativeDecode(handle, annexB, pts, if (codec == MediaVideoCodec.H264) 1 else 0)
        }
    }

    fun requestKeyframe() {
        synchronized(lock) { if (handle != 0L) nativeRequestKeyframe(handle) }
    }

    val framesDecoded: Int
        get() = synchronized(lock) { if (handle == 0L) 0 else nativeFramesDecoded(handle) }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                nativeDestroy(handle)
                handle = 0L
            }
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetSurface(handle: Long, surface: Surface?)
    private external fun nativeDecode(handle: Long, data: ByteArray, pts: Long, codec: Int): Long
    private external fun nativeRequestKeyframe(handle: Long)
    private external fun nativeFramesDecoded(handle: Long): Int

    companion object {
        init {
            System.loadLibrary("blizko_decoder")
        }

        const val decoderName: String = "FFmpeg 7.1 HEVC/H.264 (4:4:4 8/10-bit)"
    }
}
