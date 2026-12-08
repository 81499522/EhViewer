package com.ehviewer.core.network

import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.CookiesStorage
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object EhCookieStore : WebViewCookieStorage(getCookieManager())

enum class IdentityCookies {
    Missing,
    Incomplete,
    Present,
}

private const val KEY_IPB_MEMBER_ID = "ipb_member_id"
private const val KEY_IPB_PASS_HASH = "ipb_pass_hash"
private const val KEY_IGNEOUS = "igneous"
private const val KEY_UTMP_NAME = "__utmp"
private const val DOMAIN_E = ".e-hentai.org"
private const val DOMAIN_EX = ".exhentai.org"
private const val IDENTITY_MAX_AGE_SECONDS = 60 * 60 * 24 * 365
private val authenticationCookies = setOf(KEY_IPB_MEMBER_ID, KEY_IPB_PASS_HASH, KEY_IGNEOUS)

open class WebViewCookieStorage internal constructor(private val manager: CookieManager) : CookiesStorage {
    private val mutations = Mutex()
    private val urlE = URLBuilder(URLProtocol.HTTPS, "e-hentai.org").build()
    private val urlEx = URLBuilder(URLProtocol.HTTPS, "exhentai.org").build()
    private val forums = URLBuilder(URLProtocol.HTTPS, "forums.e-hentai.org").build()
    private val tipsCookie = Cookie(name = "nw", value = "1")

    suspend fun prepare() = manager.prepare()

    suspend fun removeAllCookies() = mutate {
        manager.removeAllCookies()
        check(identityCookies() == IdentityCookies.Missing) { "WebView did not clear the saved session" }
        manager.flush()
    }

    fun identityCookies(): IdentityCookies {
        if (identityPair(urlE) != null) return IdentityCookies.Present
        val hasPartialIdentity = sequenceOf(manager.getCookies(urlE), manager.getCookies(urlEx), manager.getCookies(forums))
            .filterNotNull()
            .any { cookies -> authenticationCookies.any { !cookies[it].isNullOrBlank() } }
        return if (hasPartialIdentity) IdentityCookies.Incomplete else IdentityCookies.Missing
    }

    /**
     * Forum login stores `ipb_member_id` and `ipb_pass_hash` on `forums.e-hentai.org`.
     * Gallery requests only send cookies visible to `e-hentai.org` / `exhentai.org`, so copy a
     * complete pair onto those parent domains and give it an explicit lifetime before flush.
     */
    suspend fun publishIdentityCookies(): Boolean = mutate {
        for ((url, cookie) in identityRefreshWrites()) {
            manager.setCookie(url, cookie)
        }
        val present = identityCookies() == IdentityCookies.Present
        if (present) manager.flush()
        present
    }

    suspend fun clearIgneous() = mutate {
        manager.setCookie(urlEx, Cookie(KEY_IGNEOUS, "", maxAge = 0, domain = urlEx.host, path = "/"))
        manager.flush()
    }

    suspend fun installLoginCookies(staged: LoginCookies) = mutate {
        check(identityCookies() == IdentityCookies.Missing) { "An existing session must be kept or explicitly signed out" }
        val writes = staged.writes.filter { (url, cookie) ->
            url.protocol == URLProtocol.HTTPS &&
                (url.host == urlE.host || url.host == forums.host) && cookie.name != KEY_UTMP_NAME
        }
        val installedIdentity = mutableListOf<Pair<Url, Cookie>>()
        try {
            for ((url, cookie) in writes) {
                if (cookie.name in authenticationCookies) installedIdentity.add(url to cookie)
                manager.setCookie(url, cookie)
            }
            for ((url, cookie) in identityRefreshWrites()) {
                installedIdentity.add(url to cookie)
                manager.setCookie(url, cookie)
            }
            check(identityCookies() == IdentityCookies.Present) { "The login did not establish a session" }
            manager.flush()
        } catch (failure: Exception) {
            for ((url, cookie) in installedIdentity.asReversed()) {
                runCatching { manager.setCookie(url, cookie.copy(value = "", maxAge = 0, expires = null)) }
                    .onFailure { failure.addSuppressed(it) }
            }
            runCatching { manager.flush() }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    private fun identityPair(url: Url): Pair<String, String>? {
        val cookies = manager.getCookies(url) ?: return null
        val id = cookies[KEY_IPB_MEMBER_ID]?.takeIf { it.isNotBlank() } ?: return null
        val hash = cookies[KEY_IPB_PASS_HASH]?.takeIf { it.isNotBlank() } ?: return null
        return id to hash
    }

    private fun identityRefreshWrites(): List<Pair<Url, Cookie>> {
        val source = identityPair(urlE) ?: identityPair(forums) ?: identityPair(urlEx) ?: return emptyList()
        return buildList {
            if (identityPair(urlE) == null) {
                add(urlE to identityCookie(KEY_IPB_MEMBER_ID, source.first, DOMAIN_E))
                add(urlE to identityCookie(KEY_IPB_PASS_HASH, source.second, DOMAIN_E))
            }
            if (identityPair(urlEx) == null) {
                add(urlEx to identityCookie(KEY_IPB_MEMBER_ID, source.first, DOMAIN_EX))
                add(urlEx to identityCookie(KEY_IPB_PASS_HASH, source.second, DOMAIN_EX))
            }
        }
    }

    private fun identityCookie(name: String, value: String, domain: String) = Cookie(
        name = name,
        value = value,
        encoding = CookieEncoding.RAW,
        maxAge = IDENTITY_MAX_AGE_SECONDS,
        domain = domain,
        path = "/",
        secure = true,
        httpOnly = true,
    )

    private suspend fun <T> mutate(block: suspend () -> T): T = mutations.withLock {
        // Once submitted, WebView cannot cancel a mutation. Keep the lock until its callback.
        withContext(NonCancellable) { block() }
    }

    fun getUserId() = manager.getCookies(urlE)?.get(KEY_IPB_MEMBER_ID)

    fun getHathPerks() = manager.getCookies(urlE)?.get("hath_perks")?.substringBefore('-')

    fun getIdentityCookies(): List<Pair<String, String?>> {
        val eCookies = manager.getCookies(urlE)
        val exCookies = manager.getCookies(urlEx)
        return listOf(
            KEY_IPB_MEMBER_ID to eCookies?.get(KEY_IPB_MEMBER_ID),
            KEY_IPB_PASS_HASH to eCookies?.get(KEY_IPB_PASS_HASH),
            KEY_IGNEOUS to exCookies?.get(KEY_IGNEOUS),
        )
    }

    fun isCloudflareBypassed() = sequenceOf(urlE, urlEx, forums).any { manager.getCookies(it)?.containsKey("cf_clearance") == true }

    fun flush() = manager.flush()

    // See https://github.com/Ehviewer-Overhauled/Ehviewer/issues/873
    override suspend fun addCookie(requestUrl: Url, cookie: Cookie) {
        if (cookie.name != KEY_UTMP_NAME) {
            mutate { manager.setCookie(requestUrl, cookie) }
        }
    }

    override fun close() = Unit

    override suspend fun get(requestUrl: Url): List<Cookie> {
        val cookies = manager.getCookies(requestUrl).orEmpty().map { Cookie(it.key, it.value) }
        return if (requestUrl.host == urlE.host) cookies + tipsCookie else cookies
    }
}

class LoginCookies : CookiesStorage {
    private val storage = AcceptAllCookiesStorage()
    internal val writes = mutableListOf<Pair<Url, Cookie>>()

    override suspend fun get(requestUrl: Url) = storage.get(requestUrl)

    override suspend fun addCookie(requestUrl: Url, cookie: Cookie) {
        storage.addCookie(requestUrl, cookie)
        writes.add(requestUrl to cookie)
    }

    override fun close() = storage.close()
}
