// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Ports DigitizerReportTests.swift and DirectTouchInterpreterTests.swift from the original
// Marionette iOS/Swift packages to verify byte-for-byte wire compatibility with macOS 27.3+
// UniversalHID touch screen reports (ClientMessage 0x26).

package app.bystarlight.blizko

import app.bystarlight.blizko.protocol.ClientMessage
import app.bystarlight.blizko.protocol.DigitizerReport
import app.bystarlight.blizko.protocol.TouchContact
import app.bystarlight.blizko.protocol.WireError
import app.bystarlight.blizko.ui.DirectTouchTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DigitizerTouchTests {
    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
    private fun zeros(count: Int): String = "00".repeat(count)

    // MARK: DigitizerReport (byte-for-byte vectors from DigitizerReportTests.swift)

    @Test fun twoFingersAreTwoSlotsOfIdentifierStateAndPosition() {
        val report = DigitizerReport(
            listOf(
                DigitizerReport.Contact(identifier = 1, isTouching = true, x = DigitizerReport.Contact.scaled(0.5), y = DigitizerReport.Contact.scaled(0.25)),
                DigitizerReport.Contact(identifier = 2, isTouching = true, x = DigitizerReport.Contact.scaled(0.75), y = DigitizerReport.Contact.scaled(0.75)),
            )
        )
        val expected = "090205" + "c1ff7fff3f" + "c2ffbfffbf" + zeros(45)
        val encoded = report.toBytes()
        assertEquals(expected, encoded.hex())
        assertEquals(report, DigitizerReport.parse(encoded))
    }

    @Test fun aLiftedFingerIsNeitherTouchingNorInRange() {
        val report = DigitizerReport(listOf(DigitizerReport.Contact(identifier = 3, isTouching = false, x = 0x1234, y = 0x5678)))
        assertEquals("090105" + "0334127856" + zeros(50), report.toBytes().hex())
    }

    @Test fun aCancelledFingerSetsItsSlotsBitInTheSeventhGroup() {
        val first = DigitizerReport(listOf(DigitizerReport.Contact(identifier = 0, isTouching = false, isCancelled = true, x = 0, y = 0)))
        assertEquals("090105" + zeros(53) + "40" + "00", first.toBytes().hex())

        val third = DigitizerReport(
            listOf(
                DigitizerReport.Contact(identifier = 0, isTouching = true, x = 0, y = 0),
                DigitizerReport.Contact(identifier = 1, isTouching = true, x = 0, y = 0),
                DigitizerReport.Contact(identifier = 4, isTouching = false, isCancelled = true, x = 0, y = 0),
            )
        )
        val bytes = third.toBytes()
        assertEquals("0001", bytes.copyOfRange(bytes.size - 2, bytes.size).hex())
        assertEquals(third, DigitizerReport.parse(bytes))
    }

    @Test fun positionsScaleAcrossTheWholeRangeAndClamp() {
        assertEquals(0, DigitizerReport.Contact.scaled(0.0))
        assertEquals(65535, DigitizerReport.Contact.scaled(1.0))
        assertEquals(0xfffe, DigitizerReport.Contact.scaled(0.999999))
        assertEquals(0, DigitizerReport.Contact.scaled(-3.0))
        assertEquals(65535, DigitizerReport.Contact.scaled(7.0))
        assertEquals(0, DigitizerReport.Contact.scaled(Double.NaN))
    }

    @Test fun noMoreThanFiveFingersGoIntoAReport() {
        val six = (0 until 6).map { DigitizerReport.Contact(identifier = it, isTouching = true, x = 0, y = 0) }
        val parsed = DigitizerReport.parse(DigitizerReport(six).toBytes())
        assertEquals(listOf(0, 1, 2, 3, 4), parsed.contacts.map { it.identifier })
    }

    @Test fun malformedReportsAreRefused() {
        try { DigitizerReport.parse(byteArrayOf(9, 0, 5)); throw AssertionError("accepted short report") } catch (_: WireError) {}
        val wrongId = DigitizerReport(emptyList()).toBytes().also { it[0] = 8 }
        try { DigitizerReport.parse(wrongId); throw AssertionError("accepted wrong ID") } catch (_: WireError) {}
        val tooMany = DigitizerReport(emptyList()).toBytes().also { it[1] = 6 }
        try { DigitizerReport.parse(tooMany); throw AssertionError("accepted 6 contacts") } catch (_: WireError) {}
    }

    @Test fun hidReportMessageIsLittleEndianWithDisplayAndReportLength() {
        val tap = DigitizerReport(listOf(DigitizerReport.Contact(identifier = 1, isTouching = true, x = 0x03bc, y = 0x01d1)))
        val message = ClientMessage.hidReport(1L, tap.toBytes())
        assertEquals(78, message.size)
        assertEquals("2600" + "4a00" + "0100" + zeros(8) + "01000000" + "3a00" + "090105c1bc03d101" + zeros(50), message.hex())
        assertEquals("2600" + "1100" + "0100" + zeros(8) + "01020304" + "0100" + "09", ClientMessage.hidReport(0x0403_0201L, byteArrayOf(9)).hex())
    }

    // MARK: DirectTouchTracker (ported from DirectTouchInterpreterTests.swift)

    @Test fun tapIsAFingerLandingAndLifting() {
        val tracker = DirectTouchTracker(5)
        val down = tracker.handle(listOf(DirectTouchTracker.Sample(0, DirectTouchTracker.SamplePhase.BEGAN, 200f, 100f)), 800, 600)
        assertEquals(listOf(TouchContact(0, 200f, 100f, TouchContact.Phase.TOUCHING)), down)
        assertFalse(tracker.isIdle)
        val up = tracker.handle(listOf(DirectTouchTracker.Sample(0, DirectTouchTracker.SamplePhase.ENDED, 202f, 102f)), 800, 600)
        assertEquals(listOf(TouchContact(0, 202f, 102f, TouchContact.Phase.LIFTED)), up)
        assertTrue(tracker.isIdle)
    }

    @Test fun everyFingerIsInEveryEventUntilItLiftsAndSlotIsReused() {
        val tracker = DirectTouchTracker(5)
        val e1 = tracker.handle(
            listOf(
                DirectTouchTracker.Sample(10, DirectTouchTracker.SamplePhase.BEGAN, 200f, 100f),
                DirectTouchTracker.Sample(11, DirectTouchTracker.SamplePhase.BEGAN, 400f, 200f),
            ), 800, 600
        )
        assertEquals(
            listOf(
                TouchContact(0, 200f, 100f, TouchContact.Phase.TOUCHING),
                TouchContact(1, 400f, 200f, TouchContact.Phase.TOUCHING),
            ), e1
        )
        val e2 = tracker.handle(
            listOf(
                DirectTouchTracker.Sample(10, DirectTouchTracker.SamplePhase.ENDED, 240f, 100f),
                DirectTouchTracker.Sample(11, DirectTouchTracker.SamplePhase.MOVED, 380f, 200f),
            ), 800, 600
        )
        assertEquals(
            listOf(
                TouchContact(0, 240f, 100f, TouchContact.Phase.LIFTED),
                TouchContact(1, 380f, 200f, TouchContact.Phase.TOUCHING),
            ), e2
        )
        // New finger 12 reuses slot 0 freed by finger 10.
        val e3 = tracker.handle(
            listOf(
                DirectTouchTracker.Sample(12, DirectTouchTracker.SamplePhase.BEGAN, 60f, 60f),
                DirectTouchTracker.Sample(11, DirectTouchTracker.SamplePhase.MOVED, 360f, 200f),
            ), 800, 600
        )
        assertEquals(
            listOf(
                TouchContact(0, 60f, 60f, TouchContact.Phase.TOUCHING),
                TouchContact(1, 360f, 200f, TouchContact.Phase.TOUCHING),
            ), e3
        )
    }

    @Test fun fingersBeyondMaximumAreIgnoredUntilTheyLift() {
        val tracker = DirectTouchTracker(2)
        tracker.handle(listOf(DirectTouchTracker.Sample(1, DirectTouchTracker.SamplePhase.BEGAN, 10f, 10f)), 800, 600)
        tracker.handle(listOf(DirectTouchTracker.Sample(2, DirectTouchTracker.SamplePhase.BEGAN, 20f, 20f)), 800, 600)
        assertNull(tracker.handle(listOf(DirectTouchTracker.Sample(3, DirectTouchTracker.SamplePhase.BEGAN, 30f, 30f)), 800, 600))
        assertNull(tracker.handle(listOf(DirectTouchTracker.Sample(3, DirectTouchTracker.SamplePhase.MOVED, 35f, 35f)), 800, 600))
        tracker.handle(listOf(DirectTouchTracker.Sample(1, DirectTouchTracker.SamplePhase.ENDED, 10f, 10f)), 800, 600)
        // Finger 3 landed while all slots were taken, so it stays ignored even after slot 0 frees.
        assertNull(tracker.handle(listOf(DirectTouchTracker.Sample(3, DirectTouchTracker.SamplePhase.MOVED, 36f, 36f)), 800, 600))
    }

    @Test fun positionsClampAndCancelMarksAllDownContactsCancelled() {
        val tracker = DirectTouchTracker(5)
        val clamped = tracker.handle(listOf(DirectTouchTracker.Sample(1, DirectTouchTracker.SamplePhase.BEGAN, -20f, 999f)), 800, 600)
        assertEquals(listOf(TouchContact(0, 0f, 599f, TouchContact.Phase.TOUCHING)), clamped)
        val cancelled = tracker.cancel()
        assertEquals(listOf(TouchContact(0, 0f, 599f, TouchContact.Phase.CANCELLED)), cancelled)
        assertTrue(tracker.isIdle)
        assertNull(tracker.cancel())
    }
}
