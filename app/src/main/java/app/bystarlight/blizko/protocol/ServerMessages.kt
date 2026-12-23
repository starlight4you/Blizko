// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.protocol

import java.io.EOFException
import java.io.InputStream
import java.nio.charset.StandardCharsets

data class RectangleHeader(val x: Int, val y: Int, val width: Int, val height: Int, val encoding: Int)

sealed class RectangleBody {
    data class Raw(val pixels: ByteArray) : RectangleBody()
    data class Zlib(val chunk: ByteArray) : RectangleBody()
    data class Zrle(val chunk: ByteArray) : RectangleBody()
    data class Adaptive(val chunk: ByteArray) : RectangleBody()
    data class Rekey(val body: ByteArray) : RectangleBody()
    data class CursorImage(val cacheID: Long, val deflated: ByteArray) : RectangleBody()
    object CursorPosition : RectangleBody()
    data class DisplayLayoutBody(val layout: DisplayLayout) : RectangleBody()
    data class KeyboardSource(val inputSourceID: String, val secureInputActive: Boolean) : RectangleBody()
    data class MediaStream(val body: ByteArray) : RectangleBody()
    object DesktopSize : RectangleBody()
    object LastRectangle : RectangleBody()
    object Ignored : RectangleBody()
    data class Unusable(val reason: String) : RectangleBody()
}

data class Rectangle(val header: RectangleHeader, val body: RectangleBody)

sealed class ServerEvent {
    data class UpdateBegan(val rectangleCount: Int) : ServerEvent()
    data class RectangleEvent(val rectangle: Rectangle) : ServerEvent()
    object UpdateEnded : ServerEvent()
    object Bell : ServerEvent()
    data class CutText(val text: String) : ServerEvent()
    data class Status(val code: Int) : ServerEvent()
    data class Pasteboard(val token: Long, val uncompressedLength: Long, val compressedLength: Long) : ServerEvent()
    data class Notice(val description: String) : ServerEvent()
}

class ServerStreamException(message: String) : Exception(message)

/**
 * Blocking parser for the Mac's byte stream. Runs on a dedicated reader thread, so reading exactly
 * what a message needs costs nothing and keeps the state machine small.
 */
class ServerMessageParser(private val input: InputStream) {
    var pixelFormat: PixelFormat = PixelFormat.BGRX
    private var rectanglesRemaining: Int? = null

    val isInsideUpdate: Boolean get() = rectanglesRemaining != null

    private fun readFully(count: Int): ByteArray {
        if (count < 0) throw ServerStreamException("negative read")
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n < 0) throw EOFException("connection closed")
            offset += n
        }
        return out
    }
    private fun u8(): Int = input.read().let { if (it < 0) throw EOFException("connection closed"); it }
    private fun u16(): Int = (u8() shl 8) or u8()
    private fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()
    private fun skip(count: Int) {
        var left = count
        val buffer = ByteArray(minOf(count, 65536))
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size))
            if (n < 0) throw EOFException("connection closed")
            left -= n
        }
    }
    private fun skipLong(length: Long) {
        if (length < 0 || length > Int.MAX_VALUE) throw ServerStreamException("length $length is too large")
        skip(length.toInt())
    }

    fun next(): ServerEvent {
        val remaining = rectanglesRemaining
        if (remaining != null) {
            if (remaining == 0) { rectanglesRemaining = null; return ServerEvent.UpdateEnded }
            val headerBytes = readFully(12)
            val hr = WireReader(headerBytes)
            val header = RectangleHeader(hr.u16(), hr.u16(), hr.u16(), hr.u16(), hr.i32())
            val rectangle = Rectangle(header, parseRectangleBody(header))
            rectanglesRemaining = if (rectangle.body is RectangleBody.LastRectangle) 0 else remaining - 1
            return ServerEvent.RectangleEvent(rectangle)
        }
        val type = u8()
        return when (type) {
            0x00 -> {
                u8()
                val count = u16()
                rectanglesRemaining = count
                ServerEvent.UpdateBegan(count)
            }
            0x02 -> ServerEvent.Bell
            0x03 -> {
                skip(3)
                val length = u32()
                if (length > (1 shl 20)) throw ServerStreamException("cut text of $length bytes")
                val bytes = readFully(length.toInt())
                ServerEvent.CutText(String(bytes, StandardCharsets.UTF_8))
            }
            0x14 -> {
                u8()
                val length = u16()
                val body = readFully(length)
                if (body.size < 4) return ServerEvent.Notice("status of ${body.size} bytes")
                val r = WireReader(body)
                r.skip(2)
                ServerEvent.Status(r.u16())
            }
            0x15 -> {
                skip(12)
                val length = readFully(2).let { ((it[1].toInt() and 0xff) shl 8) or (it[0].toInt() and 0xff) }
                readFully(length)
                ServerEvent.Notice("accessibility")
            }
            0x1e -> {
                u16()
                skip(2)
                val token = u32()
                val length = u32()
                val path = String(readFully(length.toInt()), StandardCharsets.UTF_8)
                ServerEvent.Notice("drop destination $token: $path")
            }
            0x1f -> {
                u8()
                val flags = u8()
                u8()
                val token = u32()
                val uncompressed = u32()
                val compressed = u32()
                if (compressed > 100L * 1024 * 1024 || uncompressed > 100L * 1024 * 1024)
                    throw ServerStreamException("pasteboard of $compressed bytes, $uncompressed inflated")
                skipLong(compressed)
                ServerEvent.Pasteboard(token, uncompressed, compressed)
            }
            0x20 -> {
                u16(); skip(2)
                val token = u32(); u32()
                val compressed = u32()
                skipLong(compressed)
                ServerEvent.Notice("drag $token")
            }
            0x22 -> {
                u16(); skip(2)
                val length = u32()
                skipLong(length)
                ServerEvent.Notice("file transfer $length bytes")
            }
            0x23 -> {
                skip(1)
                val length = u16()
                skip(maxOf(length, 14))
                ServerEvent.Notice("user request")
            }
            0x51 -> {
                skip(1)
                val length = u32()
                if (length > 16L * 1024 * 1024) throw ServerStreamException("system info of $length bytes")
                skipLong(length)
                ServerEvent.Notice("system info")
            }
            else -> throw ServerStreamException("server message type 0x%02x".format(type))
        }
    }

    private fun parseRectangleBody(header: RectangleHeader): RectangleBody {
        return when (header.encoding) {
            Ard.ENC_RAW -> {
                val length = header.width.toLong() * header.height * pixelFormat.bytesPerPixel
                if (length > 96L * 1024 * 1024) throw ServerStreamException("raw rectangle of $length bytes")
                RectangleBody.Raw(readFully(length.toInt()))
            }
            Ard.ENC_ZLIB -> RectangleBody.Zlib(counted32(96L * 1024 * 1024, "zlib rectangle"))
            Ard.ENC_ZRLE -> RectangleBody.Zrle(counted32(96L * 1024 * 1024, "ZRLE rectangle"))
            Ard.ENC_APPLE_ADAPTIVE -> RectangleBody.Adaptive(counted32(96L * 1024 * 1024, "adaptive rectangle"))
            Ard.ENC_APPLE_REKEY -> RectangleBody.Rekey(readFully(36))
            Ard.ENC_APPLE_CURSOR_IMAGE -> {
                val cacheID = u32()
                RectangleBody.CursorImage(cacheID, counted32(1L shl 20, "cursor image"))
            }
            Ard.ENC_APPLE_CURSOR_POSITION -> RectangleBody.CursorPosition
            Ard.ENC_APPLE_DISPLAY_LAYOUT -> {
                val length = u16()
                val payload = readFully(length)
                try {
                    RectangleBody.DisplayLayoutBody(DisplayLayout.parse(WireReader(payload)))
                } catch (e: Exception) {
                    RectangleBody.Unusable(e.message ?: "unreadable display layout")
                }
            }
            Ard.ENC_APPLE_KEYBOARD_SOURCE -> {
                val length = u16()
                val payload = readFully(length)
                try {
                    val r = WireReader(payload)
                    r.skip(2)
                    val flag = r.u32()
                    val name = String(r.take(r.u16()), StandardCharsets.UTF_8)
                    RectangleBody.KeyboardSource(name, (flag and 1L) != 0L)
                } catch (e: Exception) {
                    RectangleBody.Unusable(e.message ?: "unreadable keyboard source")
                }
            }
            Ard.ENC_APPLE_VENDOR_KEYSYMS, Ard.ENC_APPLE_DEVICE_INFO, Ard.ENC_APPLE_USER_INFO -> {
                skip(u16()); RectangleBody.Ignored
            }
            Ard.ENC_APPLE_DISPLAY_INFO -> {
                skip(8)
                val count = u16()
                skip(count * 0x1c)
                RectangleBody.Ignored
            }
            Ard.ENC_APPLE_MEDIA_STREAM -> RectangleBody.MediaStream(readFully(u16()))
            Ard.ENC_DESKTOP_SIZE -> RectangleBody.DesktopSize
            Ard.ENC_LAST_RECT -> RectangleBody.LastRectangle
            else -> throw ServerStreamException("rectangle encoding ${header.encoding} was never requested")
        }
    }

    private fun counted32(limit: Long, what: String): ByteArray {
        val length = u32()
        if (length > limit) throw ServerStreamException("$what of $length bytes")
        return readFully(length.toInt())
    }
}
