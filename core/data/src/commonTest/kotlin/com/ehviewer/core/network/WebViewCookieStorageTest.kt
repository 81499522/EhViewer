package com.ehviewer.core.network

import io.ktor.http.Cookie
import io.ktor.http.Url
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class WebViewCookieStorageTest {
    private val gallery = Url("https://e-hentai.org/")
    private val forum = Url("https://forums.e-hentai.org/index.php")

    @Test
    fun writesAndClearWaitForCompletionEvenWhenWriterIsCancelled() = runBlocking {
        val manager = FakeCookieManager()
        val storage = WebViewCookieStorage(manager)
        val write = launch(start = CoroutineStart.UNDISPATCHED) {
            storage.addCookie(gallery, Cookie("sample", "value", domain = gallery.host, path = "/"))
        }
        val writeCallback = manager.pending.await()
        assertFalse(write.isCompleted)
        manager.pending = CompletableDeferred()
        write.cancel()
        val clear = launch(start = CoroutineStart.UNDISPATCHED) { storage.removeAllCookies() }
        assertFalse(manager.pending.isCompleted)
        writeCallback(true)
        write.join()
        val clearCallback = manager.pending.await()
        assertFalse(clear.isCompleted)
        assertFalse(manager.flushed)
        clearCallback(false)
        clear.join()
        assertTrue(manager.flushed)
        assertTrue(write.isCancelled)
    }

    @Test
    fun stagedFailureRollsBackAndNeverClearsAnExistingIdentity() = runBlocking {
        val manager = FakeCookieManager()
        val storage = WebViewCookieStorage(manager)
        val staged = LoginCookies()
        staged.addCookie(forum, Cookie("ipb_member_id", "fixture", domain = gallery.host))
        staged.addCookie(forum, Cookie("ipb_pass_hash", "fixture", domain = gallery.host))
        val install = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<IllegalStateException> { storage.installLoginCookies(staged) }
        }
        for (success in listOf(true, false, true, true)) {
            val callback = manager.pending.await()
            manager.pending = CompletableDeferred()
            callback(success)
        }
        install.await()
        assertEquals(IdentityCookies.Missing, storage.identityCookies())
        manager.seedHostOnly(gallery.host, "ipb_member_id", "existing")
        assertEquals(IdentityCookies.Incomplete, storage.identityCookies())
        assertFailsWith<IllegalStateException> { storage.installLoginCookies(staged) }
        assertFalse(manager.pending.isCompleted)
        assertEquals("existing", manager.getCookies(gallery).getValue("ipb_member_id"))
        Unit
    }

    @Test
    fun forumHostIdentityIsCopiedOntoGalleryDomains() = runBlocking {
        val manager = FakeCookieManager(completeImmediately = true)
        val storage = WebViewCookieStorage(manager)
        manager.seed("forums.e-hentai.org", "ipb_member_id", "7")
        manager.seed("forums.e-hentai.org", "ipb_pass_hash", "abc")
        assertEquals(IdentityCookies.Incomplete, storage.identityCookies())

        assertTrue(storage.publishIdentityCookies())

        assertEquals(IdentityCookies.Present, storage.identityCookies())
        assertEquals("7", manager.getCookies(gallery).getValue("ipb_member_id"))
        assertEquals("abc", manager.getCookies(gallery).getValue("ipb_pass_hash"))
        assertEquals("abc", manager.getCookies(Url("https://exhentai.org/")).getValue("ipb_pass_hash"))
        assertEquals("7", manager.getCookies(forum).getValue("ipb_member_id"))
        assertTrue(manager.flushed)
    }

    @Test
    fun partialForumIdentityIsNotPromoted() = runBlocking {
        val manager = FakeCookieManager(completeImmediately = true)
        val storage = WebViewCookieStorage(manager)
        manager.seedHostOnly(forum.host, "ipb_member_id", "7")

        assertFalse(storage.publishIdentityCookies())

        assertEquals(IdentityCookies.Incomplete, storage.identityCookies())
        assertNull(manager.getCookies(gallery)["ipb_member_id"])
        assertFalse(manager.flushed)
    }

    @Test
    fun passwordLoginPromotesForumHostCookies() = runBlocking {
        val manager = FakeCookieManager(completeImmediately = true)
        val storage = WebViewCookieStorage(manager)
        val staged = LoginCookies()
        staged.addCookie(forum, Cookie("ipb_member_id", "7", domain = forum.host, path = "/"))
        staged.addCookie(forum, Cookie("ipb_pass_hash", "abc", domain = forum.host, path = "/"))

        storage.installLoginCookies(staged)

        assertEquals(IdentityCookies.Present, storage.identityCookies())
        assertEquals("abc", manager.getCookies(gallery).getValue("ipb_pass_hash"))
        assertEquals("7", manager.getCookies(Url("https://exhentai.org/")).getValue("ipb_member_id"))
        assertTrue(manager.flushed)
    }

    @Test
    fun presentGalleryIdentityIsLeftInPlace() = runBlocking {
        val manager = FakeCookieManager(completeImmediately = true)
        val storage = WebViewCookieStorage(manager)
        manager.seed(gallery.host, "ipb_member_id", "7")
        manager.seed(gallery.host, "ipb_pass_hash", "abc")
        manager.seed("exhentai.org", "ipb_member_id", "7")
        manager.seed("exhentai.org", "ipb_pass_hash", "abc")

        assertTrue(storage.publishIdentityCookies())

        assertEquals(0, manager.writes)
        assertEquals("abc", manager.getCookies(gallery).getValue("ipb_pass_hash"))
    }

    @Test
    fun forumCloudflareClearanceCountsAsBypassed() {
        val manager = FakeCookieManager(completeImmediately = true)
        val storage = WebViewCookieStorage(manager)
        assertFalse(storage.isCloudflareBypassed())
        manager.seedHostOnly(forum.host, "cf_clearance", "token")
        assertTrue(storage.isCloudflareBypassed())
    }

    @Test
    fun webViewCookieHeaderKeepsTheRawValueAndRequestUrlHasAPath() {
        val header = webViewSetCookieHeader(
            Cookie(
                name = "ipb_pass_hash",
                value = "abc",
                domain = ".e-hentai.org",
                path = "/",
                maxAge = 10,
                secure = true,
                httpOnly = true,
            ),
        )
        assertFalse(header.contains("\$x-enc"))
        assertTrue(header.contains("ipb_pass_hash=abc"))
        assertTrue(header.contains("Domain=.e-hentai.org"))
        assertTrue(header.contains("Max-Age=10"))
        assertTrue(header.contains("Secure"))
        assertTrue(header.contains("HttpOnly"))
        assertEquals("https://e-hentai.org/", cookieRequestUrl(gallery))
        assertEquals("https://forums.e-hentai.org/index.php", cookieRequestUrl(forum))
    }

    @Test
    fun cancelledCallbackWaitIgnoresLateCompletion() = runBlocking {
        lateinit var complete: (Boolean) -> Unit
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitCookieCallback { complete = it }
            error("Cancelled callback resumed the caller")
        }
        waiter.cancelAndJoin()
        complete(true)
    }

    private class FakeCookieManager(
        private val completeImmediately: Boolean = false,
    ) : CookieManager {
        private val jars = mutableMapOf<String, MutableMap<String, String>>()
        private val hostOnly = mutableSetOf<String>()
        var pending = CompletableDeferred<(Boolean) -> Unit>()
        var flushed = false
        var writes = 0

        fun seed(domain: String, name: String, value: String) {
            jars.getOrPut(domain) { mutableMapOf() }[name] = value
        }

        fun seedHostOnly(host: String, name: String, value: String) {
            seed(host, name, value)
            hostOnly += host
        }

        override fun getCookies(url: Url): Map<String, String> {
            val merged = linkedMapOf<String, String>()
            jars.forEach { (domain, values) ->
                val normalized = domain.trimStart('.')
                val matches = if (domain in hostOnly) {
                    url.host == normalized
                } else {
                    url.host == normalized || url.host.endsWith(".$normalized")
                }
                if (matches) merged.putAll(values)
            }
            return merged
        }

        override suspend fun setCookie(url: Url, cookie: Cookie) {
            if (!completeImmediately) check(awaitCookieCallback { pending.complete(it) })
            writes++
            val domain = cookie.domain ?: url.host
            val jar = jars.getOrPut(domain) { mutableMapOf() }
            if (cookie.domain == null) hostOnly += domain
            if (cookie.maxAge == 0) jar.remove(cookie.name) else jar[cookie.name] = cookie.value
        }

        override suspend fun removeAllCookies() {
            if (!completeImmediately) awaitCookieCallback { pending.complete(it) }
            jars.clear()
            hostOnly.clear()
        }

        override suspend fun prepare() = Unit

        override fun flush() {
            flushed = true
        }
    }
}
