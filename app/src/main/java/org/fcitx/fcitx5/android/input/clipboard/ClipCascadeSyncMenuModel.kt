/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeConnectionState
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings

/**
 * State Machine B for the Material 3 Bento Tonal ClipCascade sync popover:
 * - Connection state (ONLINE / CONNECTING / OFFLINE / AUTH_ERROR / QUIET_PAUSED / UNCONFIGURED)
 *   is decoupled from [autoSyncEnabled].
 * - Turning auto-sync OFF keeps the WebSocket connected and keeps manual "Push Latest" enabled.
 * - Only when not online is manual push disabled and the circular reconnect action highlighted.
 */
object ClipCascadeSyncMenuModel {

    enum class ConnectionPhase {
        ONLINE,
        CONNECTING,
        OFFLINE,
        QUIET_PAUSED,
        AUTH_ERROR,
        UNCONFIGURED
    }

    enum class NavDotTone {
        ONLINE,
        CONNECTING,
        PAUSED,
        OFFLINE
    }

    data class Snapshot(
        val phase: ConnectionPhase,
        val autoSyncEnabled: Boolean,
        val navDotTone: NavDotTone,
        val canManualPush: Boolean,
        val highlightReconnect: Boolean,
        val isSpinningReconnect: Boolean,
        val isUnconfigured: Boolean
    )

    fun build(
        state: ClipCascadeConnectionState,
        pausedByQuietHours: Boolean,
        settings: ClipCascadeSettings
    ): Snapshot {
        val phase = when {
            !settings.isConfigured() -> ConnectionPhase.UNCONFIGURED
            state == ClipCascadeConnectionState.CONNECTED -> ConnectionPhase.ONLINE
            state == ClipCascadeConnectionState.RECONNECTING -> ConnectionPhase.CONNECTING
            state == ClipCascadeConnectionState.AUTH_ERROR -> ConnectionPhase.AUTH_ERROR
            state == ClipCascadeConnectionState.PAUSED && pausedByQuietHours -> ConnectionPhase.QUIET_PAUSED
            else -> ConnectionPhase.OFFLINE
        }

        val autoSyncEnabled = (settings.autoUpload || settings.autoReceive) && !pausedByQuietHours

        val navDotTone = when (phase) {
            ConnectionPhase.ONLINE -> if (autoSyncEnabled) NavDotTone.ONLINE else NavDotTone.PAUSED
            ConnectionPhase.CONNECTING -> NavDotTone.CONNECTING
            ConnectionPhase.QUIET_PAUSED -> NavDotTone.PAUSED
            ConnectionPhase.OFFLINE,
            ConnectionPhase.AUTH_ERROR,
            ConnectionPhase.UNCONFIGURED -> NavDotTone.OFFLINE
        }

        val isOnline = phase == ConnectionPhase.ONLINE
        val isOfflineLike = phase == ConnectionPhase.OFFLINE ||
            phase == ConnectionPhase.AUTH_ERROR ||
            phase == ConnectionPhase.QUIET_PAUSED ||
            phase == ConnectionPhase.UNCONFIGURED

        return Snapshot(
            phase = phase,
            autoSyncEnabled = autoSyncEnabled,
            navDotTone = navDotTone,
            canManualPush = isOnline,
            highlightReconnect = isOfflineLike,
            isSpinningReconnect = phase == ConnectionPhase.CONNECTING,
            isUnconfigured = phase == ConnectionPhase.UNCONFIGURED
        )
    }
}
