package com.ehviewer.core.network

import io.ktor.http.Cookie
import io.ktor.http.Url
import io.ktor.http.parseClientCookiesHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AndroidCookieManager : CookieManager {
    private val manager = android.webkit.CookieManager.getInstance()
    override fun getCookies(url: Url) = manager.getCookie(cookieRequestUrl(url))?.let { parseClientCookiesHeader(it) }
    override suspend fun setCookie(url: Url, cookie: Cookie) {
        val header = webViewSetCookieHeader(cookie)
        val written = withContext(Dispatchers.Main.immediate) {
            awaitCookieCallback { done -> manager.setCookie(cookieRequestUrl(url), header) { done(it) } }
        }
        check(written) { "WebView rejected a cookie write" }
    }

    override suspend fun removeAllCookies() {
        withContext(Dispatchers.Main.immediate) {
            // A false result means there were no cookies to delete.
            awaitCookieCallback { done -> manager.removeAllCookies { done(it) } }
        }
    }

    override suspend fun prepare() {
        withContext(Dispatchers.Main.immediate) {
            manager.setAcceptCookie(true)
            // Reading on the main thread waits until the WebView provider has opened the store.
            manager.getCookie(cookieRequestUrl(Url("https://e-hentai.org")))
            manager.getCookie(cookieRequestUrl(Url("https://forums.e-hentai.org")))
        }
        manager.flush()
    }

    override fun flush() = manager.flush()
}

actual fun getCookieManager(): CookieManager = AndroidCookieManager()
