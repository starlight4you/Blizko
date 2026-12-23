// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.session

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Bidirectional TCP stream used by [ArdConnection]. */
interface StreamTransport {
    val input: InputStream
    val output: OutputStream
    val remoteAddress: InetAddress
    fun close()
}

/** Connected UDP datagram leg used by [MediaStreamReceiver]. */
interface DatagramTransport {
    val isClosed: Boolean
    @Throws(IOException::class)
    fun receive(buffer: ByteArray): Int
    @Throws(IOException::class)
    fun send(data: ByteArray, length: Int)
    fun close()
}

/** Opens the control TCP connection and High Performance UDP media legs for a session. */
interface TransportFactory {
    val label: String
    @Throws(IOException::class)
    fun openTcp(host: String, port: Int, connectTimeoutMs: Int, readTimeoutMs: Int): StreamTransport
    @Throws(IOException::class)
    fun openUdp(host: InetAddress, port: Int, isVideo: Boolean): DatagramTransport
}

object DirectTransportFactory : TransportFactory {
    override val label: String = "直连"

    override fun openTcp(host: String, port: Int, connectTimeoutMs: Int, readTimeoutMs: Int): StreamTransport {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        try {
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
        return object : StreamTransport {
            override val input: InputStream = socket.getInputStream()
            override val output: OutputStream = socket.getOutputStream()
            override val remoteAddress: InetAddress = socket.inetAddress
            override fun close() {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    override fun openUdp(host: InetAddress, port: Int, isVideo: Boolean): DatagramTransport {
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            if (isVideo) try { socket.receiveBufferSize = 8 shl 20 } catch (_: Exception) {}
            socket.bind(InetSocketAddress(port))
            socket.connect(InetSocketAddress(host, port))
        } catch (e: BindException) {
            try { socket.close() } catch (_: Exception) {}
            throw MediaAddressInUseException(port, e)
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
        return object : DatagramTransport {
            private val rxPacket = DatagramPacket(ByteArray(1), 1)
            override val isClosed: Boolean get() = socket.isClosed
            override fun receive(buffer: ByteArray): Int {
                rxPacket.setData(buffer, 0, buffer.size)
                socket.receive(rxPacket)
                return rxPacket.length
            }
            override fun send(data: ByteArray, length: Int) {
                socket.send(DatagramPacket(data, length))
            }
            override fun close() {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }
}
