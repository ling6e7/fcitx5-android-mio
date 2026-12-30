/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeBackoffMode
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ReconnectBackoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectBackoffTest {

    @Test
    fun exponentialBackoffCapsCleanly() {
        assertEquals(3L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 0))
        assertEquals(6L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 1))
        assertEquals(12L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 2))
        assertEquals(24L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 3))
        assertEquals(48L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 4))
        assertEquals(60L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 5))
        assertEquals(60L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.EXPONENTIAL, 3, 60, 100))
    }

    @Test
    fun fixedModeAndMaxRetries() {
        assertEquals(10L, ReconnectBackoff.nextDelaySeconds(ClipCascadeBackoffMode.FIXED, 10, 60, 5))
        assertFalse(ReconnectBackoff.shouldStopRetrying(0, 999))
        assertFalse(ReconnectBackoff.shouldStopRetrying(5, 4))
        assertTrue(ReconnectBackoff.shouldStopRetrying(5, 5))
    }
}
