/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.ClipboardSyncCoordinator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ClipboardSyncCoordinatorTest {

    @Before
    fun setUp() {
        ClipboardSyncCoordinator.clearSuppressionForTest()
    }

    @Test
    fun multiSlotSuppressionHandlesBackToBackRemoteClips() {
        ClipboardSyncCoordinator.markPendingRemoteText("first clip", nowMs = 1_000L)
        ClipboardSyncCoordinator.markPendingRemoteText("second clip", nowMs = 1_200L)

        // Both entries remain suppressed even though B arrived right after A.
        assertTrue(ClipboardSyncCoordinator.consumeIfPendingRemote("first clip", nowMs = 1_500L))
        assertTrue(ClipboardSyncCoordinator.consumeIfPendingRemote("second clip", nowMs = 1_600L))
        // Consumed entries do not match a second time.
        assertFalse(ClipboardSyncCoordinator.consumeIfPendingRemote("first clip", nowMs = 1_700L))
    }

    @Test
    fun suppressionCoversTransformedClipboardFilterOutput() {
        val raw = "https://example.com/item?utm_source=tracker"
        val cleaned = "https://example.com/item"
        ClipboardSyncCoordinator.markPendingRemoteText(raw, transformedText = cleaned, nowMs = 5_000L)

        assertTrue(ClipboardSyncCoordinator.consumeIfPendingRemote(cleaned, nowMs = 5_500L))
    }

    @Test
    fun suppressionExpiresAfterTtl() {
        ClipboardSyncCoordinator.markPendingRemoteText("stale", nowMs = 1_000L)
        assertFalse(ClipboardSyncCoordinator.consumeIfPendingRemote("stale", nowMs = 7_000L))
    }
}
