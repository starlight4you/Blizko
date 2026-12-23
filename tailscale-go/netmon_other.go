// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

//go:build !android

package main

func initAndroidEnvironment() {}

func updateDefaultRouteInterface(ifName string) {
	_ = ifName
}
