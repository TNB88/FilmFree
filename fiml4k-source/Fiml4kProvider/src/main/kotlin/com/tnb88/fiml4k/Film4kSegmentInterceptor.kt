package com.tnb88.fiml4k

import android.util.Log
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.ByteString.Companion.decodeHex

internal object Film4kSegmentInterceptor : Interceptor {
    private val prefixLengths = ConcurrentHashMap<String, Long>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val key = original.url.toString()
        var range = ByteRange.parse(original.header("Range"))
        var prefixLength = prefixLengths[key]
        Log.i(TAG, "request host=${original.url.host} range=${original.header("Range")} cachedPrefix=$prefixLength")

        // The player may first seek into a wrapped media resource. Learn its small PNG prefix,
        // then shift the requested byte range so the player sees offsets relative to the MP4.
        if (range != null && prefixLength == null && range.start > 0) {
            prefixLength = discoverPrefix(original)
            if (prefixLength != null) prefixLengths[key] = prefixLength
        }

        val request = if (range != null && prefixLength != null) {
            original.withRange(range.shift(prefixLength))
        } else original

        var response = try {
            chain.proceed(request)
        } catch (error: IOException) {
            // Re-resolve only a media CDN transport failure through Android's normal DNS.
            if (request.method != "GET" || !request.url.host.endsWith(".tiktokcdn.com") ||
                chain.call().isCanceled() || (error !is ConnectException &&
                    error !is SocketTimeoutException && error !is UnknownHostException)
            ) throw error
            recoveryClient.newCall(request).execute()
        }

        val body = response.body ?: return response
        val isPngResponse = body.contentType()?.let { it.type == "image" && it.subtype == "png" } == true
        Log.i(TAG, "response code=${response.code} contentType=${body.contentType()} contentRange=${response.header("Content-Range")} length=${body.contentLength()} requestRange=${request.header("Range")} wrapped=$isPngResponse prefix=$prefixLength")
        if (!isPngResponse) {
            return if (response.code == 206 && prefixLength != null && range != null) {
                response.withMp4Range(prefixLength)
            } else response
        }

        val source = body.source()
        if (response.code == 200) {
            val offset = segmentOffset(source.peek()) ?: return response
            prefixLengths[key] = offset
            Log.i(TAG, "strip full response offset=$offset length=${body.contentLength()}")
            return response.withMp4Body(offset)
        }

        if (response.code != 206) return response
        val contentRange = ContentRange.parse(response.header("Content-Range")) ?: return response

        // If we already shifted this range, the response begins directly at the MP4 offset.
        if (prefixLength != null && range != null) {
            return response.withMp4Range(prefixLength)
        }

        if (contentRange.start != 0L) return response
        val offset = segmentOffset(source.peek()) ?: return response
        prefixLengths[key] = offset

        // Expand a finite first range by the wrapper size, otherwise stripping the prefix would
        // return fewer bytes than the player requested.
        if (contentRange.end != null && range?.end != null) {
            Log.i(TAG, "retry first finite range end=${range.end} wrapper=$offset")
            response.close()
            val expanded = original.withRange(ByteRange(0, range.end + offset))
            response = recoveryClient.newCall(expanded).execute()
            val expandedBody = response.body ?: return response
            val expandedOffset = segmentOffset(expandedBody.source().peek()) ?: return response
            Log.i(TAG, "strip retried range offset=$expandedOffset contentRange=${response.header("Content-Range")} length=${expandedBody.contentLength()}")
            return response.withMp4Body(expandedOffset)
        }
        return response.withMp4Body(offset)
    }

    private fun discoverPrefix(request: Request): Long? {
        val probe = request.newBuilder().header("Range", "bytes=0-4095").build()
        return try {
            recoveryClient.newCall(probe).execute().use { response ->
                val body = response.body ?: return null
                if (response.code !in 200..206 ||
                    body.contentType()?.let { it.type == "image" && it.subtype == "png" } != true
                ) return null
                segmentOffset(body.source().peek())
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun Request.withRange(range: ByteRange): Request = newBuilder()
        .header("Range", "bytes=${range.start}-${range.end ?: ""}")
        .build()

    private fun Response.withMp4Body(offset: Long): Response {
        val body = body ?: return this
        val source = body.source()
        source.skip(offset)
        val remaining = body.contentLength().takeIf { it >= offset }?.minus(offset) ?: -1
        val type = "video/mp4".toMediaType()
        val builder = newBuilder()
            .removeHeader("Content-Length")
            .header("Content-Type", type.toString())
            .body(object : ResponseBody() {
                override fun contentType() = type
                override fun contentLength() = remaining
                override fun source() = source
            })
        header("Content-Range")?.let { header ->
            ContentRange.parse(header)?.let { contentRange ->
                builder.header("Content-Range", contentRange.shift(-offset).toHeader())
            }
        }
        return builder.build()
    }

    private fun Response.withMp4Range(offset: Long): Response {
        val range = ContentRange.parse(header("Content-Range")) ?: return this
        val adjusted = range.shift(-offset)
        if (adjusted.start < 0 || adjusted.end?.let { it < adjusted.start } == true) return this
        return newBuilder()
            .header("Content-Type", "video/mp4")
            .header("Content-Range", adjusted.toHeader())
            .build()
    }

    // Probe without consuming bytes. Ordinary PNGs and unrecognized data pass through unchanged.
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

    private data class ByteRange(val start: Long, val end: Long?) {
        fun shift(amount: Long) = ByteRange(start + amount, end?.plus(amount))

        companion object {
            fun parse(value: String?): ByteRange? {
                val match = RANGE.matchEntire(value ?: return null) ?: return null
                return ByteRange(match.groupValues[1].toLong(), match.groupValues[2].takeIf(String::isNotEmpty)?.toLong())
            }
        }
    }

    private data class ContentRange(val start: Long, val end: Long?, val total: String) {
        fun shift(amount: Long) = ContentRange(start + amount, end?.plus(amount), total.toLongOrNull()?.plus(amount)?.toString() ?: total)
        fun toHeader() = "bytes $start-${end ?: ""}/$total"

        companion object {
            fun parse(value: String?): ContentRange? {
                val match = CONTENT_RANGE.matchEntire(value ?: return null) ?: return null
                return ContentRange(match.groupValues[1].toLong(), match.groupValues[2].toLong(), match.groupValues[3])
            }
        }
    }

    private val PNG = "89504e470d0a1a0a".decodeHex()
    private const val TAG = "Film4kSegment"
    private val RANGE = Regex("bytes=(\\d+)-(\\d*)")
    private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)")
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
