package com.hippo.ehviewer.coil

import coil3.disk.DiskCache
import coil3.imageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult

/**
 * Drop a corrupt thumbCache entry after a decode failure and retry once.
 *
 * Coil's EngineInterceptor turns decoder exceptions into [ErrorResult] and
 * leaves the disk-cache file in place. A truncated or non-image entry would
 * otherwise keep showing 加载失败 / 加载一半 until the user clears the cache.
 */
object ThumbCacheHealInterceptor : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        return loadWithThumbCacheHeal(
            diskCacheKey = request.thumbDiskCacheKey(),
            diskCache = request.context.imageLoader.diskCache,
            load = { chain.proceed() },
            decodeFailure = { result -> (result as? ErrorResult)?.throwable },
        )
    }
}

internal fun ImageRequest.thumbDiskCacheKey(): String? = diskCacheKey ?: (data as? String)

internal suspend fun <T> loadWithThumbCacheHeal(
    diskCacheKey: String?,
    diskCache: DiskCache?,
    load: suspend () -> T,
    decodeFailure: (T) -> Throwable?,
): T {
    val first = load()
    val failure = decodeFailure(first) ?: return first
    if (!isThumbImageDecodeFailure(failure)) return first
    val key = diskCacheKey ?: return first
    val cache = diskCache ?: return first
    if (!cache.remove(key)) return first
    return load()
}

internal fun isThumbImageDecodeFailure(throwable: Throwable): Boolean {
    var current: Throwable? = throwable
    val seen = HashSet<Throwable>()
    while (current != null && seen.add(current)) {
        if (current.javaClass.name == "android.graphics.ImageDecoder\$DecodeException") {
            return true
        }
        val message = current.message.orEmpty()
        if (message.contains("Failed to create image decoder", ignoreCase = true) ||
            message.contains("BitmapFactory returned a null bitmap") ||
            message.contains("Unable to create a decoder that supports") ||
            message.contains("Input contained an error", ignoreCase = true) ||
            message.contains("Input was incomplete", ignoreCase = true)
        ) {
            return true
        }
        current = current.cause
    }
    return false
}
