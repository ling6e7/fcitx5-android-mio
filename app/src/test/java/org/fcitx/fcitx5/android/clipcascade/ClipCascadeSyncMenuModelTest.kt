/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeConnectionState
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.ConnectionPhase
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.NavDotTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipCascadeSyncMenuModelTest {

    private val configuredAuto = ClipCascadeSettings(
        enabled = true,
        serverUrl = "https://clip.example.com",
        username = "alice",
        autoUpload = true,
        autoReceive = true
    )

    private val configuredManual = configuredAuto.copy(
        autoUpload = false,
        autoReceive = false
    )

    @Test
    fun onlineWithAutoSyncOnEnablesPushAndShowsOnlineDot() {
        val snap = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.CONNECTED,
            pausedByQuietHours = false,
            settings = configuredAuto
        )
        assertEquals(ConnectionPhase.ONLINE, snap.phase)
        assertEquals(NavDotTone.ONLINE, snap.navDotTone)
        assertTrue(snap.autoSyncEnabled)
        assertTrue(snap.canManualPush)
        assertFalse(snap.highlightReconnect)
        assertFalse(snap.isSpinningReconnect)
    }

    @Test
    fun onlineWithAutoSyncOffKeepsManualPushEnabled() {
        val snap = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.CONNECTED,
            pausedByQuietHours = false,
            settings = configuredManual
        )
        assertEquals(ConnectionPhase.ONLINE, snap.phase)
        assertEquals(NavDotTone.PAUSED, snap.navDotTone)
        assertFalse(snap.autoSyncEnabled)
        assertTrue(snap.canManualPush)
        assertFalse(snap.highlightReconnect)
    }

    @Test
    fun offlineAndAuthErrorDisablePushAndHighlightReconnect() {
        val offline = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.PAUSED,
            pausedByQuietHours = false,
            settings = configuredAuto
        )
        assertEquals(ConnectionPhase.OFFLINE, offline.phase)
        assertEquals(NavDotTone.OFFLINE, offline.navDotTone)
        assertFalse(offline.canManualPush)
        assertTrue(offline.highlightReconnect)

        val authErr = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.AUTH_ERROR,
            pausedByQuietHours = false,
            settings = configuredAuto
        )
        assertEquals(ConnectionPhase.AUTH_ERROR, authErr.phase)
        assertEquals(NavDotTone.OFFLINE, authErr.navDotTone)
        assertFalse(authErr.canManualPush)
        assertTrue(authErr.highlightReconnect)
    }

    @Test
    fun reconnectingSpinsReconnectAndDisablesPush() {
        val snap = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.RECONNECTING,
            pausedByQuietHours = false,
            settings = configuredAuto
        )
        assertEquals(ConnectionPhase.CONNECTING, snap.phase)
        assertEquals(NavDotTone.CONNECTING, snap.navDotTone)
        assertFalse(snap.canManualPush)
        assertFalse(snap.highlightReconnect)
        assertTrue(snap.isSpinningReconnect)
    }

    @Test
    fun quietHoursAndUnconfiguredMapCleanly() {
        val quiet = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.PAUSED,
            pausedByQuietHours = true,
            settings = configuredAuto
        )
        assertEquals(ConnectionPhase.QUIET_PAUSED, quiet.phase)
        assertEquals(NavDotTone.PAUSED, quiet.navDotTone)
        assertFalse(quiet.autoSyncEnabled)
        assertFalse(quiet.canManualPush)
        assertTrue(quiet.highlightReconnect)

        val unconfigured = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.CONNECTED,
            pausedByQuietHours = false,
            settings = ClipCascadeSettings(enabled = true)
        )
        assertEquals(ConnectionPhase.UNCONFIGURED, unconfigured.phase)
        assertEquals(NavDotTone.OFFLINE, unconfigured.navDotTone)
        assertTrue(unconfigured.isUnconfigured)
        assertFalse(unconfigured.canManualPush)
        assertTrue(unconfigured.highlightReconnect)
    }
}
