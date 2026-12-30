/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

// OkHttp stores timeouts as Int milliseconds. HTTP calls use twice the connection timeout.
internal const val MAX_CONNECT_TIMEOUT_SEC = Int.MAX_VALUE / 2_000
internal const val PEM_PRIVATE_KEY_PATTERN = "-----BEGIN (?:[A-Z0-9-]+ )*PRIVATE KEY-----"
internal const val DEFAULT_WS_PATH = "/clipsocket"
internal const val DEFAULT_E2EE_ITERATIONS = 664_937
internal const val MIN_E2EE_ITERATIONS = 10_000
internal const val DEFAULT_TEXT_MAX_SIZE_KIB = 1024 // 1 MiB
internal const val MAX_CA_CERT_BYTES = 256 * 1024 // 256 KiB

internal fun validServerUrl(input: String): Boolean {
    val raw = input.trim()
    if (raw.isEmpty() || raw.any { it.isWhitespace() || it == '\\' }) return false
    val url = (if ("://" in raw) raw else "https://$raw").toHttpUrlOrNull() ?: return false
    return url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
}

internal fun parseE2eeIterations(input: String): Int? =
    input.trim().toIntOrNull()?.takeIf { it >= MIN_E2EE_ITERATIONS }

internal fun validHeader(key: String, value: String): Boolean =
    key.isNotBlank() &&
        key.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#\$%&'*+-.^_|~\u0060" } &&
        value.isNotBlank() &&
        value.all { it == '\t' || it in ' '..'~' }

enum class ClipCascadeConnectionState {
    UNCONFIGURED,
    CONNECTED,
    PAUSED,
    RECONNECTING,
    AUTH_ERROR
}

enum class ClipCascadeLogCategory {
    WS, SYNC, FILTER, WARN
}

enum class ClipCascadeBackoffMode {
    EXPONENTIAL,
    FIXED
}

@Serializable
data class ClipCascadeCustomHeader(
    val id: String,
    val key: String,
    val value: String
)

@Serializable
data class ClipCascadeRegexRule(
    val id: String,
    val name: String,
    val pattern: String,
    val enabled: Boolean = true
)

@Serializable
data class WireClipboardMetadata(
    val contentSizeBytes: Long? = null
)

@Serializable
data class WireClipboardMessage(
    val payload: String,
    val type: String = "text",
    val metadata: WireClipboardMetadata? = null
)

data class ClipCascadeDiagnosticLog(
    val id: Long,
    val timeLabel: String,
    val category: ClipCascadeLogCategory,
    val message: String
)

data class ClipCascadeSettings(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val wsPath: String = DEFAULT_WS_PATH,
    val username: String = "",
    val password: String = "",
    val customCaPem: String = "",
    val customCaName: String = "",
    val customHeaders: List<ClipCascadeCustomHeader> = emptyList(),

    // E2EE (Matches upstream ClipCascade defaults: enabled, empty salt, 664,937 PBKDF2 iterations)
    val e2eeEnabled: Boolean = true,
    val e2eeSalt: String = "",
    val e2eeIterations: Int = DEFAULT_E2EE_ITERATIONS,

    // Text sync policy (0 = unlimited)
    val autoUpload: Boolean = true,
    val autoReceive: Boolean = true,
    val writeSystemClipboard: Boolean = true,
    val textMaxSizeKiB: Int = DEFAULT_TEXT_MAX_SIZE_KIB,

    // Quiet hours (minutes from 00:00)
    val quietHoursEnabled: Boolean = false,
    val quietStartMinute: Int = 23 * 60,
    val quietEndMinute: Int = 7 * 60,

    // Connection tuning
    val heartbeatSec: Int = 25,
    val backoffMode: ClipCascadeBackoffMode = ClipCascadeBackoffMode.EXPONENTIAL,
    val initialRetrySec: Int = 3,
    val maxRetrySec: Int = 60,
    val maxRetries: Int = 0, // 0 = unlimited
    val connectTimeoutSec: Int = 15,
    val periodicCheckMin: Int = 15, // 0 = off

    // Privacy regex filtering
    val regexRules: List<ClipCascadeRegexRule> = defaultRegexRules()
) {
    fun isConfigured(): Boolean = normalizedBaseUrl().isNotBlank() && username.isNotBlank()

    fun textMaxBytes(): Long {
        if (textMaxSizeKiB <= 0) return Long.MAX_VALUE
        return textMaxSizeKiB.toLong() * 1024L
    }

    fun normalizedBaseUrl(): String {
        var raw = serverUrl.trim()
        if (raw.isEmpty()) return ""
        if (!raw.startsWith("http://", ignoreCase = true) && !raw.startsWith("https://", ignoreCase = true)) {
            val host = hostOf("https://$raw")
            val isLocal = host == "localhost" || host.isPrivateIpv4() || host.isLoopbackIpv4()
            raw = if (isLocal) "http://$raw" else "https://$raw"
        }
        raw = raw.trimEnd('/')
        if (raw.endsWith("/login", ignoreCase = true)) {
            raw = raw.dropLast(6).trimEnd('/')
        }
        return raw
    }

    fun normalizedWsPath(): String = "/" + wsPath.trim().ifBlank { DEFAULT_WS_PATH }.trimStart('/')

    companion object {
        fun defaultRegexRules(): List<ClipCascadeRegexRule> = listOf(
            ClipCascadeRegexRule(
                id = "r1",
                name = "Bearer / API Key",
                pattern = "(?i)(bearer\\s+[a-z0-9._-]+|sk-[a-z0-9]{20,})",
                enabled = true
            ),
            ClipCascadeRegexRule(
                id = "r2",
                name = "PEM Private Key",
                pattern = PEM_PRIVATE_KEY_PATTERN,
                enabled = true
            )
        )
    }
}

private fun hostOf(url: String): String =
    runCatching { URI(url).host?.lowercase()?.trim('[', ']') }.getOrNull().orEmpty()

private fun String.isIpv4(): Boolean {
    val parts = split('.')
    return parts.size == 4 && parts.all { it.length in 1..3 && it.all(Char::isDigit) && it.toInt() in 0..255 }
}

private fun String.isLoopbackIpv4() = startsWith("127.") && isIpv4()

private fun String.isPrivateIpv4() = isIpv4() && (
    startsWith("10.") || startsWith("192.168.") ||
        (startsWith("172.") && split('.')[1].toInt() in 16..31)
    )
