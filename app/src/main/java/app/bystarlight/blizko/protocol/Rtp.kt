// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// The Mac-specific packet layouts follow andrewtheguy/remotex (MIT, © 2026 Andrew Chen) and
// rootshell-vnc (MIT, © 2026 Rootshell LLC, Kit Knox), as recorded in Marionette's ARDProtocol.

package app.bystarlight.blizko.protocol

import app.bystarlight.blizko.crypto.SrtpSession
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class MediaPacketKind { RTP, RTCP, NEITHER }

object MediaPacketClassifier {
    fun classify(data: ByteArray): MediaPacketKind {
        if (data.size < 8 || ((data[0].toInt() and 0xff) ushr 6) != 2) return MediaPacketKind.NEITHER
        val second = data[1].toInt() and 0xff
        return if (second in 192..223) MediaPacketKind.RTCP else MediaPacketKind.RTP
    }

    fun claimedSsrc(data: ByteArray): Long? {
        if (data.size < 12) return null
        val base = if (classify(data) == MediaPacketKind.RTCP) 4 else 8
        if (data.size < base + 4) return null
        return SrtpSession.readU32(data, base)
    }
}

data class MediaControlInfo(
    val profile: Int,
    val longTermReferenceTimestamp: Long? = null,
    val framePacketCount: Int? = null,
    val frameSequence: Int? = null,
) {
    val version: Int get() = (profile ushr 14) and 3
    val cameraStatus: Int get() = (profile ushr 8) and 0x3f
    val longTermReference: Int get() = (profile ushr 4) and 0x0f
    val isFamiliar: Boolean get() = (profile ushr 8) == 0x93

    companion object {
        fun parse(profile: Int, words: ByteArray, wordOffset: Int = 0): MediaControlInfo? {
            val version = (profile ushr 14) and 3
            if (version !in 1..3 || profile == 0xBEDE) return null
            var info = MediaControlInfo(profile)
            val r = WireReader(words, wordOffset, words.size)
            if (profile and 0x02 != 0) {
                if (r.remaining < 4) return null
                val le = Integer.reverseBytes(r.i32())
                info = info.copy(longTermReferenceTimestamp = le.toLong() and 0xffff_ffffL)
            }
            if (profile and 0x01 != 0 && version == 2) {
                if (r.remaining < 4) return null
                info = info.copy(framePacketCount = r.u16(), frameSequence = r.u16())
            }
            return info
        }
    }
}

class RtpPacket(
    val payloadType: Int,
    val marker: Boolean,
    val sequence: Int,
    val timestamp: Long,
    val ssrc: Long,
    val wantsAcknowledgement: Boolean,
    val isRefresh: Boolean,
    val mediaControl: MediaControlInfo?,
    val payload: ByteArray,
) {
    companion object {
        fun parse(packet: ByteArray): RtpPacket {
            val r = WireReader(packet)
            val first = r.u8()
            if ((first ushr 6) != 2) throw WireError("not RTP version 2")
            val second = r.u8()
            val sequence = r.u16()
            val timestamp = r.u32()
            val ssrc = r.u32()
            r.skip(4 * (first and 0x0f))
            var mediaControl: MediaControlInfo? = null
            if ((first and 0x10) != 0) {
                val profile = r.u16()
                val wordCount = r.u16()
                if (r.remaining < wordCount * 4) throw WireError("RTP extension exceeds packet")
                val start = r.pos
                r.skip(wordCount * 4)
                mediaControl = MediaControlInfo.parse(profile, packet, start)
            }
            var end = packet.size
            if ((first and 0x20) != 0) {
                if (end == 0) throw WireError("RTP padding missing")
                val count = packet[end - 1].toInt() and 0xff
                if (count <= 0 || count > r.remaining) throw WireError("RTP padding exceeds the packet")
                end -= count
            }
            val reference = mediaControl?.longTermReference ?: 0
            val payload = packet.copyOfRange(r.pos, end)
            return RtpPacket(
                second and 0x7f, (second and 0x80) != 0, sequence, timestamp, ssrc,
                (reference and 1) != 0, (reference and 2) != 0, mediaControl, payload,
            )
        }
    }
}

object RtcpMessage {
    const val SENDER_REPORT = 200
    const val RECEIVER_REPORT = 201

    private fun header(first: Int, type: Int, words: Int, ssrc: Long): WireWriter =
        WireWriter(32).u8(first).u8(type).u16(words).u32(ssrc)

    fun receiverReport(ssrc: Long): ByteArray = header(0x80, RECEIVER_REPORT, 1, ssrc).toByteArray()

    data class ReceptionReport(
        val mediaSsrc: Long,
        val fractionLost: Int,
        val cumulativeLost: Long,
        val extendedHighestSequence: Long,
        val jitter: Long,
        val lastSenderReport: Long,
        val delaySinceLastSenderReport: Long,
    )

    fun receiverReport(ssrc: Long, report: ReceptionReport): ByteArray {
        val w = header(0x81, RECEIVER_REPORT, 7, ssrc)
        w.u32(report.mediaSsrc)
        w.u32(((report.fractionLost and 0xff).toLong() shl 24) or (report.cumulativeLost and 0x00ff_ffffL))
        w.u32(report.extendedHighestSequence)
        w.u32(report.jitter)
        w.u32(report.lastSenderReport)
        w.u32(report.delaySinceLastSenderReport)
        return w.toByteArray()
    }

    fun sourceDescription(ssrc: Long): ByteArray = header(0x81, 202, 2, ssrc).u32(0x0100_0000L).toByteArray()

    fun senderReportTime(packet: ByteArray): Long? {
        if (packet.size < 16 || (packet[1].toInt() and 0xff) != SENDER_REPORT) return null
        val base = 8
        val seconds = ((packet[base + 2].toLong() and 0xff) shl 8) or (packet[base + 3].toLong() and 0xff)
        val fraction = ((packet[base + 4].toLong() and 0xff) shl 8) or (packet[base + 5].toLong() and 0xff)
        return (seconds shl 16) or fraction
    }

    fun acknowledgement(ssrc: Long, picture: Long): ByteArray =
        header(0x80, 204, 3, ssrc).u32(5).u32(picture).toByteArray()

    fun pictureLoss(ssrc: Long, mediaSsrc: Long): ByteArray =
        header(0x81, 206, 2, ssrc).u32(mediaSsrc).toByteArray()

    fun refreshRequest(ssrc: Long, mediaSsrc: Long, width: Int, height: Int): ByteArray =
        header(0x82, 206, 3, ssrc).u32(mediaSsrc).u16(width).u16(height).toByteArray()

    fun leading(datagram: ByteArray): Pair<Int, Long>? {
        if (datagram.size < 8) return null
        return Pair(datagram[1].toInt() and 0xff, SrtpSession.readU32(datagram, 4))
    }
}

/**
 * Apple's receive-bandwidth estimator, as reported in the RCTL rate report. Port of
 * ARDProtocol/ReceiveBandwidthEstimator.swift (itself a port of rootshell-vnc's estimator).
 */
class ReceiveBandwidthEstimator {
    enum class State { INITIALIZED, STABLE, TRENDING_UP, TRENDING_DOWN, JUMPED_UP, JUMPED_DOWN, NO_SAMPLE }

    var estimateBps: Double = 0.0; private set
    var state: State = State.INITIALIZED; private set

    private var isInitialized = false
    private var trainTimestamp = 0L
    private var trainFirstArrival = 0.0
    private var trainLastArrival = 0.0
    private var trainBytes = 0
    private var trainPackets = 0
    private var divergeCount = 0
    private var divergeSum = 0.0
    private var divergeStart = 0.0
    private var lastProbeEnd = 0.0
    private var isProbing = false
    private var probeTimestamp = 0L

    val rctlKbps: Int
        get() {
            val bps = min(estimateBps, 4_294_967_295.0).toLong()
            if (bps == 0L) return 0
            val kbps = ((bps / 1000) and 0x7f_fff8L) + if (state == State.STABLE) 1 else 0
            return min(kbps, 65535L).toInt()
        }

    fun notePacket(arrivalSeconds: Double, rtpTimestamp: Long, sizeBytes: Int, marker: Boolean, startsProbe: Boolean) {
        if (arrivalSeconds - lastProbeEnd < 2.0) return
        val inTrain: Boolean
        if (startsProbe) {
            probeTimestamp = rtpTimestamp; isProbing = true; inTrain = true
        } else if (rtpTimestamp == probeTimestamp) {
            isProbing = true; inTrain = true
        } else if (isProbing) {
            isProbing = false; probeTimestamp = 0; inTrain = false
        } else return
        calculate(arrivalSeconds, rtpTimestamp, sizeBytes, inTrain, marker)
        if (marker || !isProbing) lastProbeEnd = arrivalSeconds
    }

    companion object {
        /** HEVC fragmentation units (type 49) and single VCL NAL units open a probe. */
        fun startsProbe(firstByte: Int): Boolean {
            val type = (firstByte ushr 1) and 0x3f
            return type == 49 || type < 32
        }
    }

    fun calculate(time: Double, rtpTimestamp: Long, sizeBytes: Int, inTrain: Boolean, endOfFrame: Boolean) {
        if (!isInitialized) {
            isInitialized = true
            trainTimestamp = if (inTrain) (rtpTimestamp - 1) and 0xffff_ffffL else rtpTimestamp
            divergeStart = time; divergeCount = 0
        }
        var sampleBps = 0.0; var sampleBytes = 0; var samplePackets = 0
        fun completed() {
            if (trainBytes > 250) {
                val duration = trainLastArrival - trainFirstArrival
                if (duration > 0) { sampleBps = 8.0 * trainBytes / duration; sampleBytes = trainBytes; samplePackets = trainPackets }
            }
        }
        if (inTrain && rtpTimestamp == trainTimestamp) {
            trainLastArrival = max(trainLastArrival, time)
            trainBytes += sizeBytes; trainPackets += 1
            if (endOfFrame) completed()
        } else {
            completed()
            trainBytes = 0; trainPackets = 0; trainTimestamp = rtpTimestamp; trainFirstArrival = time; trainLastArrival = 0.0
        }
        if (sampleBps <= 0) return
        val accepted = if (estimateBps == 0.0) sampleBps
        else if (samplePackets < 1 || sampleBytes <= 250) 0.0 else sampleBps
        update(accepted, time)
    }

    private fun update(sampleBps: Double, time: Double) {
        if (sampleBps <= 0) { state = State.NO_SAMPLE; return }
        val sample = min(sampleBps, 60_000_000.0)
        val lower = sample <= 0.5 * estimateBps || estimateBps - sample > 200_000.0
        val higher = sample >= 1.5 * estimateBps || sample - estimateBps > 200_000.0
        if (estimateBps == 0.0) { estimateBps = max(sample, 100_000.0); state = State.INITIALIZED; return }
        if (!lower && !higher) {
            estimateBps = 0.9 * estimateBps + 0.1 * sample
            divergeCount = 0; divergeSum = 0.0; state = State.STABLE; return
        }
        val sustained = time - divergeStart >= 4.0
        if (lower) {
            if (divergeCount >= 0) { divergeSum = 0.0; divergeStart = time; divergeCount = -1 } else divergeCount -= 1
            state = State.TRENDING_DOWN
        } else {
            if (divergeCount > 0) divergeCount += 1 else { divergeSum = 0.0; divergeStart = time; divergeCount = 1 }
            state = State.TRENDING_UP
        }
        divergeSum += sample
        val count = abs(divergeCount)
        if ((count >= 4 && sustained) || count >= 10) {
            estimateBps = divergeSum / count
            state = if (divergeCount < 0) State.JUMPED_DOWN else State.JUMPED_UP
            divergeCount = 0; divergeSum = 0.0
        }
    }
}

/** Builds the RCTL rate report that steers the Mac's encoder. Port of ARDProtocol/RateFeedback. */
class RateFeedback(private val epochNanos: Long) {
    private var mediaSsrc: Long? = null
    private var newestTimestamp = 0L
    private var newestArrival = 0L
    private var newestCount = 0
    private var received = 0
    private var burst = 0
    private var bandwidth = ReceiveBandwidthEstimator()
    private var first: Long? = null
    private var previousTimestamp = 0L
    private var ticks = 0L
    private var shortAverage = 0.0
    private var longAverage = 0.0
    var delay = 0.0; private set
    val bandwidthEstimate: Int get() = bandwidth.rctlKbps

    private fun seconds(nanos: Long): Double = max(0L, nanos).toDouble() / 1e9

    fun received(ssrc: Long, timestamp: Long, atNanos: Long, size: Int = 0, marker: Boolean = false, startsProbe: Boolean = false) {
        if (ssrc != mediaSsrc) {
            mediaSsrc = ssrc
            newestTimestamp = 0; newestArrival = 0; newestCount = 0; received = 0; burst = 0
            bandwidth = ReceiveBandwidthEstimator(); first = null; previousTimestamp = 0; ticks = 0
            shortAverage = 0.0; longAverage = 0.0; delay = 0.0
        }
        received++
        if (size > 0) bandwidth.notePacket(seconds(atNanos - epochNanos), timestamp, size, marker, startsProbe)
        if (newestCount != 0) {
            val ahead = (timestamp - newestTimestamp) and 0xffff_ffffL
            if (ahead == 0L || ahead >= 0x7fff_ffffL) return
        }
        newestTimestamp = timestamp; newestArrival = atNanos; newestCount = received
        val f = first
        if (f == null) { restart(timestamp, atNanos); return }
        val step = (timestamp - previousTimestamp) and 0xffff_ffffL
        previousTimestamp = timestamp
        ticks += step
        val lag = seconds(atNanos - f) - ticks.toDouble() / 24_000.0
        if (lag - shortAverage > 30.0 || longAverage - lag > 30.0) { restart(timestamp, atNanos); return }
        longAverage = 0.9999 * longAverage + 0.0001 * lag
        shortAverage = 0.9 * shortAverage + 0.1 * lag
        delay = shortAverage - longAverage
        if (delay < 0) { longAverage = shortAverage; delay = 0.0 }
    }

    fun lost(run: Int) { burst = max(burst, min(run, 15)) }

    private fun restart(timestamp: Long, arrival: Long) {
        first = arrival; previousTimestamp = timestamp; ticks = 0; shortAverage = 0.0; longAverage = 0.0; delay = 0.0
    }

    fun report(ssrc: Long, nowNanos: Long): ByteArray? {
        if (newestCount == 0) return null
        val w = WireWriter(32)
        w.u8(0x80).u8(204).u16(7).u32(ssrc)
        w.ascii("RCTL")
        w.u8(0x85).u8(0).u16(4)
        w.u16(((newestTimestamp ushr 8) and 0xffff).toInt())
        w.u32(0)
        w.u16(minOf(maxOf(seconds(nowNanos - newestArrival) * 1000.0, 0.0), 65535.0).toInt())
        w.u16(((seconds(nowNanos - epochNanos) * 1024.0).toLong() and 0xffff).toInt())
        w.u16(minOf(maxOf(delay * 8192.0, 0.0), 65535.0).toInt())
        w.u16((burst shl 12) or (newestCount and 0xfff))
        val estimate = bandwidth.rctlKbps
        w.u16(if (estimate == 0) 60_000 else estimate)
        burst = 0
        return w.toByteArray()
    }
}

class SequenceTracker {
    private var first: Long? = null
    private var highest: Long = 0
    private var expectedBeforeJump = 0

    private fun s16(v: Int): Int = (v shl 16) shr 16

    fun note(sequence: Int) {
        val f = first
        if (f == null) { first = sequence.toLong(); highest = sequence.toLong(); return }
        val ahead = s16(sequence - (highest and 0xffffL).toInt())
        if (ahead > 0) {
            highest = (highest + ahead) and 0xffff_ffffL
        } else if (ahead < -MAX_LATENESS) {
            expectedBeforeJump += (highest - f).toInt() + 1
            val jumped = (highest and 0xffff_0000L) or sequence.toLong()
            highest = if (jumped > highest) jumped else (jumped + 0x1_0000L) and 0xffff_ffffL
            first = highest
        }
    }

    val extendedHighest: Long get() = highest
    val expected: Int get() = first?.let { expectedBeforeJump + (highest - it).toInt() + 1 } ?: 0

    companion object { const val MAX_LATENESS = 2048 }
}

/** Puts reordered packets back into sending order, holding a gap for only a few milliseconds. */
class RtpReorderBuffer(
    private val holdNanos: Long = 15_000_000L,
    private val startupHoldNanos: Long = 8_000_000L,
    private val capacity: Int = 4096,
) {
    private data class Held(val packet: RtpPacket, val arrival: Long)
    private var ssrc: Long? = null
    private var isStarted = false
    private var startupDeadline: Long? = null
    private var origin = 0
    private var next = 0
    private val held = ArrayList<Held>()
    private var gapSince: Long? = null
    private var lastArrival: Long? = null

    private fun s16(v: Int): Int = (v shl 16) shr 16

    val isHolding: Boolean get() = held.isNotEmpty()
    val deadline: Long?
        get() = if (held.isEmpty()) null else if (isStarted) gapSince?.plus(holdNanos) else startupDeadline

    fun reset() {
        ssrc = null; isStarted = false; startupDeadline = null; origin = 0; next = 0; held.clear(); gapSince = null; lastArrival = null
    }

    fun push(packet: RtpPacket, now: Long): List<RtpPacket> {
        var ready = release(now)
        val previousArrival = lastArrival
        lastArrival = now
        if (packet.ssrc != ssrc) {
            ready = ready + held.map { it.packet }
            reset()
            ssrc = packet.ssrc; origin = packet.sequence
            held.add(Held(packet, now)); startupDeadline = now + startupHoldNanos
            return ready + release(now)
        }
        if (!isStarted) {
            insert(packet, now, origin)
            if (held.size > capacity) startupDeadline = now
            return ready + release(now)
        }
        val ahead = s16(packet.sequence - next)
        if (ahead < -SequenceTracker.MAX_LATENESS ||
            (ahead < 0 && previousArrival != null && now - previousArrival >= 1_000_000_000L)) {
            ready = ready + held.map { it.packet }
            held.clear(); gapSince = null; next = (packet.sequence + 1) and 0xffff
            return ready + packet
        }
        if (ahead < 0) return ready
        if (ahead == 0) {
            next = (packet.sequence + 1) and 0xffff
            return ready + packet + releaseRun(now)
        }
        insert(packet, now, next)
        if (gapSince == null) gapSince = now
        while (held.size > capacity) ready = ready + skipGap(now)
        return ready
    }

    fun release(now: Long): List<RtpPacket> {
        if (held.isEmpty()) return emptyList()
        val ready = ArrayList<RtpPacket>()
        if (!isStarted) {
            val deadline = startupDeadline
            if (deadline == null || now < deadline) return emptyList()
            isStarted = true
            next = held[0].packet.sequence
            ready += releaseRun(now)
        }
        var since = gapSince
        while (since != null && now >= since + holdNanos) {
            ready += skipGap(now)
            since = gapSince
        }
        return ready
    }

    private fun insert(packet: RtpPacket, now: Long, relativeTo: Int) {
        val distance = s16(packet.sequence - relativeTo)
        var position = held.size
        for (i in held.indices) {
            if (s16(held[i].packet.sequence - relativeTo) >= distance) { position = i; break }
        }
        if (position < held.size && held[position].packet.sequence == packet.sequence) return
        held.add(position, Held(packet, now))
    }

    private fun skipGap(now: Long): List<RtpPacket> {
        if (held.isEmpty()) return emptyList()
        next = held[0].packet.sequence
        return releaseRun(now)
    }

    private fun releaseRun(now: Long): List<RtpPacket> {
        var count = 0
        while (count < held.size && held[count].packet.sequence == next) {
            next = (next + 1) and 0xffff; count++
        }
        val ready = held.subList(0, count).map { it.packet }
        repeat(count) { held.removeAt(0) }
        if (count > 0 || held.isEmpty()) gapSince = held.minOfOrNull { it.arrival }
        return ready
    }
}
