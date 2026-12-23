// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.tailscale

import java.util.Locale

/** Pure routing and host-matching rules for deciding when a connection goes over Tailscale. */
object TailscaleRouting {
    fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)

    /** True for Tailscale CGNAT IPv4 (100.64.0.0/10) and ULA IPv6 (fd7a:115c:a1e0::/48). */
    fun isTailscaleIp(host: String): Boolean {
        val norm = normalizeHost(host)
        if (norm.isEmpty()) return false
        if (norm.contains(':')) {
            return norm.startsWith("fd7a:115c:a1e0:")
        }
        val parts = norm.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 100 && (octets[1] and 0xC0) == 64
    }

    /** True when [host] refers to a Tailscale IP, MagicDNS name, or known peer in the tailnet. */
    fun isTailscaleHost(host: String, magicDnsSuffix: String, peers: List<TailscalePeer>): Boolean {
        val norm = normalizeHost(host)
        if (norm.isEmpty()) return false
        if (isTailscaleIp(norm)) return true
        if (norm.endsWith(".ts.net")) return true
        val suffix = magicDnsSuffix.trim('.').lowercase(Locale.ROOT)
        if (suffix.isNotEmpty() && norm.endsWith(".$suffix")) return true
        return peers.any { matchesPeer(norm, it) }
    }

    fun matchesPeer(host: String, peer: TailscalePeer): Boolean {
        val norm = normalizeHost(host)
        if (norm.isEmpty()) return false
        if (peer.ips.any { normalizeHost(it) == norm }) return true
        val dns = normalizeHost(peer.dnsName)
        if (dns.isNotEmpty() && (norm == dns || norm == dns.substringBefore('.'))) return true
        val hn = normalizeHost(peer.hostName)
        if (hn.isNotEmpty() && norm == hn) return true
        return false
    }

    /**
     * Decides whether a session to [host] should dial via Blizko's embedded Tailscale node.
     * Computers explicitly marked [forceTailscale] always use Tailscale; otherwise Tailscale
     * addresses and MagicDNS peer names automatically route through Tailscale whenever Blizko's
     * built-in Tailscale is configured and enabled.
     */
    fun shouldUseTailscale(
        host: String,
        forceTailscale: Boolean,
        tailscaleConfiguredAndEnabled: Boolean,
        status: TailscaleStatus,
    ): Boolean {
        if (forceTailscale) return true
        if (!tailscaleConfiguredAndEnabled) return false
        return isTailscaleHost(host, status.magicDnsSuffix, status.peers)
    }

    /** Turns a device model or user-entered label into a valid RFC-1123 Tailscale hostname. */
    fun sanitizeHostname(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9-]+"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')
            .take(63)
            .trimEnd('-')
        return cleaned.ifEmpty { "blizko-android" }
    }
}
