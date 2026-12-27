package com.hippo.ehviewer.coil

import coil3.disk.DiskCache
import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbCacheProtectionTest {
    @Test
    fun cachesOnlySuccessfulImageResponses() {
        assertTrue(isCacheableThumbResponse(200, "image/webp"))
        assertTrue(isCacheableThumbResponse(200, "image/jpeg; charset=binary"))
        assertTrue(isCacheableThumbResponse(206, "application/octet-stream"))
        assertTrue(isCacheableThumbResponse(200, null))
        assertFalse(isCacheableThumbResponse(404, "image/webp"))
        assertFalse(isCacheableThumbResponse(403, "text/html"))
        assertFalse(isCacheableThumbResponse(500, "image/webp"))
        assertFalse(isCacheableThumbResponse(304, "image/webp"))
        assertFalse(isCacheableThumbResponse(200, "text/html"))
        assertFalse(isCacheableThumbResponse(200, "application/json"))
        assertFalse(isCacheableThumbContentType("text/plain"))
    }

    @Test
    fun skipsIdentityLengthCheckWhenBodyIsEncoded() {
        val encoded = response(
            headers = headers(
                "Content-Length" to "12",
                "Content-Encoding" to "gzip",
            ),
        )
        assertNull(encoded.expectedIdentityContentLength())

        val identity = response(
            headers = headers(
                "Content-Length" to "12",
                "Content-Encoding" to "identity",
            ),
        )
        assertEquals(12L, identity.expectedIdentityContentLength())
    }

    @Test
    fun matchingContentLengthIsAccepted() = runBlocking {
        val payload = byteArrayOf(1, 2, 3, 4)
        val body = ContentLengthVerifyingResponseBody(ByteArrayBody(payload), payload.size.toLong())
        val sink = Buffer()
        body.writeTo(sink)
        assertArrayEquals(payload, sink.readByteArray())
    }

    @Test
    fun truncatedContentLengthIsRejected() = runBlocking {
        val body = ContentLengthVerifyingResponseBody(ByteArrayBody(byteArrayOf(1, 2, 3)), 8)
        val failure = runCatching { body.writeTo(Buffer()) }.exceptionOrNull()
        assertTrue(failure is IOException && failure.message?.contains("Truncated response") == true)
    }

    @Test
    fun truncatedFileWriteIsRejected() = runBlocking {
        val directory = createTempDirectory("thumb-cache-length")
        try {
            val path = directory.toOkioPath() / "cover.webp"
            val body = ContentLengthVerifyingResponseBody(ByteArrayBody(byteArrayOf(9, 8, 7)), 10)
            val failure = runCatching { body.writeTo(FileSystem.SYSTEM, path) }.exceptionOrNull()
            assertTrue(failure is IOException && failure.message?.contains("wrote 3 bytes") == true)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun networkClientRejectsTruncatedBodiesBeforeCacheCommit() = runBlocking {
        val client = ThumbNetworkClient(
            FakeNetworkClient(
                response(
                    headers = headers("Content-Length" to "16", "Content-Type" to "image/webp"),
                    body = ByteArrayBody(ByteArray(7) { it.toByte() }),
                ),
            ),
        )
        val failure = runCatching {
            client.executeRequest(NetworkRequest(url = "https://s.exhentai.org/cover.webp")) { response ->
                response.body!!.writeTo(Buffer())
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException && failure.message?.contains("Content-Length 16") == true)
    }

    @Test
    fun decodeFailureEvictsCorruptThumbCacheAndRetriesOnce() = runBlocking {
        val directory = createTempDirectory("thumb-cache-heal")
        val cache = DiskCache.Builder()
            .directory(directory.toOkioPath())
            .maxSizeBytes(1024 * 1024)
            .build()
        try {
            val key = "w/02/881/72712-ad2cgkm1.webp"
            cache.write(key, byteArrayOf(0x00, 0x01, 0x02))
            assertTrue(cache.openSnapshot(key)!!.use { true })

            var attempts = 0
            val result = loadWithThumbCacheHeal(
                diskCacheKey = key,
                diskCache = cache,
                load = {
                    attempts++
                    if (attempts == 1) {
                        "decode-failed"
                    } else {
                        cache.write(key, byteArrayOf(0x52, 0x49, 0x46, 0x46))
                        "recovered"
                    }
                },
                decodeFailure = { value ->
                    if (value == "decode-failed") {
                        RuntimeException("Failed to create image decoder with message 'unimplemented'Input contained an error.")
                    } else {
                        null
                    }
                },
            )

            assertEquals("recovered", result)
            assertEquals(2, attempts)
            cache.openSnapshot(key)!!.use { snapshot ->
                val bytes = FileSystem.SYSTEM.read(snapshot.data) { readByteArray() }
                assertArrayEquals(byteArrayOf(0x52, 0x49, 0x46, 0x46), bytes)
            }
        } finally {
            cache.shutdown()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun networkErrorsDoNotEvictThumbCacheOrRetry() = runBlocking {
        val directory = createTempDirectory("thumb-cache-keep")
        val cache = DiskCache.Builder()
            .directory(directory.toOkioPath())
            .maxSizeBytes(1024 * 1024)
            .build()
        try {
            val key = "cover-key"
            val original = byteArrayOf(1, 2, 3, 4)
            cache.write(key, original)
            var attempts = 0
            val result = loadWithThumbCacheHeal(
                diskCacheKey = key,
                diskCache = cache,
                load = {
                    attempts++
                    "http-failed"
                },
                decodeFailure = { IOException("unexpected end of stream") },
            )
            assertEquals("http-failed", result)
            assertEquals(1, attempts)
            cache.openSnapshot(key)!!.use { snapshot ->
                val bytes = FileSystem.SYSTEM.read(snapshot.data) { readByteArray() }
                assertArrayEquals(original, bytes)
            }
        } finally {
            cache.shutdown()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun foldDecodeExceptionMessageIsTreatedAsDecodeFailure() {
        val error = RuntimeException(
            "android.graphics.ImageDecoder\$DecodeException: Failed to create image decoder with message 'unimplemented'Input contained an error.",
        )
        assertTrue(isThumbImageDecodeFailure(error))
        assertTrue(isThumbImageDecodeFailure(RuntimeException("wrapper", error)))
        assertFalse(isThumbImageDecodeFailure(IOException("timeout")))
    }
}

private fun headers(vararg pairs: Pair<String, String>): NetworkHeaders {
    val builder = NetworkHeaders.Builder()
    pairs.forEach { (key, value) -> builder[key] = value }
    return builder.build()
}

private fun response(
    code: Int = 200,
    headers: NetworkHeaders = NetworkHeaders.EMPTY,
    body: NetworkResponseBody? = null,
) = NetworkResponse(code = code, headers = headers, body = body)

private class ByteArrayBody(private val bytes: ByteArray) : NetworkResponseBody {
    override suspend fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }

    override suspend fun writeTo(fileSystem: FileSystem, path: Path) {
        fileSystem.write(path) { write(bytes) }
    }

    override fun close() = Unit
}

private class FakeNetworkClient(private val response: NetworkResponse) : NetworkClient {
    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (response: NetworkResponse) -> T,
    ): T = block(response)
}

private fun DiskCache.write(key: String, bytes: ByteArray) {
    val editor = openEditor(key) ?: error("Unable to edit $key")
    try {
        fileSystem.write(editor.data) { write(bytes) }
        editor.commit()
    } catch (error: Throwable) {
        editor.abort()
        throw error
    }
}
