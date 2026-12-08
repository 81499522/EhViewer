package com.hippo.ehviewer.ktor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromeClientHintsTest {
    @Test
    fun hintsCarryTheWebViewVersionAndDeviceFieldsChromeSendsAfterCriticalCh() {
        val hints = chromeClientHints(
            webViewVersionName = "131.0.6778.135",
            androidRelease = "15",
            model = "SM-F956B",
            primaryAbi = "arm64-v8a",
        )
        assertEquals("131", hints.majorVersion)
        assertEquals("131.0.6778.135", hints.fullVersion)
        assertEquals("15.0.0", hints.platformVersion)
        assertEquals("SM-F956B", hints.model)
        assertEquals("arm", hints.architecture)
        assertTrue(hints.bitness64)
        assertEquals(listOf("Chromium", "Google Chrome", "Not-A.Brand"), hints.brands.map { it.name })
        assertEquals("131.0.6778.135", hints.brands.first { it.name == "Google Chrome" }.fullVersion)
        assertTrue(hints.brands.all { it.majorVersion.isNotBlank() && it.fullVersion.isNotBlank() })
    }

    @Test
    fun hintsCoverOlderReleasesAndThirtyTwoBitX86() {
        val hints = chromeClientHints(
            webViewVersionName = "120.0.6099.230 extra",
            androidRelease = "8.1",
            model = "",
            primaryAbi = "x86",
        )
        assertEquals("120", hints.majorVersion)
        assertEquals("120.0.6099.230", hints.fullVersion)
        assertEquals("8.1.0", hints.platformVersion)
        assertEquals("K", hints.model)
        assertEquals("x86", hints.architecture)
        assertFalse(hints.bitness64)
        assertEquals("10.0.0", chromePlatformVersion("10"))
        assertEquals("14.0.0", chromePlatformVersion("14.0.0"))
    }
}
