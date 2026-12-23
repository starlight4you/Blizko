// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.tailscale

import java.io.IOException

/** JNI bindings to libblizko_tsnet_jni.so (Go tsnet userspace bridge). */
object TailscaleNative {
    private val loadLock = Any()
    @Volatile private var loaded = false
    @Volatile private var loadError: Throwable? = null

    fun ensureLoaded() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            loadError?.let { throw UnsatisfiedLinkError("Tailscale native library unavailable: ${it.message}") }
            try {
                System.loadLibrary("blizko_tsnet_jni")
                loaded = true
            } catch (t: Throwable) {
                loadError = t
                throw t
            }
        }
    }

    fun setInterfaces(ifacesJson: String, defaultIface: String) {
        ensureLoaded()
        nativeSetInterfaces(ifacesJson, defaultIface)
    }

    fun start(
        stateDir: String,
        hostname: String,
        authKey: String,
        controlUrl: String,
        resetState: Boolean,
    ): String? {
        ensureLoaded()
        return nativeStart(stateDir, hostname, authKey, controlUrl, resetState)
    }

    fun stop() {
        if (!loaded) return
        nativeStop()
    }

    fun logout(stateDir: String) {
        ensureLoaded()
        nativeLogout(stateDir)
    }

    fun getStatusJson(): String {
        ensureLoaded()
        return nativeGetStatusJson().orEmpty()
    }

    fun getLogs(): String {
        if (!loaded) return ""
        return nativeGetLogs().orEmpty()
    }

    @Throws(IOException::class)
    fun tcpDial(host: String, port: Int, timeoutMs: Int): Pair<Long, String> {
        ensureLoaded()
        val resolved = arrayOfNulls<String>(1)
        val handle = nativeTcpDial(host, port, timeoutMs, resolved)
        return handle to resolved[0].orEmpty()
    }

    @Throws(IOException::class)
    fun tcpRead(handle: Long, buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        return nativeTcpRead(handle, buffer, offset, length, timeoutMs)
    }

    @Throws(IOException::class)
    fun tcpWrite(handle: Long, buffer: ByteArray, offset: Int, length: Int) {
        nativeTcpWrite(handle, buffer, offset, length)
    }

    fun tcpClose(handle: Long) {
        if (!loaded) return
        nativeTcpClose(handle)
    }

    @Throws(IOException::class)
    fun udpOpen(remoteIp: String, port: Int): Long {
        ensureLoaded()
        return nativeUdpOpen(remoteIp, port)
    }

    @Throws(IOException::class)
    fun udpRecv(handle: Long, buffer: ByteArray): Int {
        return nativeUdpRecv(handle, buffer)
    }

    @Throws(IOException::class)
    fun udpSend(handle: Long, buffer: ByteArray, length: Int) {
        nativeUdpSend(handle, buffer, length)
    }

    fun udpClose(handle: Long) {
        if (!loaded) return
        nativeUdpClose(handle)
    }

    @JvmStatic private external fun nativeSetInterfaces(ifacesJson: String, defaultIface: String)
    @JvmStatic private external fun nativeStart(
        stateDir: String,
        hostname: String,
        authKey: String,
        controlUrl: String,
        resetState: Boolean,
    ): String?
    @JvmStatic private external fun nativeStop()
    @JvmStatic private external fun nativeLogout(stateDir: String)
    @JvmStatic private external fun nativeGetStatusJson(): String?
    @JvmStatic private external fun nativeGetLogs(): String?
    @JvmStatic @Throws(IOException::class)
    private external fun nativeTcpDial(host: String, port: Int, timeoutMs: Int, resolvedIpOut: Array<String?>): Long
    @JvmStatic @Throws(IOException::class)
    private external fun nativeTcpRead(handle: Long, buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int
    @JvmStatic @Throws(IOException::class)
    private external fun nativeTcpWrite(handle: Long, buffer: ByteArray, offset: Int, length: Int)
    @JvmStatic private external fun nativeTcpClose(handle: Long)
    @JvmStatic @Throws(IOException::class)
    private external fun nativeUdpOpen(remoteIp: String, port: Int): Long
    @JvmStatic @Throws(IOException::class)
    private external fun nativeUdpRecv(handle: Long, buffer: ByteArray): Int
    @JvmStatic @Throws(IOException::class)
    private external fun nativeUdpSend(handle: Long, buffer: ByteArray, length: Int)
    @JvmStatic private external fun nativeUdpClose(handle: Long)
}
