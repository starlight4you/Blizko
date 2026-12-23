// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import app.bystarlight.blizko.tailscale.TailscaleBackendState
import app.bystarlight.blizko.tailscale.TailscalePeer
import app.bystarlight.blizko.tailscale.TailscaleRouting
import app.bystarlight.blizko.tailscale.TailscaleStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleTests {
    @Test
    fun tailscaleIpRangesAreRecognizedAccurately() {
        assertTrue(TailscaleRouting.isTailscaleIp("100.64.0.1"))
        assertTrue(TailscaleRouting.isTailscaleIp("100.100.100.100"))
        assertTrue(TailscaleRouting.isTailscaleIp("100.127.255.254"))
        assertTrue(TailscaleRouting.isTailscaleIp("fd7a:115c:a1e0::1234"))
        assertTrue(TailscaleRouting.isTailscaleIp("[FD7A:115C:A1E0::1]"))

        assertFalse(TailscaleRouting.isTailscaleIp("100.63.255.255"))
        assertFalse(TailscaleRouting.isTailscaleIp("100.128.0.1"))
        assertFalse(TailscaleRouting.isTailscaleIp("192.168.1.10"))
        assertFalse(TailscaleRouting.isTailscaleIp("10.0.0.1"))
        assertFalse(TailscaleRouting.isTailscaleIp("fe80::1"))
        assertFalse(TailscaleRouting.isTailscaleIp("macbook.local"))
    }

    @Test
    fun routingDecidesBetweenDirectAndTailscale() {
        val macPeer = TailscalePeer(
            id = "node-1",
            hostName = "studio-mac",
            dnsName = "studio-mac.tail1234.ts.net",
            os = "macOS",
            ips = listOf("100.80.1.2", "fd7a:115c:a1e0::2"),
            online = true,
        )
        val status = TailscaleStatus(
            state = TailscaleBackendState.RUNNING,
            selfIp4 = "100.80.1.9",
            magicDnsSuffix = "tail1234.ts.net",
            peers = listOf(macPeer),
        )

        // Automatically routes Tailscale IPs, MagicDNS domains, and peer short names when enabled.
        assertTrue(TailscaleRouting.shouldUseTailscale("100.80.1.2", false, true, status))
        assertTrue(TailscaleRouting.shouldUseTailscale("studio-mac.tail1234.ts.net", false, true, status))
        assertTrue(TailscaleRouting.shouldUseTailscale("studio-mac", false, true, status))
        assertTrue(TailscaleRouting.shouldUseTailscale("other.ts.net", false, true, status))

        // Keeps LAN addresses direct unless the computer explicitly opts into Tailscale.
        assertFalse(TailscaleRouting.shouldUseTailscale("192.168.1.20", false, true, status))
        assertFalse(TailscaleRouting.shouldUseTailscale("my-mac.local", false, true, status))
        assertTrue(TailscaleRouting.shouldUseTailscale("192.168.1.20", true, true, status))

        // When built-in Tailscale is disabled, non-forced hosts stay direct (allows external VPN apps).
        assertFalse(TailscaleRouting.shouldUseTailscale("100.80.1.2", false, false, status))
        assertTrue(TailscaleRouting.shouldUseTailscale("100.80.1.2", true, false, status))
    }

    @Test
    fun hostnameIsSanitizedToValidDnsLabel() {
        assertEquals("blizko-pixel-9-pro", TailscaleRouting.sanitizeHostname("Blizko Pixel 9 Pro!"))
        assertEquals("blizko-android", TailscaleRouting.sanitizeHostname("   ___   "))
        assertEquals(63, TailscaleRouting.sanitizeHostname("a".repeat(80)).length)
    }

    @Test
    fun statusJsonParsesSelfAndOnlineMacPeers() {
        val raw = """
            {
              "state": "Running",
              "error": "",
              "selfIp4": "100.77.0.5",
              "selfIp6": "fd7a:115c:a1e0::5",
              "selfHostName": "blizko-tablet",
              "selfDnsName": "blizko-tablet.tailabcd.ts.net.",
              "tailnetName": "example.com",
              "magicDnsSuffix": "tailabcd.ts.net",
              "peers": [
                {
                  "id": "p1",
                  "hostName": "MacBook-Air",
                  "dnsName": "macbook-air.tailabcd.ts.net.",
                  "os": "macOS",
                  "ips": ["fd7a:115c:a1e0::10", "100.77.0.10"],
                  "online": true
                },
                {
                  "id": "p2",
                  "hostName": "Mac-Mini",
                  "dnsName": "mac-mini.tailabcd.ts.net.",
                  "os": "macOS",
                  "ips": ["100.77.0.11"],
                  "online": false
                },
                {
                  "id": "p3",
                  "hostName": "linux-box",
                  "dnsName": "linux-box.tailabcd.ts.net.",
                  "os": "linux",
                  "ips": ["100.77.0.12"],
                  "online": true
                }
              ]
            }
        """.trimIndent()

        val status = TailscaleStatus.parseJson(raw)
        assertTrue(status.isRunning)
        assertEquals("100.77.0.5", status.selfIp)
        assertEquals("blizko-tablet.tailabcd.ts.net", status.selfDnsName)
        assertEquals(2, status.macPeers.size)
        assertEquals(1, status.onlineMacPeers.size)
        assertEquals("100.77.0.10", status.onlineMacPeers.first().preferredIp)
        assertTrue(TailscaleRouting.matchesPeer("macbook-air.tailabcd.ts.net", status.onlineMacPeers.first()))
        assertTrue(TailscaleRouting.matchesPeer("100.77.0.10", status.onlineMacPeers.first()))
    }
}
