/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeConnectionState
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.ActionId
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.StatusTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClipCascadeSyncMenuModelTest {

    private val configured = ClipCascadeSettings(
        enabled = true,
        serverUrl = "https://clip.example.com:8443/subpath/",
        username = "alice",
        e2eeEnabled = true,
        quietEndMinute = 7 * 60 + 30
    )

    @Test
    fun connectedShowsRttAndConnectedActions() {
        val snap = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.CONNECTED,
            pausedByQuietHours = false,
            rttMs = 38L,
            lastError = null,
            pendingOutboxCount = 0,
            settings = configured
        )
        assertEquals(StatusTone.CONNECTED, snap.tone)
        assertEquals("clip.example.com:8443", snap.hostLabel)
        assertEquals(38L, snap.rttMs)
        assertEquals(
            listOf(ActionId.PUSH_LATEST, ActionId.RECONNECT_NOW, ActionId.PAUSE_SYNC),
            snap.actions.map { it.id }
        )
        assertEquals(ActionId.PUSH_LATEST, snap.actions.first { it.primary }.id)
    }

    @Test
    fun reconnectingHidesStaleRttAndAdaptsActions() {
        val snap = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.RECONNECTING,
            pausedByQuietHours = false,
            rttMs = 55L,
            lastError = "Connection reset",
            pendingOutboxCount = 2,
            settings = configured
        )
        assertEquals(StatusTone.CONNECTING, snap.tone)
        assertNull(snap.rttMs)
        assertEquals(2, snap.pendingOutboxCount)
        assertEquals("Connection reset", snap.errorDetail)
        assertEquals(
            listOf(ActionId.RETRY_CONNECT, ActionId.QUEUE_AND_PUSH_LATEST, ActionId.PAUSE_SYNC),
            snap.actions.map { it.id }
        )
    }

    @Test
    fun pausedDistinguishesQuietHoursFromManualPause() {
        val quiet = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.PAUSED,
            pausedByQuietHours = true,
            rttMs = null,
            lastError = null,
            pendingOutboxCount = 0,
            settings = configured
        )
        assertEquals(StatusTone.QUIET_PAUSED, quiet.tone)
        assertEquals("07:30", quiet.quietEndLabel)
        assertEquals(
            listOf(ActionId.RESUME_QUIET_HOURS, ActionId.OPEN_SETTINGS),
            quiet.actions.map { it.id }
        )

        val manual = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.PAUSED,
            pausedByQuietHours = false,
            rttMs = null,
            lastError = null,
            pendingOutboxCount = 0,
            settings = configured
        )
        assertEquals(StatusTone.PAUSED, manual.tone)
        assertNull(manual.quietEndLabel)
        assertEquals(
            listOf(ActionId.RESUME_SYNC, ActionId.OPEN_SETTINGS),
            manual.actions.map { it.id }
        )
    }

    @Test
    fun authErrorAndUnconfiguredSurfaceSettingsActionFirst() {
        val authErr = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.AUTH_ERROR,
            pausedByQuietHours = false,
            rttMs = null,
            lastError = "Invalid credentials",
            pendingOutboxCount = 0,
            settings = configured
        )
        assertEquals(StatusTone.ERROR, authErr.tone)
        assertEquals(
            listOf(ActionId.OPEN_SETTINGS, ActionId.RETRY_LOGIN, ActionId.PAUSE_SYNC),
            authErr.actions.map { it.id }
        )

        val unconfigured = ClipCascadeSyncMenuModel.build(
            state = ClipCascadeConnectionState.CONNECTED,
            pausedByQuietHours = false,
            rttMs = 10L,
            lastError = null,
            pendingOutboxCount = 0,
            settings = ClipCascadeSettings(enabled = true)
        )
        assertEquals(StatusTone.UNCONFIGURED, unconfigured.tone)
        assertEquals(listOf(ActionId.OPEN_SETTINGS), unconfigured.actions.map { it.id })
    }
}
