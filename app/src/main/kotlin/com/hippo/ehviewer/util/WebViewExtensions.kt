package com.hippo.ehviewer.util

import android.annotation.SuppressLint
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.hippo.ehviewer.ktor.CHROME_MOBILE_USER_AGENT
import com.hippo.ehviewer.ktor.chromeClientHints
import com.hippo.ehviewer.ktor.webViewVersionName

@SuppressLint("SetJavaScriptEnabled")
fun WebView.setDefaultSettings() {
    with(settings) {
        builtInZoomControls = true
        displayZoomControls = false
        javaScriptEnabled = true
        domStorageEnabled = true

        // Forum login answers with a Cloudflare challenge and critical client hints.
        // A Chrome UA whose metadata still says "Android WebView" keeps that challenge spinning.
        userAgentString = CHROME_MOBILE_USER_AGENT
        applyChromeClientHints()
    }
    // Turnstile runs in a challenges.cloudflare.com frame and needs third-party cookies.
    val cookies = CookieManager.getInstance()
    cookies.setAcceptCookie(true)
    cookies.setAcceptThirdPartyCookies(this, true)
}

private fun WebSettings.applyChromeClientHints() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
    val hints = chromeClientHints(
        webViewVersionName = webViewVersionName,
        androidRelease = Build.VERSION.RELEASE,
        model = Build.MODEL,
        primaryAbi = Build.SUPPORTED_ABIS.firstOrNull(),
    )
    val brands = hints.brands.map { brand ->
        UserAgentMetadata.BrandVersion.Builder()
            .setBrand(brand.name)
            .setMajorVersion(brand.majorVersion)
            .setFullVersion(brand.fullVersion)
            .build()
    }
    val metadata = UserAgentMetadata.Builder()
        .setBrandVersionList(brands)
        .setFullVersion(hints.fullVersion)
        .setPlatform("Android")
        .setPlatformVersion(hints.platformVersion)
        .setArchitecture(hints.architecture)
        .setModel(hints.model)
        .setMobile(true)
        // androidx stringifies this integer into sec-ch-ua-bitness. 0 would omit the hint.
        .setBitness(if (hints.bitness64) 64 else 32)
        .setWow64(false)
    if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) {
        metadata.setFormFactors(listOf(UserAgentMetadata.FORM_FACTOR_MOBILE))
    }
    WebSettingsCompat.setUserAgentMetadata(this, metadata.build())
}
