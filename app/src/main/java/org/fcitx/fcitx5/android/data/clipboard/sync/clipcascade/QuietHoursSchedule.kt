/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import java.util.Locale

/**
 * Pure schedule calculator for quiet hours (automatic sync pause window).
 * Supports both same-day windows (e.g. 09:00 -> 18:00) and overnight windows (e.g. 23:00 -> 07:00).
 */
object QuietHoursSchedule {
    const val MINUTES_PER_DAY = 24 * 60

    fun normalizeMinute(minuteOfDay: Int): Int {
        val mod = minuteOfDay % MINUTES_PER_DAY
        return if (mod < 0) mod + MINUTES_PER_DAY else mod
    }

    fun isInQuietWindow(
        enabled: Boolean,
        startMinuteOfDay: Int,
        endMinuteOfDay: Int,
        nowMinuteOfDay: Int
    ): Boolean {
        if (!enabled) return false
        val start = normalizeMinute(startMinuteOfDay)
        val end = normalizeMinute(endMinuteOfDay)
        if (start == end) return false
        val now = normalizeMinute(nowMinuteOfDay)
        return if (start < end) {
            now in start until end
        } else {
            now >= start || now < end
        }
    }

    /**
     * Computes exact milliseconds until the next quiet-window start or end boundary,
     * allowing coroutine scheduling without periodic wake-up polling.
     */
    fun millisUntilNextBoundary(
        enabled: Boolean,
        startMinuteOfDay: Int,
        endMinuteOfDay: Int,
        nowMinuteOfDay: Int,
        nowSecondOfMinute: Int = 0
    ): Long {
        if (!enabled) return Long.MAX_VALUE
        val start = normalizeMinute(startMinuteOfDay)
        val end = normalizeMinute(endMinuteOfDay)
        if (start == end) return Long.MAX_VALUE
        val now = normalizeMinute(nowMinuteOfDay)
        val sec = nowSecondOfMinute.coerceIn(0, 59)

        val target = if (isInQuietWindow(true, start, end, now)) end else start
        var diffMin = target - now
        if (diffMin <= 0) diffMin += MINUTES_PER_DAY
        val delayMs = diffMin * 60_000L - sec * 1_000L
        return delayMs.coerceAtLeast(1_000L)
    }

    fun formatMinutes(minuteOfDay: Int): String {
        val m = normalizeMinute(minuteOfDay)
        val hh = m / 60
        val mm = m % 60
        return String.format(Locale.US, "%02d:%02d", hh, mm)
    }
}
