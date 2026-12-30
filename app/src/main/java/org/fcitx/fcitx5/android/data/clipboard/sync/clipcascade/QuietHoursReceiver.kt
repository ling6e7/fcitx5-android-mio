/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fcitx.fcitx5.android.FcitxApplication

class QuietHoursReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_QUIET_BOUNDARY) return
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull() ?: return
        if (app.isDirectBootMode) return
        if (!ClipCascadeManager.isActive()) return
        ClipCascadeManager.reevaluateQuietHours()
    }

    companion object {
        const val ACTION_QUIET_BOUNDARY = "org.fcitx.fcitx5.android.clipcascade.ACTION_QUIET_BOUNDARY"
    }
}
