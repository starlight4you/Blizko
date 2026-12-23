// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.bystarlight.blizko.data.DiscoveredMac
import app.bystarlight.blizko.data.NsdMacDiscovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises the real Android DNS-SD path: registers a service of the type Mac Screen Sharing
 * advertises, then checks that NsdMacDiscovery browses, resolves and lists it.
 */
@RunWith(AndroidJUnit4::class)
class NsdDiscoveryInstrumentedTest {
    @Test fun discoversAndResolvesAnAdvertisedScreenSharingService() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val serviceName = "Blizko Discovery Test"

        val registered = CountDownLatch(1)
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { registered.countDown() }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { registered.countDown() }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = serviceName
            serviceType = NsdMacDiscovery.SERVICE_TYPE
            port = 5900
        }
        nsd.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registration)
        assertTrue("service was not registered", registered.await(10, TimeUnit.SECONDS))

        val found = CountDownLatch(1)
        val result = AtomicReference<DiscoveredMac>()
        val errors = AtomicReference<String>()
        val discovery = NsdMacDiscovery(context, object : NsdMacDiscovery.Listener {
            override fun onDiscovered(macs: List<DiscoveredMac>, searching: Boolean, error: String?) {
                if (error != null) errors.set(error)
                val match = macs.firstOrNull { it.name == serviceName }
                if (match != null) {
                    result.set(match)
                    found.countDown()
                }
            }
        })
        discovery.start()
        try {
            assertTrue("did not discover the service (error: ${errors.get()})", found.await(25, TimeUnit.SECONDS))
            val mac = result.get()
            assertEquals(5900, mac.port)
            assertTrue("host should not be empty", mac.host.isNotBlank())
        } finally {
            discovery.stop()
            try { nsd.unregisterService(registration) } catch (_: Exception) {}
        }
    }
}
