// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import app.bystarlight.blizko.crypto.AES128
import app.bystarlight.blizko.crypto.AesCbcStream
import app.bystarlight.blizko.crypto.DiffieHellmanLogin
import app.bystarlight.blizko.crypto.Digest
import app.bystarlight.blizko.crypto.InputCipher
import app.bystarlight.blizko.crypto.RecordKeys
import app.bystarlight.blizko.crypto.RecordOpener
import app.bystarlight.blizko.crypto.RecordSealer
import app.bystarlight.blizko.crypto.SRPLogin
import app.bystarlight.blizko.crypto.SrtpSession
import app.bystarlight.blizko.crypto.VNCPasswordLogin
import app.bystarlight.blizko.protocol.EncryptedInput
import app.bystarlight.blizko.protocol.WireReader
import app.bystarlight.blizko.protocol.WireWriter
import app.bystarlight.blizko.protocol.hex
import app.bystarlight.blizko.protocol.hexBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class CryptoTests {
    private val fipsKey = hexBytes("000102030405060708090a0b0c0d0e0f")
    private val fipsPlain = hexBytes("00112233445566778899aabbccddeeff")
    private val fipsCipher = hexBytes("69c4e0d86a7b0430d8cdb78070b4c55a")

    @Test fun aesEcbKnownAnswer() {
        assertArrayEquals(fipsCipher, AES128.encryptECB(fipsPlain, fipsKey))
        assertArrayEquals(fipsPlain, AES128.decryptECB(fipsCipher, fipsKey))
    }

    @Test fun aesCbcKnownAnswerFromNist() {
        val key = hexBytes("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = hexBytes("000102030405060708090a0b0c0d0e0f")
        val plain = hexBytes("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
            "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710")
        val cipher = hexBytes("7649abac8119b246cee98e9b12e9197d5086cb9b507219ee95db113a917678b2" +
            "73bed6b8e3c1743b7116e69e222295163ff1caa1681fac09120eca307586e1a7")
        val enc = AesCbcStream(AesCbcStream.Direction.ENCRYPT, key, iv)
        assertArrayEquals(cipher, enc.update(plain))
        val dec = AesCbcStream(AesCbcStream.Direction.DECRYPT, key, iv)
        assertArrayEquals(plain, dec.update(cipher))
    }

    @Test fun digestsKnownAnswers() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Digest.md5("abc".toByteArray()).hex())
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Digest.sha1("abc".toByteArray()).hex())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Digest.sha256("abc".toByteArray()).hex())
    }

    @Test fun recordLayerRoundTripsManySizesAndChains() {
        val keys = RecordKeys(hexBytes("00112233445566778899aabbccddeeff"), hexBytes("0f0e0d0c0b0a09080706050403020100"))
        for (size in listOf(0, 1, 9, 10, 11, 26, 27, 4096, 65500, 200_000)) {
            val message = ByteArray(size) { (it * 31).toByte() }
            val sealer = RecordSealer(keys)
            val sealed = sealer.seal(message)
            val opener = RecordOpener(keys)
            val out = java.io.ByteArrayOutputStream()
            var offset = 0
            while (offset < sealed.size) {
                val len = ((sealed[offset].toInt() and 0xff) shl 8) or (sealed[offset + 1].toInt() and 0xff)
                assertEquals(0, len % 16)
                out.write(opener.decryptRecord(sealed.copyOfRange(offset + 2, offset + 2 + len)))
                offset += 2 + len
            }
            assertArrayEquals(message, out.toByteArray())
        }
    }

    @Test fun recordShapeAndTamperRejection() {
        val keys = RecordKeys(hexBytes("00112233445566778899aabbccddeeff"), hexBytes("0f0e0d0c0b0a09080706050403020100"))
        val sealed = RecordSealer(keys).seal(byteArrayOf(0x0a, 0, 0, 1))
        assertEquals(34, sealed.size)
        assertEquals(0, sealed[0].toInt() and 0xff)
        assertEquals(0x20, sealed[1].toInt() and 0xff)
        val opener = RecordOpener(keys)
        val tampered = sealed.copyOf(); tampered[10] = (tampered[10].toInt() xor 1).toByte()
        try {
            RecordOpener(keys).decryptRecord(tampered.copyOfRange(2, tampered.size))
            throw AssertionError("tampering accepted")
        } catch (_: Exception) { }
    }

    @Test fun inputCipherMatchesAesEcb() {
        val cipher = InputCipher(fipsKey)
        val block = EncryptedInput.pointerBlock(1, 1914, 140, 159_218)
        val message = EncryptedInput.message(0, cipher.sealBlock(block))
        assertArrayEquals(byteArrayOf(0x10, 0x00) + AES128.encryptECB(block, fipsKey), message)
    }

    class FixedRandom(private val value: ByteArray) : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) {
            for (i in bytes.indices) bytes[i] = value[i % value.size]
        }
    }

    private val transcriptA = hexBytes(
        "030a11181f262d343b424950575e656c737a81888f969da4abb2b9c0c7ced5dce3eaf1f8ff060d141b222930373e454c535a61686f767d848b9299a0a7aeb5bc")
    private val transcriptSalt = hexBytes("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20")
    private val transcriptB = hexBytes(
        "768da1fa71f01f8c1f533495f959d1856a728d17b733e442806413cf35aed4900517c78b2b2928b803744d3fdf8797dc" +
        "fca3041a2e85ef7fc3f295358183c7e577e264c9415e72561da18ea8160e6bd0c7c88678b78e1d9961e2c5845ff4baf3" +
        "0b2825d0a53ece12a29980a2ccfae8b63da4a0e0c05eda334d0e87ad9f4657c50bda399e0785aeb1999bcc2db3a9de6d" +
        "d55aca2bde3d7dff58f04576608b68b716a048ace74c0f0c76da3d1708aff6c7b481efb30c926ebcc0327403e2cce09c" +
        "6d323d5a37454fdef9f0c66e9e7e800a22cc179092b8c9255fe3a638f8bfa331fad5e7e58d4801e3971eaaee048d8a90" +
        "40e54da8f7cf54a833f5a8174df668a3e3815c51f48831c8e34711c544d2ff7bdfd6d1a70dfa94c4d396d9eb1c72384e" +
        "aaeada8baa8a6600e108d329d84ba681db68b4e311d5de26d4d958cd29e8ff420da822b9e542b30d89bedf3364a763d9" +
        "2a217f5de9fa61ffb8d2baf2ba0d7d2c8ebbc50046a169ec95c1bbeaa7bfc987f9eb4e4b31fb9b4314d81e65bc95ba22" +
        "bc8b875405e250065f3e9dc13dea1544c754b91e81a898e39f63b434b3e7ffb5bd5d7ae6911ed0e0a24bdc71af63f22f" +
        "0c7d5a355feddf3f06fd8a51915d8b2eaf8cacf50930a3d3c2c1a4545a91f04c1705dc540e198fdae683ef6f9fcfea3a" +
        "bcf57ba1b67281fcbf7f831c115f534d37ce72f3207c60cd822adafe1d9118ba")

    @Test fun srpMatchesIndependentTranscript() {
        val n = java.math.BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
                "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
                "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33" +
                "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
                "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864" +
                "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
                "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A92108011A723C12A787E6D7" +
                "88719A10BDBA5B2699C327186AF4E23C1A946834B6150BDA2583E9CA2AD44CE8" +
                "DBBBC2DB04DE8EF92E8EFC141FBECAA6287C59474E6BC05D99B2964FA090C3A2" +
                "233BA186515BE7ED1F612970CEE2D7AFB81BDD762170481CD0069127D5B05AA9" +
                "93B4EA988D8FDDC186FFB7DC90A6C08F4DF435C934063199FFFFFFFFFFFFFFFF", 16)
        val nBytes = n.toByteArray().let { if (it[0].toInt() == 0) it.copyOfRange(1, it.size) else it }
        val challenge = SRPLogin.Challenge(nBytes, byteArrayOf(5), transcriptSalt, transcriptB, 1000,
            "mda=SHA-512,replay_detection,conf+int=ChaCha20-Poly1305,kdf=SALTED-SHA512-PBKDF2")
        val response = SRPLogin.respond(challenge, "password", FixedRandom(transcriptA))
        assertEquals("08453b2f3a8e39828cac0a1c863acdf2341c625dae5a72e0bf33343e44297c523f0111eb3d768da8272abf9ddededd8566b21e305cb88fae7229e5835677540e",
            response.expectedServerProof.hex())
        assertEquals("1a355091882c0b273358c8902e24e11b", response.wrapKey.hex())
        val r = WireReader(response.message)
        assertEquals(response.message.size - 4L, r.u32())
        assertEquals(response.message.size - 8L, r.u32())
        assertEquals(512, r.u16())
        assertEquals(512, r.take(512).size)
        assertEquals(64, r.u8())
        assertEquals("902cd640d87fd5ea58d9c740f9ceb098a9e89bafd262b764acae711f09da1776f1f937d3a60fb5477375dcd5ba6054f8f7fb35effc2c33611cc059a08d2a01aa", r.take(64).hex())
    }

    @Test fun srpFirstMessageNamesAccountTwice() {
        val m = SRPLogin.firstMessage("dev")
        assertArrayEquals(hexBytes("24 00000011 0000000d 0003 646576 0003 646576 0000 00"), m)
    }

    @Test fun diffieHellmanAgreesBetweenSides() {
        val rand = SecureRandom()
        val prime = hexBytes("EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2314C9C256576D674DF7496EA81D3383B4813D692C6E0E0D5D8E250B98BE48E495C1D6089DAD15DC7D7B46154D6B6CE8EF4AD69B15D4982559B297BCF1885C529F566660E57EC68EDBC3C05726CC02FD4CBF4976EAA9AFD5138FE8376435B9FC61D2FC0EB06E3")
        val p = java.math.BigInteger(1, prime)
        val serverPriv = java.math.BigInteger(1, Digest.sha256("server".toByteArray()))
        val g = java.math.BigInteger.valueOf(2)
        val serverPub = g.modPow(serverPriv, p)
        val challenge = DiffieHellmanLogin.Challenge(2, prime,
            app.bystarlight.blizko.crypto.BigNumbers.leftPadded(app.bystarlight.blizko.crypto.BigNumbers.unsigned(serverPub), prime.size))
        val response = DiffieHellmanLogin.respond(challenge, "dev", "pässword", rand)
        assertEquals(128 + 128, response.message.size)
        val clientPub = java.math.BigInteger(1, response.message.copyOfRange(128, 256))
        val shared = clientPub.modPow(serverPriv, p)
        val key = Digest.md5(app.bystarlight.blizko.crypto.BigNumbers.leftPadded(app.bystarlight.blizko.crypto.BigNumbers.unsigned(shared), 128))
        assertArrayEquals(key, response.wrapKey)
        val block = AES128.decryptECB(response.message.copyOfRange(0, 128), key)
        assertEquals("dev", String(block.copyOfRange(0, 64)).substringBefore('\u0000'))
        assertEquals("pässword", String(block.copyOfRange(64, 128), Charsets.UTF_8).substringBefore('\u0000'))
    }

    @Test fun srtpProtectsRtpAndRtcpAndRejectsTampering() {
        val master = ByteArray(46) { ((0x11 * (it + 3)) and 0xff).toByte() }
        val sender = SrtpSession(false, master)
        val receiver = SrtpSession(true, master)
        val rtp = hexBytes("80 64 0001 000003e8 cafe babe") + ByteArray(40) { it.toByte() }
        val protectedRtp = sender.protect(rtp)
        assertEquals(rtp.size + 10, protectedRtp.size)
        assertArrayEquals(rtp, receiver.unprotect(protectedRtp))
        try { receiver.unprotect(protectedRtp); throw AssertionError("replay accepted") } catch (_: Exception) {}
        val tampered = protectedRtp.copyOf(); tampered[20] = (tampered[20].toInt() xor 1).toByte()
        try { SrtpSession(true, master).unprotect(tampered); throw AssertionError("tamper accepted") } catch (_: Exception) {}

        val rtcp = hexBytes("80 c9 0001 01020304")
        val protectedRtcp = sender.protectRTCP(rtcp)
        assertEquals(rtcp.size + 14, protectedRtcp.size)
        assertArrayEquals(rtcp, receiver.unprotectRTCP(protectedRtcp))
        try { receiver.unprotectRTCP(protectedRtcp); throw AssertionError("RTCP replay accepted") } catch (_: Exception) {}
    }

    @Test fun srtpHandlesRolloverAndLongJumps() {
        val master = ByteArray(46) { (it * 7 + 1).toByte() }
        val sender = SrtpSession(false, master)
        val receiver = SrtpSession(true, master)
        fun packet(seq: Int) = hexBytes("80 64") + byteArrayOf((seq ushr 8).toByte(), seq.toByte()) + hexBytes("000003e8 cafebabe") + ByteArray(20) { 1 }
        // Wrap around from 65530 through 5.
        for (i in 0 until 12) {
            val seq = (65530 + i) and 0xffff
            val roc = if (65530 + i >= 65536) 1L else 0L
            val protectedPacket = sender.protect(packet(seq), roc)
            assertArrayEquals(packet(seq), receiver.unprotect(protectedPacket))
        }
    }

    @Test fun srtpLongJumpAfterBackground() {
        val master = ByteArray(46) { (it * 3 + 5).toByte() }
        val sender = SrtpSession(false, master)
        val receiver = SrtpSession(true, master)
        fun packet(seq: Int) = hexBytes("80 64") + byteArrayOf((seq ushr 8).toByte(), seq.toByte()) + hexBytes("000003e8 cafebabe") + ByteArray(20) { 1 }
        val first = sender.protect(packet(5), 0)
        assertArrayEquals(packet(5), receiver.unprotect(first))
        // Sequence jumps forward by 0x19000, i.e. ROC 1 and sequence 0x9000.
        val jumped = sender.protect(packet(0x9001), 1)
        assertArrayEquals(packet(0x9001), receiver.unprotectAfterJump(jumped))
    }

    @Test fun vncPasswordProducesDeterministicDesResponse() {
        val a = VNCPasswordLogin.response(ByteArray(16), "password")
        val b = VNCPasswordLogin.response(ByteArray(16), "password")
        assertEquals(16, a.size)
        assertArrayEquals(a, b)
        assertFalse(a.contentEquals(VNCPasswordLogin.response(ByteArray(16), "passwore")))
    }
    @Test fun srtpMatchesIndependentPythonImplementation() {
        // Computed by the independent Python implementation in tools/fake_mac.py (RFC 3711 / RFC 6188
        // AES_CM_256_HMAC_SHA1_80, labels 0..2 for RTP and 3..5 for RTCP).
        val master = ByteArray(46) { ((0x11 * (it + 3)) and 0xff).toByte() }
        val rtp = hexBytes("80640001000003e8cafebabe") + ByteArray(40) { it.toByte() }
        val expectedRtp = hexBytes("80640001000003e8cafebabe48f8063bd7bfd88db27186345708ab9ded70e41c3a88c87a1f79f1ea5967e494f092596d0a52f6452f9beb9f9691c80b7ac9")
        val sender = SrtpSession(false, master)
        val receiver = SrtpSession(true, master)
        assertEquals(expectedRtp.hex(), sender.protect(rtp, 0).hex())
        assertArrayEquals(rtp, receiver.unprotect(expectedRtp))

        val rtcp = hexBytes("80c9000101020304")
        val expectedRtcp = hexBytes("80c90001010203048000000108481af6909efeb6f46f")
        assertEquals(expectedRtcp.hex(), sender.protectRTCP(rtcp).hex())
        assertArrayEquals(rtcp, SrtpSession(true, master).unprotectRTCP(expectedRtcp))
    }

}
