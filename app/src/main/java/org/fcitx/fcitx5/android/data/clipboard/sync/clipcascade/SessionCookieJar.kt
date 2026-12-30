/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/** An in-flight HTTP response may arrive after logout or a new login. */
internal class SessionCookieJar(
    private val store: MutableMap<String, List<Cookie>>,
    private val isCurrent: () -> Boolean,
    private val persist: () -> Unit,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) : CookieJar {
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = synchronized(store) {
        if (!isCurrent()) return@synchronized
        val now = nowProvider()
        for (cookie in cookies) {
            val merged = store[cookie.domain].orEmpty().filter {
                it.expiresAt > now && !(it.name == cookie.name && it.path == cookie.path)
            }.toMutableList()
            if (cookie.expiresAt > now && cookie.value.isNotEmpty()) merged.add(cookie)
            if (merged.isEmpty()) store.remove(cookie.domain) else store[cookie.domain] = merged
        }
        persist()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(store) {
        if (!isCurrent()) return@synchronized emptyList()
        val now = nowProvider()
        store.values.flatten()
            .filter { it.expiresAt > now && it.matches(url) }
            .sortedByDescending { it.path.length }
    }
}
