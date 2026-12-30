/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeFilter
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.parseE2eeIterations
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.validHeader
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.validServerUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipCascadeModelsAndFilterTest {

    @Test
    fun normalizedBaseUrlHandlesSchemesLocalHostsAndTrailingLogin() {
        assertEquals("http://localhost:8080", ClipCascadeSettings(serverUrl = "localhost:8080/").normalizedBaseUrl())
        assertEquals("http://192.168.1.10:8080", ClipCascadeSettings(serverUrl = "192.168.1.10:8080/login").normalizedBaseUrl())
        assertEquals("https://clip.example.com/sub", ClipCascadeSettings(serverUrl = "clip.example.com/sub/login/").normalizedBaseUrl())
        assertEquals("https://clip.example.com", ClipCascadeSettings(serverUrl = "https://clip.example.com///").normalizedBaseUrl())
    }

    @Test
    fun validatorsRejectMalformedInput() {
        assertTrue(validServerUrl("https://clip.example.com/prefix"))
        assertTrue(validServerUrl("192.168.1.5:8080"))
        assertFalse(validServerUrl("https://user:pass@clip.example.com"))
        assertFalse(validServerUrl("https://clip.example.com?a=1"))
        assertFalse(validServerUrl("   "))

        assertEquals(664_937, parseE2eeIterations("664937"))
        assertNull(parseE2eeIterations("9999"))
        assertNull(parseE2eeIterations("abc"))

        assertTrue(validHeader("CF-Access-Client-Id", "abc123"))
        assertFalse(validHeader("Bad Header", "val"))
        assertFalse(validHeader("X-Test", "line1\nline2"))
    }

    @Test
    fun regexFilterBlocksDefaultSensitivePatterns() {
        val s = ClipCascadeSettings()
        assertNotNull(ClipCascadeFilter.outgoingTextError(s, "Authorization: Bearer abc.def_123"))
        assertNotNull(ClipCascadeFilter.outgoingTextError(s, "key=sk-1234567890abcdefghij1234"))
        assertNotNull(ClipCascadeFilter.outgoingTextError(s, "-----BEGIN RSA PRIVATE KEY-----\nabc"))
        assertNull(ClipCascadeFilter.outgoingTextError(s, "Normal clipboard text"))
    }

    @Test
    fun outboxOwnerIsolatesServerPathAndUsername() {
        val a = ClipCascadeSettings(serverUrl = "https://a.example.com", wsPath = "/clipsocket", username = "u1")
        val b = ClipCascadeSettings(serverUrl = "https://a.example.com", wsPath = "/clipsocket", username = "u2")
        val c = ClipCascadeSettings(serverUrl = "https://a.example.com", wsPath = "/custom", username = "u1")
        assertNotEquals(ClipCascadeFilter.outboxOwner(a), ClipCascadeFilter.outboxOwner(b))
        assertNotEquals(ClipCascadeFilter.outboxOwner(a), ClipCascadeFilter.outboxOwner(c))
    }

    @Test
    fun textSizeLimitEnforced() {
        val s = ClipCascadeSettings(textMaxSizeKiB = 1)
        assertFalse(ClipCascadeFilter.exceedsTextSizeLimit(s, 1024L))
        assertTrue(ClipCascadeFilter.exceedsTextSizeLimit(s, 1025L))

        val unlimited = ClipCascadeSettings(textMaxSizeKiB = 0)
        assertFalse(ClipCascadeFilter.exceedsTextSizeLimit(unlimited, 50_000_000L))
    }
}
