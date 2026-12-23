// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.app.Application
import android.content.Context
import app.bystarlight.blizko.tailscale.TailscaleManager

class BlizkoApp : Application() {
    lateinit var tailscale: TailscaleManager
        private set

    override fun onCreate() {
        super.onCreate()
        tailscale = TailscaleManager(this)
        tailscale.startIfConfigured()
    }

    companion object {
        fun tailscale(context: Context): TailscaleManager =
            (context.applicationContext as BlizkoApp).tailscale
    }
}
