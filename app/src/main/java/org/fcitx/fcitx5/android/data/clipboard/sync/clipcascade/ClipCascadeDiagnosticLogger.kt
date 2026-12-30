/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object ClipCascadeDiagnosticLogger {
    private const val MAX_ENTRIES = 80
    private val seq = AtomicLong(1L)
    private val _logs = MutableStateFlow<List<ClipCascadeDiagnosticLog>>(emptyList())
    val logs: StateFlow<List<ClipCascadeDiagnosticLog>> = _logs.asStateFlow()

    fun log(category: ClipCascadeLogCategory, message: String) {
        val timeLabel = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = ClipCascadeDiagnosticLog(
            id = seq.getAndIncrement(),
            timeLabel = timeLabel,
            category = category,
            message = message
        )
        _logs.update { (listOf(entry) + it).take(MAX_ENTRIES) }
    }

    fun clear() {
        _logs.value = emptyList()
    }

    fun formatLogs(filter: ClipCascadeLogCategory? = null): String {
        val list = _logs.value.let { all ->
            if (filter == null) all else all.filter { it.category == filter }
        }
        return list.joinToString("\n") { "[${it.timeLabel}] [${it.category.name}] ${it.message}" }
    }
}
