/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class ClipboardSyncProtocol(override val stringRes: Int) : ManagedPreferenceEnum {
    ClipCascade(R.string.clipboard_sync_protocol_clipcascade),
    SyncClipboard(R.string.clipboard_sync_protocol_syncclipboard)
}
