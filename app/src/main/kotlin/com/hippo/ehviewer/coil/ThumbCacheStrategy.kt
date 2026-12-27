package com.hippo.ehviewer.coil

import coil3.network.CacheStrategy
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options

private const val HTTP_NOT_MODIFIED = 304

/**
 * Disk-cache policy for gallery covers and previews.
 *
 * Coil's default strategy also stores some non-2xx responses (for example 404) and
 * does not inspect Content-Type. A cached HTML error page or other non-image body
 * then fails decoding on every later load. Only successful image responses are
 * written, and previously cached failures are ignored so the next request goes
 * back to the network.
 */
object ThumbCacheStrategy : CacheStrategy {
    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult = if (cacheResponse.isCacheableThumbResponse()) {
        CacheStrategy.ReadResult(cacheResponse)
    } else {
        CacheStrategy.ReadResult(networkRequest)
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult {
        if (networkResponse.code == HTTP_NOT_MODIFIED && cacheResponse != null) {
            if (!cacheResponse.isCacheableThumbResponse()) {
                return CacheStrategy.WriteResult.DISABLED
            }
            val combinedHeaders = cacheResponse.headers.overlay(networkResponse.headers)
            return CacheStrategy.WriteResult(networkResponse.copy(headers = combinedHeaders, body = null))
        }
        return if (networkResponse.isCacheableThumbResponse()) {
            CacheStrategy.WriteResult(networkResponse)
        } else {
            CacheStrategy.WriteResult.DISABLED
        }
    }
}

internal fun NetworkResponse.isCacheableThumbResponse(): Boolean = isCacheableThumbResponse(code, headers["Content-Type"])

internal fun isCacheableThumbResponse(code: Int, contentType: String?): Boolean {
    if (code !in 200 until 300) return false
    return isCacheableThumbContentType(contentType)
}

internal fun NetworkHeaders.overlay(other: NetworkHeaders): NetworkHeaders {
    val builder = newBuilder()
    for ((key, values) in other.asMap()) {
        builder[key] = values
    }
    return builder.build()
}

internal fun isCacheableThumbContentType(contentType: String?): Boolean {
    val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    if (mime.isEmpty()) return true
    if (mime.startsWith("image/")) return true
    return mime == "application/octet-stream" || mime == "binary/octet-stream"
}
