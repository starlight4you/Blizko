// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.protocol

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class WireError(message: String) : Exception(message)

/** Big-endian writer used for every ARD message. */
class WireWriter(initialCapacity: Int = 64) {
    private val out = ByteArrayOutputStream(initialCapacity)

    val size: Int get() = out.size()

    fun u8(value: Int) = apply { out.write(value and 0xff) }
    fun u16(value: Int) = apply {
        out.write((value ushr 8) and 0xff)
        out.write(value and 0xff)
    }
    fun u32(value: Long) = apply {
        out.write(((value ushr 24) and 0xff).toInt())
        out.write(((value ushr 16) and 0xff).toInt())
        out.write(((value ushr 8) and 0xff).toInt())
        out.write((value and 0xff).toInt())
    }
    fun u32(value: Int) = u32(value.toLong() and 0xffff_ffffL)
    fun i32(value: Int) = u32(value)
    fun u64(value: Long) = apply {
        for (shift in 56 downTo 0 step 8) out.write(((value ushr shift) and 0xff).toInt())
    }
    fun i64(value: Long) = u64(value)
    fun f32(value: Float) = apply { u32(java.lang.Float.floatToRawIntBits(value)) }
    fun f64(value: Double) = apply { u64(java.lang.Double.doubleToRawLongBits(value)) }
    fun bytes(value: ByteArray) = apply { out.write(value) }
    fun bytes(value: ByteArray, offset: Int, length: Int) = apply { out.write(value, offset, length) }
    fun zeros(count: Int) = apply { repeat(count) { out.write(0) } }
    fun padTo(length: Int) = apply { require(length >= size); zeros(length - size) }
    fun ascii(text: String) = apply { bytes(text.toByteArray(StandardCharsets.US_ASCII)) }
    fun utf8(text: String) = apply { bytes(text.toByteArray(StandardCharsets.UTF_8)) }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Bounds-checked big-endian reader. All reads throw [WireError] rather than BufferUnderflowException. */
class WireReader(val data: ByteArray, var pos: Int = 0, val end: Int = data.size) {
    val remaining: Int get() = end - pos

    private fun need(count: Int) {
        if (count < 0 || remaining < count) throw WireError("truncated: need $count bytes, have $remaining")
    }

    fun u8(): Int {
        need(1)
        return data[pos++].toInt() and 0xff
    }
    fun i8(): Int {
        need(1)
        return data[pos++].toInt()
    }
    fun u16(): Int {
        need(2)
        val v = ((data[pos].toInt() and 0xff) shl 8) or (data[pos + 1].toInt() and 0xff)
        pos += 2
        return v
    }
    fun i16(): Int {
        val v = u16()
        return if (v >= 0x8000) v - 0x10000 else v
    }
    fun u32(): Long {
        need(4)
        val v = ((data[pos].toLong() and 0xff) shl 24) or
            ((data[pos + 1].toLong() and 0xff) shl 16) or
            ((data[pos + 2].toLong() and 0xff) shl 8) or
            (data[pos + 3].toLong() and 0xff)
        pos += 4
        return v
    }
    fun u32Int(): Int = u32().toInt()
    fun i32(): Int = u32().toInt()
    fun u64(): Long {
        need(8)
        var v = 0L
        repeat(8) { v = (v shl 8) or (data[pos++].toLong() and 0xff) }
        return v
    }
    fun i64(): Long = u64()
    fun f32(): Float = java.lang.Float.intBitsToFloat(i32())
    fun f64(): Double = java.lang.Double.longBitsToDouble(u64())
    fun take(count: Int): ByteArray {
        need(count)
        val result = data.copyOfRange(pos, pos + count)
        pos += count
        return result
    }
    fun sub(count: Int): WireReader {
        need(count)
        val sub = WireReader(data, pos, pos + count)
        pos += count
        return sub
    }
    fun skip(count: Int) {
        need(count)
        pos += count
    }
    fun rest(): ByteArray = take(remaining)
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

fun hexBytes(hex: String): ByteArray {
    val clean = hex.filterNot { it.isWhitespace() }
    require(clean.length % 2 == 0)
    return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
