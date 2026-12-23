// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Hardware-accelerated MediaCodec decoder (HEVC Main 4:2:0 and H.264 4:2:0) rendering zero-copy
// straight to a Surface, with seamless fallback to NativeVideoDecoder (FFmpeg + OpenGL ES 3)
// for HEVC 4:4:4, 10-bit HDR, or unsupported resolutions.

package app.bystarlight.blizko.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import app.bystarlight.blizko.BuildConfig
import app.bystarlight.blizko.protocol.AccessUnit
import app.bystarlight.blizko.protocol.H264Nal
import app.bystarlight.blizko.protocol.HevcNal
import app.bystarlight.blizko.protocol.MediaVideoCodec
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified video decoder for a High Performance leg: prefers Android's hardware MediaCodec
 * rendering directly to the Surface when the stream is 8-bit 4:2:0 (HEVC Main or H.264) and the
 * device's hardware decoder supports the display size, and transparently falls back to
 * [NativeVideoDecoder] (FFmpeg + OpenGL ES 3) for 4:4:4, 10-bit HDR, or any hardware error.
 */
class SessionVideoDecoder(
    private val onHardwareFrameRendered: (ssrc: Long, rtpTimestamp: Long, codec: MediaVideoCodec) -> Unit,
    private val onDecoderChanged: (decoderName: String, is420: Boolean) -> Unit = { _, _ -> },
    private val onLog: (String) -> Unit = {},
    private val vsyncPeriodNs: Long = 16_666_667L,
    private val presentationLeadNs: Long = 20_000_000L,
) : AutoCloseable {

    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var surface: Surface? = null

    private var hwCodec: MediaCodec? = null
    private var hwCodecName: String? = null
    private var hwMime: String? = null
    private var hwWidth: Int = 0
    private var hwHeight: Int = 0
    private var hwDrainThread: Thread? = null
    private val hwRunning = AtomicBoolean(false)
    private var hwDisabledForStream = false
    private var hwFailedOnce = false

    private var swDecoder: NativeVideoDecoder? = null
    private var activeSoftware = false
    private var reportedName: String = NativeVideoDecoder.decoderName

    // Map synthetic monotonic presentationTimeUs -> (rtpTimestamp, ssrc, codec)
    private val inputSeq = AtomicLong(0L)
    private data class InFlight(val rtpTimestamp: Long, val ssrc: Long, val codec: MediaVideoCodec, val submittedNanos: Long)
    private val inFlight = ConcurrentHashMap<Long, InFlight>()
    private val hwFramesDecoded = AtomicInteger(0)

    // Profiling (1s summary on hardware output thread)
    private var profLastNanos = 0L
    private var profFrames = 0
    private var profLatencyNanos = 0L
    private var profMaxLatencyNanos = 0L

    val activeDecoderName: String get() = reportedName
    val framesDecoded: Int
        get() = hwFramesDecoded.get() + (synchronized(lock) { swDecoder?.framesDecoded ?: 0 })

    fun setSurface(newSurface: Surface?) {
        val valid = newSurface != null && newSurface.isValid
        synchronized(lock) {
            if (closed) return
            val previous = surface
            surface = if (valid) newSurface else null
            swDecoder?.setSurface(surface)
            val codec = hwCodec
            if (codec != null) {
                if (valid && newSurface !== previous) {
                    try {
                        codec.setOutputSurface(newSurface!!)
                    } catch (e: Exception) {
                        Log.w(TAG, "setOutputSurface failed (${e.message}); recreating hardware codec")
                        releaseHardwareLocked()
                    }
                } else if (!valid) {
                    releaseHardwareLocked()
                }
            }
        }
    }

    /**
     * Decodes one picture.
     * For hardware MediaCodec, frames are acknowledged asynchronously via [onHardwareFrameRendered]
     * as soon as the hardware decoder produces them, and this returns [RESULT_ASYNC].
     * For software FFmpeg decoding, this returns the decoded RTP timestamp (>= 0) or -1.
     */
    fun decode(unit: AccessUnit, width: Int, height: Int): Long {
        if (closed) return -1L
        val wantsHardware = shouldUseHardware(unit, width, height)
        if (wantsHardware) {
            val submitted = submitHardware(unit, width, height)
            if (submitted) return RESULT_ASYNC
            if (!hwDisabledForStream) {
                // Waiting for a valid Surface or initial keyframe; do not fall back to software.
                return RESULT_WAITING
            }
        }
        return decodeSoftware(unit)
    }

    fun requestKeyframe() {
        synchronized(lock) {
            swDecoder?.requestKeyframe()
            val codec = hwCodec
            if (codec != null) {
                try {
                    codec.flush()
                    inFlight.clear()
                } catch (_: Exception) {
                    releaseHardwareLocked()
                }
            }
        }
    }

    fun resetForNewStream() {
        synchronized(lock) {
            hwDisabledForStream = false
            hwFailedOnce = false
            activeSoftware = false
            releaseHardwareLocked()
            swDecoder?.requestKeyframe()
        }
    }

    private fun shouldUseHardware(unit: AccessUnit, width: Int, height: Int): Boolean {
        if (hwDisabledForStream || activeSoftware) return false
        val profile = inspectProfile(unit)
        if (profile == StreamProfile.UNSUPPORTED_FOR_HW) {
            hwDisabledForStream = true
            return false
        }
        val currentSurface = surface
        if (currentSurface == null || !currentSurface.isValid) {
            // Surface is not attached yet (or app is paused). Keep waiting if a HW decoder exists.
            return findHardwareDecoder(unit.codec, width, height) != null
        }
        return hwCodec != null || findHardwareDecoder(unit.codec, width, height) != null
    }

    private fun submitHardware(unit: AccessUnit, width: Int, height: Int): Boolean {
        val mime = if (unit.codec == MediaVideoCodec.H264) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
        var codec: MediaCodec?
        synchronized(lock) {
            if (closed) return false
            val surf = surface
            if (surf == null || !surf.isValid) return false
            if (hwCodec != null && (hwMime != mime || hwWidth != width || hwHeight != height)) {
                releaseHardwareLocked()
            }
            if (hwCodec == null) {
                if (!unit.isKeyframe) return false
                val name = findHardwareDecoder(unit.codec, width, height)
                if (name == null) {
                    hwDisabledForStream = true
                    return false
                }
                if (!startHardwareLocked(name, mime, width, height, surf, unit)) {
                    hwFailedOnce = true
                    hwDisabledForStream = true
                    return false
                }
            }
            codec = hwCodec
        }
        val active = codec ?: return false
        val annexB = unit.annexB()
        val ptsUs = inputSeq.incrementAndGet() * 16_666L
        return try {
            // Wait longer during initial codec warm-up so we do not drop the first P-frames
            // right behind the opening keyframe while the hardware buffer pool initializes.
            val timeoutUs = if (hwFramesDecoded.get() < 4 || unit.isKeyframe) 150_000L else 30_000L
            val inIdx = active.dequeueInputBuffer(timeoutUs)
            if (inIdx < 0) {
                Log.w(TAG, "MediaCodec input buffer busy; skipping frame")
                return true
            }
            val buf = active.getInputBuffer(inIdx)
            if (buf == null || buf.capacity() < annexB.size) {
                active.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                Log.w(TAG, "MediaCodec input buffer too small (${buf?.capacity()} < ${annexB.size}); falling back to software")
                synchronized(lock) {
                    releaseHardwareLocked()
                    hwDisabledForStream = true
                }
                return false
            }
            buf.clear()
            buf.put(annexB)
            val flags = if (unit.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            inFlight[ptsUs] = InFlight(unit.timestamp, unit.ssrc, unit.codec, System.nanoTime())
            active.queueInputBuffer(inIdx, 0, annexB.size, ptsUs, flags)
            true
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec queueInputBuffer failed: ${e.message}")
            synchronized(lock) {
                releaseHardwareLocked()
                hwFailedOnce = true
                hwDisabledForStream = true
            }
            false
        }
    }

    private fun startHardwareLocked(
        codecName: String,
        mime: String,
        width: Int,
        height: Int,
        surface: Surface,
        keyframe: AccessUnit,
    ): Boolean {
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(mime, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(2 * 1024 * 1024, keyframe.totalBytes * 4))
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val csd = extractCsd(keyframe)
            if (csd != null && csd.isNotEmpty()) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
            created = MediaCodec.createByCodecName(codecName)
            created.configure(format, surface, null, 0)
            created.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            created.start()

            hwCodec = created
            hwCodecName = codecName
            hwMime = mime
            hwWidth = width
            hwHeight = height
            inFlight.clear()
            hwRunning.set(true)
            val thread = Thread({ drainHardwareLoop(created) }, "blizko-hw-out").apply {
                isDaemon = true
                start()
            }
            hwDrainThread = thread
            reportedName = "MediaCodec ($codecName)"
            onLog("hardware decoder started: $codecName (${width}x$height, $mime)")
            onDecoderChanged(reportedName, true)
            true
        } catch (e: Exception) {
            Log.w(TAG, "failed to start hardware decoder $codecName: ${e.message}")
            try { created?.release() } catch (_: Exception) {}
            false
        }
    }

    private var lastRenderNs = 0L

    private fun drainHardwareLoop(codec: MediaCodec) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) } catch (_: Throwable) {}
        val info = MediaCodec.BufferInfo()
        lastRenderNs = 0L
        while (hwRunning.get() && !closed) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 25_000L)
            } catch (e: IllegalStateException) {
                if (!hwRunning.get() || closed) return
                Log.w(TAG, "MediaCodec dequeueOutputBuffer failed: ${e.message}")
                synchronized(lock) {
                    if (hwCodec === codec) {
                        releaseHardwareLocked()
                        hwDisabledForStream = true
                    }
                }
                return
            } catch (_: Exception) {
                return
            }
            if (outIdx >= 0) {
                val now = System.nanoTime()
                val render = info.size > 0
                try {
                    if (render) {
                        val targetNs = nextPresentTimeNs(now, lastRenderNs, vsyncPeriodNs, presentationLeadNs)
                        lastRenderNs = targetNs
                        codec.releaseOutputBuffer(outIdx, targetNs)
                    } else {
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                } catch (_: Exception) {
                    return
                }
                if (render) {
                    val item = inFlight.remove(info.presentationTimeUs)
                    val total = hwFramesDecoded.incrementAndGet()
                    if (item != null) {
                        val lat = now - item.submittedNanos
                        profLatencyNanos += lat
                        if (lat > profMaxLatencyNanos) profMaxLatencyNanos = lat
                        onHardwareFrameRendered(item.ssrc, item.rtpTimestamp, item.codec)
                    }
                    if (BuildConfig.DEBUG) {
                        profFrames++
                        if (profLastNanos == 0L) profLastNanos = now
                        else if (now - profLastNanos >= 1_000_000_000L) {
                            val sec = (now - profLastNanos) / 1e9
                            val n = maxOf(1, profFrames)
                            Log.i(
                                "BlizkoPerf",
                                "HW_DECODE($hwCodecName) fps=%.1f total=%d lat_avg=%.2fms lat_max=%.2fms inFlight=%d".format(
                                    profFrames / sec, total, profLatencyNanos / 1e6 / n, profMaxLatencyNanos / 1e6, inFlight.size
                                )
                            )
                            profLastNanos = now
                            profFrames = 0
                            profLatencyNanos = 0L
                            profMaxLatencyNanos = 0L
                        }
                    }
                }
                // Evict any very old entries from inFlight if a frame was dropped by codec
                if (inFlight.size > 32) {
                    val cutoff = info.presentationTimeUs - 32 * 16_666L
                    inFlight.keys.removeIf { it < cutoff }
                }
            }
        }
    }

    private fun releaseHardwareLocked() {
        hwRunning.set(false)
        val codec = hwCodec
        val thread = hwDrainThread
        hwCodec = null
        hwDrainThread = null
        hwMime = null
        hwWidth = 0
        hwHeight = 0
        inFlight.clear()
        if (codec != null) {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
        }
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
            try { thread.join(200) } catch (_: InterruptedException) {}
        }
    }

    private fun decodeSoftware(unit: AccessUnit): Long {
        val decoder: NativeVideoDecoder
        synchronized(lock) {
            if (closed) return -1L
            if (hwCodec != null) releaseHardwareLocked()
            activeSoftware = true
            var existing = swDecoder
            if (existing == null) {
                existing = NativeVideoDecoder()
                surface?.let { if (it.isValid) existing.setSurface(it) }
                swDecoder = existing
                reportedName = NativeVideoDecoder.decoderName
                val is420 = inspectProfile(unit) == StreamProfile.SUPPORTED_420_8BIT
                onDecoderChanged(reportedName, is420)
            }
            decoder = existing
        }
        return decoder.decode(unit.annexB(), unit.timestamp, unit.codec)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            releaseHardwareLocked()
            swDecoder?.close()
            swDecoder = null
            surface = null
        }
    }

    private enum class StreamProfile { UNKNOWN, SUPPORTED_420_8BIT, UNSUPPORTED_FOR_HW }

    private fun inspectProfile(unit: AccessUnit): StreamProfile {
        if (unit.codec == MediaVideoCodec.HEVC) {
            for (nal in unit.nalUnits) {
                if (nal.size >= 4 && HevcNal.type(nal[0].toInt() and 0xff) == HevcNal.SPS) {
                    // SPS byte 0..1 = NAL header, byte 2 = vps_id(4)|max_sub_layers(3)|nesting(1),
                    // byte 3 = profile_space(2)|tier(1)|general_profile_idc(5).
                    // general_profile_idc == 1 is HEVC Main (8-bit 4:2:0).
                    // general_profile_idc == 4 is Format Range Extensions (e.g. Main 4:4:4).
                    val profileIdc = nal[3].toInt() and 0x1f
                    return if (profileIdc == 1) StreamProfile.SUPPORTED_420_8BIT else StreamProfile.UNSUPPORTED_FOR_HW
                }
            }
            return StreamProfile.UNKNOWN
        } else {
            for (nal in unit.nalUnits) {
                if (nal.size >= 2 && H264Nal.type(nal[0].toInt() and 0xff) == H264Nal.SPS) {
                    val profileIdc = nal[1].toInt() and 0xff
                    // Baseline(66), Main(77), High(100) are 8-bit 4:2:0; 122/244 are 4:2:2/4:4:4.
                    return if (profileIdc <= 100) StreamProfile.SUPPORTED_420_8BIT else StreamProfile.UNSUPPORTED_FOR_HW
                }
            }
            return StreamProfile.UNKNOWN
        }
    }

    private fun extractCsd(unit: AccessUnit): ByteArray? {
        val out = ByteArrayOutputStream()
        for (nal in unit.nalUnits) {
            if (nal.isEmpty()) continue
            val isParam = if (unit.codec == MediaVideoCodec.HEVC) {
                val t = HevcNal.type(nal[0].toInt() and 0xff)
                t == HevcNal.VPS || t == HevcNal.SPS || t == HevcNal.PPS
            } else {
                val t = H264Nal.type(nal[0].toInt() and 0xff)
                t == H264Nal.SPS || t == H264Nal.PPS
            }
            if (isParam) {
                out.write(0); out.write(0); out.write(0); out.write(1)
                out.write(nal)
            }
        }
        return if (out.size() > 0) out.toByteArray() else null
    }

    companion object {
        private const val TAG = "BlizkoHwDecoder"
        const val RESULT_ASYNC = -2L
        const val RESULT_WAITING = -3L

        /**
         * Computes the desired presentation timestamp in the System.nanoTime() clock domain so
         * SurfaceFlinger's TransactionHandler schedules each decoded frame on its own VSYNC rather
         * than coalescing two queued buffers into a single commit when desiredPresentTime is stale.
         */
        fun nextPresentTimeNs(nowNs: Long, lastPresentNs: Long, vsyncPeriodNs: Long, presentationLeadNs: Long): Long {
            val stepNs = (vsyncPeriodNs + 100_000L).coerceIn(8_000_000L, 17_000_000L)
            val leadNs = presentationLeadNs.coerceIn(stepNs, 35_000_000L)
            val earliest = nowNs + leadNs
            val spaced = if (lastPresentNs > 0L) lastPresentNs + stepNs else earliest
            val cap = nowNs + leadNs + stepNs * 3
            return maxOf(earliest, spaced).coerceAtMost(cap)
        }

        /** Returns true if an HEVC SPS NAL declares Main profile (8-bit 4:2:0, profile_idc == 1). */
        fun isHevcMain420Sps(nal: ByteArray): Boolean =
            nal.size >= 4 && HevcNal.type(nal[0].toInt() and 0xff) == HevcNal.SPS && (nal[3].toInt() and 0x1f) == 1

        /** Returns true if an H.264 SPS NAL declares an 8-bit 4:2:0 profile (Baseline/Main/High). */
        fun isH264420Sps(nal: ByteArray): Boolean =
            nal.size >= 2 && H264Nal.type(nal[0].toInt() and 0xff) == H264Nal.SPS && (nal[1].toInt() and 0xff) <= 100

        fun findHardwareDecoder(codec: MediaVideoCodec, width: Int, height: Int): String? {
            val mime = if (codec == MediaVideoCodec.H264) MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
            return try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                for (info in list.codecInfos) {
                    if (info.isEncoder) continue
                    if (!isHardwareCodec(info)) continue
                    if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                    val caps = try { info.getCapabilitiesForType(mime) } catch (_: Exception) { continue }
                    val vcaps = caps.videoCapabilities ?: continue
                    if (width > 0 && height > 0 && !vcaps.isSizeSupported(width, height)) continue
                    return info.name
                }
                null
            } catch (_: Throwable) {
                null
            }
        }

        private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return info.isHardwareAccelerated && !info.isSoftwareOnly
            }
            val lower = info.name.lowercase()
            return !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.") && !lower.contains("sw")
        }
    }
}
