/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input

/**
 * Lightweight, pure-Kotlin state machine for "Tap-to-Revert" (backspace right after a phrase
 * commit deletes the committed word and restores the original pinyin keys for re-editing),
 * without requiring the smart-learning engine or any C++ submodule modifications.
 */
class TapToRevertTracker {

    data class RecordedComposeKey(
        val act: String,
        val states: UInt,
        val code: Int,
    )

    data class PendingRevert(
        val committedText: String,
        val codePointCount: Int,
        val keys: List<RecordedComposeKey>,
        val commitUptimeMs: Long,
        val appPackage: String,
        val imUniqueName: String,
    )

    private val composingKeys = ArrayDeque<RecordedComposeKey>()
    private var tainted = false
    private var pendingRevert: PendingRevert? = null

    fun onComposeKey(
        act: String,
        states: UInt,
        code: Int,
        imUniqueName: String,
    ) {
        pendingRevert = null
        if (imUniqueName !in SUPPORTED_IMS || act.length != 1) {
            return
        }
        val ch = act[0]
        val isAllowedChar = ch in 'a'..'z' ||
            ch in 'A'..'Z' ||
            ch == '\'' ||
            (ch == ';' && (imUniqueName == IM_SHUANGPIN || imUniqueName == IM_RIME))
        if (!isAllowedChar) {
            return
        }
        if (tainted) return
        if (composingKeys.size >= MAX_RECORDED_KEYS) {
            tainted = true
            composingKeys.clear()
            return
        }
        composingKeys.addLast(RecordedComposeKey(act, states, code))
    }

    fun onComposingBackspace(preeditText: String) {
        pendingRevert = null
        if (hasHanziSelectionPrefix(preeditText)) {
            tainted = true
            composingKeys.clear()
            return
        }
        if (!tainted && composingKeys.isNotEmpty()) {
            composingKeys.removeLast()
        }
    }

    fun onComposingEditedNonLinearly() {
        pendingRevert = null
        tainted = true
        composingKeys.clear()
    }

    /**
     * Called when Fcitx composing preedit transitions from non-empty to empty.
     * Preserves [pendingRevert] because a commit is immediately followed by preedit clear.
     */
    fun onPreeditCleared() {
        composingKeys.clear()
        tainted = false
    }

    fun onFcitxCommit(
        text: String,
        cursor: Int,
        imUniqueName: String,
        appPackage: String,
        canRevertInField: Boolean,
        nowMs: Long,
    ) {
        pendingRevert = null
        val capturedKeys = composingKeys.toList()
        val wasTainted = tainted
        composingKeys.clear()
        tainted = false

        if (!canRevertInField || wasTainted || capturedKeys.isEmpty()) return
        if (imUniqueName !in SUPPORTED_IMS) return
        if (text.isEmpty()) return
        if (cursor != -1 && cursor != text.length) return

        val cpLen = text.codePointCount(0, text.length)
        if (cpLen !in MIN_CODE_POINTS..MAX_CODE_POINTS) return

        val rawAscii = buildString(capturedKeys.size) {
            for (k in capturedKeys) append(k.act)
        }
        if (text.equals(rawAscii, ignoreCase = true)) return

        pendingRevert = PendingRevert(
            committedText = text,
            codePointCount = cpLen,
            keys = capturedKeys,
            commitUptimeMs = nowMs,
            appPackage = appPackage,
            imUniqueName = imUniqueName,
        )
    }

    fun clearPendingRevert() {
        pendingRevert = null
    }

    fun onEditorContextChanged() {
        pendingRevert = null
        composingKeys.clear()
        tainted = false
    }

    fun consumeIfEligible(
        enabled: Boolean,
        isComposing: Boolean,
        isRepeat: Boolean,
        imUniqueName: String,
        appPackage: String,
        canRevertInField: Boolean,
        hasSelection: Boolean,
        textBeforeCursor: String?,
        nowMs: Long,
    ): PendingRevert? {
        val pending = pendingRevert ?: return null
        pendingRevert = null

        if (!enabled || isComposing || isRepeat || !canRevertInField || hasSelection) {
            return null
        }
        if (imUniqueName != pending.imUniqueName || appPackage != pending.appPackage) {
            return null
        }
        if (nowMs < pending.commitUptimeMs || nowMs - pending.commitUptimeMs > REVERT_TTL_MS) {
            return null
        }
        if (textBeforeCursor == null || !textBeforeCursor.endsWith(pending.committedText)) {
            return null
        }

        composingKeys.clear()
        composingKeys.addAll(pending.keys)
        tainted = false
        return pending
    }

    companion object {
        const val IM_PINYIN = "pinyin"
        const val IM_SHUANGPIN = "shuangpin"
        const val IM_RIME = "rime"
        val SUPPORTED_IMS = setOf(IM_PINYIN, IM_SHUANGPIN, IM_RIME)

        const val REVERT_TTL_MS = 3500L
        const val MIN_CODE_POINTS = 2
        const val MAX_CODE_POINTS = 12
        const val MAX_RECORDED_KEYS = 48

        internal fun hasHanziSelectionPrefix(preedit: String): Boolean {
            var i = 0
            while (i < preedit.length) {
                val cp = Character.codePointAt(preedit, i)
                if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                    return true
                }
                i += Character.charCount(cp)
            }
            return false
        }
    }
}
