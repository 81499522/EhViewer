package com.hippo.ehviewer.coil

import coil3.network.NetworkClient
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import java.io.IOException
import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.ForwardingSink
import okio.Path
import okio.buffer

/**
 * Reject truncated image bodies before Coil can commit them to [thumbCache].
 *
 * Coil 3.6.3's NetworkFetcher writes the response body to disk and commits the
 * editor without comparing Content-Length to the bytes actually stored. A
 * dropped connection can therefore leave a WebP with an intact header that
 * later renders as a half-loaded cover.
 */
internal class ThumbNetworkClient(
    private val delegate: NetworkClient,
) : NetworkClient {
    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (response: NetworkResponse) -> T,
    ): T = delegate.executeRequest(request) { response ->
        block(response.withVerifiedContentLength())
    }
}

internal fun NetworkResponse.withVerifiedContentLength(): NetworkResponse {
    val body = body ?: return this
    val expected = expectedIdentityContentLength() ?: return this
    return copy(body = ContentLengthVerifyingResponseBody(body, expected))
}

internal fun NetworkResponse.expectedIdentityContentLength(): Long? {
    val encoding = headers["Content-Encoding"]?.trim().orEmpty()
    if (encoding.isNotEmpty() && !encoding.equals("identity", ignoreCase = true)) {
        return null
    }
    return headers["Content-Length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
}

internal class ContentLengthVerifyingResponseBody(
    private val delegate: NetworkResponseBody,
    private val expectedLength: Long,
) : NetworkResponseBody {
    override suspend fun writeTo(sink: BufferedSink) {
        val counting = CountingSink(sink)
        val buffered = counting.buffer()
        delegate.writeTo(buffered)
        buffered.flush()
        checkWrittenLength(counting.bytesWritten, expectedLength)
    }

    override suspend fun writeTo(fileSystem: FileSystem, path: Path) {
        delegate.writeTo(fileSystem, path)
        val actual = fileSystem.metadataOrNull(path)?.size ?: -1L
        checkWrittenLength(actual, expectedLength)
    }

    override fun close() {
        delegate.close()
    }
}

internal fun checkWrittenLength(actual: Long, expected: Long) {
    if (actual != expected) {
        throw IOException("Truncated response: Content-Length $expected but wrote $actual bytes")
    }
}

private class CountingSink(delegate: BufferedSink) : ForwardingSink(delegate) {
    var bytesWritten: Long = 0L
        private set

    override fun write(source: Buffer, byteCount: Long) {
        super.write(source, byteCount)
        bytesWritten += byteCount
    }
}
