/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

object ClipCascadeFilter {

    fun outboxOwner(settings: ClipCascadeSettings): String {
        val path = settings.normalizedWsPath()
        return ClipCrypto.sha256Hex("${settings.normalizedBaseUrl()}$path\u0000${settings.username}")
    }

    fun isSameSyncCryptoContext(a: ClipCascadeSettings, b: ClipCascadeSettings): Boolean =
        a === b || (
            a.e2eeEnabled == b.e2eeEnabled &&
                a.e2eeSalt == b.e2eeSalt &&
                a.e2eeIterations == b.e2eeIterations &&
                outboxOwner(a) == outboxOwner(b)
            )

    fun stillAllowsText(
        previous: ClipCascadeSettings,
        current: ClipCascadeSettings,
        text: String
    ): Boolean =
        (previous.autoUpload == current.autoUpload &&
            previous.textMaxSizeKiB == current.textMaxSizeKiB &&
            previous.regexRules == current.regexRules) ||
            outgoingTextError(current, text, checkAutoUpload = false) == null

    fun outgoingTextError(
        settings: ClipCascadeSettings,
        text: String,
        checkAutoUpload: Boolean = false
    ): String? {
        if (text.isBlank()) return "Empty content"
        if (checkAutoUpload && !settings.autoUpload) return "Auto upload is disabled"
        val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
        if (exceedsTextSizeLimit(settings, bytes)) return "Exceeds text size limit (${settings.textMaxSizeKiB} KiB)"
        val rule = findMatchingRegexRule(settings.regexRules, text)
        return rule?.let { "Blocked by regex rule '${it.name}'" }
    }

    fun exceedsTextSizeLimit(settings: ClipCascadeSettings, byteSize: Long): Boolean {
        return byteSize > settings.textMaxBytes()
    }

    private fun ClipCascadeRegexRule.matchesText(text: String): Boolean =
        enabled && pattern.isNotBlank() &&
            runCatching { Regex(pattern).containsMatchIn(text) }.getOrDefault(false)

    fun findMatchingRegexRule(
        rules: List<ClipCascadeRegexRule>,
        text: String
    ): ClipCascadeRegexRule? = rules.firstOrNull { it.matchesText(text) }

    fun matchingRegexRuleNames(text: String, rules: List<ClipCascadeRegexRule>): List<String> =
        rules.mapNotNull { if (it.matchesText(text)) it.name else null }

    fun isDuplicateWithinWindow(
        candidateHash: String,
        lastHash: String,
        lastAtMs: Long,
        nowMs: Long,
        windowMs: Long = 2_000L
    ): Boolean {
        if (candidateHash.isEmpty() || lastHash.isEmpty()) return false
        if (candidateHash != lastHash) return false
        val delta = nowMs - lastAtMs
        return delta in 0L until windowMs
    }
}
