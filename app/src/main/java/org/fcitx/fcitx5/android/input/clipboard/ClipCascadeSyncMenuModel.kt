/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeConnectionState
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.QuietHoursSchedule
import java.net.URI

/**
 * Pure-Kotlin state-to-UI mapping for the ClipCascade quick popup in ClipboardWindow.
 * Keeps status badges, subtitles, and available actions strictly synchronized with live state.
 */
object ClipCascadeSyncMenuModel {

    enum class StatusTone {
        CONNECTED,
        CONNECTING,
        QUIET_PAUSED,
        PAUSED,
        ERROR,
        UNCONFIGURED
    }

    enum class ActionId {
        PUSH_LATEST,
        QUEUE_AND_PUSH_LATEST,
        RECONNECT_NOW,
        RETRY_CONNECT,
        RETRY_LOGIN,
        PAUSE_SYNC,
        RESUME_SYNC,
        RESUME_QUIET_HOURS,
        OPEN_SETTINGS
    }

    data class ActionSpec(
        val id: ActionId,
        val primary: Boolean = false
    )

    data class Snapshot(
        val tone: StatusTone,
        val hostLabel: String,
        val rttMs: Long?,
        val pendingOutboxCount: Int,
        val e2eeEnabled: Boolean,
        val quietEndLabel: String?,
        val errorDetail: String?,
        val actions: List<ActionSpec>
    )

    fun extractHost(normalizedBaseUrl: String): String {
        val trimmed = normalizedBaseUrl.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val uri = URI(trimmed)
            val host = uri.host.orEmpty()
            val port = uri.port
            when {
                host.isEmpty() -> trimmed.removePrefix("https://").removePrefix("http://").substringBefore('/')
                port > 0 -> "$host:$port"
                else -> host
            }
        }.getOrElse {
            trimmed.removePrefix("https://").removePrefix("http://").substringBefore('/')
        }
    }

    fun build(
        state: ClipCascadeConnectionState,
        pausedByQuietHours: Boolean,
        rttMs: Long?,
        lastError: String?,
        pendingOutboxCount: Int,
        settings: ClipCascadeSettings
    ): Snapshot {
        val effectiveState = if (!settings.isConfigured()) {
            ClipCascadeConnectionState.UNCONFIGURED
        } else {
            state
        }
        val host = extractHost(settings.normalizedBaseUrl())
        val quietEnd = if (pausedByQuietHours) QuietHoursSchedule.formatMinutes(settings.quietEndMinute) else null
        val compactError = lastError?.trim()?.takeIf { it.isNotEmpty() }

        val tone = when (effectiveState) {
            ClipCascadeConnectionState.CONNECTED -> StatusTone.CONNECTED
            ClipCascadeConnectionState.RECONNECTING -> StatusTone.CONNECTING
            ClipCascadeConnectionState.PAUSED ->
                if (pausedByQuietHours) StatusTone.QUIET_PAUSED else StatusTone.PAUSED
            ClipCascadeConnectionState.AUTH_ERROR -> StatusTone.ERROR
            ClipCascadeConnectionState.UNCONFIGURED -> StatusTone.UNCONFIGURED
        }

        val actions = when (tone) {
            StatusTone.CONNECTED -> listOf(
                ActionSpec(ActionId.PUSH_LATEST, primary = true),
                ActionSpec(ActionId.RECONNECT_NOW),
                ActionSpec(ActionId.PAUSE_SYNC)
            )
            StatusTone.CONNECTING -> listOf(
                ActionSpec(ActionId.RETRY_CONNECT, primary = true),
                ActionSpec(ActionId.QUEUE_AND_PUSH_LATEST),
                ActionSpec(ActionId.PAUSE_SYNC)
            )
            StatusTone.QUIET_PAUSED -> listOf(
                ActionSpec(ActionId.RESUME_QUIET_HOURS, primary = true),
                ActionSpec(ActionId.OPEN_SETTINGS)
            )
            StatusTone.PAUSED -> listOf(
                ActionSpec(ActionId.RESUME_SYNC, primary = true),
                ActionSpec(ActionId.OPEN_SETTINGS)
            )
            StatusTone.ERROR -> listOf(
                ActionSpec(ActionId.OPEN_SETTINGS, primary = true),
                ActionSpec(ActionId.RETRY_LOGIN),
                ActionSpec(ActionId.PAUSE_SYNC)
            )
            StatusTone.UNCONFIGURED -> listOf(
                ActionSpec(ActionId.OPEN_SETTINGS, primary = true)
            )
        }

        return Snapshot(
            tone = tone,
            hostLabel = host,
            rttMs = if (tone == StatusTone.CONNECTED) rttMs else null,
            pendingOutboxCount = pendingOutboxCount.coerceAtLeast(0),
            e2eeEnabled = settings.e2eeEnabled,
            quietEndLabel = quietEnd,
            errorDetail = compactError,
            actions = actions
        )
    }
}
