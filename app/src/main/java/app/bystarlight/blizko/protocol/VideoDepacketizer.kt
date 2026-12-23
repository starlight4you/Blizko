// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.protocol

import java.io.ByteArrayOutputStream

/** One coded picture: every NAL unit that shares an RTP timestamp, in order, without start codes. */
data class AccessUnit(
    val codec: MediaVideoCodec,
    val timestamp: Long,
    val ssrc: Long,
    val nalUnits: List<ByteArray>,
    val isKeyframe: Boolean,
    val isRefresh: Boolean,
    val wantsAcknowledgement: Boolean,
) {
    val totalBytes: Int get() = nalUnits.sumOf { it.size }

    /** The picture as an Annex B byte stream: each NAL unit behind a four-byte start code. */
    fun annexB(): ByteArray {
        val out = ByteArrayOutputStream(totalBytes + nalUnits.size * 4)
        for (unit in nalUnits) {
            out.write(0); out.write(0); out.write(0); out.write(1)
            out.write(unit)
        }
        return out.toByteArray()
    }
}

object HevcNal {
    const val IDR_WITH_RADL = 19
    const val IDR_NO_LP = 20
    const val CRA = 21
    const val VPS = 32
    const val SPS = 33
    const val PPS = 34
    const val AGGREGATION = 48
    const val FRAGMENTATION = 49
    const val PACI = 50
    fun type(firstByte: Int): Int = (firstByte ushr 1) and 0x3f
}

object H264Nal {
    const val IDR = 5
    const val SPS = 7
    const val PPS = 8
    const val APPLE_SAMPLE_DESCRIPTION = 18
    const val AGGREGATION = 24
    const val FRAGMENTATION = 28
    fun type(firstByte: Int): Int = firstByte and 0x1f

    /** SPS and PPS units of an `avcC` box (ISO/IEC 14496-15, 5.3.3.1) found anywhere in [data]. */
    fun parameterSetsInSampleDescription(data: ByteArray): List<ByteArray>? {
        if (data.size < 8) return null
        var at = -1
        for (i in 4..(data.size - 4)) {
            if (data[i] == 'a'.code.toByte() && data[i + 1] == 'v'.code.toByte() &&
                data[i + 2] == 'c'.code.toByte() && data[i + 3] == 'C'.code.toByte()) { at = i; break }
        }
        if (at < 0) return null
        val boxStart = at - 4
        val boxSize = ((data[boxStart].toInt() and 0xff) shl 24) or ((data[boxStart + 1].toInt() and 0xff) shl 16) or
            ((data[boxStart + 2].toInt() and 0xff) shl 8) or (data[boxStart + 3].toInt() and 0xff)
        val end = minOf(data.size, boxStart + maxOf(boxSize, 0))
        var offset = at + 4 + 5
        val units = ArrayList<ByteArray>()
        if (offset >= end) return null
        val spsCount = data[offset].toInt() and 0x1f
        offset += 1
        fun read(count: Int): Boolean {
            repeat(count) {
                if (offset + 2 > end) return false
                val length = ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)
                offset += 2
                if (length <= 0 || offset + length > end) return false
                units.add(data.copyOfRange(offset, offset + length))
                offset += length
            }
            return true
        }
        if (!read(spsCount) || offset >= end) return null
        val ppsCount = data[offset].toInt() and 0xff
        offset += 1
        if (!read(ppsCount)) return null
        val types = units.map { type(it[0].toInt() and 0xff) }
        if (SPS !in types || PPS !in types) return null
        return units
    }
}

/**
 * Reassembles the pictures of one RTP video stream as a Mac sends a whole display: HEVC
 * (RFC 7798) or H.264 (RFC 6184, packetization mode 1). Port of ARDProtocol/VideoDepacketizer.
 */
class VideoDepacketizer(val codec: MediaVideoCodec = MediaVideoCodec.HEVC) {
    sealed class Output {
        object None : Output()
        object Loss : Output()
        data class Picture(val unit: AccessUnit) : Output()
    }

    private var ssrc: Long? = null
    private var nextSequence: Int? = null
    private var parameterSets: MutableList<ByteArray> = ArrayList()
    private var timestamp: Long? = null
    private val units = ArrayList<ByteArray>()
    private var fragment: ByteArrayOutputStream? = null
    private var gathered = 0
    private var pictureSpoiled = false
    private var pictureFollowsGap = false
    private var picturePackets = 0
    private var framePacketCount: Int? = null
    private var isRefresh = false
    private var wantsAcknowledgement = false

    var isWaitingForRestart = true; private set
    var acceptsRefresh = false
    var withheld = 0; private set
    var lastWithheld: Pair<List<Int>, Boolean>? = null; private set
    var spoiled = 0; private set

    fun requireKeyframe() { isWaitingForRestart = true; acceptsRefresh = false }
    fun requireRestart() { isWaitingForRestart = true }

    private fun resetAll() {
        ssrc = null; nextSequence = null; parameterSets = ArrayList(); timestamp = null; units.clear()
        fragment = null; gathered = 0; pictureSpoiled = false; pictureFollowsGap = false
        picturePackets = 0; framePacketCount = null; isRefresh = false; wantsAcknowledgement = false
        isWaitingForRestart = true; acceptsRefresh = false; withheld = 0; lastWithheld = null; spoiled = 0
    }

    private fun s16(v: Int): Int = (v shl 16) shr 16

    fun push(packet: RtpPacket): Output {
        var output: Output = Output.None
        var followsGap = false
        if (packet.ssrc != ssrc) {
            if (ssrc != null) resetAll()
            ssrc = packet.ssrc
        } else {
            val expected = nextSequence
            if (expected != null && packet.sequence != expected) {
                val distance = s16(packet.sequence - expected)
                if (distance < 0 && distance >= -SequenceTracker.MAX_LATENESS) return Output.None
                followsGap = true
                if (!isWaitingForRestart) { isWaitingForRestart = true; output = Output.Loss }
            }
        }
        nextSequence = (packet.sequence + 1) and 0xffff

        if (timestamp == null || packet.timestamp != timestamp) {
            beginPicture(packet.timestamp)
            pictureFollowsGap = followsGap
        } else if (followsGap) {
            pictureSpoiled = true
            fragment = null
        }
        isRefresh = isRefresh || packet.isRefresh
        wantsAcknowledgement = wantsAcknowledgement || packet.wantsAcknowledgement
        picturePackets++
        packet.mediaControl?.framePacketCount?.let { framePacketCount = it }

        if (!pictureSpoiled && !take(packet.payload)) {
            pictureSpoiled = true
            fragment = null
        }
        if (!packet.marker) return output
        val result = finishPicture(packet)
        beginPicture(null)
        return if (result != null) result else output
    }

    private fun finishPicture(packet: RtpPacket): Output? {
        if (pictureFollowsGap) {
            val count = framePacketCount
            if (count == null || count != picturePackets) pictureSpoiled = true
        }
        if (pictureSpoiled || fragment != null || units.isEmpty()) {
            spoiled++
            if (!isWaitingForRestart) { isWaitingForRestart = true; return Output.Loss }
            return null
        }
        val isKeyframe: Boolean
        val types: List<Int>
        when (codec) {
            MediaVideoCodec.HEVC -> {
                types = units.map { HevcNal.type(it[0].toInt() and 0xff) }
                val hasParameters = types.contains(HevcNal.SPS) && types.contains(HevcNal.PPS)
                val hasIntra = types.any { it == HevcNal.IDR_WITH_RADL || it == HevcNal.IDR_NO_LP || it == HevcNal.CRA }
                isKeyframe = hasParameters && hasIntra
            }
            MediaVideoCodec.H264 -> {
                val inBand = units.filter { val t = H264Nal.type(it[0].toInt() and 0xff); t == H264Nal.SPS || t == H264Nal.PPS }
                if (inBand.isNotEmpty()) parameterSets = ArrayList(inBand)
                var found = units.map { H264Nal.type(it[0].toInt() and 0xff) }
                if (found.none { it != H264Nal.SPS && it != H264Nal.PPS }) return null
                val hasIntra = found.contains(H264Nal.IDR)
                if (hasIntra && inBand.isEmpty() && parameterSets.isNotEmpty()) {
                    units.addAll(0, parameterSets)
                    found = units.map { H264Nal.type(it[0].toInt() and 0xff) }
                }
                types = found
                isKeyframe = hasIntra && found.contains(H264Nal.SPS) && found.contains(H264Nal.PPS)
            }
        }
        if (isWaitingForRestart) {
            val allowed = isKeyframe || (codec == MediaVideoCodec.HEVC && isRefresh && acceptsRefresh)
            if (!allowed) {
                withheld++
                lastWithheld = types to isRefresh
                return null
            }
            isWaitingForRestart = false
        }
        return Output.Picture(
            AccessUnit(codec, packet.timestamp, packet.ssrc, ArrayList(units), isKeyframe, isRefresh, wantsAcknowledgement)
        )
    }

    private fun beginPicture(newTimestamp: Long?) {
        timestamp = newTimestamp
        units.clear(); fragment = null; gathered = 0
        pictureSpoiled = false; pictureFollowsGap = false; picturePackets = 0; framePacketCount = null
        isRefresh = false; wantsAcknowledgement = false
    }

    private fun take(payload: ByteArray): Boolean {
        if (gathered + payload.size > MAX_PICTURE_SIZE) return false
        gathered += payload.size
        val taken = if (codec == MediaVideoCodec.HEVC) takeHEVC(payload) else takeH264(payload)
        return taken && units.size <= MAX_UNITS
    }

    private fun takeH264(payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false
        val first = payload[0].toInt() and 0xff
        return when (H264Nal.type(first)) {
            H264Nal.APPLE_SAMPLE_DESCRIPTION -> {
                if (fragment != null) return false
                val sets = H264Nal.parameterSetsInSampleDescription(payload) ?: return false
                units.addAll(sets)
                true
            }
            H264Nal.AGGREGATION -> {
                if (fragment != null) return false
                var offset = 1
                while (offset < payload.size) {
                    if (offset + 2 > payload.size || units.size >= MAX_UNITS) return false
                    val size = ((payload[offset].toInt() and 0xff) shl 8) or (payload[offset + 1].toInt() and 0xff)
                    offset += 2
                    if (size < 1 || offset + size > payload.size) return false
                    units.add(payload.copyOfRange(offset, offset + size))
                    offset += size
                }
                true
            }
            H264Nal.FRAGMENTATION -> {
                if (payload.size < 3) return false
                val header = payload[1].toInt() and 0xff
                val isStart = (header and 0x80) != 0
                val isEnd = (header and 0x40) != 0
                if (isStart) {
                    if (fragment != null) return false
                    val out = ByteArrayOutputStream(payload.size * 4)
                    out.write((first and 0xe0) or (header and 0x1f))
                    fragment = out
                }
                val current = fragment ?: return false
                current.write(payload, 2, payload.size - 2)
                if (isEnd) { units.add(current.toByteArray()); fragment = null }
                true
            }
            in 1..23 -> {
                if (fragment != null) return false
                units.add(payload.copyOf())
                true
            }
            else -> false
        }
    }

    private fun takeHEVC(payload: ByteArray): Boolean {
        if (payload.size < 2) return false
        val first = payload[0].toInt() and 0xff
        return when (HevcNal.type(first)) {
            HevcNal.AGGREGATION -> {
                if (fragment != null) return false
                var offset = 2
                while (offset < payload.size) {
                    if (offset + 2 > payload.size || units.size >= MAX_UNITS) return false
                    val size = ((payload[offset].toInt() and 0xff) shl 8) or (payload[offset + 1].toInt() and 0xff)
                    offset += 2
                    if (size < 2 || offset + size > payload.size) return false
                    units.add(payload.copyOfRange(offset, offset + size))
                    offset += size
                }
                true
            }
            HevcNal.FRAGMENTATION -> {
                if (payload.size < 4) return false
                val header = payload[2].toInt() and 0xff
                val isStart = (header and 0x80) != 0
                val isEnd = (header and 0x40) != 0
                if (isStart) {
                    if (fragment != null) return false
                    val out = ByteArrayOutputStream(payload.size * 4)
                    out.write((first and 0x81) or ((header and 0x3f) shl 1))
                    out.write(payload[1].toInt() and 0xff)
                    fragment = out
                }
                val current = fragment ?: return false
                current.write(payload, 3, payload.size - 3)
                if (isEnd) { units.add(current.toByteArray()); fragment = null }
                true
            }
            in HevcNal.PACI..63 -> false
            else -> {
                if (fragment != null) return false
                units.add(payload.copyOf())
                true
            }
        }
    }

    companion object {
        const val MAX_PICTURE_SIZE = 32 shl 20
        const val MAX_UNITS = 1024
    }
}
