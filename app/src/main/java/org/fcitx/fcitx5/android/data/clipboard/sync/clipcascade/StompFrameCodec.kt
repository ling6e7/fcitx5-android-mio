/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

object StompFrameCodec {
    data class Frame(val command: String, val headers: Map<String, String>, val body: String)

    private val headerEnd = Regex("\\r?\\n\\r?\\n")

    fun parse(text: String): Frame? {
        val frame = text.trimStart('\r', '\n')
        val separator = headerEnd.find(frame) ?: return null
        val lines = frame.substring(0, separator.range.first).lines()
        val command = lines.firstOrNull().orEmpty()
        if (command.isBlank()) return null

        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) headers.putIfAbsent(line.substring(0, colon), line.substring(colon + 1))
        }
        val bodyStart = separator.range.last + 1
        val bodyEnd = frame.lastIndexOf('\u0000').takeIf { it >= bodyStart } ?: frame.length
        return Frame(command, headers, frame.substring(bodyStart, bodyEnd))
    }

    // STOMP 1.2 server -> client uses max(sx, cy). Either side can disable it with zero.
    fun negotiatedServerHeartbeatMs(heartBeat: String?, clientReceiveMs: Long): Long {
        val parts = heartBeat?.split(',') ?: return 0L
        if (parts.size != 2 || clientReceiveMs <= 0L) return 0L
        val sx = parts[0].trim().toLongOrNull() ?: return 0L
        val sy = parts[1].trim().toLongOrNull() ?: return 0L
        return if (sx > 0L && sy >= 0L) maxOf(sx, clientReceiveMs) else 0L
    }

    fun isHeartbeatTimedOut(idleMs: Long, serverHeartbeatMs: Long): Boolean =
        serverHeartbeatMs in 1L..Long.MAX_VALUE / 3 && idleMs > maxOf(serverHeartbeatMs * 3, 60_000L)
}
