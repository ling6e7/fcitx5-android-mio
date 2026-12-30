/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import kotlin.math.min

object ReconnectBackoff {
    fun shouldStopRetrying(maxRetries: Int, retryAttempt: Int): Boolean {
        return maxRetries > 0 && retryAttempt >= maxRetries
    }

    fun nextDelaySeconds(
        mode: ClipCascadeBackoffMode,
        initialRetrySec: Int,
        maxRetrySec: Int,
        retryAttempt: Int
    ): Long {
        val base = initialRetrySec.toLong().coerceAtLeast(1L)
        if (mode == ClipCascadeBackoffMode.FIXED) {
            return base
        }
        val cap = maxRetrySec.toLong().coerceAtLeast(5L)
        if (base >= cap) return cap
        val attempt = retryAttempt.coerceAtLeast(0)
        var delay = base
        repeat(attempt) {
            if (delay >= cap) return cap
            delay = if (delay > cap / 2L) cap else delay * 2L
        }
        return min(delay, cap)
    }
}
