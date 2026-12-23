// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.tailscale

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.bystarlight.blizko.session.ArdException
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the app-wide embedded Tailscale (tsnet) node, feeds Android network interface updates into
 * Go's netmon, and notifies UI listeners of connection state and tailnet peers.
 */
class TailscaleManager(context: Context) {
    interface Listener {
        fun onTailscaleStatus(status: TailscaleStatus)
    }

    private val appContext = context.applicationContext
    val store = TailscaleStore(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "blizko-tailscale").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val networkCallbackRegistered = AtomicBoolean(false)
    @Volatile private var currentStatus = TailscaleStatus()
    @Volatile private var started = false
    private var pollScheduled = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollScheduled = false
            if (!started) return
            refreshStatusAsync()
            val delayMs = when {
                currentStatus.state == TailscaleBackendState.STARTING -> 1_000L
                listeners.isNotEmpty() -> 4_000L
                else -> 0L
            }
            if (delayMs > 0L) {
                pollScheduled = true
                mainHandler.postDelayed(this, delayMs)
            }
        }
    }

    private val connectivityCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            pushInterfacesAsync()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            pushInterfacesAsync()
        }

        override fun onLost(network: Network) {
            pushInterfacesAsync()
        }
    }

    fun status(): TailscaleStatus = currentStatus

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onTailscaleStatus(currentStatus)
        if (started) {
            refreshStatusAsync()
            schedulePollSoon()
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** Starts the embedded Tailscale node automatically if enabled and already configured. */
    fun startIfConfigured() {
        val cfg = store.load()
        if (!cfg.enabled) return
        if (cfg.authKey.isBlank() && !store.hasPersistedNodeState()) return
        startWithConfig(cfg, resetState = false)
    }

    /** Saves the user's auth key and settings, then starts or stops the embedded node. */
    fun saveAndApply(authKey: String, hostname: String, enabled: Boolean, controlUrl: String = "") {
        val prev = store.load()
        val trimmedKey = authKey.trim()
        val cleanHost = TailscaleRouting.sanitizeHostname(hostname.ifBlank { store.defaultHostname() })
        val cleanControl = controlUrl.trim()
        val keyChanged = trimmedKey.isNotEmpty() && trimmedKey != prev.authKey
        val controlChanged = cleanControl != prev.controlUrl
        val resetState = keyChanged || controlChanged || !store.hasPersistedNodeState()
        val next = TailscaleConfig(
            enabled = enabled,
            authKey = trimmedKey,
            hostname = cleanHost,
            controlUrl = cleanControl,
        )
        store.save(next)
        if (!enabled) {
            stop()
            return
        }
        if (next.authKey.isBlank() && !store.hasPersistedNodeState()) {
            updateStatus(TailscaleStatus(state = TailscaleBackendState.ERROR, error = "请输入 Tailscale Auth Key。"))
            return
        }
        startWithConfig(next, resetState = resetState)
    }

    fun setEnabled(enabled: Boolean) {
        val cfg = store.load().copy(enabled = enabled)
        store.save(cfg)
        if (enabled && (cfg.authKey.isNotBlank() || store.hasPersistedNodeState())) {
            startWithConfig(cfg, resetState = false)
        } else {
            stop()
        }
    }

    fun stop() {
        started = false
        mainHandler.removeCallbacks(pollRunnable)
        pollScheduled = false
        executor.execute {
            try {
                TailscaleNative.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "stop failed: ${t.message}")
            }
            updateStatus(TailscaleStatus(state = TailscaleBackendState.STOPPED))
        }
    }

    fun disconnectAndClear() {
        started = false
        mainHandler.removeCallbacks(pollRunnable)
        pollScheduled = false
        store.clear()
        val dir = store.stateDir().absolutePath
        executor.execute {
            try {
                TailscaleNative.logout(dir)
            } catch (t: Throwable) {
                Log.w(TAG, "logout failed: ${t.message}")
                runCatching { store.stateDir().deleteRecursively() }
            }
            updateStatus(TailscaleStatus(state = TailscaleBackendState.STOPPED))
        }
    }

    fun refreshStatusAsync() {
        if (!started) return
        executor.execute {
            val status = pollStatusNow()
            updateStatus(status)
        }
    }

    fun logs(): String = try {
        TailscaleNative.getLogs()
    } catch (_: Throwable) {
        ""
    }

    /**
     * Blocks the calling background thread until Tailscale is running or [timeoutMs] expires.
     * Used by [TailscaleTransportFactory] before opening a TCP control connection.
     */
    @Throws(ArdException::class)
    fun waitUntilReady(timeoutMs: Long): TailscaleStatus {
        val cfg = store.load()
        if (cfg.authKey.isBlank() && !store.hasPersistedNodeState()) {
            throw ArdException("尚未配置 Tailscale Auth Key，请先在首页 Tailscale 设置中输入并保存。", ArdException.Kind.AUTHENTICATION)
        }
        if (!cfg.enabled) {
            throw ArdException("Tailscale 已关闭，请先在首页 Tailscale 设置中启用。", ArdException.Kind.AUTHENTICATION)
        }
        if (!started) {
            startWithConfig(cfg, resetState = false)
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val st = try {
                pollStatusNow().also { updateStatus(it) }
            } catch (t: Throwable) {
                throw ArdException("Tailscale 引擎不可用：${t.message ?: t.javaClass.simpleName}", ArdException.Kind.TRANSPORT, t)
            }
            if (st.isRunning) return st
            if (st.state == TailscaleBackendState.ERROR && st.error.isNotBlank()) {
                throw ArdException("Tailscale 连接失败：${st.error}", ArdException.Kind.AUTHENTICATION)
            }
            if (st.state == TailscaleBackendState.NEEDS_LOGIN && st.error.isNotBlank()) {
                throw ArdException(st.error, ArdException.Kind.AUTHENTICATION)
            }
            if (st.state == TailscaleBackendState.NEEDS_MACHINE_AUTH) {
                throw ArdException("此设备需要在 Tailscale 管理后台批准授权（Machine Auth）。", ArdException.Kind.AUTHENTICATION)
            }
            if (System.nanoTime() >= deadline) {
                val detail = st.error.ifBlank { "当前状态：${st.state.name}" }
                throw ArdException("等待 Tailscale 就绪超时（$detail）。", ArdException.Kind.TRANSPORT)
            }
            try {
                Thread.sleep(200L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ArdException("连接已取消。", ArdException.Kind.TRANSPORT, e)
            }
        }
    }

    private fun startWithConfig(config: TailscaleConfig, resetState: Boolean) {
        registerNetworkCallbackOnce()
        started = true
        updateStatus(TailscaleStatus(state = TailscaleBackendState.STARTING))
        val stateDir = store.stateDir().absolutePath
        executor.execute {
            try {
                pushInterfacesNow()
                val err = TailscaleNative.start(
                    stateDir = stateDir,
                    hostname = config.hostname.ifBlank { store.defaultHostname() },
                    authKey = config.authKey,
                    controlUrl = config.controlUrl,
                    resetState = resetState,
                )
                if (err != null) {
                    started = false
                    updateStatus(TailscaleStatus(state = TailscaleBackendState.ERROR, error = err))
                    return@execute
                }
                updateStatus(pollStatusNow())
                schedulePollSoon()
            } catch (t: Throwable) {
                started = false
                Log.e(TAG, "Tailscale start failed", t)
                updateStatus(
                    TailscaleStatus(
                        state = TailscaleBackendState.ERROR,
                        error = t.message ?: t.javaClass.simpleName,
                    )
                )
            }
        }
    }

    private fun pollStatusNow(): TailscaleStatus {
        return try {
            TailscaleStatus.parseJson(TailscaleNative.getStatusJson())
        } catch (t: Throwable) {
            TailscaleStatus(state = TailscaleBackendState.ERROR, error = t.message ?: t.javaClass.simpleName)
        }
    }

    private fun updateStatus(status: TailscaleStatus) {
        currentStatus = status
        mainHandler.post {
            for (listener in listeners) {
                listener.onTailscaleStatus(status)
            }
        }
    }

    private fun schedulePollSoon() {
        mainHandler.post {
            if (!started || pollScheduled) return@post
            pollScheduled = true
            mainHandler.postDelayed(pollRunnable, 600L)
        }
    }

    private fun registerNetworkCallbackOnce() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(connectivityCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${t.message}")
        }
    }

    private fun pushInterfacesAsync() {
        if (!started) return
        executor.execute { pushInterfacesNow() }
    }

    private fun pushInterfacesNow() {
        try {
            val (json, defaultIface) = collectAndroidInterfaces()
            TailscaleNative.setInterfaces(json, defaultIface)
        } catch (t: Throwable) {
            Log.w(TAG, "pushInterfaces failed: ${t.message}")
        }
    }

    internal fun collectAndroidInterfaces(): Pair<String, String> {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val defaultIface = try {
            cm?.getLinkProperties(cm.activeNetwork)?.interfaceName.orEmpty()
        } catch (_: Throwable) {
            ""
        }

        val byName = LinkedHashMap<String, MutableIface>()

        // 1. Collect interfaces and addresses from ConnectivityManager (works on API 30+ where netlink is blocked).
        if (cm != null) {
            try {
                @Suppress("DEPRECATION")
                val networks = buildList {
                    cm.activeNetwork?.let { add(it) }
                    for (n in cm.allNetworks) if (n !in this) add(n)
                }
                for (network in networks) {
                    val lp = cm.getLinkProperties(network) ?: continue
                    val name = lp.interfaceName ?: continue
                    if (name.isBlank()) continue
                    val entry = byName.getOrPut(name) {
                        MutableIface(
                            name = name,
                            index = byName.size + 2,
                            mtu = lp.mtu.takeIf { it > 0 } ?: 1500,
                            flags = GO_FLAG_UP or GO_FLAG_BROADCAST or GO_FLAG_MULTICAST or GO_FLAG_RUNNING,
                        )
                    }
                    if (lp.mtu > 0) entry.mtu = lp.mtu
                    for (la in lp.linkAddresses) {
                        val hostAddr = la.address?.hostAddress?.substringBefore('%') ?: continue
                        val prefix = la.prefixLength
                        entry.addrs.add("$hostAddr/$prefix")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ConnectivityManager interface scan failed: ${t.message}")
            }
        }

        // 2. Enrich or fall back with Java NetworkInterface (gives exact index, MTU, loopback/p2p flags when allowed).
        try {
            val nis = NetworkInterface.getNetworkInterfaces()
            while (nis != null && nis.hasMoreElements()) {
                val ni = nis.nextElement()
                val name = ni.name ?: continue
                var flags = 0
                if (ni.isUp) flags = flags or GO_FLAG_UP or GO_FLAG_RUNNING
                if (ni.isLoopback) flags = flags or GO_FLAG_LOOPBACK
                if (ni.isPointToPoint) flags = flags or GO_FLAG_POINT_TO_POINT
                if (ni.supportsMulticast()) flags = flags or GO_FLAG_MULTICAST
                if (!ni.isLoopback && !ni.isPointToPoint) flags = flags or GO_FLAG_BROADCAST

                val entry = byName.getOrPut(name) {
                    MutableIface(
                        name = name,
                        index = ni.index.takeIf { it > 0 } ?: (byName.size + 1),
                        mtu = ni.mtu.takeIf { it > 0 } ?: 1500,
                        flags = flags,
                    )
                }
                if (ni.index > 0) entry.index = ni.index
                if (ni.mtu > 0) entry.mtu = ni.mtu
                entry.flags = flags
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address ?: continue
                    val hostAddr = addr.hostAddress?.substringBefore('%') ?: continue
                    val prefix = ia.networkPrefixLength.toInt().let {
                        if (it > 0) it else if (addr is Inet4Address) 32 else 128
                    }
                    entry.addrs.add("$hostAddr/$prefix")
                }
            }
        } catch (_: Throwable) {
        }

        val array = JSONArray()
        for (entry in byName.values) {
            if (entry.addrs.isEmpty()) continue
            val o = JSONObject()
            o.put("name", entry.name)
            o.put("index", entry.index)
            o.put("mtu", entry.mtu)
            o.put("flags", entry.flags)
            val addrsArr = JSONArray()
            for (cidr in entry.addrs) addrsArr.put(cidr)
            o.put("addrs", addrsArr)
            array.put(o)
        }
        return array.toString() to defaultIface
    }

    private class MutableIface(
        val name: String,
        var index: Int,
        var mtu: Int,
        var flags: Int,
        val addrs: LinkedHashSet<String> = LinkedHashSet(),
    )

    companion object {
        private const val TAG = "BlizkoTailscale"
        private const val GO_FLAG_UP = 1 shl 0
        private const val GO_FLAG_BROADCAST = 1 shl 1
        private const val GO_FLAG_LOOPBACK = 1 shl 2
        private const val GO_FLAG_POINT_TO_POINT = 1 shl 3
        private const val GO_FLAG_MULTICAST = 1 shl 4
        private const val GO_FLAG_RUNNING = 1 shl 5
    }
}
