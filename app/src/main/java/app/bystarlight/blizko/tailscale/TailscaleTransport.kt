// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.tailscale

import app.bystarlight.blizko.session.DatagramTransport
import app.bystarlight.blizko.session.MediaAddressInUseException
import app.bystarlight.blizko.session.StreamTransport
import app.bystarlight.blizko.session.TransportFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Opens TCP streams and port-bound UDP media legs over the embedded tsnet node. */
class TailscaleTransportFactory(
    private val manager: TailscaleManager,
) : TransportFactory {
    override val label: String = "Tailscale"

    override fun openTcp(host: String, port: Int, connectTimeoutMs: Int, readTimeoutMs: Int): StreamTransport {
        manager.waitUntilReady(minOf(connectTimeoutMs.toLong(), 20_000L))
        val (handle, resolvedIp) = TailscaleNative.tcpDial(host, port, connectTimeoutMs)
        val remoteAddr = try {
            InetAddress.getByName(resolvedIp.ifBlank { host })
        } catch (e: Exception) {
            TailscaleNative.tcpClose(handle)
            throw IOException("无法解析 Tailscale 对端地址：$resolvedIp", e)
        }
        return TailscaleStreamTransport(handle, remoteAddr, readTimeoutMs)
    }

    override fun openUdp(host: InetAddress, port: Int, isVideo: Boolean): DatagramTransport {
        val ip = host.hostAddress ?: throw IOException("无效的 Tailscale 媒体地址")
        val handle = try {
            TailscaleNative.udpOpen(ip, port)
        } catch (e: IOException) {
            val msg = e.message?.lowercase(Locale.ROOT).orEmpty()
            if (msg.contains("in use") || msg.contains("already")) {
                throw MediaAddressInUseException(port, e)
            }
            throw e
        }
        return TailscaleDatagramTransport(handle)
    }
}

private class TailscaleStreamTransport(
    private val handle: Long,
    override val remoteAddress: InetAddress,
    private val readTimeoutMs: Int,
) : StreamTransport {
    private val closed = AtomicBoolean(false)

    override val input: InputStream = object : InputStream() {
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n < 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (closed.get()) return -1
            return TailscaleNative.tcpRead(handle, b, off, len, readTimeoutMs)
        }

        override fun close() {
            this@TailscaleStreamTransport.close()
        }
    }

    override val output: OutputStream = object : OutputStream() {
        private val single = ByteArray(1)

        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            if (closed.get()) throw IOException("Tailscale stream closed")
            TailscaleNative.tcpWrite(handle, b, off, len)
        }

        override fun close() {
            this@TailscaleStreamTransport.close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        TailscaleNative.tcpClose(handle)
    }
}

private class TailscaleDatagramTransport(
    private val handle: Long,
) : DatagramTransport {
    private val closed = AtomicBoolean(false)

    override val isClosed: Boolean get() = closed.get()

    override fun receive(buffer: ByteArray): Int {
        if (closed.get()) throw IOException("socket closed")
        return TailscaleNative.udpRecv(handle, buffer)
    }

    override fun send(data: ByteArray, length: Int) {
        if (closed.get()) return
        TailscaleNative.udpSend(handle, data, length)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        TailscaleNative.udpClose(handle)
    }
}
