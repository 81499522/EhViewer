package com.ehviewer.core.network

import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.Url
import io.ktor.http.renderSetCookieHeader
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

interface CookieManager {
    fun getCookies(url: Url): Map<String, String>?
    suspend fun setCookie(url: Url, cookie: Cookie)
    suspend fun removeAllCookies()

    /**
     * Open the WebView cookie database before the first sign-in read.
     * A cold process can answer with no cookies until this has run.
     */
    suspend fun prepare()
    fun flush()
}

internal fun cookieRequestUrl(url: Url): String = when {
    url.encodedPath.isNotEmpty() -> url.toString()
    else -> url.toString().trimEnd('/') + "/"
}

// Ktor's Cookie overload appends `$x-enc`, which WebView's Set-Cookie parser can reject.
internal fun webViewSetCookieHeader(cookie: Cookie): String = renderSetCookieHeader(
    name = cookie.name,
    value = cookie.value,
    encoding = CookieEncoding.RAW,
    maxAge = cookie.maxAge,
    expires = cookie.expires,
    domain = cookie.domain,
    path = cookie.path,
    secure = cookie.secure,
    httpOnly = cookie.httpOnly,
    extensions = emptyMap(),
    includeEncoding = false,
)

internal suspend fun awaitCookieCallback(start: ((Boolean) -> Unit) -> Unit): Boolean = suspendCancellableCoroutine { continuation -> start { continuation.resume(it) } }

expect fun getCookieManager(): CookieManager
