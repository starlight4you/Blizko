// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.protocol

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** Client-to-server message builders. Each returns a complete message. */
object ClientMessage {
    private fun framed(type: Int, body: ByteArray): ByteArray {
        require(body.size <= 0xffff)
        return WireWriter(4 + body.size).u8(type).u8(0).u16(body.size).bytes(body).toByteArray()
    }

    fun clientInit(flags: Int): ByteArray = byteArrayOf(flags.toByte())

    fun setPixelFormat(format: PixelFormat): ByteArray =
        WireWriter(20).u8(Ard.C_SET_PIXEL_FORMAT).zeros(3).also { format.write(it) }.toByteArray()

    fun setEncodings(encodings: IntArray): ByteArray {
        val w = WireWriter(4 + encodings.size * 4)
        w.u8(Ard.C_SET_ENCODINGS).u8(0).u16(encodings.size)
        for (enc in encodings) w.i32(enc)
        return w.toByteArray()
    }

    fun framebufferUpdateRequest(incremental: Boolean, x: Int, y: Int, width: Int, height: Int): ByteArray =
        WireWriter(10).u8(Ard.C_FRAMEBUFFER_UPDATE_REQUEST).u8(if (incremental) 1 else 0)
            .u16(x).u16(y).u16(width).u16(height).toByteArray()

    fun keyEvent(keysym: Int, isDown: Boolean): ByteArray =
        WireWriter(8).u8(Ard.C_KEY_EVENT).u8(if (isDown) 1 else 0).u16(0).u32(keysym).toByteArray()

    /** Apple's numbering: bit 0 left, bit 1 right, bit 2 centre. */
    fun pointerEvent(buttonMask: Int, x: Int, y: Int): ByteArray =
        WireWriter(6).u8(Ard.C_POINTER_EVENT).u8(buttonMask).u16(x).u16(y).toByteArray()

    fun viewerInfo(): ByteArray {
        val w = WireWriter(66)
        w.u8(Ard.C_VIEWER_INFO).u8(0).u16(62)
        w.u16(1).u32(2)
        for (part in intArrayOf(6, 1, 0)) w.u32(part)
        for (part in intArrayOf(26, 6, 2)) w.u32(part)
        val bitmap = ByteArray(32)
        bitmap[0] = 0xb0.toByte()
        bitmap[2] = 0x0c
        bitmap[3] = 0x03
        bitmap[4] = 0x90.toByte()
        bitmap[10] = 0x40
        w.bytes(bitmap)
        return w.toByteArray()
    }

    fun setMode(mode: Int): ByteArray = WireWriter(4).u8(Ard.C_SET_MODE).u8(0).u16(mode).toByteArray()

    fun startEncryption(): ByteArray =
        byteArrayOf(0x12, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01)

    fun enableInboundDecryption(): ByteArray =
        byteArrayOf(0x12, 0x00, 0x00, 0x02, 0x00, 0x01, 0x00, 0x00)

    fun autoPasteboard(enabled: Boolean): ByteArray =
        byteArrayOf(Ard.C_AUTO_PASTEBOARD.toByte(), 0, 0, if (enabled) 1 else 2, 0, 0, 0, 0)

    fun pasteboardFetch(token: Long): ByteArray =
        WireWriter(8).u8(Ard.C_PASTEBOARD_FETCH).zeros(3).u32(token).toByteArray()

    fun autoFramebufferUpdate(intervalMicros: Long?, width: Int, height: Int): ByteArray {
        val w = WireWriter(16)
        w.u8(Ard.C_AUTO_FRAMEBUFFER_UPDATE).u8(0).u16(1)
        if (intervalMicros == null) w.u32(0xffff_ffffL)
        else w.u32(minOf(maxOf(intervalMicros, 0L), 0xffff_fffeL))
        w.u16(0).u16(0).u16(width).u16(height)
        return w.toByteArray()
    }

    fun setDisplay(id: Long?): ByteArray =
        WireWriter(8).u8(Ard.C_SET_DISPLAY).u8(if (id == null) 1 else 0).u16(0).u32(id ?: 0L).toByteArray()

    fun setServerScaling(factor: Double): ByteArray =
        WireWriter(10).u8(Ard.C_SET_SERVER_SCALING).u8(0).f64(factor).toByteArray()

    fun setDisplayConfiguration(displays: List<VirtualDisplayMode>, dynamic: Boolean): ByteArray {
        require(displays.size in 1..2)
        val body = WireWriter(8 + displays.size * 0x130)
        body.u16(1).u16(displays.size).u32(0)
        for ((index, mode) in displays.withIndex()) body.bytes(descriptor(mode, index, dynamic))
        return framed(Ard.C_SET_DISPLAY_CONFIGURATION, body.toByteArray())
    }

    private fun descriptor(mode: VirtualDisplayMode, index: Int, dynamic: Boolean): ByteArray {
        val presets = listOf(
            VirtualDisplayMode(2880, 1800, 1440, 900, mode.refreshRate, mode.isHDR),
            VirtualDisplayMode(3840, 2160, 1920, 1080, mode.refreshRate, mode.isHDR),
            VirtualDisplayMode(2880, 1620, 1440, 810, mode.refreshRate, mode.isHDR),
            VirtualDisplayMode(2624, 1696, 1312, 848, mode.refreshRate, mode.isHDR),
        )
        val modes = listOf(mode) + presets
        val name = if (index == 0) "Screen Sharing Virtual Display" else "Screen Sharing Virtual Display #${index + 1}"
        val mmPerPixel = 25.4 / 264.0
        val maxW = modes.maxOf { it.pixelWidth }
        val maxH = modes.maxOf { it.pixelHeight }
        val w = WireWriter(0x9c + modes.size * 0x1c)
        w.u16(w.size) // placeholder, fixed at the end
        w.bytes(name.toByteArray(StandardCharsets.UTF_8).let { if (it.size > 119) it.copyOf(119) else it })
        w.padTo(0x7a)
        w.u32(if (dynamic) 1 else 0)
        w.u32(0)
        w.f32((maxW * mmPerPixel).toFloat())
        w.f32((maxH * mmPerPixel).toFloat())
        w.u32(maxW).u32(maxH)
        w.u16(0).u16(0).u32(7)
        w.u16(modes.size)
        check(w.size == 0x9c)
        for (entry in modes) {
            w.u32(entry.pixelWidth).u32(entry.pixelHeight).u32(entry.pointWidth).u32(entry.pointHeight)
                .f64(entry.refreshRate).u32(if (entry.isHDR) 1 else 0)
        }
        val bytes = w.toByteArray()
        check(bytes.size == 0x9c + modes.size * 0x1c)
        // The total length was written before the child entries existed.
        bytes[0] = (bytes.size ushr 8).toByte()
        bytes[1] = (bytes.size and 0xff).toByte()
        return bytes
    }

    // MARK: Scroll and gestures

    const val FLAG_CONTINUOUS = 0x2

    fun scroll(deltaX: Int, deltaY: Int, x: Int, y: Int, phase: Int = 0, momentumPhase: Int = 0, flags: Int = FLAG_CONTINUOUS): ByteArray {
        val pointsPerLine = 10
        val axes = intArrayOf(deltaX, deltaY, 0)
        val w = WireWriter(58)
        w.u8(Ard.C_EVENT2).u8(0).u16(54).u16(1).u16(11)
        for (p in axes) w.u16(p / pointsPerLine and 0xffff)
        for (p in axes) w.i32(((p.toLong() * 65536) / pointsPerLine).toInt())
        for (p in axes) w.i32(p)
        w.u32(phase).u32(momentumPhase).u32(0).u32(flags)
        w.u16(x).u16(y)
        return w.toByteArray()
    }

    private fun eventHeader(kind: Int, bodyLength: Int, version: Int = 1): WireWriter =
        WireWriter(4 + bodyLength).u8(Ard.C_EVENT2).u8(0).u16(bodyLength).u16(version).u16(kind)

    fun gestureBegin(seriesType: Long, x: Int, y: Int): ByteArray =
        eventHeader(1, 12).u32(seriesType).u16(x).u16(y).toByteArray()

    fun gestureEnd(seriesType: Long, x: Int, y: Int): ByteArray =
        eventHeader(2, 12).u32(seriesType).u16(x).u16(y).toByteArray()

    fun gestureMagnify(magnification: Double, phase: Long, mask: Long = 4, x: Int, y: Int): ByteArray =
        eventHeader(3, 32, 2).f64(if (magnification.isFinite()) magnification else 0.0).u16(x).u16(y).u64(phase).u64(mask).toByteArray()

    fun gestureSmartMagnify(x: Int, y: Int): ByteArray = eventHeader(4, 8).u16(x).u16(y).toByteArray()

    fun gestureRotate(degrees: Double, phase: Long, mask: Long = 4, x: Int, y: Int): ByteArray =
        eventHeader(5, 32, 2).f64(if (degrees.isFinite()) degrees else 0.0).u16(x).u16(y).u64(phase).u64(mask).toByteArray()

    fun gestureLookUp(x: Int, y: Int): ByteArray = eventHeader(7, 8).u16(x).u16(y).toByteArray()

    fun gestureScroll(dx: Float, dy: Float, dz: Float = 0f, naturalScrolling: Boolean, phase: Int, mask: Int, x: Int, y: Int): ByteArray =
        eventHeader(8, 32).f32(dx).f32(dy).f32(dz).u32(if (naturalScrolling) 1 else 0).u32(phase).u32(mask).u16(x).u16(y).toByteArray()

    /**
     * A HID input report (`0x26`) for the virtual touch screen macOS 27.3+ keeps for each display.
     * Unlike every other RFB message, its header fields are little-endian (`RFBSendHIDReport`):
     * `26 00`, u16 LE length (`16 + report.size`), u16 LE version (`1`), 8 zero bytes,
     * u32 LE display screen id, u16 LE report length, report bytes.
     */
    fun hidReport(display: Long, report: ByteArray): ByteArray {
        require(report.size <= 0xffff - 16) { "HID report exceeds its length field" }
        val out = ByteArray(20 + report.size)
        out[0] = Ard.C_HID_REPORT.toByte()
        out[1] = 0
        val bodyLen = 16 + report.size
        out[2] = (bodyLen and 0xff).toByte()
        out[3] = ((bodyLen ushr 8) and 0xff).toByte()
        out[4] = 1; out[5] = 0 // version 1 LE
        // bytes 6..13 are zero
        out[14] = (display and 0xff).toByte()
        out[15] = ((display ushr 8) and 0xff).toByte()
        out[16] = ((display ushr 16) and 0xff).toByte()
        out[17] = ((display ushr 24) and 0xff).toByte()
        out[18] = (report.size and 0xff).toByte()
        out[19] = ((report.size ushr 8) and 0xff).toByte()
        System.arraycopy(report, 0, out, 20, report.size)
        return out
    }
}

/** Records the plaintext blocks of `0x10` EncryptedInputEvent before the input key encrypts them. */
object EncryptedInput {
    const val PLAIN_FLAGS = 0x00

    fun pointerBlock(buttonMask: Int, x: Int, y: Int, elapsedMicros: Long): ByteArray =
        WireWriter(16).zeros(6).u32(elapsedMicros and 0xffff_ffffL).u8(0xff).u8(buttonMask).u16(x).u16(y).toByteArray()

    fun keyBlock(keysym: Int, isDown: Boolean, elapsedMicros: Long): ByteArray =
        WireWriter(16).u8(0xff).u8(if (isDown) 1 else 0).u32(keysym).u32(elapsedMicros and 0xffff_ffffL).zeros(6).toByteArray()

    fun message(flags: Int, sealedBlock: ByteArray): ByteArray =
        WireWriter(18).u8(Ard.C_ENCRYPTED_INPUT).u8(flags).bytes(sealedBlock).toByteArray()
}

/** X11 keysyms as a Mac's Screen Sharing server reads them. */
object Keysyms {
    const val BACKSPACE = 0xff08
    const val TAB = 0xff09
    const val RETURN = 0xff0d
    const val ESCAPE = 0xff1b
    const val DELETE = 0xffff
    const val HOME = 0xff50
    const val LEFT = 0xff51
    const val UP = 0xff52
    const val RIGHT = 0xff53
    const val DOWN = 0xff54
    const val PAGE_UP = 0xff55
    const val PAGE_DOWN = 0xff56
    const val END = 0xff57
    const val INSERT = 0xff63
    const val PRINT_SCREEN = 0xff61
    const val SCROLL_LOCK = 0xff14
    const val PAUSE = 0xff13
    const val MENU = 0xff67
    const val CAPS_LOCK = 0xffe5
    const val SHIFT_LEFT = 0xffe1
    const val SHIFT_RIGHT = 0xffe2
    const val CONTROL_LEFT = 0xffe3
    const val CONTROL_RIGHT = 0xffe4
    const val META_LEFT = 0xffe7 // Option on a Mac
    const val META_RIGHT = 0xffe8
    const val ALT_LEFT = 0xffe9
    const val ALT_RIGHT = 0xffea
    const val SUPER_LEFT = 0xffeb // Command on a Mac
    const val SUPER_RIGHT = 0xffec
    const val F1 = 0xffbe
    const val F13 = 0xffca

    /**
     * Keysyms that type one Unicode code point (or, for a supplementary character, its two UTF-16
     * surrogates, as a Mac drops keysyms above U+FFFF). Mirrors X11Keysym.keysyms(for:style: .mac).
     */
    fun forCodePoint(cp: Int): List<Int> = when (cp) {
        '\n'.code, '\r'.code -> listOf(RETURN)
        '\t'.code -> listOf(TAB)
        0x08 -> listOf(BACKSPACE)
        0x1b -> listOf(ESCAPE)
        0x7f -> listOf(DELETE)
        in 0x20..0x7e, in 0xa0..0xff -> listOf(cp)
        in 0x100..0xffff -> listOf(0x0100_0000 or cp)
        in 0x10000..0x10ffff -> {
            val v = cp - 0x10000
            listOf(0x0100_0000 or (0xd800 + (v shr 10)), 0x0100_0000 or (0xdc00 + (v and 0x3ff)))
        }
        else -> emptyList()
    }

    fun keysymsForText(text: String): List<Int> {
        val result = ArrayList<Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            result += forCodePoint(cp)
            i += Character.charCount(cp)
        }
        return result
    }

    fun keypadNumber(digit: Int): Int = if (digit == 0) 0xffb0 else 0xffb1 + (digit - 1)
    fun functionKey(n: Int): Int = if (n in 1..12) F1 + (n - 1) else F13 + (n - 13)
}
