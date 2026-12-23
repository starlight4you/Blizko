// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Port of Marionette's AppleScreenSharing/MediaStream.swift adapted to Android's sockets and
// threads: every datagram is authenticated before reading, reordered, depacketized, acknowledged
// only after the decoder accepts the picture, and fed back to the Mac's rate controller.

package app.bystarlight.blizko.session

import app.bystarlight.blizko.BuildConfig
import app.bystarlight.blizko.crypto.SrtpSession
import app.bystarlight.blizko.protocol.AccessUnit
import app.bystarlight.blizko.protocol.MediaLegKeys
import app.bystarlight.blizko.protocol.MediaOffer
import app.bystarlight.blizko.protocol.MediaPacketClassifier
import app.bystarlight.blizko.protocol.MediaPacketKind
import app.bystarlight.blizko.protocol.MediaVideoCodec
import app.bystarlight.blizko.protocol.RateFeedback
import app.bystarlight.blizko.protocol.ReceiveBandwidthEstimator
import app.bystarlight.blizko.protocol.RtpPacket
import app.bystarlight.blizko.protocol.RtpReorderBuffer
import app.bystarlight.blizko.protocol.RtcpMessage
import app.bystarlight.blizko.protocol.SequenceTracker
import app.bystarlight.blizko.protocol.VideoDepacketizer
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed class MediaStreamEvent {
    data class Picture(val leg: Int, val unit: AccessUnit, val arrivalNanos: Long) : MediaStreamEvent()
    data class Audio(val payload: ByteArray, val timestamp: Long, val arrivalNanos: Long) : MediaStreamEvent()
    data class PictureLoss(val leg: Int) : MediaStreamEvent()
    data class Failed(val message: String) : MediaStreamEvent()
}

data class MediaLegStatistics(
    var packets: Int = 0,
    var expectedPackets: Int = 0,
    var bytes: Long = 0,
    var pictures: Int = 0,
    var keyframes: Int = 0,
    var losses: Int = 0,
    var rejected: Int = 0,
    var stalePackets: Int = 0,
    var overflowed: Int = 0,
    var reportsFromServer: Int = 0,
    var codec: MediaVideoCodec? = null,
    var withheldPictures: Int = 0,
    var spoiledPictures: Int = 0,
    var oneWayDelay: Double = 0.0,
    var bandwidthEstimate: Int = 0,
    var lastAuthenticPacketNanos: Long = 0,
    var streamStartedAtNanos: Long = 0,
    var waitingForRestartSinceNanos: Long = 0,
    var serverIsSending: Boolean = false,
)

class MediaAddressInUseException(val port: Int, cause: Throwable? = null) : Exception("UDP port $port is already in use", cause)

class MediaStreamReceiver(
    private val host: InetAddress,
    val ports: Ports,
    offer: MediaOffer,
    private val onEvent: (MediaStreamEvent) -> Unit,
    private val transportFactory: TransportFactory = DirectTransportFactory,
    private val diagnostics: (String) -> Unit = {},
) {
    data class Ports(val audio: Int, val video: List<Int>)

    private data class Datagram(val payload: ByteArray, val receivedAt: Long)

    private inner class Leg(
        val id: Id,
        val socket: DatagramTransport,
        var inbound: SrtpSession,
        var outbound: SrtpSession,
        var keys: MediaLegKeys,
        var viewerSsrc: Long,
        var width: Int,
        var height: Int,
    ) {
        val lock = Any()
        val queue = LinkedBlockingQueue<Datagram>(8192)
        val overflowed = AtomicInteger(0)
        var reorder = RtpReorderBuffer()
        var depacketizer = VideoDepacketizer(MediaVideoCodec.HEVC)
        var rate = RateFeedback(epochNanos)
        var mediaSsrc: Long? = null
        val retired = ArrayList<Long>()
        var pictureWidth = width
        var pictureHeight = height
        val stats = MediaLegStatistics()
        var lastSenderReport: Pair<Long, Long>? = null // (middle NTP, arrival nanos)
        var reportedExpected = 0
        var reportedReceived = 0
        var sequence = SequenceTracker()
        var expectedBefore = 0
        var lastOrdered: Int? = null
        var restartRequestedAt: Long? = null
        var streamStartedAt: Long? = null
        var lastRestartPointAt: Long? = null
        var waitingSince: Long? = null
        var lastAuthenticMedia: Long? = null
        var rejectedSinceAuthentic = 0
        var lastJumpRecovery: Long? = null
        var epoch: Long = 0
        var notedExtension = false
        @Volatile var lastDatagramNanos: Long = 0
        @Volatile var readerThread: Thread? = null
        @Volatile var processorThread: Thread? = null
        // Profiling (processorThread only)
        var profLastNanos: Long = 0
        var profPkts: Int = 0
        var profPics: Int = 0
        var profSrtpNanos: Long = 0
        var profProcNanos: Long = 0
        var profEventNanos: Long = 0
        var profMaxQ: Int = 0
    }

    private enum class Id { AUDIO, VIDEO0, VIDEO1 }

    sealed class Source { object Audio : Source(); data class Video(val index: Int) : Source() }

    private val epochNanos = System.nanoTime()
    private val lock = Any()
    private val stopped = AtomicBoolean(false)
    private val legs = ArrayList<Leg>()
    private var timer: ScheduledThreadPoolExecutor? = null

    init {
        val videoPorts = ports.video
        require(videoPorts.size == offer.videos.size) { "one port per offered picture leg" }
        try {
            legs.add(openLeg(Id.AUDIO, Source.Audio, ports.audio, offer.audioKeys, offer.audioSSRC, 0, 0))
            videoPorts.forEachIndexed { index, port ->
                val video = offer.videos[index]
                legs.add(openLeg(videoId(index), Source.Video(index), port, video.keys, video.ssrc, video.width, video.height))
            }
        } catch (e: Exception) {
            legs.forEach { try { it.socket.close() } catch (_: Exception) {} }
            throw e
        }
    }

    private fun videoId(index: Int) = if (index == 0) Id.VIDEO0 else Id.VIDEO1

    private fun openLeg(id: Id, source: Source, port: Int, keys: MediaLegKeys, ssrc: Long, width: Int, height: Int): Leg {
        // The Mac sends from each port to the same port number here, to the address TCP reached.
        val socket = transportFactory.openUdp(host, port, isVideo = source is Source.Video)
        try {
            return Leg(id, socket, SrtpSession(true, keys.serverToViewer), SrtpSession(false, keys.viewerToServer), keys, ssrc, width, height)
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
    }

    fun start() {
        for (leg in legs) {
            if (stopped.get()) break
            val reader = Thread({ receiveLoop(leg) }, "media-recv-${leg.id}").apply { isDaemon = true; start() }
            leg.readerThread = reader
            val processor = Thread({ processLoop(leg) }, "media-proc-${leg.id}").apply { isDaemon = true; start() }
            leg.processorThread = processor
        }
        val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "media-reports").apply { isDaemon = true } }
        executor.scheduleAtFixedRate({ tick() }, 50, 50, TimeUnit.MILLISECONDS)
        timer = executor
        // Reports from the viewer's ports are also what opens a path through a NAT.
        tick()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        timer?.shutdownNow()
        for (leg in legs) {
            try { leg.socket.close() } catch (_: Exception) {}
            leg.readerThread?.interrupt()
            leg.processorThread?.interrupt()
            synchronized(leg.lock) {
                try { leg.inbound.close() } catch (_: Exception) {}
                try { leg.outbound.close() } catch (_: Exception) {}
            }
        }
    }

    private fun receiveLoop(leg: Leg) {
        if (leg.id != Id.AUDIO) {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Throwable) {}
        }
        val buffer = ByteArray(65536)
        while (!stopped.get()) {
            try {
                val len = leg.socket.receive(buffer)
                if (len < 0) {
                    if (stopped.get() || leg.socket.isClosed) return
                    continue
                }
                val arrival = System.nanoTime()
                leg.lastDatagramNanos = arrival
                if (leg.id == Id.AUDIO && len >= 12) {
                    val b0 = buffer[0].toInt() and 0xff
                    val b1 = buffer[1].toInt() and 0xff
                    if ((b0 ushr 6) == 2 && b1 !in 192..223) {
                        // Audio playback is not yet active; track sequence/SSRC from the
                        // cleartext RTP header so RTCP receiver reports stay accurate without
                        // burning CPU decrypting 100 discarded audio packets per second.
                        if ((b1 and 0x7f) == AUDIO_PAYLOAD_TYPE) {
                            val seq = ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
                            val ssrc = SrtpSession.readU32(buffer, 8)
                            synchronized(leg.lock) {
                                if (leg.mediaSsrc != ssrc) {
                                    if (leg.mediaSsrc != null) retireStream(leg)
                                    leg.mediaSsrc = ssrc
                                    leg.streamStartedAt = arrival
                                    leg.stats.streamStartedAtNanos = arrival
                                }
                                leg.stats.packets++
                                leg.stats.bytes += (len - 12).coerceAtLeast(0)
                                leg.stats.lastAuthenticPacketNanos = arrival
                                leg.lastAuthenticMedia = arrival
                                leg.sequence.note(seq)
                                leg.stats.expectedPackets = leg.expectedBefore + leg.sequence.expected
                            }
                        }
                        continue
                    }
                }
                val data = buffer.copyOf(len)
                if (!leg.queue.offer(Datagram(data, arrival))) leg.overflowed.incrementAndGet()
            } catch (e: IOException) {
                if (stopped.get() || leg.socket.isClosed) return
                if (isTransientReceiveError(e)) {
                    // A connected UDP socket reports ICMP errors (for example port unreachable while
                    // the Mac has not opened its media ports yet, or a brief routing blip) through
                    // the next receive. They are not the end of the socket; the media watchdog
                    // decides whether the path is actually dead.
                    diagnostics("leg ${leg.id}: media receive carried on after ${e.message ?: e.javaClass.simpleName}")
                    try { Thread.sleep(10) } catch (interrupted: InterruptedException) { return }
                    continue
                }
                onEvent(MediaStreamEvent.Failed("媒体连接中断：${e.message ?: e.javaClass.simpleName}"))
                return
            } catch (e: Exception) {
                if (!stopped.get()) diagnostics("media receive error: ${e.message}")
            }
        }
    }

    private fun processLoop(leg: Leg) {
        if (leg.id != Id.AUDIO) {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Throwable) {}
        }
        try {
            while (!stopped.get()) {
                val deadline = synchronized(leg.lock) { leg.reorder.deadline }
                val item = if (deadline == null) {
                    leg.queue.take()
                } else {
                    val waitNanos = deadline - System.nanoTime()
                    if (waitNanos <= 0) null else leg.queue.poll(waitNanos, TimeUnit.NANOSECONDS)
                }
                if (stopped.get()) return
                if (item != null) ingest(leg, item)
                releaseOverdue(leg)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (!stopped.get()) onEvent(MediaStreamEvent.Failed("Media processing failed: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    private fun releaseOverdue(leg: Leg) {
        val now = System.nanoTime()
        val events = ArrayList<MediaStreamEvent>()
        val clearReplies = ArrayList<Pair<SrtpSession, ByteArray>>()
        synchronized(leg.lock) {
            if (stopped.get()) return
            if (leg.reorder.deadline?.let { it <= now } != true) return
            for (packet in leg.reorder.release(now)) {
                when (leg.id) {
                    Id.AUDIO -> { noteOrdered(packet, leg); events.add(MediaStreamEvent.Audio(packet.payload, packet.timestamp, now)) }
                    else -> consume(leg, packet, now, events, clearReplies)
                }
            }
        }
        sendProtected(leg, clearReplies)
        events.forEach { onEvent(it) }
    }

    private fun ingest(leg: Leg, datagram: Datagram) {
        val payload = datagram.payload
        val arrival = datagram.receivedAt
        val kind = MediaPacketClassifier.classify(payload)
        val claimed = MediaPacketClassifier.claimedSsrc(payload)
        val mayJump: Boolean
        val session: SrtpSession
        val epoch: Long
        synchronized(leg.lock) {
            if (stopped.get()) return
            if (kind == MediaPacketKind.NEITHER || claimed == null) { leg.stats.rejected++; return }
            if (claimed in leg.retired) { leg.stats.stalePackets++; return }
            val quiet = leg.lastAuthenticMedia?.let { arrival - it >= 500_000_000L } ?: false
            mayJump = kind == MediaPacketKind.RTP && claimed == leg.mediaSsrc &&
                (quiet || leg.rejectedSinceAuthentic >= 4) &&
                (leg.lastJumpRecovery?.let { arrival - it >= 50_000_000L } ?: true)
            if (mayJump) leg.lastJumpRecovery = arrival
            session = leg.inbound
            epoch = leg.epoch
        }
        val tSrtp0 = System.nanoTime()
        val clear: ByteArray? = try {
            when {
                kind == MediaPacketKind.RTCP -> session.unprotectRTCP(payload)
                mayJump -> session.unprotectAfterJump(payload, 16)
                else -> session.unprotect(payload)
            }
        } catch (e: Exception) {
            synchronized(leg.lock) {
                leg.stats.rejected++
                if (kind == MediaPacketKind.RTP && claimed == leg.mediaSsrc) leg.rejectedSinceAuthentic++
            }
            null
        }
        val tSrtp1 = System.nanoTime()
        if (clear == null) return

        val events = ArrayList<MediaStreamEvent>()
        val clearReplies = ArrayList<Pair<SrtpSession, ByteArray>>()
        synchronized(leg.lock) {
            if (stopped.get() || leg.epoch != epoch) return
            if (kind == MediaPacketKind.RTCP) {
                noteReport(clear, arrival, leg)
                return
            }
            val packet = try { RtpPacket.parse(clear) } catch (e: Exception) { leg.stats.rejected++; return }
            if (leg.id == Id.AUDIO) {
                if (packet.payloadType != AUDIO_PAYLOAD_TYPE) { leg.stats.rejected++; return }
                noteAuthentic(packet, arrival, leg)
                for (ordered in leg.reorder.push(packet, arrival)) {
                    noteOrdered(ordered, leg)
                    events.add(MediaStreamEvent.Audio(ordered.payload, ordered.timestamp, arrival))
                }
            } else {
                takeVideo(leg, packet, clear.size, arrival, events, clearReplies)
            }
        }
        val tProc1 = System.nanoTime()
        sendProtected(leg, clearReplies)
        events.forEach { onEvent(it) }
        val tEv1 = System.nanoTime()
        if (BuildConfig.DEBUG && leg.id == Id.VIDEO0) {
            leg.profPkts++
            leg.profPics += events.count { it is MediaStreamEvent.Picture }
            leg.profSrtpNanos += (tSrtp1 - tSrtp0)
            leg.profProcNanos += (tProc1 - tSrtp1)
            leg.profEventNanos += (tEv1 - tProc1)
            val q = leg.queue.size
            if (q > leg.profMaxQ) leg.profMaxQ = q
            if (leg.profLastNanos == 0L) leg.profLastNanos = tEv1
            else if (tEv1 - leg.profLastNanos >= 1_000_000_000L) {
                val sec = (tEv1 - leg.profLastNanos) / 1e9
                val pkts = maxOf(1, leg.profPkts)
                android.util.Log.i(
                    "BlizkoPerf",
                    "NET(%s) pkts=%.0f/s pics=%.1f/s srtp=%.1fms/s(%.0fus/pkt) proc=%.1fms/s onEvent=%.1fms/s maxQ=%d ovf=%d loss=%d".format(
                        leg.id, leg.profPkts / sec, leg.profPics / sec,
                        leg.profSrtpNanos / 1e6 / sec, leg.profSrtpNanos / 1e3 / pkts,
                        leg.profProcNanos / 1e6 / sec, leg.profEventNanos / 1e6 / sec,
                        leg.profMaxQ, leg.overflowed.get(), leg.stats.losses
                    )
                )
                leg.profLastNanos = tEv1
                leg.profPkts = 0; leg.profPics = 0
                leg.profSrtpNanos = 0; leg.profProcNanos = 0; leg.profEventNanos = 0; leg.profMaxQ = 0
            }
        }
    }

    private fun takeVideo(leg: Leg, packet: RtpPacket, wireSize: Int, arrival: Long, events: MutableList<MediaStreamEvent>, replies: MutableList<Pair<SrtpSession, ByteArray>>) {
        noteAuthentic(packet, arrival, leg)
        leg.rate.received(packet.ssrc, packet.timestamp, arrival, wireSize, packet.marker,
            packet.payload.isNotEmpty() && ReceiveBandwidthEstimator.startsProbe(packet.payload[0].toInt() and 0xff))
        val control = packet.mediaControl
        if (control != null && !control.isFamiliar && !leg.notedExtension) {
            leg.notedExtension = true
            diagnostics("leg ${leg.id}: unfamiliar picture header extension 0x%x".format(control.profile))
        }
        val codec = MediaVideoCodec.fromPayloadType(packet.payloadType)
        if (codec != null && codec != leg.depacketizer.codec) leg.depacketizer = VideoDepacketizer(codec)
        for (ordered in leg.reorder.push(packet, arrival)) consume(leg, ordered, arrival, events, replies)
    }

    private fun noteAuthentic(packet: RtpPacket, arrival: Long, leg: Leg) {
        if (leg.mediaSsrc != packet.ssrc) {
            if (leg.mediaSsrc != null) retireStream(leg)
            leg.mediaSsrc = packet.ssrc
            leg.streamStartedAt = arrival
            leg.waitingSince = arrival
            leg.stats.streamStartedAtNanos = arrival
        }
        leg.stats.packets++
        leg.stats.bytes += packet.payload.size
        leg.stats.lastAuthenticPacketNanos = arrival
        leg.lastAuthenticMedia = arrival
        leg.rejectedSinceAuthentic = 0
        leg.sequence.note(packet.sequence)
        leg.stats.expectedPackets = leg.expectedBefore + leg.sequence.expected
    }

    private fun noteOrdered(packet: RtpPacket, leg: Leg) {
        val last = leg.lastOrdered
        if (last != null) {
            val missing = (packet.sequence - last - 1) and 0xffff
            if (missing in 1 until 0x8000) leg.rate.lost(missing)
        }
        leg.lastOrdered = packet.sequence
    }

    private fun consume(leg: Leg, packet: RtpPacket, arrival: Long, events: MutableList<MediaStreamEvent>, replies: MutableList<Pair<SrtpSession, ByteArray>>) {
        noteOrdered(packet, leg)
        when (val output = leg.depacketizer.push(packet)) {
            VideoDepacketizer.Output.None -> {}
            VideoDepacketizer.Output.Loss -> {
                leg.stats.losses++
                events.add(MediaStreamEvent.PictureLoss(legIndexOf(leg)))
                leg.restartRequestedAt = null
                if (leg.waitingSince == null) leg.waitingSince = arrival
                if (acceptsRestartRequest(leg, arrival)) clearRestartMessage(leg, arrival)?.let { replies.add(leg.outbound to it) }
            }
            is VideoDepacketizer.Output.Picture -> {
                val unit = output.unit
                leg.stats.pictures++
                if (unit.isKeyframe) leg.stats.keyframes++
                if (unit.isKeyframe || unit.isRefresh) leg.lastRestartPointAt = arrival
                leg.restartRequestedAt = null
                leg.waitingSince = null
                events.add(MediaStreamEvent.Picture(legIndexOf(leg), unit, arrival))
            }
        }
    }

    private fun legIndexOf(leg: Leg): Int = when (leg.id) {
        Id.AUDIO -> -1
        Id.VIDEO0 -> 0
        Id.VIDEO1 -> 1
    }

    private fun noteReport(clear: ByteArray, arrival: Long, leg: Leg) {
        val leading = RtcpMessage.leading(clear)
        if (leading == null) { leg.stats.rejected++; return }
        leg.stats.reportsFromServer++
        leg.stats.lastAuthenticPacketNanos = arrival
        if (leading.first == RtcpMessage.SENDER_REPORT) {
            RtcpMessage.senderReportTime(clear)?.let { leg.lastSenderReport = it to arrival }
            leg.stats.serverIsSending = true
        } else if (leading.first == RtcpMessage.RECEIVER_REPORT) {
            leg.stats.serverIsSending = false
        }
    }

    private fun acceptsRestartRequest(leg: Leg, now: Long): Boolean {
        val since = maxOf(leg.streamStartedAt ?: Long.MIN_VALUE, leg.lastRestartPointAt ?: Long.MIN_VALUE)
        if (since == Long.MIN_VALUE) return true
        return now - since >= SERVER_GAP_NANOS
    }

    private fun owesRestartRequest(leg: Leg, now: Long): Boolean {
        if (!leg.depacketizer.isWaitingForRestart || leg.mediaSsrc == null || !acceptsRestartRequest(leg, now)) return false
        val requested = leg.restartRequestedAt ?: return true
        return now - requested >= 500_000_000L
    }

    private fun clearRestartMessage(leg: Leg, now: Long): ByteArray? {
        val media = leg.mediaSsrc ?: return null
        leg.restartRequestedAt = now
        return if (leg.depacketizer.acceptsRefresh) {
            RtcpMessage.refreshRequest(leg.viewerSsrc, media, leg.pictureWidth, leg.pictureHeight)
        } else {
            RtcpMessage.pictureLoss(leg.viewerSsrc, media)
        }
    }

    private fun receiverReport(leg: Leg, now: Long, withDescription: Boolean): ByteArray {
        val description = if (withDescription) RtcpMessage.sourceDescription(leg.viewerSsrc) else ByteArray(0)
        val media = leg.mediaSsrc
        if (media == null || leg.sequence.expected <= 0) return RtcpMessage.receiverReport(leg.viewerSsrc) + description
        val expected = leg.expectedBefore + leg.sequence.expected
        val received = leg.stats.packets
        val expectedSince = expected - leg.reportedExpected
        val lostSince = maxOf(0, expectedSince - (received - leg.reportedReceived))
        leg.reportedExpected = expected
        leg.reportedReceived = received
        var echoed = 0L; var delay = 0L
        leg.lastSenderReport?.let { (time, arrival) ->
            val elapsed = maxOf(0L, now - arrival).toDouble() / 1e9
            echoed = time
            delay = minOf(elapsed * 65536.0, 4_294_967_295.0).toLong()
        }
        val report = RtcpMessage.ReceptionReport(
            mediaSsrc = media,
            fractionLost = if (expectedSince > 0) (lostSince * 256 / expectedSince).coerceIn(0, 255) else 0,
            cumulativeLost = maxOf(0, expected - received).toLong() and 0x00ff_ffffL,
            extendedHighestSequence = leg.sequence.extendedHighest,
            jitter = 0L,
            lastSenderReport = echoed,
            delaySinceLastSenderReport = delay,
        )
        return RtcpMessage.receiverReport(leg.viewerSsrc, report) + description
    }

    /** Runs every 50 ms on the report timer thread. */
    private fun tick() {
        if (stopped.get()) return
        tickCount = (tickCount + 1) % 1000000
        val now = System.nanoTime()
        val outgoing = ArrayList<Triple<Leg, SrtpSession, ByteArray>>()
        for (leg in legs) {
            synchronized(leg.lock) {
                if (stopped.get()) return
                val out = leg.outbound
                if (tickCount % 20 == 0) {
                    outgoing.add(Triple(leg, out, receiverReport(leg, now, leg.id == Id.AUDIO)))
                }
                if (leg.id != Id.AUDIO) {
                    leg.rate.report(leg.viewerSsrc, now)?.let { report ->
                        outgoing.add(Triple(leg, out, report))
                    }
                    if (owesRestartRequest(leg, now)) clearRestartMessage(leg, now)?.let { outgoing.add(Triple(leg, out, it)) }
                }
            }
        }
        for ((leg, out, clear) in outgoing) {
            val datagram = try { out.protectRTCP(clear) } catch (_: Exception) { continue }
            sendDatagram(leg, datagram)
        }
    }
    private var tickCount = 0

    private fun sendProtected(leg: Leg, clearReplies: List<Pair<SrtpSession, ByteArray>>) {
        for ((out, clear) in clearReplies) {
            val datagram = try { out.protectRTCP(clear) } catch (_: Exception) { continue }
            sendDatagram(leg, datagram)
        }
    }
    private fun sendDatagram(leg: Leg, bytes: ByteArray) {
        if (stopped.get()) return
        try { leg.socket.send(bytes, bytes.size) } catch (_: Exception) {}
    }

    /** Readies every leg for the stream of a new offer. Call before sending the offer. */
    fun beginStream(offer: MediaOffer) {
        val wanted = HashMap<Id, MediaLegKeys>()
        wanted[Id.AUDIO] = offer.audioKeys
        offer.videos.forEachIndexed { index, v -> wanted[videoId(index)] = v.keys }
        for (leg in legs) {
            synchronized(leg.lock) {
                val keys = wanted[leg.id]
                if (keys != null && keys != leg.keys) {
                    val oldIn = leg.inbound
                    val oldOut = leg.outbound
                    leg.inbound = SrtpSession(true, keys.serverToViewer)
                    leg.outbound = SrtpSession(false, keys.viewerToServer)
                    leg.keys = keys
                    try { oldIn.close() } catch (_: Exception) {}
                    try { oldOut.close() } catch (_: Exception) {}
                }
                if (keys != null) retireStream(leg)
                if (leg.id == Id.AUDIO) {
                    leg.viewerSsrc = offer.audioSSRC
                } else {
                    val v = offer.videos.getOrNull(legIndexOf(leg))
                    if (v != null) {
                        leg.viewerSsrc = v.ssrc
                        leg.pictureWidth = v.width; leg.pictureHeight = v.height
                    }
                }
            }
        }
    }

    private fun retireStream(leg: Leg) {
        val old = leg.mediaSsrc
        if (old != null) {
            if (old !in leg.retired) leg.retired.add(old)
            while (leg.retired.size > 8) leg.retired.removeAt(0)
            leg.inbound.removeStream(old)
        }
        leg.mediaSsrc = null
        leg.reorder.reset()
        leg.depacketizer = VideoDepacketizer(leg.depacketizer.codec)
        leg.expectedBefore += leg.sequence.expected
        leg.sequence = SequenceTracker()
        leg.lastOrdered = null
        leg.restartRequestedAt = null
        leg.streamStartedAt = null
        leg.lastRestartPointAt = null
        leg.waitingSince = null
        leg.rejectedSinceAuthentic = 0
        leg.notedExtension = false
        leg.epoch++
    }

    fun requestKeyframe(legIndex: Int) = requestRestart(legIndex) { it.requireKeyframe() }
    fun requestRefresh(legIndex: Int) = requestRestart(legIndex) { it.requireRestart() }

    private fun requestRestart(legIndex: Int, prepare: (VideoDepacketizer) -> Unit) {
        val leg = legs.firstOrNull { it.id == videoId(legIndex) } ?: return
        var clear: ByteArray? = null
        var outbound: SrtpSession? = null
        synchronized(leg.lock) {
            if (stopped.get()) return
            prepare(leg.depacketizer)
            leg.restartRequestedAt = null
            val now = System.nanoTime()
            if (leg.waitingSince == null) leg.waitingSince = now
            if (acceptsRestartRequest(leg, now)) {
                clear = clearRestartMessage(leg, now)
                outbound = leg.outbound
            }
        }
        val msg = clear ?: return
        val out = outbound ?: return
        val datagram = try { out.protectRTCP(msg) } catch (_: Exception) { return }
        sendDatagram(leg, datagram)
    }

    /** Tells the Mac a picture decoded, so it may predict a refresh picture from it. */
    fun acknowledge(legIndex: Int, ssrc: Long, timestamp: Long) {
        val leg = legs.firstOrNull { it.id == videoId(legIndex) } ?: return
        var clear: ByteArray? = null
        var outbound: SrtpSession? = null
        synchronized(leg.lock) {
            if (stopped.get()) return
            if (leg.mediaSsrc != ssrc) return
            leg.depacketizer.acceptsRefresh = leg.depacketizer.codec == MediaVideoCodec.HEVC
            clear = RtcpMessage.acknowledgement(leg.viewerSsrc, timestamp)
            outbound = leg.outbound
        }
        val msg = clear ?: return
        val out = outbound ?: return
        val datagram = try { out.protectRTCP(msg) } catch (_: Exception) { return }
        sendDatagram(leg, datagram)
    }

    fun setPictureSize(legIndex: Int, width: Int, height: Int) {
        val leg = legs.firstOrNull { it.id == videoId(legIndex) } ?: return
        synchronized(leg.lock) { leg.pictureWidth = width; leg.pictureHeight = height }
    }

    /** When a datagram last arrived on the picture socket, before any decode backlog. */
    fun videoLastDatagramNanos(legIndex: Int): Long =
        legs.firstOrNull { it.id == videoId(legIndex) }?.lastDatagramNanos ?: 0L

    fun audioStatistics(): MediaLegStatistics {
        val leg = legs.first { it.id == Id.AUDIO }
        return synchronized(leg.lock) { leg.stats.copy(overflowed = leg.overflowed.get()) }
    }

    fun videoStatistics(legIndex: Int): MediaLegStatistics {
        val leg = legs.first { it.id == videoId(legIndex) }
        return synchronized(leg.lock) {
            leg.stats.copy(
                overflowed = leg.overflowed.get(),
                oneWayDelay = leg.rate.delay,
                bandwidthEstimate = leg.rate.bandwidthEstimate,
                waitingForRestartSinceNanos = leg.waitingSince ?: 0,
                codec = if (leg.mediaSsrc != null) leg.depacketizer.codec else leg.stats.codec,
                withheldPictures = leg.depacketizer.withheld,
                spoiledPictures = leg.depacketizer.spoiled,
            )
        }
    }

    companion object {
        const val AUDIO_PAYLOAD_TYPE = 101
        const val SERVER_GAP_NANOS = 1_050_000_000L

        /**
         * Whether a failed UDP receive is a path report on a still-usable socket rather than the
         * socket itself being gone. Mirrors Marionette's UDPDatagramChannel: ICMP unreachable and
         * similar network errors are survived, while a closed or invalid socket ends the leg.
         */
        fun isTransientReceiveError(error: IOException): Boolean {
            if (error is java.net.PortUnreachableException) return true
            val message = error.message?.lowercase(java.util.Locale.ROOT) ?: return false
            val fatal = listOf("socket closed", "bad file number", "not a socket", "socket operation on non-socket", "broken pipe", "invalid argument")
            if (fatal.any { message.contains(it) }) return false
            val transient = listOf("port unreachable", "econnrefused", "connection refused", "ehostunreach", "no route to host",
                "enetunreach", "network is unreachable", "econnreset", "connection reset", "etimedout", "timed out")
            return transient.any { message.contains(it) }
        }
    }
}
