// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.crypto

import app.bystarlight.blizko.protocol.WireError
import app.bystarlight.blizko.protocol.WireReader
import app.bystarlight.blizko.protocol.WireWriter
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class CryptoException(message: String) : Exception(message)

object Digest {
    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)
    fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)
    fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }
    fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(key, "HmacSHA512"))
        return mac.doFinal(data)
    }
}

object AES128 {
    const val BLOCK = 16
    private fun check(key: ByteArray) { if (key.size != 16) throw CryptoException("AES-128 key of ${key.size} bytes") }

    fun encryptECB(data: ByteArray, key: ByteArray): ByteArray {
        check(key)
        if (data.size % BLOCK != 0) throw CryptoException("not block aligned: ${data.size}")
        return Cipher.getInstance("AES/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(data)
        }
    }

    fun decryptECB(data: ByteArray, key: ByteArray): ByteArray {
        check(key)
        if (data.size % BLOCK != 0) throw CryptoException("not block aligned: ${data.size}")
        return Cipher.getInstance("AES/ECB/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(data)
        }
    }

    fun ctr(key: ByteArray, counter: ByteArray, data: ByteArray): ByteArray {
        if (key.size != 16 && key.size != 32) throw CryptoException("AES-CTR key of ${key.size} bytes")
        return Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(counter))
            doFinal(data)
        }
    }
}

/** One direction of an AES-128-CBC stream whose chain carries across calls. */
class AesCbcStream(direction: Direction, key: ByteArray, iv: ByteArray) {
    enum class Direction { ENCRYPT, DECRYPT }
    private val cipher: Cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
        if (key.size != 16) throw CryptoException("AES-128 key of ${key.size} bytes")
        if (iv.size != 16) throw CryptoException("AES IV of ${iv.size} bytes")
        init(if (direction == Direction.ENCRYPT) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

    fun update(data: ByteArray): ByteArray {
        if (data.size % 16 != 0) throw CryptoException("not block aligned: ${data.size}")
        return cipher.update(data) ?: ByteArray(0)
    }
}

data class RecordKeys(val key: ByteArray, val iv: ByteArray) {
    override fun equals(other: Any?): Boolean = other is RecordKeys && key.contentEquals(other.key) && iv.contentEquals(other.iv)
    override fun hashCode(): Int = 31 * key.contentHashCode() + iv.contentHashCode()

    companion object {
        const val REKEY_LENGTH = 36
        fun unwrap(body: ByteArray, wrapKey: ByteArray): RecordKeys {
            if (body.size != REKEY_LENGTH) throw CryptoException("rekey body of ${body.size} bytes")
            val r = WireReader(body)
            r.u32() // generation
            val key = AES128.decryptECB(r.take(16), wrapKey)
            val iv = AES128.decryptECB(r.take(16), wrapKey)
            return RecordKeys(key, iv)
        }
    }
}

class RecordException(message: String) : Exception(message)

/**
 * Record format shared by both directions:
 *   u16 ciphertext_len | AES-128-CBC(u16 body_len || body || filler || SHA1(u32 seq || everything before it))
 */
class RecordSealer(keys: RecordKeys) {
    private val cipher = AesCbcStream(AesCbcStream.Direction.ENCRYPT, keys.key, keys.iv)
    private var sequence: Long = 0

    @Synchronized
    fun seal(message: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(message.size + 64)
        var offset = 0
        do {
            val length = minOf(MAX_BODY, message.size - offset)
            appendRecord(message.copyOfRange(offset, offset + length), out)
            offset += length
        } while (offset < message.size)
        return out.toByteArray()
    }

    private fun appendRecord(body: ByteArray, out: java.io.ByteArrayOutputStream) {
        val filler = (16 - (2 + body.size + 20) % 16) % 16
        val plaintext = ByteArray(2 + body.size + filler + 20)
        plaintext[0] = (body.size ushr 8).toByte()
        plaintext[1] = (body.size and 0xff).toByte()
        System.arraycopy(body, 0, plaintext, 2, body.size)
        val covered = plaintext.size - 20
        val trailerInput = ByteArray(4 + covered)
        trailerInput[0] = (sequence ushr 24).toByte(); trailerInput[1] = (sequence ushr 16).toByte()
        trailerInput[2] = (sequence ushr 8).toByte(); trailerInput[3] = sequence.toByte()
        System.arraycopy(plaintext, 0, trailerInput, 4, covered)
        val trailer = Digest.sha1(trailerInput)
        System.arraycopy(trailer, 0, plaintext, covered, 20)
        sequence = (sequence + 1) and 0xffff_ffffL
        val ciphertext = cipher.update(plaintext)
        out.write((ciphertext.size ushr 8) and 0xff)
        out.write(ciphertext.size and 0xff)
        out.write(ciphertext)
    }

    companion object {
        const val MAX_CIPHERTEXT = (0xffff / 16) * 16
        const val MAX_BODY = MAX_CIPHERTEXT - 2 - 20
        const val MIN_CIPHERTEXT = 2 + ((16 - (2 + 20) % 16) % 16) + 20
    }
}

class RecordOpener(keys: RecordKeys) {
    private val cipher = AesCbcStream(AesCbcStream.Direction.DECRYPT, keys.key, keys.iv)
    private var sequence: Long = 0

    /** Decrypts and authenticates one whole record (ciphertext only, without the length prefix). */
    fun decryptRecord(record: ByteArray): ByteArray {
        if (record.size % 16 != 0 || record.size < RecordSealer.MIN_CIPHERTEXT) {
            throw RecordException("misframed record of ${record.size} bytes")
        }
        val clear = cipher.update(record)
        val seq = sequence
        sequence = (sequence + 1) and 0xffff_ffffL
        val covered = clear.size - 20
        val bodyLength = ((clear[0].toInt() and 0xff) shl 8) or (clear[1].toInt() and 0xff)
        if (bodyLength > covered - 2) throw RecordException("record body length $bodyLength exceeds $covered")
        val trailerInput = ByteArray(4 + covered)
        trailerInput[0] = (seq ushr 24).toByte(); trailerInput[1] = (seq ushr 16).toByte()
        trailerInput[2] = (seq ushr 8).toByte(); trailerInput[3] = seq.toByte()
        System.arraycopy(clear, 0, trailerInput, 4, covered)
        val expected = Digest.sha1(trailerInput)
        var diff = 0
        for (i in 0 until 20) diff = diff or (expected[i].toInt() xor clear[covered + i].toInt())
        if (diff != 0) throw RecordException("integrity failure on record $seq")
        return clear.copyOfRange(2, 2 + bodyLength)
    }
}

/** AES-128-ECB under the record layer's key, one block per input event. */
class InputCipher(key: ByteArray) {
    private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
        if (key.size != 16) throw CryptoException("AES-128 key of ${key.size} bytes")
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    }

    @Synchronized
    fun sealBlock(block: ByteArray): ByteArray {
        require(block.size == 16)
        return cipher.doFinal(block)
    }
}

object VNCPasswordLogin {
    fun response(challenge: ByteArray, password: String): ByteArray {
        if (challenge.size != 16) throw CryptoException("VNC challenge of ${challenge.size} bytes")
        val key = ByteArray(8)
        val bytes = password.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(8, bytes.size)) {
            val b = bytes[i].toInt() and 0xff
            var reversed = 0
            for (bit in 0..7) if ((b and (1 shl bit)) != 0) reversed = reversed or (0x80 ushr bit)
            key[i] = reversed.toByte()
        }
        return Cipher.getInstance("DES/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
            doFinal(challenge)
        }
    }
}

object Credentials {
    const val FIELD_LENGTH = 64

    /** The 128-byte name/password block sealed with AES-128-ECB under [key]. */
    fun seal(username: String, password: String, key: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        val name = username.toByteArray(Charsets.UTF_8)
        val secret = password.toByteArray(Charsets.UTF_8)
        if (name.size >= FIELD_LENGTH || secret.size >= FIELD_LENGTH) throw CryptoException("credentials exceed 63 bytes")
        val block = ByteArray(128)
        random.nextBytes(block)
        System.arraycopy(name, 0, block, 0, name.size); block[name.size] = 0
        System.arraycopy(secret, 0, block, FIELD_LENGTH, secret.size); block[FIELD_LENGTH + secret.size] = 0
        return AES128.encryptECB(block, key)
    }
}

object BigNumbers {
    /** Unsigned big-endian bytes of a non-negative BigInteger, with a leading zero only when zero. */
    fun unsigned(value: java.math.BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0].toInt() == 0) bytes.copyOfRange(1, bytes.size) else bytes
    }
    fun leftPadded(data: ByteArray, length: Int): ByteArray {
        if (data.size >= length) return data.copyOfRange(data.size - length, data.size)
        val out = ByteArray(length)
        System.arraycopy(data, 0, out, length - data.size, data.size)
        return out
    }
    fun fromUnsigned(bytes: ByteArray): java.math.BigInteger = java.math.BigInteger(1, bytes)
}

object DiffieHellmanLogin {
    data class Challenge(val generator: Int, val prime: ByteArray, val serverPublicKey: ByteArray) {
        val keyLength get() = prime.size
    }
    data class Response(val message: ByteArray, val wrapKey: ByteArray)

    fun parseChallenge(r: WireReader): Challenge {
        val generator = r.u16()
        val length = r.u16()
        if (length !in 64..1024) throw WireError("Diffie-Hellman key of $length bytes")
        return Challenge(generator, r.take(length), r.take(length))
    }

    fun respond(challenge: Challenge, username: String, password: String, random: SecureRandom = SecureRandom()): Response {
        val prime = BigNumbers.fromUnsigned(challenge.prime)
        val generator = java.math.BigInteger.valueOf(challenge.generator.toLong())
        val serverPublic = BigNumbers.fromUnsigned(challenge.serverPublicKey)
        if (prime <= java.math.BigInteger.valueOf(3) || !prime.testBit(0) ||
            generator <= java.math.BigInteger.ONE || generator >= prime.subtract(java.math.BigInteger.ONE) ||
            serverPublic <= java.math.BigInteger.ONE || serverPublic >= prime.subtract(java.math.BigInteger.ONE)
        ) throw CryptoException("unusable Diffie-Hellman parameters")
        val privateBytes = ByteArray(64).also { random.nextBytes(it) }
        val privateKey = BigNumbers.fromUnsigned(privateBytes).or(java.math.BigInteger.ONE)
        val publicKey = generator.modPow(privateKey, prime)
        val shared = serverPublic.modPow(privateKey, prime)
        val wrapKey = Digest.md5(BigNumbers.leftPadded(BigNumbers.unsigned(shared), challenge.keyLength))
        val encrypted = Credentials.seal(username, password, wrapKey, random)
        val message = encrypted + BigNumbers.leftPadded(BigNumbers.unsigned(publicKey), challenge.keyLength)
        return Response(message, wrapKey)
    }
}

/**
 * Security type 36: SRP-6a over RFC 5054's 4096-bit (or wayshare's 2048-bit) group, SHA-512, with
 * the password stretched by PBKDF2-HMAC-SHA512. Port of Marionette's ARDCrypto/SRPLogin.swift.
 */
object SRPLogin {
    data class Group(val modulusHex: String, val generator: Int) {
        val modulus: java.math.BigInteger by lazy { java.math.BigInteger(modulusHex, 16) }
        val length: Int get() = modulusHex.length / 2
    }

    private val group4096 = Group(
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
            "93B4EA988D8FDDC186FFB7DC90A6C08F4DF435C934063199FFFFFFFFFFFFFFFF", 5,
    )
    private val group2048 = Group(
        "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050" +
            "A37329CBB4A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50" +
            "E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B93B8" +
            "55F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773B" +
            "CA97B43A23FB801676BD207A436C6481F1D2B9078717461A5B9D32E688F87748" +
            "544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB3786160279004E57AE6" +
            "AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DBFBB6" +
            "94B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F9E4AFF73", 2,
    )
    private val groups = listOf(group4096, group2048)
    const val OPTIONS = "mda=SHA-512,replay_detection,kdf=SALTED-SHA512-PBKDF2"

    class LoginException(message: String) : Exception(message)

    data class Challenge(
        val modulus: ByteArray, val generator: ByteArray, val salt: ByteArray,
        val serverPublicKey: ByteArray, val iterations: Long, val options: String,
    )

    data class Response(val message: ByteArray, val expectedServerProof: ByteArray, val wrapKey: ByteArray)
    sealed class Verdict {
        data class Accepted(val serverProof: ByteArray) : Verdict()
        object Refused : Verdict()
    }

    private fun pad(value: java.math.BigInteger, group: Group): ByteArray =
        BigNumbers.leftPadded(BigNumbers.unsigned(value), group.length)

    private fun utf8(text: String, w: WireWriter) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        w.u16(bytes.size).bytes(bytes)
    }

    private fun framed(fields: ByteArray): ByteArray {
        val w = WireWriter(fields.size + 8)
        w.u32(fields.size + 4).u32(fields.size).bytes(fields)
        return w.toByteArray()
    }

    fun firstMessage(username: String, repeatsType: Boolean = true): ByteArray {
        if (username.toByteArray(Charsets.UTF_8).size > 255) throw LoginException("credential too long")
        val fields = WireWriter()
        utf8(username, fields); utf8(username, fields); utf8("", fields); fields.u8(0)
        val framedFields = framed(fields.toByteArray())
        return if (repeatsType) byteArrayOf(36) + framedFields else framedFields
    }

    private fun unframeInner(outer: WireReader): WireReader {
        val inner = outer.u32().toInt()
        if (inner != outer.remaining) throw WireError("SRP buffer of $inner bytes in ${outer.remaining}")
        return outer.sub(inner)
    }

    private fun unframe(r: WireReader): WireReader {
        val length = r.u32().toInt()
        if (length < 0 || length > (1 shl 16)) throw WireError("SRP message of $length bytes")
        return unframeInner(r.sub(length))
    }

    private fun mpi(r: WireReader, maxLength: Int = 512): ByteArray {
        val count = r.u16()
        if (count > maxLength) throw WireError("SRP number of $count bytes")
        return r.take(count)
    }

    fun parseChallenge(r: WireReader): Challenge {
        val buffer = unframe(r)
        if (buffer.u8() != 0) throw WireError("SRP challenge offers to reuse a session")
        val modulus = mpi(buffer)
        val generator = mpi(buffer)
        val salt = buffer.take(buffer.u8())
        val serverPublicKey = mpi(buffer)
        val iterations = buffer.u64()
        val options = String(buffer.take(buffer.u16()), Charsets.UTF_8)
        if (iterations < 0) throw WireError("SRP iteration count out of range")
        return Challenge(modulus, generator, salt, serverPublicKey, iterations, options)
    }

    fun parseVerdict(r: WireReader): Verdict {
        val length = r.u32()
        if (length < 8) return Verdict.Refused
        if (length > 0xffff) throw WireError("SRP verdict of $length bytes")
        val outer = r.sub(length.toInt())
        val buffer = unframeInner(outer)
        val proof = buffer.take(buffer.u8())
        return Verdict.Accepted(proof)
    }

    private fun pbkdf2Sha512(password: ByteArray, salt: ByteArray, iterations: Long, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        val out = ByteArray(length)
        val blockCount = (length + 63) / 64
        var offset = 0
        for (block in 1..blockCount) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            var i = 1L
            while (i < iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                i++
            }
            val take = minOf(64, length - offset)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
        }
        return out
    }

    fun passwordKey(password: ByteArray, salt: ByteArray, iterations: Long): java.math.BigInteger {
        val stretched = pbkdf2Sha512(password, salt, iterations, 128)
        val inner = Digest.sha512(byteArrayOf(':'.code.toByte()) + stretched)
        return BigNumbers.fromUnsigned(Digest.sha512(salt + inner))
    }

    fun respond(challenge: Challenge, password: String, random: SecureRandom = SecureRandom()): Response {
        val offeredModulus = BigNumbers.fromUnsigned(challenge.modulus)
        val offeredGenerator = BigNumbers.fromUnsigned(challenge.generator)
        val group = groups.firstOrNull { it.modulus == offeredModulus && java.math.BigInteger.valueOf(it.generator.toLong()) == offeredGenerator }
            ?: throw LoginException("the server offered an SRP group other than RFC 5054's 2048- or 4096-bit one")
        val n = group.modulus
        val g = java.math.BigInteger.valueOf(group.generator.toLong())
        val offeredOptions = challenge.options.split(',').map { it.trim().lowercase() }.toSet()
        if ("mda=sha-512" !in offeredOptions || "kdf=salted-sha512-pbkdf2" !in offeredOptions)
            throw LoginException("the server offered SRP options ${challenge.options}")
        if (challenge.iterations !in 1_000L..20_000_000L)
            throw LoginException("the server asked for ${challenge.iterations} rounds of PBKDF2")
        if (challenge.salt.isEmpty()) throw LoginException("empty salt")
        val b = BigNumbers.fromUnsigned(challenge.serverPublicKey)
        if (b >= n || b.mod(n).signum() == 0) throw LoginException("degenerate server key")
        val passwordBytes = password.toByteArray(Charsets.UTF_8)
        if (passwordBytes.size > 1024) throw LoginException("credential too long")

        val x = passwordKey(passwordBytes, challenge.salt, challenge.iterations)
        val k = BigNumbers.fromUnsigned(Digest.sha512(pad(n, group) + pad(g, group)))
        val randomBytes = ByteArray(64).also { random.nextBytes(it) }
        var a = BigNumbers.fromUnsigned(randomBytes)
        if (a.signum() == 0) a = java.math.BigInteger.ONE
        val aPub = g.modPow(a, n)
        val paddedA = pad(aPub, group)
        val paddedB = pad(b, group)
        val u = BigNumbers.fromUnsigned(Digest.sha512(paddedA + paddedB))
        if (u.signum() == 0) throw LoginException("degenerate scrambling parameter")

        val kgx = k.multiply(g.modPow(x, n)).mod(n)
        val base = b.add(n).subtract(kgx).mod(n)
        val s = base.modPow(a.add(u.multiply(x)), n)
        val keyK = Digest.sha512(pad(s, group))

        val hashN = Digest.sha512(pad(n, group))
        val hashG = Digest.sha512(pad(g, group))
        val mixed = ByteArray(hashN.size) { i -> (hashN[i].toInt() xor hashG[i].toInt()).toByte() }
        val m1 = Digest.sha512(mixed + Digest.sha512(ByteArray(0)) + challenge.salt + paddedA + paddedB + keyK)
        val m2 = Digest.sha512(paddedA + m1 + keyK)

        val fields = WireWriter()
        fields.u16(paddedA.size).bytes(paddedA)
        fields.u8(m1.size).bytes(m1)
        utf8(OPTIONS, fields)
        fields.u8(0)
        return Response(framed(fields.toByteArray()), m2, Digest.sha256(keyK).copyOfRange(0, 16))
    }

    fun verify(serverProof: ByteArray, expected: ByteArray): Boolean {
        if (serverProof.size != expected.size) return false
        var diff = 0
        for (i in expected.indices) diff = diff or (serverProof[i].toInt() xor expected[i].toInt())
        return diff == 0
    }
}
