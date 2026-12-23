// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.tailscale

import org.json.JSONObject

enum class TailscaleBackendState {
    STOPPED,
    STARTING,
    RUNNING,
    NEEDS_LOGIN,
    NEEDS_MACHINE_AUTH,
    ERROR,
}

data class TailscalePeer(
    val id: String,
    val hostName: String,
    val dnsName: String,
    val os: String,
    val ips: List<String>,
    val online: Boolean,
    val active: Boolean = false,
    val relay: String = "",
    val curAddr: String = "",
) {
    val isMac: Boolean get() = os.equals("macOS", ignoreCase = true)

    val preferredIp: String
        get() = ips.firstOrNull { !it.contains(':') } ?: ips.firstOrNull().orEmpty()

    val displayName: String
        get() = hostName.ifBlank { dnsName.substringBefore('.').ifBlank { preferredIp } }
}

data class TailscaleStatus(
    val state: TailscaleBackendState = TailscaleBackendState.STOPPED,
    val error: String = "",
    val selfIp4: String = "",
    val selfIp6: String = "",
    val selfHostName: String = "",
    val selfDnsName: String = "",
    val tailnetName: String = "",
    val magicDnsSuffix: String = "",
    val health: List<String> = emptyList(),
    val peers: List<TailscalePeer> = emptyList(),
) {
    val isRunning: Boolean
        get() = state == TailscaleBackendState.RUNNING && (selfIp4.isNotBlank() || selfIp6.isNotBlank())

    val selfIp: String
        get() = selfIp4.ifBlank { selfIp6 }

    val macPeers: List<TailscalePeer>
        get() = peers.filter { it.isMac }

    val onlineMacPeers: List<TailscalePeer>
        get() = peers.filter { it.isMac && it.online }

    companion object {
        fun parseJson(raw: String): TailscaleStatus {
            if (raw.isBlank()) return TailscaleStatus()
            return try {
                val o = JSONObject(raw)
                val stateStr = o.optString("state", "Stopped")
                val state = when (stateStr) {
                    "Running" -> TailscaleBackendState.RUNNING
                    "Starting", "NoState" -> TailscaleBackendState.STARTING
                    "NeedsLogin" -> TailscaleBackendState.NEEDS_LOGIN
                    "NeedsMachineAuth" -> TailscaleBackendState.NEEDS_MACHINE_AUTH
                    "Error" -> TailscaleBackendState.ERROR
                    else -> TailscaleBackendState.STOPPED
                }
                val healthArr = o.optJSONArray("health")
                val health = ArrayList<String>()
                if (healthArr != null) {
                    for (i in 0 until healthArr.length()) {
                        val line = healthArr.optString(i, "")
                        if (line.isNotBlank()) health.add(line)
                    }
                }
                val peersArr = o.optJSONArray("peers")
                val peers = ArrayList<TailscalePeer>()
                if (peersArr != null) {
                    for (i in 0 until peersArr.length()) {
                        val p = peersArr.optJSONObject(i) ?: continue
                        val ipsArr = p.optJSONArray("ips")
                        val ips = ArrayList<String>()
                        if (ipsArr != null) {
                            for (j in 0 until ipsArr.length()) {
                                val ip = ipsArr.optString(j, "")
                                if (ip.isNotBlank()) ips.add(ip)
                            }
                        }
                        peers.add(
                            TailscalePeer(
                                id = p.optString("id", ""),
                                hostName = p.optString("hostName", ""),
                                dnsName = p.optString("dnsName", "").trimEnd('.'),
                                os = p.optString("os", ""),
                                ips = ips,
                                online = p.optBoolean("online", false),
                                active = p.optBoolean("active", false),
                                relay = p.optString("relay", ""),
                                curAddr = p.optString("curAddr", ""),
                            )
                        )
                    }
                }
                TailscaleStatus(
                    state = state,
                    error = o.optString("error", ""),
                    selfIp4 = o.optString("selfIp4", ""),
                    selfIp6 = o.optString("selfIp6", ""),
                    selfHostName = o.optString("selfHostName", ""),
                    selfDnsName = o.optString("selfDnsName", "").trimEnd('.'),
                    tailnetName = o.optString("tailnetName", ""),
                    magicDnsSuffix = o.optString("magicDnsSuffix", "").trim('.'),
                    health = health,
                    peers = peers,
                )
            } catch (_: Exception) {
                TailscaleStatus(state = TailscaleBackendState.ERROR, error = "无法解析 Tailscale 状态")
            }
        }
    }
}
