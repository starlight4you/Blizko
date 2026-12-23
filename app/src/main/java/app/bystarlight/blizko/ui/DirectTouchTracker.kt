// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Port of Marionette's RemoteDesktopInteraction/DirectTouchInterpreter.swift: forwards raw
// multi-touch fingers (up to maximumContacts) directly to a remote Mac that supports native
// touch screen HID reports (0x26).

package app.bystarlight.blizko.ui

import app.bystarlight.blizko.protocol.DigitizerReport
import app.bystarlight.blizko.protocol.TouchContact

/**
 * Tracks platform touch pointers and assigns stable contact identifiers in `0 until maximumContacts`
 * from landing to lifting. Fingers landing while all slots are taken are ignored until they lift;
 * lifted/cancelled fingers are included once in the emitted contact snapshot and then removed so
 * their slot is reused by the next finger to land.
 */
class DirectTouchTracker(var maximumContacts: Int = DigitizerReport.MAXIMUM_CONTACTS) {
    enum class SamplePhase { BEGAN, MOVED, ENDED, CANCELLED }

    data class Sample(val pointerId: Int, val phase: SamplePhase, val remoteX: Float, val remoteY: Float)

    private data class Finger(var contactId: Int, var x: Float, var y: Float, var phase: TouchContact.Phase)

    private val fingers = HashMap<Int, Finger>()

    val isIdle: Boolean get() = fingers.isEmpty()

    /**
     * Applies one platform touch event's [samples] (in remote display pixel coordinates, already
     * clamped to the display). Returns the contact snapshot to send if any tracked finger changed,
     * or null when nothing changed.
     */
    fun handle(samples: List<Sample>, videoWidth: Int, videoHeight: Int): List<TouchContact>? {
        if (videoWidth <= 0 || videoHeight <= 0 || maximumContacts <= 0) return null
        val maxX = (videoWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (videoHeight - 1).coerceAtLeast(0).toFloat()
        var changed = false
        for (sample in samples) {
            val rx = sample.remoteX.coerceIn(0f, maxX)
            val ry = sample.remoteY.coerceIn(0f, maxY)
            when (sample.phase) {
                SamplePhase.BEGAN -> {
                    if (fingers.containsKey(sample.pointerId)) continue
                    val freeSlot = firstFreeSlot() ?: continue
                    fingers[sample.pointerId] = Finger(freeSlot, rx, ry, TouchContact.Phase.TOUCHING)
                    changed = true
                }
                SamplePhase.MOVED -> {
                    val finger = fingers[sample.pointerId] ?: continue
                    finger.x = rx
                    finger.y = ry
                    finger.phase = TouchContact.Phase.TOUCHING
                    changed = true
                }
                SamplePhase.ENDED -> {
                    val finger = fingers[sample.pointerId] ?: continue
                    finger.x = rx
                    finger.y = ry
                    finger.phase = TouchContact.Phase.LIFTED
                    changed = true
                }
                SamplePhase.CANCELLED -> {
                    val finger = fingers[sample.pointerId] ?: continue
                    finger.phase = TouchContact.Phase.CANCELLED
                    changed = true
                }
            }
        }
        if (!changed) return null
        val snapshot = snapshot()
        fingers.entries.removeAll { it.value.phase != TouchContact.Phase.TOUCHING }
        return snapshot
    }

    /** Cancels all fingers currently touching, returning the cancel report or null if idle. */
    fun cancel(): List<TouchContact>? {
        if (fingers.isEmpty()) return null
        for (finger in fingers.values) finger.phase = TouchContact.Phase.CANCELLED
        val snapshot = snapshot()
        fingers.clear()
        return snapshot
    }

    private fun firstFreeSlot(): Int? {
        for (slot in 0 until maximumContacts) {
            if (fingers.values.none { it.contactId == slot }) return slot
        }
        return null
    }

    private fun snapshot(): List<TouchContact> =
        fingers.values
            .sortedBy { it.contactId }
            .map { TouchContact(it.contactId, it.x, it.y, it.phase) }
}
