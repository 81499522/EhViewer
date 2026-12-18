package com.hippo.ehviewer.client

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbUrlTest {
    @Test
    fun exHentaiWebpCoverKeepsTheWPathAndRefererHasAPath() {
        val key = "w/02/881/72712-ad2cgkm1.webp"
        assertEquals(
            "https://s.exhentai.org/w/02/881/72712-ad2cgkm1.webp",
            keyToUrl(key, exSite = true),
        )
        assertEquals("https://exhentai.org/", thumbReferer(exSite = true))
        assertEquals(
            "https://ehgt.org/w/02/881/72712-ad2cgkm1.webp",
            keyToUrl(key, exSite = false),
        )
        assertEquals("https://e-hentai.org/", thumbReferer(exSite = false))
    }
}
