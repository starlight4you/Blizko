// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import app.bystarlight.blizko.protocol.AccessUnit
import app.bystarlight.blizko.protocol.BandwidthProfile
import app.bystarlight.blizko.protocol.ClientMessage
import app.bystarlight.blizko.protocol.DisplayLayout
import app.bystarlight.blizko.protocol.EncryptedInput
import app.bystarlight.blizko.protocol.Keysyms
import app.bystarlight.blizko.protocol.MediaLegKeys
import app.bystarlight.blizko.protocol.MediaOffer
import app.bystarlight.blizko.protocol.MediaOfferVideo
import app.bystarlight.blizko.protocol.MediaReply
import app.bystarlight.blizko.protocol.MediaVideoCodec
import app.bystarlight.blizko.protocol.RtcpMessage
import app.bystarlight.blizko.protocol.RateFeedback
import app.bystarlight.blizko.protocol.ReceiveBandwidthEstimator
import app.bystarlight.blizko.protocol.RtpPacket
import app.bystarlight.blizko.protocol.VideoDepacketizer
import app.bystarlight.blizko.protocol.VirtualDisplayMode
import app.bystarlight.blizko.protocol.WireReader
import app.bystarlight.blizko.protocol.WireWriter
import app.bystarlight.blizko.protocol.hex
import app.bystarlight.blizko.protocol.hexBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.zip.Inflater

class ProtocolTests {
    private val capturedAudioBlob =
        "080110011a120885a2c6b70d1000180020ffbc0128003000320d56696365726f7920312e372e3040004a05080110ab02" +
        "4a0908ea1f1000188080014a0b080010c0d1e123188080204a0b08001080dac409188080064a0a08001080b489131880" +
        "604a0b080010808ece1c188080104a0508101084204a0b08001080c2d72f188080404a05080410e4324a0b080010809b" +
        "ee02188080086880e0f084deafb6a3ee017002800100"
    private val capturedVideoBlob =
        "080110012af5010895a1c8a10b10001a7d087b120a0801100118c387032000120a0801100218c387032000120a080110" +
        "0118c387032000120a0801100218c3870320001a47464c533b4d533a2d313b4c463a2d313b4c54523b43414241433b50" +
        "4f533a303b454f443a313b4854533a323b52523a333b41523a342f332c352f383b58523a342f332c352f383b20011a5c" +
        "0864120a0801100118c387032000120a0801100218c3870320001a3e464c533b4c463a2d313b504f533a353b454f443a" +
        "313b4854533a323b52523a333b504f53453a343b41523a342f332c352f383b58523a342f332c352f383b200e20c00c28" +
        "e80730043801403f48016001320d56696365726f7920312e372e3040004a0a08001080b489131880604a05080110ab02" +
        "4a0908ea1f1000188080014a0b080010c0d1e123188080204a0b08001080dac409188080064a0b080010808ece1c1880" +
        "80104a0508101084204a0b08001080c2d72f188080404a05080410e4324a0b080010809bee0218808008688080e7dedf" +
        "afb6a3ee017002800100"

    private fun varintAt(data: ByteArray, offset: Int): Long {
        var value = 0L; var shift = 0; var index = offset
        while (true) {
            val b = data[index].toInt() and 0xff
            value = value or ((b and 0x7f).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7; index++
        }
        return value
    }

    @Test fun audioBlobMatchesAppleViewer() {
        val expected = hexBytes(capturedAudioBlob)
        val ssrc = varintAt(expected, 7)
        assertArrayEquals(expected, MediaOffer.audioBlob(ssrc))
    }

    @Test fun videoBlobMatchesAppleViewer() {
        val expected = hexBytes(capturedVideoBlob)
        val ssrc = varintAt(expected, 8)
        val zero = MediaLegKeys(ByteArray(46), ByteArray(46))
        val video = MediaOfferVideo(ssrc, zero, 1600, 1000, MediaVideoCodec.HEVC, 4)
        assertArrayEquals(expected, MediaOffer.videoBlob(video))
    }

    @Test fun offerMessageHasAppleLayoutAndValidPropertyList() {
        val key = { seed: Int -> MediaLegKeys(ByteArray(46) { (seed + it).toByte() }, ByteArray(46) { (seed + 50 + it).toByte() }) }
        val offer = MediaOffer(
            UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"), BandwidthProfile.FULL,
            MediaOffer.FLAG_60FPS or MediaOffer.FLAG_OMIT_CURSOR,
            0x11112222, key(1),
            mutableListOf(MediaOfferVideo(0x33334444, key(120), 2880, 1800, MediaVideoCodec.HEVC, 1)),
        )
        val message = offer.message()
        val r = WireReader(message)
        assertEquals(0x1c, r.u8()); assertEquals(0, r.u8()); assertEquals(message.size - 4, r.u16()); assertEquals(3, r.u16())
        assertEquals(0x5L, r.u32())
        val audioLen = r.u16(); val v0Len = r.u16(); val v1Len = r.u16()
        assertEquals(0L, r.u32())
        assertEquals("00112233445566778899aabbccddeeff", r.take(16).hex())
        assertArrayEquals(key(1).viewerToServer, r.take(46)); assertArrayEquals(key(1).serverToViewer, r.take(46))
        assertEquals(0x80, r.pos)
        val audio = r.take(audioLen)
        assertArrayEquals(key(120).viewerToServer, r.take(46)); assertArrayEquals(key(120).serverToViewer, r.take(46))
        val video = r.take(v0Len)
        assertEquals(0, v1Len)
        assertEquals(0, r.remaining)
        // The property lists start with bplist00 and contain a zlib-compressed media blob.
        assertEquals("bplist00", String(audio.copyOfRange(0, 8), Charsets.US_ASCII))
        assertEquals("bplist00", String(video.copyOfRange(0, 8), Charsets.US_ASCII))
        assertTrue(String(audio, Charsets.ISO_8859_1).contains("avcMediaStreamNegotiatorMode"))
        assertTrue(String(audio, Charsets.ISO_8859_1).contains("00112233-4455-6677-8899-AABBCCDDEEFF"))
    }

    @Test fun hevcOffersPropertyListCarriesItsWholeCompressedBlob() {
        val offer = MediaOffer.make(1, MediaVideoCodec.HEVC, BandwidthProfile.FULL)
        offer.videos[0].width = 2940; offer.videos[0].height = 1912
        val message = offer.message()
        val r = WireReader(message)
        r.u8(); r.u8(); r.u16(); r.u16(); r.u32()
        val audioLen = r.u16(); val videoLen = r.u16(); r.u16(); r.u32()
        r.take(16 + 92); r.take(audioLen)
        r.take(92)
        val plist = r.take(videoLen)
        assertEquals("bplist00", String(plist.copyOfRange(0, 8), Charsets.US_ASCII))

        // Read the flat dictionary this writer produces and pull out the compressed media blob.
        var pos = 8
        fun lengthAfterMarker(marker: Int): Int {
            if (marker and 0x0f != 0x0f) return marker and 0x0f
            val intMarker = plist[pos++].toInt() and 0xff
            return when (intMarker) {
                0x10 -> plist[pos++].toInt() and 0xff
                0x11 -> ((plist[pos++].toInt() and 0xff) shl 8) or (plist[pos++].toInt() and 0xff)
                else -> error("unexpected length marker $intMarker")
            }
        }
        val dict = plist[pos++].toInt() and 0xff
        assertEquals(0xd4, dict)
        val keys = List(4) { plist[pos++].toInt() and 0xff }
        val values = List(4) { plist[pos++].toInt() and 0xff }
        val objects = HashMap<Int, ByteArray>()
        val totalObjects = 1 + 8
        for (ref in 1 until totalObjects) {
            val start = pos
            val marker = plist[pos++].toInt() and 0xff
            when (marker and 0xf0) {
                0x50 -> { val n = lengthAfterMarker(marker); pos += n }
                0x40 -> { val n = lengthAfterMarker(marker); pos += n }
                0x10 -> pos += 1
                else -> error("unexpected object marker $marker at $start in ${plist.size}-byte plist")
            }
            objects[ref] = plist.copyOfRange(start, pos)
        }
        var media: ByteArray? = null
        for (i in 0 until 4) {
            val keyBytes = objects[keys[i]]!!
            val keyMarker = keyBytes[0].toInt() and 0xff
            assertEquals(0x50, keyMarker and 0xf0)
            val keyLength = if (keyMarker and 0x0f != 0x0f) keyMarker and 0x0f else keyBytes[2].toInt() and 0xff
            val keyStart = if (keyMarker and 0x0f != 0x0f) 1 else 3
            assertEquals(keyStart + keyLength, keyBytes.size)
            val text = String(keyBytes, keyStart, keyLength, Charsets.UTF_8)
            if (text == "avcMediaStreamNegotiatorMediaBlob") {
                val value = objects[values[i]]!!
                assertTrue("compressed HEVC blob exceeds one-byte plist length", value.size > 260)
                media = value
            }
        }
        assertNotNull("offer lists its media blob", media)
        val raw = media!!
        val marker = raw[0].toInt() and 0xff
        assertEquals(0x4f, marker)
        val lengthMarker = raw[1].toInt() and 0xff
        assertEquals(0x11, lengthMarker)
        val blobLen = ((raw[2].toInt() and 0xff) shl 8) or (raw[3].toInt() and 0xff)
        assertTrue(blobLen > 255)
        assertEquals(raw.size, 4 + blobLen)
        val compressed = raw.copyOfRange(4, 4 + blobLen)
        val inflated = ByteArray(4096)
        val inflater = Inflater()
        inflater.setInput(compressed)
        val n = inflater.inflate(inflated)
        inflater.end()
        assertArrayEquals(MediaOffer.videoBlob(offer.videos[0]), inflated.copyOfRange(0, n))
    }

    @Test fun mediaReplyParsesPortsAnswerAndFailures() {
        val ports = MediaReply.parse(hexBytes("0001 0001 00000000 170c 00000001 170d 00000003 170e 00000000 00000000000000000000"))
        assertEquals(MediaReply.Ports(5900, 5901, null, listOf(true)), ports)
        val two = MediaReply.parse(hexBytes("0001 0001 00000000 170c 00000001 170d 00000001 170e 00000003 00000000000000000000"))
        assertEquals(MediaReply.Ports(5900, 5901, 5902, listOf(false, true)), two)
        assertEquals(MediaReply.Answer(1), MediaReply.parse(hexBytes("0002 0001 00000000 0003 0002 0000 00000000 0000000000")))
        assertEquals(MediaReply.Answer(2), MediaReply.parse(hexBytes("0002 0001 00000000 0001 0001 0001 00000000 000000")))
        val failure = MediaReply.parse(hexBytes("0003 0001 00000000 00000001 00000001")) as MediaReply.Failure
        assertTrue(failure.heldByAnotherViewer)
        assertEquals(MediaReply.Unknown(99), MediaReply.parse(hexBytes("0063 0001 00000000")))
    }

    @Test fun virtualDisplayFittingFollowsMacLimits() {
        assertEquals(VirtualDisplayMode(2844, 1778, 1422, 889), VirtualDisplayMode.fitting(1422, 889, 2))
        // A phone portrait is too small for 2x points, so the same pixels are served at 1x.
        val phone = VirtualDisplayMode.fitting(412, 915, 2)
        assertEquals(1, phone.pixelWidth / phone.pointWidth)
        assertEquals(824, phone.pixelWidth)
        assertEquals(1830, phone.pixelHeight)
        // Clamped to 3840x2160.
        val big = VirtualDisplayMode.fitting(3000, 2000, 2)
        assertEquals(3840, big.pixelWidth)
        assertEquals(2160, big.pixelHeight)
        assertEquals(1920, big.pointWidth)
        assertEquals(1080, big.pointHeight)
        // 1x portrait is permitted.
        val tall = VirtualDisplayMode.fitting(400, 1000, 1)
        assertEquals(400, tall.pixelWidth); assertEquals(1000, tall.pixelHeight)
    }

    @Test fun displayLayoutParsesPointsPixelsAndDensity() {
        val w = WireWriter()
        w.u16(1).u16(1920).u16(1080).u16(2880).u16(1800).u32(0xffffffffL).u32(5).u16(1)
        w.f64(2.0).f64(1.0).u32(3)
        w.u16(0).u16(0).u16(900).u16(1440) // points top,left,bottom,right
        w.u16(0).u16(0).u16(1800).u16(2880)
        w.u32(5)
        w.zeros(16)
        val layout = DisplayLayout.parse(WireReader(w.toByteArray()))
        assertEquals(2880, layout.framebufferWidth)
        assertEquals(null, layout.currentScreen)
        assertTrue(layout.onVirtualDisplay)
        val s = layout.screens.single()
        assertEquals(1440, s.pointWidth); assertEquals(900, s.pointHeight)
        assertEquals(2880, s.pixelWidth); assertEquals(1800, s.pixelHeight)
        assertEquals(2.0, s.density, 0.0001)
    }

    @Test fun encryptedInputBlocksMatchProtocolRecordings() {
        // Left press at (1914, 140) 159,218 µs after the last event.
        assertArrayEquals(hexBytes("000000000000 00026df2 ff 01 077a 008c"), EncryptedInput.pointerBlock(1, 1914, 140, 159_218))
        // "c" going down.
        assertArrayEquals(hexBytes("ff 01 00000063 00185779 000000000000"), EncryptedInput.keyBlock(0x63, true, 1_595_257))
    }

    @Test fun keysymsTypeBmpAndSurrogates() {
        assertEquals(listOf(0x61), Keysyms.keysymsForText("a"))
        assertEquals(listOf(0xe9), Keysyms.keysymsForText("é"))
        assertEquals(listOf(0x0100_20ac), Keysyms.keysymsForText("€"))
        assertEquals(listOf(0x0100_D83D, 0x0100_DC4D), Keysyms.keysymsForText("👍"))
        assertEquals(listOf(Keysyms.RETURN), Keysyms.keysymsForText("\n"))
    }

    @Test fun rtcpLayoutsMatchTheMacsExpectedBytes() {
        assertEquals("80c9000101020304", RtcpMessage.receiverReport(0x01020304).hex())
        assertEquals("81ca00020102030401000000", RtcpMessage.sourceDescription(0x01020304).hex())
        assertEquals("80cc00030102030400000005aabbccdd", RtcpMessage.acknowledgement(0x01020304, 0xAABBCCDD).hex())
        assertEquals("81ce00020000000100000002", RtcpMessage.pictureLoss(1, 2).hex())
        assertEquals("82ce000300000001000000020b400708", RtcpMessage.refreshRequest(1, 2, 2880, 1800).hex())
    }

    @Test fun rateFeedbackReportLayout() {
        val epoch = 1_000_000_000L
        val feedback = RateFeedback(epoch)
        assertNull(feedback.report(1, epoch))
        feedback.received(500, 0x00123456, epoch + 2_000_000_000L)
        feedback.received(500, 0x00123456, epoch + 2_001_000_000L)
        val report = feedback.report(0xAABBCCDD, epoch + 2_031_000_000L)!!
        assertEquals(32, report.size)
        val r = WireReader(report)
        assertEquals(0x80CC0007L, r.u32())
        assertEquals(0xAABBCCDDL, r.u32())
        assertEquals("RCTL", String(r.take(4), Charsets.US_ASCII))
        assertEquals(0x85, r.u8()); assertEquals(0, r.u8()); assertEquals(4, r.u16())
        assertEquals(0x1234, r.u16()); assertEquals(0L, r.u32())
        assertEquals(31, r.u16())
        assertEquals((2031 * 1024 / 1000) and 0xffff, r.u16())
        assertEquals(0, r.u16()); assertEquals(1, r.u16()); assertEquals(60_000, r.u16())
    }

    @Test fun bandwidthEstimatorReachesLinkRate() {
        val e = ReceiveBandwidthEstimator()
        // 20 packets of 1200 bytes sent back to back in 2 ms => ~96 Mbit/s, capped at 60 Mbit/s.
        for (i in 0 until 20) e.notePacket(2.0 + i * 0.0001, 1000, 1200, i == 19, i == 0)
        assertTrue(e.estimateBps > 0)
        assertEquals(60_000, e.rctlKbps)
    }

    private fun nal(type: Int, size: Int = 6, fill: Int = 0xAA): ByteArray =
        byteArrayOf(((type shl 1) and 0xff).toByte(), 1) + ByteArray(size) { fill.toByte() }

    private fun rtp(sequence: Int, timestamp: Long, marker: Boolean = false, ssrc: Long = 77, extProfile: Int? = null,
                    framePackets: Int = 3, payload: ByteArray): RtpPacket {
        val w = WireWriter()
        w.u8(if (extProfile == null) 0x80 else 0x90).u8((if (marker) 0x80 else 0) or 100)
            .u16(sequence).u32(timestamp).u32(ssrc)
        if (extProfile != null) w.u16(extProfile).u16(1).u16(framePackets).u16(1)
        w.bytes(payload)
        return RtpPacket.parse(w.toByteArray())
    }

    private fun aggregation(units: List<ByteArray>): ByteArray {
        val w = WireWriter().u8(48 shl 1).u8(1)
        for (u in units) w.u16(u.size).bytes(u)
        return w.toByteArray()
    }

    private fun fragments(unit: ByteArray, size: Int): List<ByteArray> {
        val type = (unit[0].toInt() and 0xff) ushr 1 and 0x3f
        val body = unit.copyOfRange(2, unit.size)
        val result = ArrayList<ByteArray>()
        var offset = 0
        while (offset < body.size) {
            val end = minOf(body.size, offset + size)
            var header = type
            if (offset == 0) header = header or 0x80
            if (end == body.size) header = header or 0x40
            result.add(byteArrayOf((((unit[0].toInt() and 0xff) and 0x81) or (49 shl 1)).toByte(), unit[1], header.toByte()) +
                body.copyOfRange(offset, end))
            offset = end
        }
        return result
    }

    @Test fun rtpParsesHeaderExtensionAndFlags() {
        val familiar = rtp(1, 1, extProfile = 0x9301, framePackets = 250, payload = byteArrayOf(9))
        assertEquals(250, familiar.mediaControl?.framePacketCount)
        assertEquals(1, familiar.mediaControl?.frameSequence)
        assertEquals(0x13, familiar.mediaControl?.cameraStatus)
        assertTrue(familiar.mediaControl?.isFamiliar == true)
        assertTrue(rtp(1, 1, extProfile = 0x9311, payload = byteArrayOf(9)).wantsAcknowledgement)
        assertTrue(rtp(1, 1, extProfile = 0x9331, payload = byteArrayOf(9)).isRefresh)
        assertNull(rtp(1, 1, extProfile = 0xBEDE, payload = byteArrayOf(9)).mediaControl)
        val withTimestamp = RtpPacket.parse(hexBytes("9064 0001 00000001 00000002 9313 0002 78563412 00fa 0007 aa"))
        assertEquals(0x12345678L, withTimestamp.mediaControl?.longTermReferenceTimestamp)
        assertEquals(250, withTimestamp.mediaControl?.framePacketCount)
        assertEquals(7, withTimestamp.mediaControl?.frameSequence)
        assertArrayEquals(byteArrayOf(0xaa.toByte()), withTimestamp.payload)
    }

    @Test fun hevcDepacketizerReassemblesKeyframeAndWithholdsUntilKeyframe() {
        val parameterSets = listOf(nal(32), nal(33), nal(34))
        val slice = nal(19, 3000, 0x19)
        val pieces = fragments(slice, 1000)
        val packets = listOf(rtp(100, 5000, payload = aggregation(parameterSets))) +
            pieces.mapIndexed { i, p -> rtp(101 + i, 5000, marker = i == pieces.lastIndex, payload = p) }
        val d = VideoDepacketizer()
        assertEquals(VideoDepacketizer.Output.None, d.push(rtp(99, 50, marker = true, payload = nal(1))))
        var picture: AccessUnit? = null
        for (p in packets) {
            val out = d.push(p)
            if (out is VideoDepacketizer.Output.Picture) picture = out.unit
        }
        assertNotNull(picture)
        assertTrue(picture!!.isKeyframe)
        assertEquals(5000L, picture.timestamp)
        assertEquals(4, picture.nalUnits.size)
        assertArrayEquals(slice, picture.nalUnits[3])
        val annexB = picture.annexB()
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x40, 1), annexB.copyOfRange(0, 6))
        assertEquals(1, d.withheld)
    }

    @Test fun hevcDepacketizerTreatsGapAsLossAndRequiresRestart() {
        val d = VideoDepacketizer()
        val slice = nal(19, 3000, 0x19)
        val pieces = fragments(slice, 1000)
        val key = listOf(rtp(100, 5000, payload = aggregation(listOf(nal(32), nal(33), nal(34))))) +
            pieces.mapIndexed { i, p -> rtp(101 + i, 5000, marker = i == 2, payload = p) }
        for (p in key) d.push(p)
        // Lose packet 104, then packet 105 arrives.
        val out = d.push(rtp(105, 6000, marker = true, payload = nal(1)))
        assertEquals(VideoDepacketizer.Output.Loss, out)
        assertTrue(d.isWaitingForRestart)
    }

    @Test fun h264AppleSampleDescriptionAndFragmentationReassemble() {
        // Build an avcC box inside a sample description, as a Mac's first keyframe carries it.
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1f.toByte())
        val pps = byteArrayOf(0x68, 0xce.toByte(), 0x3c, 0x80.toByte())
        val avccBody = byteArrayOf(1, 0x42, 0x00, 0x1f, 0xff.toByte(), 0xe1.toByte(), 0, sps.size.toByte()) + sps +
            byteArrayOf(1, 0, pps.size.toByte()) + pps
        val box = WireWriter().u32(8 + avccBody.size).ascii("avcC").bytes(avccBody).toByteArray()
        val sampleDesc = byteArrayOf(0x92.toByte(), 0, 0, 0) + box
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val fuA = fragmentsH264(idr, 2)
        val d = VideoDepacketizer(MediaVideoCodec.H264)
        assertEquals(VideoDepacketizer.Output.None, d.push(rtp(1, 100, payload = sampleDesc)))
        var pic: AccessUnit? = null
        fuA.forEachIndexed { i, payload ->
            val out = d.push(rtp(2 + i, 100, marker = i == fuA.lastIndex, payload = payload))
            if (out is VideoDepacketizer.Output.Picture) pic = out.unit
        }
        assertNotNull(pic)
        assertTrue(pic!!.isKeyframe)
        assertEquals(3, pic.nalUnits.size)
        assertArrayEquals(idr, pic.nalUnits[2])
    }

    private fun fragmentsH264(unit: ByteArray, size: Int): List<ByteArray> {
        val body = unit.copyOfRange(1, unit.size)
        val result = ArrayList<ByteArray>()
        var offset = 0
        while (offset < body.size) {
            val end = minOf(body.size, offset + size)
            var header = unit[0].toInt() and 0x1f
            if (offset == 0) header = header or 0x80
            if (end == body.size) header = header or 0x40
            result.add(byteArrayOf(((unit[0].toInt() and 0xe0) or 28).toByte(), header.toByte()) + body.copyOfRange(offset, end))
            offset = end
        }
        return result
    }

    @Test fun rtpReorderBufferRestoresOrderAndReleasesGapAfterHold() {
        val buffer = app.bystarlight.blizko.protocol.RtpReorderBuffer(15_000_000L, 8_000_000L)
        fun p(seq: Int) = rtp(seq, 1000, payload = byteArrayOf(1))
        var now = 0L
        // First packet starts a stream; it is held for the startup hold.
        assertTrue(buffer.push(p(10), now).isEmpty())
        now += 8_000_000L
        assertEquals(listOf(10), buffer.release(now).map { it.sequence })
        // 12 overtakes 11: when 11 arrives both go out at once, in order.
        assertTrue(buffer.push(p(12), now).isEmpty())
        assertEquals(listOf(11, 12), buffer.push(p(11), now + 1_000_000L).map { it.sequence })
        // A real gap releases after 15 ms.
        buffer.push(p(14), now + 2_000_000L)
        val released = buffer.release(now + 2_000_000L + 15_000_000L).map { it.sequence }
        assertEquals(listOf(14), released)
    }

    @Test fun videoOffer420OnlyEncodesPixelFormatBitmask3() {
        val keys = MediaLegKeys(ByteArray(46), ByteArray(46))
        val v420 = MediaOfferVideo(1L, keys, 1890, 1418, MediaVideoCodec.HEVC, pixelFormats = MediaOfferVideo.PIXEL_FORMATS_420_ONLY)
        val vAll = MediaOfferVideo(1L, keys, 1890, 1418, MediaVideoCodec.HEVC, pixelFormats = MediaOfferVideo.PIXEL_FORMATS_ALL)
        val blob420 = MediaOffer.videoBlob(v420)
        val blobAll = MediaOffer.videoBlob(vAll)
        assertFalse(blob420.hex() == blobAll.hex())
        // Field 8 (tag 0x40) carries pixelFormats: 0x03 for 4:2:0 only vs 0x3f for all (including 4:4:4).
        assertTrue(blob420.hex().contains("3801400348016001"))
        assertTrue(blobAll.hex().contains("3801403f48016001"))
    }

    @Test fun hardwareProfileDetectionDistinguishes420From444() {
        val hevcMain420Sps = byteArrayOf(0x42, 0x01, 0x01, 0x01, 0x60) // NAL 33, general_profile_idc = 1
        val hevcMain444Sps = byteArrayOf(0x42, 0x01, 0x01, 0x04, 0x08) // NAL 33, general_profile_idc = 4
        assertTrue(app.bystarlight.blizko.media.SessionVideoDecoder.isHevcMain420Sps(hevcMain420Sps))
        assertFalse(app.bystarlight.blizko.media.SessionVideoDecoder.isHevcMain420Sps(hevcMain444Sps))
        val h264HighSps = byteArrayOf(0x67, 100, 0x00, 0x33) // NAL 7, High (100)
        val h264High444Sps = byteArrayOf(0x67, 244.toByte(), 0x00, 0x33) // NAL 7, High 4:4:4 (244)
        assertTrue(app.bystarlight.blizko.media.SessionVideoDecoder.isH264420Sps(h264HighSps))
        assertFalse(app.bystarlight.blizko.media.SessionVideoDecoder.isH264420Sps(h264High444Sps))
    }

    @Test fun presentPacingSpacesFramesAcrossVsyncsAndBoundsLatency() {
        val vsync85 = 11_764_706L
        val lead85 = 28_058_824L
        val t0 = 1_000_000_000L
        val p1 = app.bystarlight.blizko.media.SessionVideoDecoder.nextPresentTimeNs(t0, 0L, vsync85, lead85)
        assertEquals(t0 + lead85, p1)
        // A bursty second frame arriving 3 ms later is spaced by >= 1 VSYNC period rather than coalesced.
        val p2 = app.bystarlight.blizko.media.SessionVideoDecoder.nextPresentTimeNs(t0 + 3_000_000L, p1, vsync85, lead85)
        assertTrue(p2 - p1 >= vsync85)
        // Bounded lead: even under sustained bursts, target stays within lead + 3*step.
        var last = p2
        for (i in 0 until 20) {
            last = app.bystarlight.blizko.media.SessionVideoDecoder.nextPresentTimeNs(t0 + 4_000_000L, last, vsync85, lead85)
        }
        assertTrue(last - (t0 + 4_000_000L) <= lead85 + (vsync85 + 100_000L) * 3)
    }
}
