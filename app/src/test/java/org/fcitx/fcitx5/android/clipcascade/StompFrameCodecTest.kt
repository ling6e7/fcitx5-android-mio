/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.StompFrameCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StompFrameCodecTest {

    @Test
    fun parseIgnoresStandaloneHeartbeats() {
        assertNull(StompFrameCodec.parse("\n"))
        assertNull(StompFrameCodec.parse("\r\n\r\n"))
    }

    @Test
    fun parsePreservesBodyWhitespaceAndHandlesCrlf() {
        val raw = "MESSAGE\r\ndestination:/user/queue/cliptext\r\ncontent-type:application/json\r\n\r\n  line1\nline2  \n\u0000"
        val frame = StompFrameCodec.parse(raw)
        assertNotNull(frame)
        assertEquals("MESSAGE", frame!!.command)
        assertEquals("/user/queue/cliptext", frame.headers["destination"])
        assertEquals("  line1\nline2  \n", frame.body)
    }

    @Test
    fun negotiatedServerHeartbeatFollowsStomp12() {
        assertEquals(25_000L, StompFrameCodec.negotiatedServerHeartbeatMs("10000,10000", 25_000L))
        assertEquals(30_000L, StompFrameCodec.negotiatedServerHeartbeatMs("30000,0", 25_000L))
        assertEquals(0L, StompFrameCodec.negotiatedServerHeartbeatMs("0,10000", 25_000L))
        assertEquals(0L, StompFrameCodec.negotiatedServerHeartbeatMs("10000,10000", 0L))
    }

    @Test
    fun heartbeatTimeoutRequiresThreePeriodsAndOver60Seconds() {
        assertFalse(StompFrameCodec.isHeartbeatTimedOut(120_000L, 0L))
        assertFalse(StompFrameCodec.isHeartbeatTimedOut(59_000L, 10_000L))
        assertTrue(StompFrameCodec.isHeartbeatTimedOut(61_000L, 10_000L))
        assertFalse(StompFrameCodec.isHeartbeatTimedOut(74_000L, 25_000L))
        assertTrue(StompFrameCodec.isHeartbeatTimedOut(76_000L, 25_000L))
    }
}
