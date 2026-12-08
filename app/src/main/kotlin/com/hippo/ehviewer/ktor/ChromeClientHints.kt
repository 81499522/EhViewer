package com.hippo.ehviewer.ktor

internal data class ChromeBrand(
    val name: String,
    val majorVersion: String,
    val fullVersion: String,
)

internal data class ChromeClientHints(
    val majorVersion: String,
    val fullVersion: String,
    val platformVersion: String,
    val model: String,
    val architecture: String,
    val bitness64: Boolean,
    val brands: List<ChromeBrand>,
)

/**
 * High-entropy hints that match [CHROME_MOBILE_USER_AGENT].
 * The UA string stays in Chrome's reduced form; client hints carry the real WebView version and device.
 */
internal fun chromeClientHints(
    webViewVersionName: String,
    androidRelease: String,
    model: String,
    primaryAbi: String?,
): ChromeClientHints {
    val full = webViewVersionName.substringBefore(' ').ifBlank { "0.0.0.0" }
    val major = full.substringBefore('.').ifBlank { "0" }
    return ChromeClientHints(
        majorVersion = major,
        fullVersion = full,
        platformVersion = chromePlatformVersion(androidRelease),
        model = model.ifBlank { "K" },
        architecture = if (primaryAbi?.startsWith("x86") == true) "x86" else "arm",
        bitness64 = primaryAbi?.contains("64") == true,
        brands = listOf(
            ChromeBrand("Chromium", major, full),
            ChromeBrand("Google Chrome", major, full),
            ChromeBrand("Not-A.Brand", "99", "99.0.0.0"),
        ),
    )
}

internal fun chromePlatformVersion(androidRelease: String): String {
    val release = androidRelease.substringBefore(' ').ifBlank { "10" }
    return when (release.count { it == '.' }) {
        0 -> "$release.0.0"
        1 -> "$release.0"
        else -> release
    }
}
