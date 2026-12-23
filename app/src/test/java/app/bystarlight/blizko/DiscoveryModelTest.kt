// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko

import app.bystarlight.blizko.data.DiscoveryModel
import app.bystarlight.blizko.data.DiscoveredMac
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryModelTest {
    @Test fun advertisedServicesMustResolveBeforeTheyAreListed() {
        val model = DiscoveryModel()
        assertTrue(model.serviceFound("Studio Mac"))
        assertFalse(model.serviceFound("Studio Mac"))
        assertTrue(model.snapshot().isEmpty())
        // A resolution for something no longer advertised is ignored.
        assertFalse(model.resolved("Ghost", "ghost.local", 5900))
        assertTrue(model.resolved("Studio Mac", "10.0.0.5", 5900))
        assertEquals(listOf(DiscoveredMac("Studio Mac", "10.0.0.5", 5900)), model.snapshot())
    }

    @Test fun daisyChainedServicesBecomeOneSortedListPerAddress() {
        val model = DiscoveryModel()
        listOf("studio Mac", "Build Server", "Mac 10", "Mac 2", "Mac 2 (2)").forEach { model.serviceFound(it) }
        model.resolved("studio Mac", "Studio-Mac.local.", 5900)
        model.resolved("Build Server", "build.local", 5901)
        model.resolved("Mac 10", "mac-10.local", 5900)
        model.resolved("Mac 2", "mac-2.local", 5900)
        // The same machine advertised under a second name is listed once.
        model.resolved("Mac 2 (2)", "MAC-2.LOCAL", 5900)
        val list = model.snapshot()
        assertEquals(listOf("Build Server", "Mac 2", "Mac 10", "studio Mac"), list.map { it.name })
        assertEquals(DiscoveredMac("Build Server", "build.local", 5901), list[0])
    }

    @Test fun lostServicesDisappearAndReturningOnesAreResolvedAgain() {
        val model = DiscoveryModel()
        model.serviceFound("Studio Mac")
        model.serviceFound("Build Server")
        model.resolved("Studio Mac", "studio.local", 5900)
        model.resolved("Build Server", "build.local", 5900)
        assertTrue(model.serviceLost("Studio Mac"))
        assertFalse(model.serviceLost("Studio Mac"))
        assertEquals(listOf("Build Server"), model.snapshot().map { it.name })

        // A full set reported by a browser drops what is absent and asks for new names.
        val needsResolve = model.setAdvertised(setOf("Build Server", "Studio Mac"))
        assertEquals(listOf("Studio Mac"), needsResolve)
        assertTrue(model.isAdvertised("Studio Mac"))
        assertFalse(model.isResolved("Studio Mac"))
        assertTrue(model.isResolved("Build Server"))
        assertTrue(model.snapshot().map { it.name } == listOf("Build Server"))

        val dropped = model.setAdvertised(setOf("Studio Mac"))
        assertEquals(listOf("Studio Mac"), dropped)
        assertFalse(model.isAdvertised("Build Server"))
        assertFalse(model.isResolved("Build Server"))
        assertTrue(model.snapshot().isEmpty())
    }

    @Test fun failedResolutionsCountRetriesUntilOneSucceeds() {
        val model = DiscoveryModel()
        model.serviceFound("Studio Mac")
        assertEquals(1, model.resolveFailed("Studio Mac"))
        assertEquals(2, model.resolveFailed("Studio Mac"))
        assertEquals(2, model.attemptCount("Studio Mac"))
        assertTrue(model.resolved("Studio Mac", "studio.local", 5900))
        assertEquals(0, model.attemptCount("Studio Mac"))
        model.serviceLost("Studio Mac")
        model.serviceFound("Studio Mac")
        assertEquals(1, model.resolveFailed("Studio Mac"))
    }
}

class MediaSocketErrorTests {
    @Test fun icmpAndPathErrorsAreTransientButClosedSocketsAreNot() {
        assertTrue(app.bystarlight.blizko.session.MediaStreamReceiver.isTransientReceiveError(java.net.PortUnreachableException("ICMP Port Unreachable")))
        assertTrue(app.bystarlight.blizko.session.MediaStreamReceiver.isTransientReceiveError(java.net.SocketException("recvfrom failed: ECONNREFUSED (Connection refused)")))
        assertTrue(app.bystarlight.blizko.session.MediaStreamReceiver.isTransientReceiveError(java.net.SocketException("recvfrom failed: EHOSTUNREACH (No route to host)")))
        assertTrue(app.bystarlight.blizko.session.MediaStreamReceiver.isTransientReceiveError(java.net.SocketException("recvfrom failed: ECONNRESET (Connection reset by peer)")))
        assertFalse(app.bystarlight.blizko.session.MediaStreamReceiver.isTransientReceiveError(java.net.SocketException("Socket closed")))
        assertFalse(app.bystarlight.blizko.session.MediaStreamReceiver.isTransientReceiveError(java.net.SocketException("recvfrom failed: EBADF (Bad file number)")))
    }
}
