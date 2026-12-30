/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.QuietHoursSchedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietHoursScheduleTest {

    @Test
    fun overnightWindowChecksBoundaries() {
        val start = 23 * 60
        val end = 7 * 60
        assertFalse(QuietHoursSchedule.isInQuietWindow(true, start, end, 22 * 60 + 59))
        assertTrue(QuietHoursSchedule.isInQuietWindow(true, start, end, 23 * 60))
        assertTrue(QuietHoursSchedule.isInQuietWindow(true, start, end, 0))
        assertTrue(QuietHoursSchedule.isInQuietWindow(true, start, end, 6 * 60 + 59))
        assertFalse(QuietHoursSchedule.isInQuietWindow(true, start, end, 7 * 60))
    }

    @Test
    fun equalStartAndEndDisablesQuietWindow() {
        assertFalse(QuietHoursSchedule.isInQuietWindow(true, 600, 600, 600))
        assertEquals(Long.MAX_VALUE, QuietHoursSchedule.millisUntilNextBoundary(true, 600, 600, 600))
    }

    @Test
    fun nextBoundaryDelayAndFormatting() {
        assertEquals("07:05", QuietHoursSchedule.formatMinutes(7 * 60 + 5))
        assertEquals(
            60 * 60_000L,
            QuietHoursSchedule.millisUntilNextBoundary(true, 23 * 60, 7 * 60, 22 * 60, 0)
        )
        assertEquals(
            8 * 60 * 60_000L - 30_000L,
            QuietHoursSchedule.millisUntilNextBoundary(true, 23 * 60, 7 * 60, 23 * 60, 30)
        )
    }
}
