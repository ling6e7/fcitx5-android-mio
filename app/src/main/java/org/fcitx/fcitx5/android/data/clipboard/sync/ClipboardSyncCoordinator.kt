/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync

import android.content.Context
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeManager
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCrypto
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/**
 * Unified dual-protocol clipboard sync facade (ClipCascade & SyncClipboard) with a
 * multi-slot TTL anti-echo suppression table (also handling clipboard-filter transforms).
 */
object ClipboardSyncCoordinator {

    private const val SUPPRESSION_TTL_MS = 5_000L
    private const val SUPPRESSION_MAX_SLOTS = 32

    private val suppressionLock = Any()
    private val pendingRemoteHashes = LinkedHashMap<String, Long>()

    fun init(context: Context) {
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return
        ClipCascadeManager.init(context)
    }

    fun currentProtocol(): ClipboardSyncProtocol =
        AppPrefs.getInstance().clipboard.clipboardSyncProtocol.getValue()

    fun isSyncEnabledForToolbar(): Boolean {
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return false
        val prefs = AppPrefs.getInstance().clipboard
        if (!prefs.clipboardListening.getValue()) return false
        return when (prefs.clipboardSyncProtocol.getValue()) {
            ClipboardSyncProtocol.ClipCascade ->
                ClipCascadeManager.isInitialized() && ClipCascadeManager.currentSettings().enabled
            ClipboardSyncProtocol.SyncClipboard ->
                prefs.syncClipboardEnabled.getValue()
        }
    }

    /**
     * Records both the raw synced text and (if different) its clipboard-filter-transformed variant
     * so writing to the system clipboard cannot trigger a feedback upload loop.
     */
    fun markPendingRemoteText(
        rawText: String,
        transformedText: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val rawHash = ClipCrypto.sha256Hex(rawText)
        val transformedHash = transformedText
            ?.takeIf { it != rawText && it.isNotBlank() }
            ?.let { ClipCrypto.sha256Hex(it) }
        synchronized(suppressionLock) {
            pruneExpiredLocked(nowMs)
            putSlotLocked(rawHash, nowMs)
            if (transformedHash != null) {
                putSlotLocked(transformedHash, nowMs)
            }
        }
    }

    fun consumeIfPendingRemote(
        text: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val hash = ClipCrypto.sha256Hex(text)
        synchronized(suppressionLock) {
            pruneExpiredLocked(nowMs)
            val ts = pendingRemoteHashes.remove(hash) ?: return false
            return (nowMs - ts) in 0L until SUPPRESSION_TTL_MS
        }
    }

    internal fun clearSuppressionForTest() {
        synchronized(suppressionLock) {
            pendingRemoteHashes.clear()
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iter = pendingRemoteHashes.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowMs - entry.value >= SUPPRESSION_TTL_MS || nowMs < entry.value) {
                iter.remove()
            }
        }
    }

    private fun putSlotLocked(hash: String, nowMs: Long) {
        pendingRemoteHashes.remove(hash)
        pendingRemoteHashes[hash] = nowMs
        while (pendingRemoteHashes.size > SUPPRESSION_MAX_SLOTS) {
            val oldestKey = pendingRemoteHashes.entries.firstOrNull()?.key ?: break
            pendingRemoteHashes.remove(oldestKey)
        }
    }

    fun onLocalClipCaptured(entry: ClipboardEntry) {
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return
        if (consumeIfPendingRemote(entry.text)) return

        when (currentProtocol()) {
            ClipboardSyncProtocol.ClipCascade -> ClipCascadeManager.onLocalClipCaptured(entry)
            ClipboardSyncProtocol.SyncClipboard -> SyncClipboardManager.onLocalClipCaptured(entry)
        }
    }

    fun onImeWindowShown() {
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return
        if (currentProtocol() == ClipboardSyncProtocol.ClipCascade) {
            ClipCascadeManager.onImeWindowShown()
        }
    }

    fun onClipboardWindowOpened() {
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return
        if (currentProtocol() == ClipboardSyncProtocol.ClipCascade) {
            ClipCascadeManager.onClipboardWindowOpened()
        }
    }
}
