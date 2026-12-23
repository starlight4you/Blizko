// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// AES_CM_256_HMAC_SHA1_80 (RFC 3711 / RFC 6188 / RFC 7714 naming), interoperating with libsrtp
// as used by macOS's Screen Sharing media streams. Session keys are derived with labels 0..2 for
// RTP and 3..5 for RTCP.

package app.bystarlight.blizko.crypto

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SrtpException(message: String) : Exception(message)

internal object NativeSrtp {
    val available: Boolean = try {
        System.loadLibrary("blizko_decoder")
        true
    } catch (_: Throwable) {
        false
    }

    @JvmStatic external fun nativeCreate(
        rtpEncKey: ByteArray, rtpAuthKey: ByteArray, rtpSalt: ByteArray,
        rtcpEncKey: ByteArray, rtcpAuthKey: ByteArray, rtcpSalt: ByteArray,
    ): Long

    @JvmStatic external fun nativeDestroy(handle: Long)

    @JvmStatic external fun nativeUnprotectRtp(
        handle: Long, packet: ByteArray, length: Int, headerLen: Int,
        ssrc: Long, seq: Int, guessedRoc: Long, jumpStartRoc: Long, maxJumpSteps: Int,
        outClear: ByteArray,
    ): Long

    @JvmStatic external fun nativeProtectRtp(
        handle: Long, packet: ByteArray, length: Int, headerLen: Int,
        ssrc: Long, seq: Int, roc: Long, outProtected: ByteArray,
    ): Boolean

    @JvmStatic external fun nativeUnprotectRtcp(
        handle: Long, packet: ByteArray, length: Int, ssrc: Long, index: Long, encrypted: Boolean,
        outClear: ByteArray,
    ): Boolean

    @JvmStatic external fun nativeProtectRtcp(
        handle: Long, packet: ByteArray, length: Int, ssrc: Long, index: Long,
        outProtected: ByteArray,
    ): Boolean
}

class SrtpSession(val inbound: Boolean, masterKey: ByteArray, private val replayWindow: Int = 2048) : AutoCloseable {
    init { if (masterKey.size != 46) throw SrtpException("SRTP master key of ${masterKey.size} bytes") }

    private val masterKeyBytes = masterKey.copyOf()
    private val rtpEncKey = derive(0, 32)
    private val rtpAuthKey = derive(1, 20)
    private val rtpSalt = derive(2, 14)
    private val rtcpEncKey = derive(3, 32)
    private val rtcpAuthKey = derive(4, 20)
    private val rtcpSalt = derive(5, 14)

    @Volatile private var nativeHandle: Long = if (NativeSrtp.available) {
        NativeSrtp.nativeCreate(rtpEncKey, rtpAuthKey, rtpSalt, rtcpEncKey, rtcpAuthKey, rtcpSalt)
    } else 0L

    // Fallback reused JCA Cipher and Mac instances for JVM unit tests (where native lib isn't loaded).
    private val rtpCryptoLock = Any()
    private val rtpEncKeySpec by lazy { SecretKeySpec(rtpEncKey, "AES") }
    private val rtpCipher: Cipher by lazy { Cipher.getInstance("AES/CTR/NoPadding") }
    private val rtpMac: Mac by lazy { Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(rtpAuthKey, "HmacSHA1")) } }
    private val rtpTagBuf = ByteArray(20)
    private val rtpRocBuf = ByteArray(4)
    private val rtpIvBuf = ByteArray(16)

    private val rtcpCryptoLock = Any()
    private val rtcpEncKeySpec by lazy { SecretKeySpec(rtcpEncKey, "AES") }
    private val rtcpCipher: Cipher by lazy { Cipher.getInstance("AES/CTR/NoPadding") }
    private val rtcpMac: Mac by lazy { Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(rtcpAuthKey, "HmacSHA1")) } }
    private val rtcpTagBuf = ByteArray(20)
    private val rtcpIvBuf = ByteArray(16)

    override fun close() {
        val h: Long
        synchronized(rtpCryptoLock) {
            synchronized(rtcpCryptoLock) {
                h = nativeHandle
                nativeHandle = 0L
            }
        }
        if (h != 0L) NativeSrtp.nativeDestroy(h)
    }

    protected fun finalize() {
        close()
    }

    private fun derive(label: Int, length: Int): ByteArray {
        val counter = ByteArray(16)
        System.arraycopy(masterKeyBytes, 32, counter, 0, 14)
        counter[7] = (counter[7].toInt() xor label).toByte()
        return AES128.ctr(masterKeyBytes.copyOfRange(0, 32), counter, ByteArray(length))
    }

    private class RtpStreamState {
        var initialized = false
        var roc: Long = 0
        var sL: Int = 0
        var highestIndex: Long = -1
        val replay = LongArray((2048 + 63) / 64)
    }

    private class RtcpState {
        var highest = -1L
        val replay = LongArray((2048 + 63) / 64)
    }

    private val rtpStates = ConcurrentHashMap<Long, RtpStreamState>()
    private val rtcpStates = ConcurrentHashMap<Long, RtcpState>()
    private val outboundRtcpIndexes = ConcurrentHashMap<Long, Long>()
    private val lock = Any()

    fun removeStream(ssrc: Long) {
        synchronized(lock) {
            rtpStates.remove(ssrc)
            rtcpStates.remove(ssrc)
        }
    }

    private fun recordReplay(state: RtcpState, index: Long): Boolean {
        if (state.highest < 0) { state.highest = index; state.replay.fill(0); state.replay[0] = 1L; return true }
        if (index > state.highest) {
            val advance = index - state.highest
            shiftReplay(state.replay, advance)
            state.highest = index
            state.replay[0] = state.replay[0] or 1L
            return true
        }
        val delta = state.highest - index
        if (delta >= replayWindow) return false
        val word = (delta / 64).toInt(); val bit = (delta % 64).toInt()
        if ((state.replay[word] shr bit) and 1L != 0L) return false
        state.replay[word] = state.replay[word] or (1L shl bit)
        return true
    }

    private fun replaySeen(state: RtpStreamState, index: Long): Boolean {
        val delta = state.highestIndex - index
        if (delta < 0 || delta >= replayWindow) return false
        return ((state.replay[(delta / 64).toInt()] shr (delta % 64).toInt()) and 1L) != 0L
    }

    private fun markReplay(state: RtpStreamState, index: Long) {
        if (state.highestIndex < 0) {
            state.highestIndex = index; state.replay.fill(0); state.replay[0] = 1L; return
        }
        if (index > state.highestIndex) {
            shiftReplay(state.replay, index - state.highestIndex)
            state.highestIndex = index
            state.replay[0] = state.replay[0] or 1L
        } else {
            val delta = state.highestIndex - index
            if (delta in 0 until replayWindow) state.replay[(delta / 64).toInt()] = state.replay[(delta / 64).toInt()] or (1L shl (delta % 64).toInt())
        }
    }

    private fun shiftReplay(bits: LongArray, advance: Long) {
        if (advance >= replayWindow) { bits.fill(0); bits[0] = 1L; return }
        val words = (advance / 64).toInt(); val rem = (advance % 64).toInt()
        if (words > 0) {
            for (i in bits.indices.reversed()) bits[i] = if (i >= words) bits[i - words] else 0L
        }
        if (rem > 0) {
            var carry = 0L
            for (i in bits.indices) {
                val nextCarry = bits[i] ushr (64 - rem)
                bits[i] = (bits[i] shl rem) or carry
                carry = nextCarry
            }
        }
        bits[0] = bits[0] or 1L
    }

    private fun estimateRoc(state: RtpStreamState, seq: Int): Long {
        if (!state.initialized) return 0
        return when {
            state.sL < 32768 -> if (seq - state.sL > 32768) state.roc - 1 else state.roc
            else -> if (seq < state.sL - 32768) state.roc + 1 else state.roc
        }
    }

    private fun fillRtpIv(iv: ByteArray, salt: ByteArray, ssrc: Long, index: Long) {
        System.arraycopy(salt, 0, iv, 0, 14)
        iv[14] = 0; iv[15] = 0
        iv[4] = (iv[4].toInt() xor (ssrc ushr 24).toInt()).toByte()
        iv[5] = (iv[5].toInt() xor (ssrc ushr 16).toInt()).toByte()
        iv[6] = (iv[6].toInt() xor (ssrc ushr 8).toInt()).toByte()
        iv[7] = (iv[7].toInt() xor ssrc.toInt()).toByte()
        for (shift in 0..5) iv[13 - shift] = (iv[13 - shift].toInt() xor (index ushr (8 * shift)).toInt()).toByte()
    }

    private fun fillRtcpIv(iv: ByteArray, index: Long, ssrc: Long) {
        System.arraycopy(rtcpSalt, 0, iv, 0, 14)
        iv[14] = 0; iv[15] = 0
        iv[4] = (iv[4].toInt() xor (ssrc ushr 24).toInt()).toByte()
        iv[5] = (iv[5].toInt() xor (ssrc ushr 16).toInt()).toByte()
        iv[6] = (iv[6].toInt() xor (ssrc ushr 8).toInt()).toByte()
        iv[7] = (iv[7].toInt() xor ssrc.toInt()).toByte()
        // The 31-bit SRTCP index shifted left 16, in bytes 8..15.
        iv[10] = (iv[10].toInt() xor ((index ushr 24) and 0x7f).toInt()).toByte()
        iv[11] = (iv[11].toInt() xor (index ushr 16).toInt()).toByte()
        iv[12] = (iv[12].toInt() xor (index ushr 8).toInt()).toByte()
        iv[13] = (iv[13].toInt() xor index.toInt()).toByte()
    }

    private fun rtpHeaderLength(packet: ByteArray): Int {
        if (packet.size < 12) throw SrtpException("invalid RTP packet")
        var len = 12 + 4 * (packet[0].toInt() and 0x0f)
        if ((packet[0].toInt() and 0x10) != 0) {
            if (len + 4 > packet.size) throw SrtpException("invalid RTP extension")
            val words = ((packet[len + 2].toInt() and 0xff) shl 8) or (packet[len + 3].toInt() and 0xff)
            len += 4 + 4 * words
        }
        if (len > packet.size) throw SrtpException("RTP header exceeds packet")
        return len
    }

    private fun tagEquals(a: ByteArray, aOffset: Int, b: ByteArray, length: Int): Boolean {
        var diff = 0
        for (i in 0 until length) diff = diff or (a[aOffset + i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private fun writeRoc(buf: ByteArray, roc: Long) {
        buf[0] = (roc ushr 24).toByte()
        buf[1] = (roc ushr 16).toByte()
        buf[2] = (roc ushr 8).toByte()
        buf[3] = roc.toByte()
    }

    /** Verifies and decrypts one SRTP packet. Returns clear RTP. */
    fun unprotect(packet: ByteArray): ByteArray = unprotectInternal(packet, maximumRolloverSteps = 0)

    /** As [unprotect], retrying up to [maximumRollovers] rollover counters past the current one after a long jump. */
    fun unprotectAfterJump(packet: ByteArray, maximumRollovers: Int = 16): ByteArray =
        unprotectInternal(packet, maximumRolloverSteps = maximumRollovers)

    private fun unprotectInternal(packet: ByteArray, maximumRolloverSteps: Int): ByteArray {
        if (!inbound) throw SrtpException("unprotect on an outbound session")
        if (packet.size < 12 + 10 || packet.size > 65535) throw SrtpException("invalid SRTP packet")
        val seq = ((packet[2].toInt() and 0xff) shl 8) or (packet[3].toInt() and 0xff)
        val ssrc = readU32(packet, 8)
        val headerLen = rtpHeaderLength(packet)
        if (headerLen > packet.size - 10) throw SrtpException("invalid SRTP packet")
        val authLen = packet.size - 10

        val state: RtpStreamState
        val guessedRoc: Long
        var jumpStartRoc = 0L
        synchronized(lock) {
            state = rtpStates.getOrPut(ssrc) { RtpStreamState() }
            guessedRoc = estimateRoc(state, seq)
            if (maximumRolloverSteps > 0) jumpStartRoc = if (state.initialized) state.roc + 1 else 0L
        }

        val out = ByteArray(authLen)
        var chosenRoc = -1L
        synchronized(rtpCryptoLock) {
            val nh = nativeHandle
            if (nh != 0L) {
                chosenRoc = NativeSrtp.nativeUnprotectRtp(
                    nh, packet, packet.size, headerLen, ssrc, seq, guessedRoc, jumpStartRoc, maximumRolloverSteps, out
                )
                if (chosenRoc < 0) throw SrtpException("authentication failed")
                val index = (chosenRoc shl 16) or seq.toLong()
                synchronized(lock) {
                    if (replaySeen(state, index)) throw SrtpException("replayed packet")
                    if (!state.initialized) {
                        state.initialized = true
                        state.roc = chosenRoc; state.sL = seq
                    } else {
                        val ahead = ((seq - state.sL) shl 16) shr 16
                        if (chosenRoc > state.roc) {
                            state.roc = chosenRoc; state.sL = seq
                        } else if (chosenRoc == state.roc && ahead > 0) {
                            state.sL = seq
                        }
                    }
                    markReplay(state, index)
                }
                return out
            }
            if (guessedRoc >= 0) {
                writeRoc(rtpRocBuf, guessedRoc)
                rtpMac.update(packet, 0, authLen)
                rtpMac.update(rtpRocBuf, 0, 4)
                rtpMac.doFinal(rtpTagBuf, 0)
                if (tagEquals(packet, authLen, rtpTagBuf, 10)) chosenRoc = guessedRoc
            }
            if (chosenRoc < 0 && maximumRolloverSteps > 0) {
                for (step in 0..maximumRolloverSteps) {
                    val candidate = jumpStartRoc + step
                    if (candidate < 0 || candidate == guessedRoc) continue
                    writeRoc(rtpRocBuf, candidate)
                    rtpMac.update(packet, 0, authLen)
                    rtpMac.update(rtpRocBuf, 0, 4)
                    rtpMac.doFinal(rtpTagBuf, 0)
                    if (tagEquals(packet, authLen, rtpTagBuf, 10)) { chosenRoc = candidate; break }
                }
            }
            if (chosenRoc < 0) throw SrtpException("authentication failed")
            val index = (chosenRoc shl 16) or seq.toLong()

            synchronized(lock) {
                if (replaySeen(state, index)) throw SrtpException("replayed packet")
                // Authentication succeeded, so commit ROC state and replay window.
                if (!state.initialized) {
                    state.initialized = true
                    state.roc = chosenRoc; state.sL = seq
                } else {
                    val ahead = ((seq - state.sL) shl 16) shr 16
                    if (chosenRoc > state.roc) {
                        state.roc = chosenRoc; state.sL = seq
                    } else if (chosenRoc == state.roc && ahead > 0) {
                        state.sL = seq
                    }
                    // A packet from the previous rollover does not move the receiver's latest sequence.
                }
                markReplay(state, index)
            }

            System.arraycopy(packet, 0, out, 0, headerLen)
            val payloadLen = authLen - headerLen
            if (payloadLen > 0) {
                fillRtpIv(rtpIvBuf, rtpSalt, ssrc, index)
                rtpCipher.init(Cipher.ENCRYPT_MODE, rtpEncKeySpec, IvParameterSpec(rtpIvBuf))
                rtpCipher.doFinal(packet, headerLen, payloadLen, out, headerLen)
            }
        }
        return out
    }

    /** Encrypts and authenticates one clear RTP packet (for tests and any future upload path). */
    fun protect(packet: ByteArray, rolloverCounter: Long = 0): ByteArray {
        if (inbound) throw SrtpException("protect on an inbound session")
        val seq = ((packet[2].toInt() and 0xff) shl 8) or (packet[3].toInt() and 0xff)
        val ssrc = readU32(packet, 8)
        val headerLen = rtpHeaderLength(packet)
        val index = (rolloverCounter shl 16) or seq.toLong()
        val out = ByteArray(packet.size + 10)
        val payloadLen = packet.size - headerLen
        synchronized(rtpCryptoLock) {
            val nh = nativeHandle
            if (nh != 0L) {
                if (!NativeSrtp.nativeProtectRtp(nh, packet, packet.size, headerLen, ssrc, seq, rolloverCounter, out)) {
                    throw SrtpException("native protect failed")
                }
                return out
            }
            System.arraycopy(packet, 0, out, 0, headerLen)
            if (payloadLen > 0) {
                fillRtpIv(rtpIvBuf, rtpSalt, ssrc, index)
                rtpCipher.init(Cipher.ENCRYPT_MODE, rtpEncKeySpec, IvParameterSpec(rtpIvBuf))
                rtpCipher.doFinal(packet, headerLen, payloadLen, out, headerLen)
            }
            writeRoc(rtpRocBuf, rolloverCounter)
            rtpMac.update(out, 0, packet.size)
            rtpMac.update(rtpRocBuf, 0, 4)
            rtpMac.doFinal(rtpTagBuf, 0)
            System.arraycopy(rtpTagBuf, 0, out, packet.size, 10)
        }
        return out
    }

    /** Verifies and decrypts one SRTCP datagram. Returns clear RTCP. */
    fun unprotectRTCP(packet: ByteArray): ByteArray {
        if (!inbound) throw SrtpException("unprotectRTCP on an outbound session")
        if (packet.size < 8 + 4 + 10) throw SrtpException("invalid SRTCP packet")
        val trailerPos = packet.size - 14
        val tagPos = packet.size - 10
        val ssrc = readU32(packet, 4)
        val trailer = readU32(packet, trailerPos)
        val encrypted = (trailer and 0x8000_0000L) != 0L
        val index = trailer and 0x7fff_ffffL
        val out = ByteArray(trailerPos)
        synchronized(rtcpCryptoLock) {
            val nh = nativeHandle
            if (nh != 0L) {
                if (!NativeSrtp.nativeUnprotectRtcp(nh, packet, packet.size, ssrc, index, encrypted, out)) {
                    throw SrtpException("authentication failed")
                }
                synchronized(lock) {
                    val state = rtcpStates.getOrPut(ssrc) { RtcpState() }
                    if (!recordReplay(state, index)) throw SrtpException("replayed packet")
                }
                return out
            }
            rtcpMac.update(packet, 0, tagPos)
            rtcpMac.doFinal(rtcpTagBuf, 0)
            if (!tagEquals(packet, tagPos, rtcpTagBuf, 10)) throw SrtpException("authentication failed")
            synchronized(lock) {
                val state = rtcpStates.getOrPut(ssrc) { RtcpState() }
                if (!recordReplay(state, index)) throw SrtpException("replayed packet")
            }
            System.arraycopy(packet, 0, out, 0, 8)
            val bodyLen = trailerPos - 8
            if (bodyLen > 0) {
                if (!encrypted) {
                    System.arraycopy(packet, 8, out, 8, bodyLen)
                } else {
                    fillRtcpIv(rtcpIvBuf, index, ssrc)
                    rtcpCipher.init(Cipher.ENCRYPT_MODE, rtcpEncKeySpec, IvParameterSpec(rtcpIvBuf))
                    rtcpCipher.doFinal(packet, 8, bodyLen, out, 8)
                }
            }
        }
        return out
    }

    /** Encrypts and authenticates one clear RTCP packet. The first packet's SSRC selects the stream. */
    fun protectRTCP(packet: ByteArray): ByteArray {
        if (inbound) throw SrtpException("protectRTCP on an inbound session")
        if (packet.size < 8) throw SrtpException("invalid RTCP packet")
        val ssrc = readU32(packet, 4)
        val index: Long
        synchronized(lock) {
            val next = (outboundRtcpIndexes[ssrc] ?: 0L) + 1L
            index = next and 0x7fff_ffffL
            outboundRtcpIndexes[ssrc] = index
        }
        val bodyLen = packet.size - 8
        val out = ByteArray(packet.size + 14)
        synchronized(rtcpCryptoLock) {
            val nh = nativeHandle
            if (nh != 0L) {
                if (!NativeSrtp.nativeProtectRtcp(nh, packet, packet.size, ssrc, index, out)) {
                    throw SrtpException("native protectRTCP failed")
                }
                return out
            }
            System.arraycopy(packet, 0, out, 0, 8)
            val trailer = 0x8000_0000L or index
            val trailerPos = packet.size
            out[trailerPos] = (trailer ushr 24).toByte()
            out[trailerPos + 1] = (trailer ushr 16).toByte()
            out[trailerPos + 2] = (trailer ushr 8).toByte()
            out[trailerPos + 3] = trailer.toByte()
            if (bodyLen > 0) {
                fillRtcpIv(rtcpIvBuf, index, ssrc)
                rtcpCipher.init(Cipher.ENCRYPT_MODE, rtcpEncKeySpec, IvParameterSpec(rtcpIvBuf))
                rtcpCipher.doFinal(packet, 8, bodyLen, out, 8)
            }
            rtcpMac.update(out, 0, trailerPos + 4)
            rtcpMac.doFinal(rtcpTagBuf, 0)
            System.arraycopy(rtcpTagBuf, 0, out, trailerPos + 4, 10)
        }
        return out
    }

    companion object {
        const val RTP_OVERHEAD = 10
        const val RTCP_OVERHEAD = 14
        fun readU32(data: ByteArray, offset: Int): Long =
            ((data[offset].toLong() and 0xff) shl 24) or ((data[offset + 1].toLong() and 0xff) shl 16) or
                ((data[offset + 2].toLong() and 0xff) shl 8) or (data[offset + 3].toLong() and 0xff)
    }
}
