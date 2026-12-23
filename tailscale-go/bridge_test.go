// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package main

import (
	"net"
	"testing"
)

func TestParseAndroidInterfaces(t *testing.T) {
	raw := `[
		{"name":"wlan0","index":12,"mtu":1500,"flags":19,"addrs":["192.168.1.42/24","fe80::1/64"]},
		{"name":"","index":1,"mtu":1500,"flags":1,"addrs":["10.0.0.1/8"]}
	]`
	list, err := parseAndroidInterfaces(raw)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(list) != 1 {
		t.Fatalf("expected 1 interface, got %d", len(list))
	}
	iface := list[0]
	if iface.Name != "wlan0" || iface.Index != 12 || iface.MTU != 1500 {
		t.Fatalf("unexpected interface fields: %+v", iface.Interface)
	}
	if len(iface.AltAddrs) != 2 {
		t.Fatalf("expected 2 addresses, got %d", len(iface.AltAddrs))
	}
	ipNet, ok := iface.AltAddrs[0].(*net.IPNet)
	if !ok || ipNet.IP.String() != "192.168.1.42" {
		t.Fatalf("unexpected first addr: %v", iface.AltAddrs[0])
	}
}

func TestLogRingBoundsCapacity(t *testing.T) {
	var ring logRing
	for i := 0; i < maxLogLines+25; i++ {
		ring.addf("line-%d", i)
	}
	if len(ring.lines) != maxLogLines {
		t.Fatalf("expected %d lines, got %d", maxLogLines, len(ring.lines))
	}
}
