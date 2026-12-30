/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.SessionCookieJar
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.isLoginPage
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.sessionMatchesUser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class SessionCookieJarTest {

    @Test
    fun cookieJarRespectsExpiryCurrentGuardAndPathOrder() {
        val store = ConcurrentHashMap<String, List<Cookie>>()
        var isCurrent = true
        var now = 1_000_000L
        var persistCount = 0
        val jar = SessionCookieJar(
            store = store,
            isCurrent = { isCurrent },
            persist = { persistCount++ },
            nowProvider = { now }
        )

        val url = "https://clip.example.com/app/login".toHttpUrl()
        val rootCookie = Cookie.Builder()
            .name("JSESSIONID")
            .value("root-val")
            .domain("clip.example.com")
            .path("/")
            .expiresAt(now + 60_000L)
            .build()
        val subCookie = Cookie.Builder()
            .name("XSRF")
            .value("sub-val")
            .domain("clip.example.com")
            .path("/app")
            .expiresAt(now + 60_000L)
            .build()

        jar.saveFromResponse(url, listOf(rootCookie, subCookie))
        assertEquals(1, persistCount)

        val loaded = jar.loadForRequest("https://clip.example.com/app/whoami".toHttpUrl())
        assertEquals(listOf("XSRF", "JSESSIONID"), loaded.map { it.name })

        // Stale generation cannot read or write
        isCurrent = false
        assertTrue(jar.loadForRequest(url).isEmpty())
        jar.saveFromResponse(url, listOf(rootCookie))
        assertEquals(1, persistCount)

        // Expired cookies are omitted
        isCurrent = true
        now += 120_000L
        assertTrue(jar.loadForRequest(url).isEmpty())
    }

    @Test
    fun sessionAndLoginUrlHelpersWork() {
        assertTrue("https://example.com/login".toHttpUrl().isLoginPage())
        assertTrue("https://example.com/clip/login/".toHttpUrl().isLoginPage())
        assertFalse("https://example.com/whoami".toHttpUrl().isLoginPage())

        assertTrue(sessionMatchesUser("""{"username":"alice"}""", "alice"))
        assertFalse(sessionMatchesUser("""{"username":"other"}""", "alice"))
        assertFalse(sessionMatchesUser("not json", "alice"))
    }
}
