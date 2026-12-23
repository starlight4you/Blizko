// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

//go:build android

package main

import (
	"os"

	"tailscale.com/net/netmon"
)

func initAndroidEnvironment() {
	if os.Getenv("SSL_CERT_DIR") == "" {
		_ = os.Setenv(
			"SSL_CERT_DIR",
			"/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts:/data/misc/keychain/certs-added",
		)
	}
	netmon.RegisterInterfaceGetter(androidGetInterfaces)
}

func updateDefaultRouteInterface(ifName string) {
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
}
