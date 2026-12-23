// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.session

import app.bystarlight.blizko.crypto.CryptoException
import app.bystarlight.blizko.crypto.DiffieHellmanLogin
import app.bystarlight.blizko.crypto.InputCipher
import app.bystarlight.blizko.crypto.RecordKeys
import app.bystarlight.blizko.crypto.RecordOpener
import app.bystarlight.blizko.crypto.RecordSealer
import app.bystarlight.blizko.crypto.SRPLogin
import app.bystarlight.blizko.crypto.VNCPasswordLogin
import app.bystarlight.blizko.protocol.Ard
import app.bystarlight.blizko.protocol.ClientMessage
import app.bystarlight.blizko.protocol.MessageBitmap
import app.bystarlight.blizko.protocol.PixelFormat
import app.bystarlight.blizko.protocol.RectangleBody
import app.bystarlight.blizko.protocol.ServerEvent
import app.bystarlight.blizko.protocol.ServerInit
import app.bystarlight.blizko.protocol.ServerMessageParser
import app.bystarlight.blizko.protocol.WireReader
import app.bystarlight.blizko.protocol.WireWriter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class ArdException(message: String, val kind: Kind = Kind.PROTOCOL, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind { AUTHENTICATION, PROTOCOL, TRANSPORT, REFUSED, NOT_MAC }
}

/** Raw byte input that decrypts the Mac's AES-CBC record layer records as they arrive. */
class RecordInputStream(private val raw: InputStream, private val opener: RecordOpener) : InputStream() {
    private var plain = ByteArray(0)
    private var offset = 0
    private var eof = false

    private fun readFully(count: Int): ByteArray? {
        val out = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val n = raw.read(out, filled, count - filled)
            if (n < 0) return if (filled == 0) null else throw EOFException("record cut short")
            filled += n
        }
        return out
    }

    private fun fill(): Boolean {
        if (eof) return false
        while (offset >= plain.size) {
            val header = readFully(2) ?: run { eof = true; return false }
            val length = ((header[0].toInt() and 0xff) shl 8) or (header[1].toInt() and 0xff)
            if (length % 16 != 0 || length < RecordSealer.MIN_CIPHERTEXT) throw ArdException("misframed record length $length")
            val record = readFully(length) ?: throw EOFException("record cut short")
            plain = try { opener.decryptRecord(record) } catch (e: Exception) {
                throw ArdException("Encrypted session failed integrity check: ${e.message}", ArdException.Kind.PROTOCOL, e)
            }
            offset = 0
        }
        return true
    }

    override fun read(): Int {
        if (!fill()) return -1
        return plain[offset++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, plain.size - offset)
        System.arraycopy(plain, offset, b, off, n)
        offset += n
        return n
    }
}

class ArdConnection(
    private val host: String,
    private val port: Int,
    private val username: String,
    private val password: String,
    private val transportFactory: TransportFactory = DirectTransportFactory,
    private val log: (String) -> Unit = {},
) {
    data class Established(
        val serverInit: ServerInit,
        val offeredSecurityTypes: List<Int>,
        val usedSecurityType: Int,
        val encrypted: Boolean,
        val inputKey: ByteArray?,
        val serverAddress: java.net.InetAddress,
    )

    @Volatile private var transport: StreamTransport? = null
    private lateinit var rawOut: OutputStream
    private lateinit var rawIn: InputStream
    private val random = SecureRandom()
    private val outbound = ArdOutboundWriter()
    private var parser: ServerMessageParser? = null
    private val closed = AtomicBoolean(false)

    var established: Established? = null; private set
    var inputCipher: InputCipher? = null; private set
    val serverParser: ServerMessageParser get() = parser ?: throw IllegalStateException("handshake has not completed")

    @Volatile private var writerFailure: Exception? = null

    private inner class ArdOutboundWriter {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val lock = Any()
        private var sealer: RecordSealer? = null
        @Volatile private var finished = false
        private val poison = ByteArray(0)

        fun start(out: OutputStream) {
            Thread({
                try {
                    while (true) {
                        val chunk = queue.take()
                        if (chunk === poison) { out.flush(); break }
                        out.write(chunk)
                        if (queue.isEmpty()) out.flush()
                    }
                } catch (_: InterruptedException) {
                } catch (e: Exception) {
                    if (!finished) { writerFailure = e; try { transport?.close() } catch (_: Exception) {} }
                }
            }, "ard-writer").apply { isDaemon = true; start() }
        }

        fun startSealing(keys: RecordKeys) {
            synchronized(lock) { sealer = RecordSealer(keys) }
        }

        fun send(message: ByteArray) {
            synchronized(lock) {
                if (finished) return
                val bytes = try { sealer?.seal(message) ?: message } catch (e: Exception) {
                    writerFailure = e; try { transport?.close() } catch (_: Exception) {}; return
                }
                queue.offer(bytes)
            }
        }

        fun finish() {
            finished = true
            queue.offer(poison)
        }
    }

    fun connect() {
        val opened = try {
            transportFactory.openTcp(host, port, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
        } catch (e: ArdException) {
            throw e
        } catch (e: Exception) {
            throw ArdException("无法连接到 $host:$port（${e.message ?: e.javaClass.simpleName}）", ArdException.Kind.TRANSPORT, e)
        }
        transport = opened
        rawIn = BufferedInputStream(opened.input, 1 shl 16)
        rawOut = BufferedOutputStream(opened.output, 1 shl 16)
        outbound.start(rawOut)
    }

    fun handshake() {
        try {
            handshakeInternal()
        } catch (e: ArdException) {
            close(); throw e
        } catch (e: SocketTimeoutException) {
            close(); throw ArdException("电脑未在规定时间内响应。", ArdException.Kind.TRANSPORT, e)
        } catch (e: Exception) {
            close(); throw ArdException("连接失败：${e.message ?: e.javaClass.simpleName}", ArdException.Kind.TRANSPORT, e)
        }
    }

    private fun readFully(count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = rawIn.read(out, offset, count - offset)
            if (n < 0) throw EOFException("connection closed")
            offset += n
        }
        return out
    }

    private fun rawReadU8(): Int = rawIn.read().let { if (it < 0) throw EOFException("connection closed") else it }
    private fun rawReadU16(): Int = (rawReadU8() shl 8) or rawReadU8()
    private fun rawReadU32(): Long = (rawReadU16().toLong() shl 16) or rawReadU16().toLong()

    private fun handshakeInternal() {
        val version = String(readFully(12), StandardCharsets.US_ASCII)
        log("server version: ${version.trim()}")
        if (version != Ard.VERSION_APPLE) {
            throw ArdException("这台电脑不是支持屏幕共享的 Mac（RFB 版本 ${version.trim().removePrefix("RFB ")}）。", ArdException.Kind.NOT_MAC)
        }
        outbound.send(Ard.VERSION_APPLE.toByteArray(StandardCharsets.US_ASCII))

        val count = rawReadU8()
        if (count == 0) {
            val length = rawReadU32().toInt().coerceIn(0, 4096)
            val reason = String(readFully(length), StandardCharsets.UTF_8)
            throw ArdException("Mac 拒绝了连接：$reason", ArdException.Kind.REFUSED)
        }
        val offered = (0 until count).map { rawReadU8() }
        log("security types offered: $offered")
        val chosen = listOf(Ard.SEC_SRP, Ard.SEC_DIFFIE_HELLMAN, Ard.SEC_VNC_PASSWORD).firstOrNull { it in offered }
            ?: throw ArdException("Mac 没有提供此应用可用的登录方式。", ArdException.Kind.PROTOCOL)

        val wrapKey: ByteArray?
        when (chosen) {
            Ard.SEC_SRP -> {
                wrapKey = loginSRP()
            }
            Ard.SEC_DIFFIE_HELLMAN -> {
                outbound.send(byteArrayOf(Ard.SEC_DIFFIE_HELLMAN.toByte()))
                wrapKey = loginDiffieHellman()
                if (rawReadU32() != 0L) throw ArdException("用户名或密码错误。", ArdException.Kind.AUTHENTICATION)
            }
            else -> {
                outbound.send(byteArrayOf(Ard.SEC_VNC_PASSWORD.toByte()))
                loginVNCPassword()
                if (rawReadU32() != 0L) throw ArdException("密码错误。", ArdException.Kind.AUTHENTICATION)
                wrapKey = null
            }
        }

        outbound.send(ClientMessage.clientInit(0x81))
        val serverInit = readServerInit()
        if (serverInit.flags == null) {
            throw ArdException("电脑未返回 Apple 扩展屏幕共享初始化信息。", ArdException.Kind.PROTOCOL)
        }
        if (serverInit.sessionSelectFollows) {
            throw ArdException("Mac 询问如何共享它的屏幕。请使用正登录在 Mac 本机上的账户。", ArdException.Kind.PROTOCOL)
        }
        val bitmap: MessageBitmap? = serverInit.acceptedMessages
        val offersRecords = bitmap?.contains(Ard.C_SET_ENCRYPTION) == true
        val isMac = Ard.SEC_DIFFIE_HELLMAN in offered || Ard.SEC_RSA in offered
        if (wrapKey != null && !offersRecords && isMac) {
            throw ArdException("Mac 表示不会加密会话，而 Mac 始终会加密。", ArdException.Kind.PROTOCOL)
        }
        val keyForRecords = if (offersRecords) wrapKey else null
        val encrypts = keyForRecords != null
        log("login type $chosen, server ${serverInit.name}, ${serverInit.framebufferWidth}x${serverInit.framebufferHeight}, " +
            "high performance=${serverInit.supportsHighPerformance}, encrypted=$encrypts")

        // The prelude goes out back to back, in clear, as Apple's viewer sends it.
        outbound.send(ClientMessage.viewerInfo())
        outbound.send(ClientMessage.setMode(1)) // control
        outbound.send(ClientMessage.autoPasteboard(true))
        if (keyForRecords != null) {
            outbound.send(ClientMessage.startEncryption())
            outbound.send(ClientMessage.enableInboundDecryption())
        }

        var keys: RecordKeys? = null
        if (keyForRecords != null) {
            keys = awaitRekey(keyForRecords, serverInit.pixelFormat)
            outbound.startSealing(keys)
            val plainIn = RecordInputStream(rawIn, RecordOpener(keys))
            parser = ServerMessageParser(plainIn).also { it.pixelFormat = PixelFormat.BGRX }
            if (bitmap?.contains(Ard.C_ENCRYPTED_INPUT) == true) {
                try { inputCipher = InputCipher(keys.key) } catch (_: CryptoException) {}
            }
        } else {
            parser = ServerMessageParser(rawIn).also { it.pixelFormat = serverInit.pixelFormat }
        }

        val remoteAddr = transport?.remoteAddress ?: throw ArdException("连接已关闭。", ArdException.Kind.TRANSPORT)
        established = Established(
            serverInit, offered, chosen, keys != null,
            if (keys != null && bitmap?.contains(Ard.C_ENCRYPTED_INPUT) == true) keys.key else null,
            remoteAddr,
        )
    }

    private fun readServerInit(): ServerInit {
        val fixed = readFully(2 + 2 + 16 + 4)
        val r = WireReader(fixed)
        val width = r.u16(); val height = r.u16()
        val format = PixelFormat.parse(r)
        val nameLength = r.u32().toInt()
        if (nameLength < 0 || nameLength > 4096) throw ArdException("ServerInit name of $nameLength bytes")
        val field = readFully(nameLength)
        var flags: Long? = null
        var bitmap: MessageBitmap? = null
        var nameBytes = field
        if (nameLength >= 22) {
            val probe = WireReader(field)
            if (probe.u16() == 0) {
                flags = probe.u32()
                bitmap = MessageBitmap(probe.take(16))
                nameBytes = probe.rest()
            }
        }
        return ServerInit(width, height, format, String(nameBytes, StandardCharsets.UTF_8), flags, bitmap)
    }

    private fun loginSRP(): ByteArray {
        val first = try { SRPLogin.firstMessage(username) } catch (e: Exception) {
            throw ArdException("用户名太长。", ArdException.Kind.AUTHENTICATION)
        }
        outbound.send(first)
        val length = rawReadU32()
        if (length < 8 || length > 0xffff) throw ArdException("SRP challenge of $length bytes", ArdException.Kind.PROTOCOL)
        val body = readFully(length.toInt())
        val framed = WireWriter(4 + body.size).u32(length).bytes(body).toByteArray()
        val challenge = try {
            SRPLogin.parseChallenge(WireReader(framed))
        } catch (e: Exception) {
            throw ArdException("Unreadable SRP challenge: ${e.message}", ArdException.Kind.PROTOCOL, e)
        }
        val response = try {
            SRPLogin.respond(challenge, password, random)
        } catch (e: Exception) {
            throw ArdException("Login failed: ${e.message}", ArdException.Kind.PROTOCOL, e)
        }
        outbound.send(response.message)
        val verdictLength = rawReadU32()
        if (verdictLength < 8) throw ArdException("用户名或密码错误。", ArdException.Kind.AUTHENTICATION)
        if (verdictLength > 0xffff) throw ArdException("SRP verdict of $verdictLength bytes", ArdException.Kind.PROTOCOL)
        val outerBytes = readFully(verdictLength.toInt())
        val outer = WireReader(outerBytes)
        val innerLen = outer.u32().toInt()
        if (innerLen != outer.remaining) throw ArdException("Malformed SRP verdict", ArdException.Kind.PROTOCOL)
        val inner = outer.sub(innerLen)
        val proof = inner.take(inner.u8())
        if (!SRPLogin.verify(proof, response.expectedServerProof)) {
            throw ArdException("电脑无法证明它知道此账户的密码。", ArdException.Kind.AUTHENTICATION)
        }
        if (rawReadU32() != 0L) throw ArdException("用户名或密码错误。", ArdException.Kind.AUTHENTICATION)
        return response.wrapKey
    }

    private fun loginDiffieHellman(): ByteArray {
        val generator = rawReadU16()
        val keyLength = rawReadU16()
        if (keyLength !in 64..1024) throw ArdException("Diffie-Hellman key of $keyLength bytes", ArdException.Kind.PROTOCOL)
        val prime = readFully(keyLength)
        val serverPublic = readFully(keyLength)
        val response = try {
            DiffieHellmanLogin.respond(DiffieHellmanLogin.Challenge(generator, prime, serverPublic), username, password, random)
        } catch (e: Exception) {
            throw ArdException("Login failed: ${e.message}", ArdException.Kind.PROTOCOL, e)
        }
        outbound.send(response.message)
        return response.wrapKey
    }

    private fun loginVNCPassword() {
        val challenge = readFully(16)
        try {
            outbound.send(VNCPasswordLogin.response(challenge, password))
        } catch (e: Exception) {
            throw ArdException("VNC login failed: ${e.message}", ArdException.Kind.PROTOCOL, e)
        }
    }

    /** Reads clear events until the Mac's rekey rectangle, then unwraps the record layer's keys. */
    private fun awaitRekey(wrapKey: ByteArray, pixelFormat: PixelFormat): RecordKeys {
        val clearParser = ServerMessageParser(rawIn).also { it.pixelFormat = pixelFormat }
        while (true) {
            when (val event = clearParser.next()) {
                is ServerEvent.RectangleEvent -> {
                    val body = event.rectangle.body
                    if (body is RectangleBody.Rekey) {
                        return try { RecordKeys.unwrap(body.body, wrapKey) } catch (e: Exception) {
                            throw ArdException("Could not unwrap the session's record keys: ${e.message}", ArdException.Kind.PROTOCOL, e)
                        }
                    }
                    throw ArdException("Rectangle ${event.rectangle.header.encoding} arrived before the record layer.", ArdException.Kind.PROTOCOL)
                }
                is ServerEvent.UpdateBegan -> if (event.rectangleCount > 1) {
                    throw ArdException("The rekey update carries ${event.rectangleCount} rectangles.", ArdException.Kind.PROTOCOL)
                }
                is ServerEvent.Bell, is ServerEvent.Status, ServerEvent.UpdateEnded, is ServerEvent.Notice -> continue
                else -> throw ArdException("Unexpected message before the record layer.", ArdException.Kind.PROTOCOL)
            }
        }
    }

    /** Queues a complete message. Thread-safe; sealing and enqueueing happen under one lock. */
    fun send(message: ByteArray) { outbound.send(message) }

    fun setPixelFormat(format: PixelFormat) {
        serverParser.pixelFormat = format
        send(ClientMessage.setPixelFormat(format))
    }

    /** Reads the next server event. Blocks on the reader thread. */
    fun nextEvent(): ServerEvent? {
        writerFailure?.let { throw ArdException("连接中断：${it.message}", ArdException.Kind.TRANSPORT, it) }
        val event = serverParser.next()
        if (event is ServerEvent.RectangleEvent && event.rectangle.body is RectangleBody.Rekey) {
            throw ArdException("服务器在会话中途更换了密钥。", ArdException.Kind.PROTOCOL)
        }
        return event
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        outbound.finish()
        try { transport?.close() } catch (_: Exception) {}
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 25_000
        const val READ_TIMEOUT_MS = 30_000
    }
}
