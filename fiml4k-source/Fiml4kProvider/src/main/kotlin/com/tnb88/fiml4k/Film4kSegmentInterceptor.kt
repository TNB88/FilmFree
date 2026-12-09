package com.tnb88.fiml4k

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.ByteString.Companion.decodeHex

internal object Film4kSegmentInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = try {
            chain.proceed(request)
        } catch (error: java.io.IOException) {
            // Re-resolve only a media CDN transport failure through Android's normal DNS.
            // HTTP errors from the CDN continue to reach the player as-is.
            if (request.method != "GET" || !request.url.host.endsWith(".tiktokcdn.com") ||
                chain.call().isCanceled() || (error !is ConnectException &&
                    error !is SocketTimeoutException && error !is UnknownHostException)
            ) throw error
            recoveryClient.newCall(request).execute()
        }
        val body = response.body ?: return response
        if (response.code != 200 || body.contentType()?.let { it.type != "image" || it.subtype != "png" } != false) {
            return response
        }
        val source = body.source()
        val prefixLength = segmentOffset(source.peek()) ?: return response
        source.skip(prefixLength)
        val remaining = body.contentLength().takeIf { it >= prefixLength }?.minus(prefixLength) ?: -1
        val type = "video/mp4".toMediaType()
        return response.newBuilder()
            .removeHeader("Content-Length")
            .header("Content-Type", type.toString())
            .body(object : ResponseBody() {
                override fun contentType() = type
                override fun contentLength() = remaining
                override fun source() = source
            }).build()
    }

    // The site's player reads the media appended to a small PNG header.
    // Probe without consuming the response so ordinary PNGs pass through unchanged.
    internal fun segmentOffset(source: BufferedSource): Long? {
        if (!source.rangeEquals(0, PNG)) return null
        source.skip(PNG.size.toLong())
        var offset = PNG.size.toLong()
        while (offset + 12 <= MAX_HEADER && source.request(12)) {
            val length = source.readInt().toLong() and 0xffffffffL
            val type = source.readInt()
            offset += 12 + length
            if (offset > MAX_HEADER || !source.request(length + 4)) return null
            source.skip(length + 4)
            if (type == IEND) {
                if (length != 0L || !source.request(8)) return null
                val box = source.peek()
                val boxSize = box.readInt().toLong() and 0xffffffffL
                return offset.takeIf { boxSize >= 8 && box.readInt() in MP4_BOXES }
            }
        }
        return null
    }

    private val PNG = "89504e470d0a1a0a".decodeHex()
    private val recoveryClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
    private const val IEND = 0x49454e44
    private const val MAX_HEADER = 1_048_576L
    private val MP4_BOXES = setOf(0x66747970, 0x73747970, 0x6d6f6f66, 0x6d6f6f76, 0x73696478)
}
