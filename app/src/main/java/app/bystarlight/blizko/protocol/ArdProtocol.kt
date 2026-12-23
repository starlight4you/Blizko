// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Protocol layouts follow Marionette's Packages/AppleScreenSharing (Apache-2.0) and
// Docs/protocol/apple-screen-sharing.md. The offer's protobuf and property-list layouts follow
// andrewtheguy/remotex (MIT, © 2026 Andrew Chen).

package app.bystarlight.blizko.protocol

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.Deflater

object Ard {
    const val VERSION_APPLE = "RFB 003.889\n"
    const val VERSION_PLAIN = "RFB 003.008\n"

    // Security types
    const val SEC_VNC_PASSWORD = 2
    const val SEC_DIFFIE_HELLMAN = 30
    const val SEC_RSA = 33
    const val SEC_SRP = 36

    // Client messages
    const val C_SET_PIXEL_FORMAT = 0x00
    const val C_SET_ENCODINGS = 0x02
    const val C_FRAMEBUFFER_UPDATE_REQUEST = 0x03
    const val C_KEY_EVENT = 0x04
    const val C_POINTER_EVENT = 0x05
    const val C_SET_SERVER_SCALING = 0x08
    const val C_AUTO_FRAMEBUFFER_UPDATE = 0x09
    const val C_SET_MODE = 0x0a
    const val C_PASTEBOARD_FETCH = 0x0b
    const val C_SET_SESSION_VISIBILITY = 0x0c
    const val C_SET_DISPLAY = 0x0d
    const val C_ENCRYPTED_INPUT = 0x10
    const val C_SET_ENCRYPTION = 0x12
    const val C_AUTO_PASTEBOARD = 0x15
    const val C_EVENT2 = 0x17
    const val C_MEDIA_OFFER = 0x1c
    const val C_SET_DISPLAY_CONFIGURATION = 0x1d
    const val C_PASTEBOARD_DATA = 0x1f
    const val C_DRAG_PASTEBOARD = 0x20
    const val C_VIEWER_INFO = 0x21
    const val C_FILE_TRANSFER = 0x22
    const val C_HID_REPORT = 0x26

    // Encodings
    const val ENC_RAW = 0
    const val ENC_ZLIB = 6
    const val ENC_ZRLE = 16
    const val ENC_DESKTOP_SIZE = -223
    const val ENC_LAST_RECT = -224
    const val ENC_APPLE_MEDIA_STREAM = 0x3f2
    const val ENC_APPLE_ADAPTIVE = 0x3f3
    const val ENC_APPLE_CURSOR_POSITION = 0x44c
    const val ENC_APPLE_DISPLAY_INFO = 0x44d
    const val ENC_APPLE_USER_INFO = 0x44e
    const val ENC_APPLE_REKEY = 0x44f
    const val ENC_APPLE_CURSOR_IMAGE = 0x450
    const val ENC_APPLE_DISPLAY_LAYOUT = 0x451
    const val ENC_APPLE_VENDOR_KEYSYMS = 0x453
    const val ENC_APPLE_KEYBOARD_SOURCE = 0x455
    const val ENC_APPLE_DEVICE_INFO = 0x456

    val APPLE_METADATA = intArrayOf(
        ENC_RAW, ENC_APPLE_CURSOR_POSITION, ENC_APPLE_DISPLAY_INFO, ENC_APPLE_REKEY,
        ENC_APPLE_CURSOR_IMAGE, ENC_APPLE_DISPLAY_LAYOUT, ENC_APPLE_VENDOR_KEYSYMS,
        ENC_APPLE_KEYBOARD_SOURCE, ENC_DESKTOP_SIZE, ENC_LAST_RECT,
    )
    val ENCODINGS_STANDARD_FULL: IntArray = APPLE_METADATA + intArrayOf(ENC_ZLIB)
    val ENCODINGS_HIGH_PERFORMANCE: IntArray = intArrayOf(ENC_APPLE_MEDIA_STREAM) + APPLE_METADATA + intArrayOf(ENC_ZRLE)
}

data class PixelFormat(
    val bitsPerPixel: Int = 32,
    val depth: Int = 24,
    val bigEndian: Boolean = false,
    val trueColour: Boolean = true,
    val redMax: Int = 255,
    val greenMax: Int = 255,
    val blueMax: Int = 255,
    val redShift: Int = 16,
    val greenShift: Int = 8,
    val blueShift: Int = 0,
) {
    val bytesPerPixel: Int get() = bitsPerPixel / 8

    fun write(w: WireWriter) {
        w.u8(bitsPerPixel).u8(depth).u8(if (bigEndian) 1 else 0).u8(if (trueColour) 1 else 0)
            .u16(redMax).u16(greenMax).u16(blueMax)
            .u8(redShift).u8(greenShift).u8(blueShift).zeros(3)
    }

    companion object {
        val BGRX = PixelFormat()
        fun parse(r: WireReader): PixelFormat {
            val bpp = r.u8()
            val depth = r.u8()
            val be = r.u8() != 0
            val tc = r.u8() != 0
            val rm = r.u16(); val gm = r.u16(); val bm = r.u16()
            val rs = r.u8(); val gs = r.u8(); val bs = r.u8()
            r.skip(3)
            if (bpp != 8 && bpp != 16 && bpp != 32) throw WireError("$bpp bits per pixel")
            return PixelFormat(bpp, depth, be, tc, rm, gm, bm, rs, gs, bs)
        }
    }
}

class MessageBitmap(val bytes: ByteArray) {
    fun contains(type: Int): Boolean {
        if (type < 0) return false
        val index = type / 8
        if (index >= bytes.size) return false
        return (bytes[index].toInt() and (0x80 ushr (type % 8))) != 0
    }
    fun types(): List<Int> = (0 until bytes.size * 8).filter { contains(it) }
}

data class ServerInit(
    val framebufferWidth: Int,
    val framebufferHeight: Int,
    val pixelFormat: PixelFormat,
    val name: String,
    val flags: Long?,
    val acceptedMessages: MessageBitmap?,
) {
    val maximumVirtualDisplays: Int get() = ((flags ?: 0L) shr 5).toInt()
    val sessionSelectFollows: Boolean get() = ((flags ?: 0L) and 0x04L) != 0L
    val observeOnly: Boolean get() = ((flags ?: 0L) and 0x01L) != 0L
    val mayControl: Boolean get() = ((flags ?: 0L) and 0x02L) != 0L
    val supportsHighPerformance: Boolean
        get() {
            val bitmap = acceptedMessages ?: return false
            return bitmap.contains(Ard.C_SET_DISPLAY_CONFIGURATION) &&
                bitmap.contains(Ard.C_MEDIA_OFFER) && maximumVirtualDisplays >= 1
        }

    companion object {
        private const val MAX_NAME = 4096
        fun parse(r: WireReader, extended: Boolean): ServerInit {
            val width = r.u16(); val height = r.u16()
            val format = PixelFormat.parse(r)
            val length = r.u32().toInt()
            if (length < 0 || length > MAX_NAME) throw WireError("ServerInit name of $length bytes")
            var field = r.sub(length)
            var flags: Long? = null
            var bitmap: MessageBitmap? = null
            if (extended && length >= 22) {
                var probe = WireReader(field.data, field.pos, field.end)
                if (probe.u16() == 0) {
                    flags = probe.u32()
                    bitmap = MessageBitmap(probe.take(16))
                    field = probe
                }
            }
            val name = String(field.rest(), StandardCharsets.UTF_8)
            return ServerInit(width, height, format, name, flags, bitmap)
        }
    }
}

data class DisplayLayout(
    val version: Int,
    val desktopPointWidth: Int,
    val desktopPointHeight: Int,
    val framebufferWidth: Int,
    val framebufferHeight: Int,
    val currentScreen: Long?,
    val flags: Long,
    val screens: List<Screen>,
) {
    data class Screen(
        val id: Long,
        val density: Double,
        val serverScale: Double,
        val pointLeft: Int, val pointTop: Int, val pointWidth: Int, val pointHeight: Int,
        val pixelLeft: Int, val pixelTop: Int, val pixelWidth: Int, val pixelHeight: Int,
        val flags: Long,
    ) {
        val isMain: Boolean get() = (flags and 0x01L) != 0L
        val isDynamicVirtual: Boolean get() = (flags and 0x04L) != 0L
    }

    val onVirtualDisplay: Boolean get() = (flags and 0x01L) != 0L
    val onConsole: Boolean get() = (flags and 0x04L) != 0L
    val lockScreen: Boolean get() = (flags and 0x08L) != 0L
    val loginWindow: Boolean get() = (flags and 0x10L) != 0L
    val outputScale: Double get() = screens.firstOrNull()?.let { it.density * it.serverScale } ?: 1.0

    companion object {
        private const val HEADER = 0x14
        private const val RECORD = 0x38
        private const val MAX_PIXELS = 1 shl 26

        fun single(width: Int, height: Int) = DisplayLayout(
            0, width, height, width, height, null, 0L,
            listOf(Screen(0, 1.0, 1.0, 0, 0, width, height, 0, 0, width, height, 1L)),
        )

        fun parse(r: WireReader): DisplayLayout {
            if (r.remaining < HEADER) throw WireError("display layout of ${r.remaining} bytes")
            val version = r.u16()
            val desktopW = r.u16(); val desktopH = r.u16()
            val fbW = r.u16(); val fbH = r.u16()
            val current = r.u32()
            val rawFlags = r.u32()
            val flags = plausibleFlags(rawFlags)
            val count = r.u16()
            if (count !in 1..25) throw WireError("display layout lists $count screens")
            if (r.remaining < count * RECORD) throw WireError("display layout lists $count screens in ${r.remaining} bytes")
            if (fbW <= 0 || fbH <= 0 || fbW * fbH > MAX_PIXELS) throw WireError("display layout gives a ${fbW}x$fbH framebuffer")
            val screens = ArrayList<Screen>(count)
            val mirrorOrigins = ArrayList<Pair<Int, Int>>()
            repeat(count) {
                val record = r.sub(RECORD)
                val statedDensity = record.f64()
                var serverScale = record.f64()
                val id = record.u32()
                val ptTop = record.i16(); val ptLeft = record.i16(); val ptBottom = record.i16(); val ptRight = record.i16()
                val pxTop = record.i16(); val pxLeft = record.i16(); val pxBottom = record.i16(); val pxRight = record.i16()
                val screenFlags = record.u32()
                val pw = ptRight - ptLeft; val ph = ptBottom - ptTop
                val xw = pxRight - pxLeft; val xh = pxBottom - pxTop
                if (pw <= 0 || ph <= 0 || xw <= 0 || xh <= 0) return@repeat
                if ((screenFlags and 0x02L) != 0L) {
                    val origin = ptLeft to ptTop
                    if (origin in mirrorOrigins) return@repeat
                    mirrorOrigins.add(origin)
                }
                if (!(serverScale.isFinite() && serverScale > 0 && serverScale <= 1)) serverScale = 1.0
                var density = statedDensity
                if (!(density.isFinite() && density >= 1 && density <= 4)) {
                    density = Math.round(xw.toDouble() / pw / serverScale).toDouble()
                    if (density < 1 || density > 4) return@repeat
                }
                screens.add(Screen(id, density, serverScale, ptLeft, ptTop, pw, ph, pxLeft, pxTop, xw, xh, screenFlags))
            }
            if (screens.isEmpty()) throw WireError("display layout lists no usable screen")
            return DisplayLayout(
                version, desktopW, desktopH, fbW, fbH,
                if (current == 0xffff_ffffL) null else current, flags, screens,
            )
        }

        private fun plausibleFlags(raw: Long): Long {
            val swapped = Integer.toUnsignedLong(Integer.reverseBytes(raw.toInt()))
            return if (raw and 0xffL.inv() != 0L && swapped and 0xffL.inv() == 0L) swapped else raw
        }
    }
}

enum class MediaVideoCodec(val payloadType: Int) {
    HEVC(100), H264(123);

    companion object {
        fun fromPayloadType(type: Int): MediaVideoCodec? = entries.firstOrNull { it.payloadType == type }
    }
}

data class VirtualDisplayMode(
    val pixelWidth: Int,
    val pixelHeight: Int,
    val pointWidth: Int,
    val pointHeight: Int,
    val refreshRate: Double = 60.0,
    val isHDR: Boolean = false,
) {
    companion object {
        const val MAX_PIXEL_WIDTH = 3840
        const val MAX_PIXEL_HEIGHT = 2160
        const val MIN_POINT_WIDTH = 800
        const val MIN_POINT_HEIGHT = 600
        const val MIN_POINT_SIDE_1X = 200
        val OPENING = VirtualDisplayMode(3840, 2160, 1920, 1080)

        /** Picks a Retina 2x display when the Mac can make one, otherwise a 1x display with the same pixels. */
        fun fitting(pointWidth: Int, pointHeight: Int, scale: Int, refreshRate: Double = 60.0, isHDR: Boolean = false): VirtualDisplayMode {
            var sc = if (scale >= 2) 2 else 1
            var wantW = maxOf(pointWidth, 1)
            var wantH = maxOf(pointHeight, 1)
            if (sc == 2 && (wantW < MIN_POINT_WIDTH || wantH < MIN_POINT_HEIGHT)) {
                sc = 1
                wantW *= 2
                wantH *= 2
            }
            fun axis(points: Int, minimum: Int, maximum: Int): Pair<Int, Int> {
                val wanted = maxOf(points, minimum)
                val pixels = minOf(wanted * sc, maximum) and 1.inv()
                return pixels to pixels / sc
            }
            val w = axis(wantW, if (sc == 2) MIN_POINT_WIDTH else MIN_POINT_SIDE_1X, MAX_PIXEL_WIDTH)
            val h = axis(wantH, if (sc == 2) MIN_POINT_HEIGHT else MIN_POINT_SIDE_1X, MAX_PIXEL_HEIGHT)
            return VirtualDisplayMode(w.first, h.first, w.second, h.second, refreshRate, isHDR)
        }
    }
}

data class VirtualDisplayRequest(
    val pointWidth: Int,
    val pointHeight: Int,
    val scale: Int,
    val refreshRate: Double = 60.0,
    val wantsHDR: Boolean = false,
)

// MARK: Media negotiation

data class MediaLegKeys(val viewerToServer: ByteArray, val serverToViewer: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (other !is MediaLegKeys) return false
        return viewerToServer.contentEquals(other.viewerToServer) && serverToViewer.contentEquals(other.serverToViewer)
    }
    override fun hashCode(): Int = 31 * viewerToServer.contentHashCode() + serverToViewer.contentHashCode()
}

class MediaKey(val bytes: ByteArray) {
    init { require(bytes.size == 46) { "an SRTP master key is 46 bytes" } }
}

data class MediaOfferVideo(
    var ssrc: Long,
    var keys: MediaLegKeys,
    var width: Int,
    var height: Int,
    val codec: MediaVideoCodec,
    val tilesPerFrame: Int = 1,
    var offersHDR: Boolean = false,
    val pixelFormats: Long = PIXEL_FORMATS_ALL,
) {
    companion object {
        const val PIXEL_FORMAT_420_FULL = 1L shl 0
        const val PIXEL_FORMAT_420_VIDEO = 1L shl 1
        const val PIXEL_FORMAT_444_FULL = 1L shl 3
        const val PIXEL_FORMAT_444_VIDEO = 1L shl 4
        const val PIXEL_FORMATS_420_ONLY = PIXEL_FORMAT_420_FULL or PIXEL_FORMAT_420_VIDEO // 3
        const val PIXEL_FORMATS_ALL = 63L
    }
}

enum class BandwidthProfile(val mode: Int) { FULL(7), CONSTRAINED(5) }

data class MediaOffer(
    val sessionID: UUID,
    var bandwidthProfile: BandwidthProfile = BandwidthProfile.FULL,
    var flags: Int,
    var audioSSRC: Long,
    var audioKeys: MediaLegKeys,
    val videos: MutableList<MediaOfferVideo>,
) {
    companion object {
        const val FLAG_60FPS = 0x1
        const val FLAG_60FPS_SECOND = 0x2
        const val FLAG_OMIT_CURSOR = 0x4

        private const val AUDIO_MODE = 8
        private const val LIBRARY_NAME = "Viceroy 1.7.0"
        // Unsigned 64-bit constants as Apple's viewer sends them (0xEE46D97DE09C3000 and 0xEE46D97DFBD9C000).
        private val AUDIO_FIELD13: Long = java.lang.Long.parseUnsignedLong("EE46D97DE09C3000", 16)
        private val VIDEO_FIELD13: Long = java.lang.Long.parseUnsignedLong("EE46D97DFBD9C000", 16)

        private val REMOTE_ENDPOINT_INFO = ProtobufWriter().apply {
            uint(1, 0); uint(2, 1)
            string(3, "VirtualMac2,1"); string(4, "2215.5.1"); string(5, "25G83")
        }.data

        private val CODEC_ENTRIES: List<Triple<Long, Long, Long?>> = listOf(
            Triple(1L, 299L, null),
            Triple(4074L, 0L, 16384L),
            Triple(0L, 75_000_000L, 524_288L),
            Triple(0L, 20_000_000L, 98_304L),
            Triple(0L, 40_000_000L, 12_288L),
            Triple(0L, 60_000_000L, 262_144L),
            Triple(16L, 4100L, null),
            Triple(0L, 100_000_000L, 1_048_576L),
            Triple(4L, 6500L, null),
            Triple(0L, 6_000_000L, 131_072L),
        )

        private fun tail(blob: ProtobufWriter, entries: List<Triple<Long, Long, Long?>>, field13: Long) {
            blob.string(6, LIBRARY_NAME)
            blob.uint(8, 0)
            for (entry in entries) {
                blob.message(9) { m ->
                    m.uint(1, entry.first); m.uint(2, entry.second); entry.third?.let { m.uint(3, it) }
                }
            }
            blob.uint(13, field13)
            blob.uint(14, 2)
            blob.uint(16, 0)
        }

        fun audioBlob(ssrc: Long): ByteArray {
            val blob = ProtobufWriter()
            blob.uint(1, 1); blob.uint(2, 1)
            blob.message(3) { s ->
                s.uint(1, ssrc); s.uint(2, 0); s.uint(3, 0); s.uint(4, 0x5E7F); s.uint(5, 0); s.uint(6, 0)
            }
            tail(blob, CODEC_ENTRIES, AUDIO_FIELD13)
            return blob.data
        }

        fun videoBlob(video: MediaOfferVideo): ByteArray {
            fun codec(s: ProtobufWriter, id: Long, levels: List<Long>, features: String, field4: Long) {
                s.message(3) { c ->
                    c.uint(1, id)
                    for (level in levels) c.message(2) { e ->
                        e.uint(1, 1); e.uint(2, level); e.uint(3, 50115); e.uint(4, 0)
                    }
                    c.string(3, features)
                    c.uint(4, field4)
                }
            }
            val blob = ProtobufWriter()
            blob.uint(1, 1); blob.uint(2, 1)
            blob.message(5) { s ->
                s.uint(1, video.ssrc); s.uint(2, 0)
                codec(s, 123, listOf(1, 2, 1, 2), "FLS;MS:-1;LF:-1;LTR;CABAC;POS:0;EOD:1;HTS:2;RR:3;AR:4/3,5/8;XR:4/3,5/8;", 1)
                if (video.codec == MediaVideoCodec.HEVC) {
                    codec(s, 100, listOf(1, 2), "FLS;LF:-1;POS:5;EOD:1;HTS:2;RR:3;POSE:4;AR:4/3,5/8;XR:4/3,5/8;", 14)
                }
                s.uint(4, video.width.toLong()); s.uint(5, video.height.toLong()); s.uint(6, video.tilesPerFrame.toLong())
                s.uint(7, 1); s.uint(8, video.pixelFormats); s.uint(9, if (video.offersHDR) 0b1001L else 0b1L); s.uint(12, 1)
            }
            val entries = CODEC_ENTRIES.toMutableList().apply { add(0, removeAt(4)) }
            tail(blob, entries, VIDEO_FIELD13)
            return blob.data
        }

        private fun wrapped(mode: Int, blob: ByteArray, sessionID: UUID): ByteArray {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
            deflater.setInput(blob)
            deflater.finish()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                out.write(buffer, 0, n)
            }
            deflater.end()
            return BinaryPropertyList.dictionary(
                listOf(
                    "avcMediaStreamOptionRemoteEndpointInfo" to BplistValue.Data(REMOTE_ENDPOINT_INFO),
                    "avcMediaStreamNegotiatorMode" to BplistValue.Integer(mode),
                    "avcMediaStreamNegotiatorMediaBlob" to BplistValue.Data(out.toByteArray()),
                    "avcMediaStreamOptionCallID" to BplistValue.Text(sessionID.toString().uppercase()),
                )
            )
        }

        fun renewed(template: MediaOffer, random: java.security.SecureRandom = java.security.SecureRandom()): MediaOffer {
            fun key(): MediaLegKeys {
                val a = ByteArray(46); val b = ByteArray(46)
                random.nextBytes(a); random.nextBytes(b)
                return MediaLegKeys(a, b)
            }
            fun nextSsrc(): Long {
                while (true) {
                    val v = random.nextInt().toLong() and 0xffff_ffffL
                    if (v != 0L) return v
                }
            }
            val videos = template.videos.map { v ->
                MediaOfferVideo(nextSsrc(), key(), v.width, v.height, v.codec, v.tilesPerFrame, v.offersHDR, v.pixelFormats)
            }.toMutableList()
            return MediaOffer(template.sessionID, template.bandwidthProfile, template.flags, nextSsrc(), key(), videos)
        }

        fun make(legs: Int, codec: MediaVideoCodec, profile: BandwidthProfile, pixelFormats: Long = MediaOfferVideo.PIXEL_FORMATS_ALL): MediaOffer {
            var flags = FLAG_60FPS or FLAG_OMIT_CURSOR
            if (legs > 1) flags = flags or FLAG_60FPS_SECOND
            val zero = MediaLegKeys(ByteArray(46), ByteArray(46))
            val template = MediaOffer(
                UUID.randomUUID(), profile, flags, 0L, zero,
                (0 until legs).map { MediaOfferVideo(0L, zero, 0, 0, codec, 1, false, pixelFormats) }.toMutableList(),
            )
            return renewed(template)
        }
    }

    fun message(): ByteArray {
        val audio = Companion.wrapped(MediaOffer.AUDIO_MODE, MediaOffer.audioBlob(audioSSRC), sessionID)
        val videoOffers = videos.map { Companion.wrapped(bandwidthProfile.mode, MediaOffer.videoBlob(it), sessionID) }
        val w = WireWriter(0x80 + audio.size + videoOffers.sumOf { it.size + 92 })
        w.u8(Ard.C_MEDIA_OFFER).u8(0).u16(0).u16(3).u32(flags.toLong())
        w.u16(audio.size).u16(videoOffers[0].size).u16(if (videoOffers.size > 1) videoOffers[1].size else 0)
        w.u32(0)
        w.u64(sessionID.mostSignificantBits).u64(sessionID.leastSignificantBits)
        w.bytes(audioKeys.viewerToServer).bytes(audioKeys.serverToViewer)
        check(w.size == 0x80)
        w.bytes(audio)
        for ((video, offer) in videos.zip(videoOffers)) {
            w.bytes(video.keys.viewerToServer).bytes(video.keys.serverToViewer).bytes(offer)
        }
        val out = w.toByteArray()
        val bodyLength = out.size - 4
        check(bodyLength <= 0xffff)
        out[2] = (bodyLength ushr 8).toByte(); out[3] = bodyLength.toByte()
        return out
    }
}

class ProtobufWriter {
    private val out = java.io.ByteArrayOutputStream()
    val data: ByteArray get() = out.toByteArray()
    private fun varint(value: Long) {
        var v = value
        while (v and 0x7fL.inv() != 0L) {
            out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7
        }
        out.write((v and 0x7f).toInt())
    }
    fun uint(field: Long, value: Long) = apply { varint(field shl 3); varint(value) }
    fun bytes(field: Long, value: ByteArray) = apply { varint((field shl 3) or 2); varint(value.size.toLong()); out.write(value) }
    fun string(field: Long, value: String) = bytes(field, value.toByteArray(StandardCharsets.UTF_8))
    fun message(field: Long, build: (ProtobufWriter) -> Unit) = apply {
        val inner = ProtobufWriter(); build(inner); bytes(field, inner.data)
    }
}

sealed class BplistValue {
    data class Data(val bytes: ByteArray) : BplistValue()
    data class Integer(val value: Int) : BplistValue()
    data class Text(val text: String) : BplistValue()
}

object BinaryPropertyList {
    fun dictionary(entries: List<Pair<String, BplistValue>>): ByteArray {
        require(entries.size < 15)
        val out = java.io.ByteArrayOutputStream()
        fun marker(kind: Int, count: Int) {
            if (count < 15) {
                out.write(kind or count)
            } else if (count < 256) {
                out.write(kind or 0x0f); out.write(0x10); out.write(count)
            } else {
                // Binary plists need a two-byte length above 255; writing one byte here truncated
                // a long HEVC offer's compressed media blob and the Mac failed to decompress it.
                out.write(kind or 0x0f); out.write(0x11)
                out.write((count ushr 8) and 0xff); out.write(count and 0xff)
            }
        }
        out.write("bplist00".toByteArray(StandardCharsets.US_ASCII))
        val offsets = ArrayList<Int>()
        val n = entries.size
        offsets.add(out.size())
        marker(0xd0, n)
        for (i in 0 until n) out.write(1 + i)
        for (i in 0 until n) out.write(1 + n + i)
        for ((key, _) in entries) {
            offsets.add(out.size())
            val kb = key.toByteArray(StandardCharsets.UTF_8)
            marker(0x50, kb.size); out.write(kb)
        }
        for ((_, value) in entries) {
            offsets.add(out.size())
            when (value) {
                is BplistValue.Data -> { marker(0x40, value.bytes.size); out.write(value.bytes) }
                is BplistValue.Integer -> { out.write(0x10); out.write(value.value) }
                is BplistValue.Text -> {
                    val sb = value.text.toByteArray(StandardCharsets.UTF_8)
                    marker(0x50, sb.size); out.write(sb)
                }
            }
        }
        val table = out.size()
        require(table <= 0xffff)
        for (offset in offsets) { out.write(offset ushr 8); out.write(offset and 0xff) }
        out.write(byteArrayOf(0, 0, 0, 0, 0, 0, 2, 1))
        val trailer = WireWriter(24)
        trailer.u64(offsets.size.toLong()).u64(0).u64(table.toLong())
        out.write(trailer.toByteArray())
        return out.toByteArray()
    }
}

sealed class MediaReply {
    data class Ports(val audio: Int, val video: Int, val secondVideo: Int?, val hdr: List<Boolean>) : MediaReply()
    data class Answer(val videoLegs: Int) : MediaReply()
    data class Failure(val kind: Long, val subCode: Long) : MediaReply() {
        val heldByAnotherViewer get() = kind == 1L && subCode == 1L
        val noConfiguration get() = kind == 2L
    }
    data class Unknown(val type: Int) : MediaReply()

    companion object {
        fun parse(body: ByteArray): MediaReply {
            val r = WireReader(body)
            if (r.remaining < 8) throw WireError("media-stream reply of ${r.remaining} bytes")
            val type = r.u16()
            r.skip(6)
            return when (type) {
                1 -> {
                    if (r.remaining < 28) throw WireError("media-stream port message of ${body.size} bytes")
                    val audio = r.u16(); r.skip(4)
                    val video = r.u16(); val videoFlags = r.u32()
                    val second = r.u16(); val secondFlags = r.u32()
                    val hasSecond = (secondFlags and 1L) != 0L
                    val hdr = ArrayList<Boolean>()
                    hdr.add((videoFlags and 2L) != 0L)
                    if (hasSecond) hdr.add((secondFlags and 2L) != 0L)
                    Ports(audio, video, if (hasSecond) second else null, hdr)
                }
                2 -> {
                    if (r.remaining < 10) throw WireError("media-stream answer of ${body.size} bytes")
                    val audio = r.u16(); val video = r.u16(); val second = r.u16(); r.skip(4)
                    if (r.remaining < audio + video + second) throw WireError("media-stream answer lengths do not describe its ${body.size} bytes")
                    Answer(if (second == 0) 1 else 2)
                }
                3 -> {
                    if (r.remaining < 8) throw WireError("media-stream error of ${body.size} bytes")
                    Failure(r.u32(), r.u32())
                }
                else -> Unknown(type)
            }
        }
    }
}
