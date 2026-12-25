// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.bystarlight.blizko.tailscale.TailscaleBackendState
import app.bystarlight.blizko.tailscale.TailscaleConfig
import app.bystarlight.blizko.tailscale.TailscaleNative
import app.bystarlight.blizko.tailscale.TailscaleStatus
import app.bystarlight.blizko.tailscale.TailscaleStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Verifies Keystore sealing, native tsnet bridge boot on Android, and Tailscale settings UI. */
@RunWith(AndroidJUnit4::class)
class TailscaleInstrumentedTest {
    @Test
    fun authKeySealsInAndroidKeystoreAndRoundTrips() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TailscaleStore(context)
        val previous = store.load()
        try {
            // Split so secret scanners do not flag this dummy value as a real Tailscale auth key.
            val testKey = "tskey-" + "auth-testKey12345-abcdef"
            store.save(
                TailscaleConfig(
                    enabled = true,
                    authKey = testKey,
                    hostname = "blizko-test",
                    controlUrl = "",
                )
            )
            val loaded = store.load()
            assertTrue(loaded.enabled)
            assertEquals(testKey, loaded.authKey)
            assertEquals("blizko-test", loaded.hostname)
        } finally {
            if (previous.authKey.isEmpty() && !previous.enabled) {
                store.clear()
            } else {
                store.save(previous)
            }
        }
    }

    @Test
    fun nativeTsnetLibraryLoadsStartsAndStopsCleanly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tempDir = File(context.cacheDir, "tsnet-instrumented-test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            TailscaleNative.ensureLoaded()
            val (ifacesJson, defaultIface) = BlizkoApp.tailscale(context).collectAndroidInterfaces()
            assertTrue("Expected at least one network interface JSON", ifacesJson.startsWith("["))
            TailscaleNative.setInterfaces(ifacesJson, defaultIface)
            val err = TailscaleNative.start(
                stateDir = tempDir.absolutePath,
                hostname = "blizko-test",
                authKey = "",
                controlUrl = "",
                resetState = true,
            )
            assertNull("Expected tsnet_start to succeed, got: $err", err)
            val deadline = System.nanoTime() + 5_000_000_000L
            var status = TailscaleStatus.parseJson(TailscaleNative.getStatusJson())
            while (status.state == TailscaleBackendState.STARTING && System.nanoTime() < deadline) {
                Thread.sleep(100L)
                status = TailscaleStatus.parseJson(TailscaleNative.getStatusJson())
            }
            assertTrue(
                "Unexpected backend state: ${status.state}, error=${status.error}",
                status.state != TailscaleBackendState.ERROR,
            )
            TailscaleNative.stop()
            val afterStop = TailscaleStatus.parseJson(TailscaleNative.getStatusJson())
            assertEquals(TailscaleBackendState.STOPPED, afterStop.state)
        } finally {
            runCatching { TailscaleNative.stop() }
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tailscaleActivityRendersConfigurationControls() {
        ActivityScenario.launch(TailscaleActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.findViewById<View>(R.id.statusTitle))
                assertNotNull(activity.findViewById<View>(R.id.enabledSwitch))
                assertNotNull(activity.findViewById<View>(R.id.authKeyInput))
                assertNotNull(activity.findViewById<View>(R.id.hostnameInput))
                assertNotNull(activity.findViewById<View>(R.id.saveButton))
            }
        }
    }
}
