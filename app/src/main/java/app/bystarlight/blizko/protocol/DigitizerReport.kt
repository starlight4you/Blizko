// Copyright © 2026 Turing Software, LLC
// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Port of Marionette's ARDProtocol/DigitizerReport.swift: UniversalHID's 58-byte touch screen
// input report (ID 9, up to 5 fingers) carried in ClientMessage 0x26 (HIDReport) on macOS 27.3+.

package app.bystarlight.blizko.protocol

import kotlin.math.floor

/** A platform-independent multi-touch contact in remote display pixels. */
data class TouchContact(
    val id: Int,
    val x: Float,
    val y: Float,
    val phase: Phase,
) {
    enum class Phase { TOUCHING, LIFTED, CANCELLED }
}

/**
 * A touch screen's input report, as a Mac (macOS 27.3+) takes it in [ClientMessage.hidReport].
 *
 * Layout (58 bytes, all multi-byte fields little-endian):
 * - Byte 0: Report ID (9)
 * - Byte 1: Contact count (slots in use, 0..5)
 * - Byte 2: Contact count maximum (5)
 * - Bytes 3..27: Five 5-byte slots: bits 0..4 identifier (0..4), bit 5 resting, bit 6 touching,
 *   bit 7 in range; u16 LE x (0..65535); u16 LE y (0..65535)
 * - Bytes 28..39: Scroll fields (unused, zero)
 * - Bytes 40..44: Per-slot contact identity (unused, zero)
 * - Bytes 45..52: u64 remote timestamp (unused, zero)
 * - Bytes 53..57: Seven 5-bit groups (1 bit per slot); group 6 (starting at bit 454) is cancelled
 */
data class DigitizerReport(val contacts: List<Contact>) {
    data class Contact(
        val identifier: Int,
        val isTouching: Boolean,
        val isInRange: Boolean = isTouching,
        val isCancelled: Boolean = false,
        val x: Int,
        val y: Int,
    ) {
        companion object {
            /** Scales a 0..1 fraction of the display's width or height into 0..65535, rounded down. */
            fun scaled(fraction: Double): Int {
                if (!fraction.isFinite()) return 0
                val clamped = fraction.coerceIn(0.0, 1.0)
                return floor(clamped * 65535.0).toInt().coerceIn(0, 65535)
            }
        }
    }

    fun toBytes(): ByteArray {
        val bytes = ByteArray(BYTE_COUNT)
        bytes[0] = REPORT_ID.toByte()
        val count = minOf(contacts.size, MAXIMUM_CONTACTS)
        bytes[1] = count.toByte()
        bytes[2] = MAXIMUM_CONTACTS.toByte()
        for (slot in 0 until count) {
            val c = contacts[slot]
            val offset = CONTACTS_OFFSET + slot * CONTACT_LENGTH
            val flags = (c.identifier and 0x1f) or
                (if (c.isTouching) 0x40 else 0) or
                (if (c.isInRange) 0x80 else 0)
            bytes[offset] = flags.toByte()
            bytes[offset + 1] = (c.x and 0xff).toByte()
            bytes[offset + 2] = ((c.x ushr 8) and 0xff).toByte()
            bytes[offset + 3] = (c.y and 0xff).toByte()
            bytes[offset + 4] = ((c.y ushr 8) and 0xff).toByte()
            if (c.isCancelled) {
                val bit = CANCEL_BIT_OFFSET + slot
                bytes[bit / 8] = (bytes[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
            }
        }
        return bytes
    }

    companion object {
        const val REPORT_ID = 9
        const val MAXIMUM_CONTACTS = 5
        const val BYTE_COUNT = 58

        private const val CONTACTS_OFFSET = 3
        private const val CONTACT_LENGTH = 5
        private const val CANCEL_BIT_OFFSET = 53 * 8 + 6 * MAXIMUM_CONTACTS

        /** Parses a 58-byte report as a Mac would; used for tests and verification. */
        fun parse(data: ByteArray): DigitizerReport {
            if (data.size != BYTE_COUNT || (data[0].toInt() and 0xff) != REPORT_ID) {
                throw WireError("a digitizer report of ${data.size} bytes, ID ${if (data.isNotEmpty()) data[0].toInt() and 0xff else 0}")
            }
            val count = data[1].toInt() and 0xff
            if (count > MAXIMUM_CONTACTS) {
                throw WireError("a digitizer report with $count contacts")
            }
            val list = ArrayList<Contact>(count)
            for (slot in 0 until count) {
                val offset = CONTACTS_OFFSET + slot * CONTACT_LENGTH
                val b0 = data[offset].toInt() and 0xff
                val x = (data[offset + 1].toInt() and 0xff) or ((data[offset + 2].toInt() and 0xff) shl 8)
                val y = (data[offset + 3].toInt() and 0xff) or ((data[offset + 4].toInt() and 0xff) shl 8)
                val bit = CANCEL_BIT_OFFSET + slot
                val cancelled = ((data[bit / 8].toInt() ushr (bit % 8)) and 1) != 0
                list.add(
                    Contact(
                        identifier = b0 and 0x1f,
                        isTouching = (b0 and 0x40) != 0,
                        isInRange = (b0 and 0x80) != 0,
                        isCancelled = cancelled,
                        x = x,
                        y = y,
                    )
                )
            }
            return DigitizerReport(list)
        }

        /** Converts remote-pixel [TouchContact]s into display-scaled [DigitizerReport.Contact]s. */
        fun fromTouchContacts(contacts: List<TouchContact>, frameWidth: Int, frameHeight: Int): List<Contact> {
            val width = maxOf(frameWidth - 1, 1).toDouble()
            val height = maxOf(frameHeight - 1, 1).toDouble()
            val result = ArrayList<Contact>(minOf(contacts.size, MAXIMUM_CONTACTS))
            for (c in contacts) {
                if (c.id !in 0 until MAXIMUM_CONTACTS || result.size >= MAXIMUM_CONTACTS) continue
                val sx = Contact.scaled(c.x.toDouble() / width)
                val sy = Contact.scaled(c.y.toDouble() / height)
                result.add(
                    Contact(
                        identifier = c.id,
                        isTouching = c.phase == TouchContact.Phase.TOUCHING,
                        isInRange = c.phase == TouchContact.Phase.TOUCHING,
                        isCancelled = c.phase == TouchContact.Phase.CANCELLED,
                        x = sx,
                        y = sy,
                    )
                )
            }
            return result
        }
    }
}
