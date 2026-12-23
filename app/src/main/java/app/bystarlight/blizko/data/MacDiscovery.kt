// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.text.Collator
import java.util.Locale

/** A Mac (or other Screen Sharing server) advertised on the local network with Bonjour. */
data class DiscoveredMac(
    val name: String,
    val host: String,
    val port: Int,
)

/**
 * Pure bookkeeping for discovery: which services are advertised, which have resolved to an
 * address, retry counts, and the de-duplicated, name-sorted list the UI shows.
 */
class DiscoveryModel {
    private val advertised = LinkedHashSet<String>()
    private val resolved = LinkedHashMap<String, DiscoveredMac>()
    private val attempts = HashMap<String, Int>()

    fun isAdvertised(name: String): Boolean = name in advertised
    fun isResolved(name: String): Boolean = name in resolved
    fun attemptCount(name: String): Int = attempts[name] ?: 0

    /** Adds one advertised service and returns true when it needs resolving. */
    fun serviceFound(name: String): Boolean {
        if (!advertised.add(name)) return false
        return name !in resolved
    }

    /** Replaces the advertised set with a full set a browser reports, dropping absent services. */
    fun setAdvertised(names: Set<String>): List<String> {
        advertised.clear()
        advertised.addAll(names)
        resolved.keys.retainAll(names)
        attempts.keys.retainAll(names)
        return names.filter { it !in resolved }
    }

    /** Records a resolved address. Returns false when the service is no longer advertised. */
    fun resolved(name: String, host: String, port: Int): Boolean {
        if (name !in advertised) return false
        resolved[name] = DiscoveredMac(name, host, port)
        attempts.remove(name)
        return true
    }

    /** Records a failed resolution and returns the attempt number (1 for the first failure). */
    fun resolveFailed(name: String): Int {
        val next = (attempts[name] ?: 0) + 1
        attempts[name] = next
        return next
    }

    fun serviceLost(name: String): Boolean {
        val had = advertised.remove(name)
        resolved.remove(name)
        attempts.remove(name)
        return had
    }

    fun clear() {
        advertised.clear()
        resolved.clear()
        attempts.clear()
    }

    /** One entry per address (host and port), sorted by name with numbers compared as numbers. */
    fun snapshot(): List<DiscoveredMac> {
        val collator = Collator.getInstance(Locale.CHINA)
        val seen = HashSet<String>()
        return resolved.values
            .sortedWith { a, b ->
                val order = naturalNameCompare(a.name, b.name)
                if (order != 0) order else collator.compare(a.name, b.name)
            }
            .filter { seen.add(normalizeHostKey(it.host) + ":" + it.port) }
    }

    private fun normalizeHostKey(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)

    /** "Mac 2" before "Mac 10", ignoring case; ties fall through to the collator. */
    private fun naturalNameCompare(a: String, b: String): Int {
        val left = a.lowercase(Locale.ROOT)
        val right = b.lowercase(Locale.ROOT)
        var i = 0
        var j = 0
        while (i < left.length && j < right.length) {
            val ca = left[i]
            val cb = right[j]
            if (ca.isDigit() && cb.isDigit()) {
                var iEnd = i
                while (iEnd < left.length && left[iEnd].isDigit()) iEnd++
                var jEnd = j
                while (jEnd < right.length && right[jEnd].isDigit()) jEnd++
                val na = left.substring(i, iEnd).trimStart('0').ifEmpty { "0" }
                val nb = right.substring(j, jEnd).trimStart('0').ifEmpty { "0" }
                val cmp = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
                if (cmp != 0) return cmp
                i = iEnd; j = jEnd
            } else {
                if (ca != cb) return ca.compareTo(cb)
                i++; j++
            }
        }
        return (left.length - i) - (right.length - j)
    }
}

/**
 * Browses the local network for Screen Sharing servers with Android's DNS-SD client
 * (`NsdManager`, service type `_rfb._tcp.`, the type a Mac's Screen Sharing advertises) and
 * resolves each to an address and port. All callbacks are delivered on the main thread.
 */
class NsdMacDiscovery(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onDiscovered(macs: List<DiscoveredMac>, searching: Boolean, error: String?)
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val manager: NsdManager? = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val model = DiscoveryModel()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val inQueueOrResolving = HashSet<String>()
    private val retryRunnables = HashMap<String, Runnable>()
    private var activeListener: NsdManager.DiscoveryListener? = null
    private var resolveInFlight = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wantRunning = false
    private var restartRunnable: Runnable? = null
    private var lastError: String? = null
    private var activeRetries = 0

    fun start() {
        wantRunning = true
        if (activeListener != null) return
        val nsd = manager
        if (nsd == null) {
            lastError = "此设备不支持本地网络搜索"
            listener.onDiscovered(emptyList(), searching = false, error = lastError)
            return
        }
        lastError = null
        model.clear()
        resolveQueue.clear()
        inQueueOrResolving.clear()
        cancelRetries()
        resolveInFlight = false
        acquireMulticastLock()
        val discoveryListener = createListener()
        activeListener = discoveryListener
        listener.onDiscovered(emptyList(), searching = true, error = null)
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            fail(e.message ?: "无法开始搜索")
        }
    }

    fun restart() {
        wantRunning = true
        stopInternal(notify = false)
        restartRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            restartRunnable = null
            if (wantRunning) start()
        }
        restartRunnable = runnable
        handler.postDelayed(runnable, 300L)
    }

    fun stop() {
        wantRunning = false
        restartRunnable?.let { handler.removeCallbacks(it) }
        restartRunnable = null
        stopInternal(notify = false)
    }

    private fun stopInternal(notify: Boolean) {
        val nsd = manager
        val discovery = activeListener
        activeListener = null
        if (nsd != null && discovery != null) {
            try { nsd.stopServiceDiscovery(discovery) } catch (_: Exception) {}
        }
        resolveQueue.clear()
        inQueueOrResolving.clear()
        cancelRetries()
        resolveInFlight = false
        model.clear()
        releaseMulticastLock()
        if (notify) listener.onDiscovered(emptyList(), searching = false, error = lastError)
    }

    private fun createListener() = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            handler.post { if (activeListener === this) activeRetries = 0 }
        }
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            handler.post { handleServiceFound(serviceInfo, this) }
        }
        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            handler.post { handleServiceLost(serviceInfo.serviceName, this) }
        }
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            handler.post {
                if (activeListener !== this) return@post
                activeListener = null
                releaseMulticastLock()
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && wantRunning && activeRetries < 4) {
                    activeRetries++
                    handler.postDelayed({ if (wantRunning && activeListener == null) start() }, 400L)
                    return@post
                }
                activeRetries = 0
                val message = "无法开始搜索内网 Mac（错误码 $errorCode）"
                lastError = message
                listener.onDiscovered(model.snapshot(), searching = false, error = message)
            }
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
    }

    private fun isCurrent(discovery: NsdManager.DiscoveryListener): Boolean = activeListener === discovery

    private fun handleServiceFound(serviceInfo: NsdServiceInfo, discovery: NsdManager.DiscoveryListener) {
        if (!isCurrent(discovery)) return
        val name = serviceInfo.serviceName ?: return
        val needsResolve = model.serviceFound(name)
        if (needsResolve) enqueueResolve(serviceInfo, name, discovery)
        publish(searching = true, error = null)
    }

    private fun handleServiceLost(name: String, discovery: NsdManager.DiscoveryListener) {
        if (!isCurrent(discovery)) return
        retryRunnables.remove(name)?.let { handler.removeCallbacks(it) }
        model.serviceLost(name)
        publish(searching = true, error = null)
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo, name: String, discovery: NsdManager.DiscoveryListener) {
        if (inQueueOrResolving.contains(name) || model.isResolved(name)) return
        inQueueOrResolving.add(name)
        resolveQueue.addLast(serviceInfo)
        pumpResolve(discovery)
    }

    private fun pumpResolve(discovery: NsdManager.DiscoveryListener) {
        if (resolveInFlight || !isCurrent(discovery)) return
        val nsd = manager ?: return
        while (resolveQueue.isNotEmpty()) {
            val next = resolveQueue.removeFirst()
            val name = next.serviceName ?: continue
            if (!model.isAdvertised(name)) {
                inQueueOrResolving.remove(name)
                continue
            }
            resolveInFlight = true
            try {
                nsd.resolveService(next, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        handler.post {
                            resolveInFlight = false
                            if (!isCurrent(discovery)) return@post
                            val serviceName = serviceInfo.serviceName ?: name
                            inQueueOrResolving.remove(serviceName)
                            val attempt = model.resolveFailed(serviceName)
                            scheduleRetry(serviceInfo, serviceName, attempt, discovery)
                            pumpResolve(discovery)
                        }
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        handler.post {
                            resolveInFlight = false
                            if (!isCurrent(discovery)) return@post
                            val serviceName = serviceInfo.serviceName ?: name
                            inQueueOrResolving.remove(serviceName)
                            val host = pickHost(serviceInfo)
                            val port = serviceInfo.port
                            if (host != null && port in 1..65535 && model.resolved(serviceName, host, port)) {
                                publish(searching = true, error = null)
                            } else {
                                val attempt = model.resolveFailed(serviceName)
                                scheduleRetry(serviceInfo, serviceName, attempt, discovery)
                            }
                            pumpResolve(discovery)
                        }
                    }
                })
            } catch (e: Exception) {
                resolveInFlight = false
                inQueueOrResolving.remove(name)
                val attempt = model.resolveFailed(name)
                scheduleRetry(next, name, attempt, discovery)
            }
            return
        }
    }

    private fun scheduleRetry(
        serviceInfo: NsdServiceInfo,
        name: String,
        attempt: Int,
        discovery: NsdManager.DiscoveryListener,
    ) {
        if (!isCurrent(discovery) || !model.isAdvertised(name)) return
        retryRunnables.remove(name)?.let { handler.removeCallbacks(it) }
        val seconds = minOf(1L shl minOf(attempt - 1, 5), 30L)
        val runnable = Runnable {
            retryRunnables.remove(name)
            if (!isCurrent(discovery) || !model.isAdvertised(name) || model.isResolved(name)) return@Runnable
            inQueueOrResolving.remove(name)
            enqueueResolve(serviceInfo, name, discovery)
        }
        retryRunnables[name] = runnable
        handler.postDelayed(runnable, seconds * 1000L)
    }

    /** The address a connection can use: IPv4 first, then a routable IPv6, then anything. */
    private fun pickHost(serviceInfo: NsdServiceInfo): String? {
        val addresses: List<java.net.InetAddress> = if (Build.VERSION.SDK_INT >= 34) {
            try { serviceInfo.hostAddresses } catch (_: Exception) { emptyList() }
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(serviceInfo.host)
        }
        val candidates = addresses.filter { it != null }
        val chosen = candidates.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
            ?: candidates.firstOrNull { it is java.net.Inet6Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?: candidates.firstOrNull { it is java.net.Inet4Address }
            ?: candidates.firstOrNull()
        return chosen?.hostAddress
    }

    private fun publish(searching: Boolean, error: String?) {
        lastError = error
        listener.onDiscovered(model.snapshot(), searching, error)
    }

    private fun fail(message: String) {
        val discovery = activeListener
        activeListener = null
        val nsd = manager
        if (discovery != null && nsd != null) {
            try { nsd.stopServiceDiscovery(discovery) } catch (_: Exception) {}
        }
        resolveQueue.clear()
        inQueueOrResolving.clear()
        cancelRetries()
        releaseMulticastLock()
        lastError = message
        listener.onDiscovered(model.snapshot(), searching = false, error = message)
    }

    private fun cancelRetries() {
        for (runnable in retryRunnables.values) handler.removeCallbacks(runnable)
        retryRunnables.clear()
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifi.createMulticastLock("blizko-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (_: Exception) {
            // Without the lock NSD still works on most devices; discovery reports if it does not.
        }
    }

    private fun releaseMulticastLock() {
        try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        multicastLock = null
    }

    companion object {
        const val SERVICE_TYPE = "_rfb._tcp."
    }
}
