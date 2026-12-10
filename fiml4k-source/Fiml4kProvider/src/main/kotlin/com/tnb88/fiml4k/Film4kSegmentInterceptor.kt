package com.tnb88.fiml4k

import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.ByteString.Companion.decodeHex
import org.json.JSONObject

internal object Film4kSegmentInterceptor : Interceptor {
    private data class WrapperInfo(val offset: Long, val mediaType: MediaType)

    private val wrappers = ConcurrentHashMap<String, WrapperInfo>()
    private val stickyHostIp = ConcurrentHashMap<String, String>()
    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val pinnedClients = ConcurrentHashMap<String, OkHttpClient>()
    private val fastlyIps by lazy { CopyOnWriteArrayList(INITIAL_FASTLY_IPS) }
    private val dohStarted = AtomicBoolean(false)

    override fun intercept(chain: Interceptor.Chain): Response {
        triggerDohDiscoveryOnce()
        val original = chain.request()
        val key = original.url.toString()
        val range = ByteRange.parse(original.header("Range"))
        var wrapper = wrappers[key]
        Log.i(TAG, "request host=${original.url.host} range=${original.header("Range")} cachedPrefix=${wrapper?.offset}")

        // The player may first seek into a wrapped media resource. Learn its small PNG prefix,
        // then shift the requested byte range so the player sees offsets relative to the media.
        if (range != null && wrapper == null && range.start > 0) {
            wrapper = discoverPrefix(original)
            if (wrapper != null) wrappers[key] = wrapper
        }

        val request = if (range != null && wrapper != null) {
            original.withRange(range.shift(wrapper.offset))
        } else original

        var response = executeWithFailover(request, chain)
        val body = response.body ?: return response

        if (response.code == 200) {
            val pathLower = response.request.url.encodedPath.lowercase(Locale.US)
            val ct = body.contentType()
            if (pathLower.endsWith(".m3u8") || ct?.subtype?.contains("mpegurl", ignoreCase = true) == true) {
                val text = body.string()
                val normalized = try {
                    normalizeMasterPlaylist(text)
                } catch (t: Throwable) {
                    Log.w(TAG, "normalizeMasterPlaylist failed", t)
                    text
                }
                val outType = ct ?: "application/vnd.apple.mpegurl; charset=utf-8".toMediaType()
                val outBody = normalized.toByteArray(Charsets.UTF_8).toResponseBody(outType)
                return response.newBuilder()
                    .removeHeader("Content-Encoding")
                    .header("Content-Type", outType.toString())
                    .header("Content-Length", outBody.contentLength().toString())
                    .body(outBody)
                    .build()
            }
            if (pathLower.endsWith(".vtt") || ct?.subtype?.contains("vtt", ignoreCase = true) == true) {
                val text = body.string()
                val cleaned = try {
                    cleanWebVtt(text)
                } catch (t: Throwable) {
                    Log.w(TAG, "cleanWebVtt failed", t)
                    text
                }
                val outType = ct ?: "text/vtt; charset=utf-8".toMediaType()
                val outBody = cleaned.toByteArray(Charsets.UTF_8).toResponseBody(outType)
                return response.newBuilder()
                    .removeHeader("Content-Encoding")
                    .header("Content-Type", outType.toString())
                    .header("Content-Length", outBody.contentLength().toString())
                    .body(outBody)
                    .build()
            }
        }

        val isPngResponse = body.contentType()?.let { it.type == "image" && it.subtype == "png" } == true
        Log.i(
            TAG,
            "response code=${response.code} contentType=${body.contentType()} contentRange=${response.header("Content-Range")} length=${body.contentLength()} requestRange=${request.header("Range")} wrapped=$isPngResponse prefix=${wrapper?.offset}"
        )
        if (!isPngResponse) {
            return if (response.code == 206 && wrapper != null && range != null) {
                response.withMediaRange(wrapper.offset, wrapper.mediaType)
            } else response
        }

        val source = body.source()
        if (response.code == 200) {
            val probed = probeWrapper(source.peek()) ?: return response
            wrappers[key] = probed
            Log.i(TAG, "strip full response offset=${probed.offset} type=${probed.mediaType} length=${body.contentLength()}")
            return response.withMediaBody(probed.offset, probed.mediaType)
        }

        if (response.code != 206) return response
        val contentRange = ContentRange.parse(response.header("Content-Range")) ?: return response

        // If we already shifted this range, the response begins directly at the media offset.
        if (wrapper != null && range != null) {
            return response.withMediaRange(wrapper.offset, wrapper.mediaType)
        }

        if (contentRange.start != 0L) return response
        val probed = probeWrapper(source.peek()) ?: return response
        wrappers[key] = probed

        // Expand a finite first range by the wrapper size, otherwise stripping the prefix would
        // return fewer bytes than the player requested.
        if (contentRange.end != null && range?.end != null) {
            Log.i(TAG, "retry first finite range end=${range.end} wrapper=${probed.offset}")
            response.close()
            val expanded = original.withRange(ByteRange(0, range.end + probed.offset))
            response = executeWithFailover(expanded, null)
            val expandedBody = response.body ?: return response
            val expandedProbed = probeWrapper(expandedBody.source().peek()) ?: return response
            Log.i(
                TAG,
                "strip retried range offset=${expandedProbed.offset} contentRange=${response.header("Content-Range")} length=${expandedBody.contentLength()}"
            )
            return response.withMediaBody(expandedProbed.offset, expandedProbed.mediaType)
        }
        return response.withMediaBody(probed.offset, probed.mediaType)
    }

    private fun executeWithFailover(request: Request, chain: Interceptor.Chain?): Response {
        val host = request.url.host.lowercase(Locale.US)
        if (host.endsWith(".tiktokcdn.com") && request.method == "GET") {
            return executeTiktokWithFailover(request, host, chain)
        }
        if (isFilm4kHost(host)) {
            return executeFilm4kWithFailover(request, host, chain)
        }
        return proceedOrRecover(request, chain)
    }

    private fun proceedOrRecover(request: Request, chain: Interceptor.Chain?): Response {
        if (chain == null) {
            return recoveryClient.newCall(request).execute()
        }
        return try {
            chain.proceed(request)
        } catch (error: IOException) {
            if (request.method != "GET" || chain.call().isCanceled()) throw error
            recoveryClient.newCall(request).execute()
        }
    }

    private fun executeFilm4kWithFailover(request: Request, host: String, chain: Interceptor.Chain?): Response {
        var lastError: IOException? = null
        var response: Response? = null
        try {
            response = if (chain != null) chain.proceed(request) else recoveryClient.newCall(request).execute()
            if (!shouldRetryHttp(response.code)) {
                return response
            }
            Log.w(TAG, "Film4K host $host returned HTTP ${response.code}, retrying")
            response.close()
            response = null
        } catch (error: IOException) {
            if (request.method != "GET" || (chain != null && chain.call().isCanceled())) throw error
            lastError = error
        }

        if (request.method != "GET") {
            if (lastError != null) throw lastError
            return recoveryClient.newCall(request).execute()
        }

        try {
            val sameHostRetry = recoveryClient.newCall(request).execute()
            if (!shouldRetryHttp(sameHostRetry.code)) {
                return sameHostRetry
            }
            sameHostRetry.close()
        } catch (error: IOException) {
            lastError = error
        }

        for (altHost in alternateFilm4kHosts(host)) {
            if (chain != null && chain.call().isCanceled()) break
            val altUrl = request.url.newBuilder().host(altHost).build()
            val altReqBuilder = request.newBuilder().url(altUrl)
            val ref = request.header("Referer")
            if (ref != null && ref.contains(host, ignoreCase = true)) {
                altReqBuilder.header("Referer", ref.replace(host, altHost, ignoreCase = true))
            }
            val altReq = altReqBuilder.build()
            Log.i(TAG, "Failing over Film4K origin $host -> $altHost")
            try {
                val altRes = recoveryClient.newCall(altReq).execute()
                if (!shouldRetryHttp(altRes.code)) {
                    return altRes
                }
                response?.close()
                response = altRes
            } catch (error: IOException) {
                lastError = error
            }
        }

        if (response != null) return response
        if (lastError != null) throw lastError
        return recoveryClient.newCall(request).execute()
    }

    private fun executeTiktokWithFailover(request: Request, host: String, chain: Interceptor.Chain?): Response {
        var failedStickyIp: String? = null
        var lastResponse: Response? = null
        var lastError: IOException? = null

        val stickyIp = stickyHostIp[host]
        if (stickyIp != null && !isInCooldown(stickyIp)) {
            try {
                val res = pinnedClient(stickyIp).newCall(request).execute()
                if (!shouldRetryHttp(res.code)) {
                    return res
                }
                if (shouldCooldown(res.code)) markCooldown(stickyIp)
                stickyHostIp.remove(host, stickyIp)
                failedStickyIp = stickyIp
                lastResponse = res
            } catch (error: IOException) {
                markCooldown(stickyIp)
                stickyHostIp.remove(host, stickyIp)
                failedStickyIp = stickyIp
                lastError = error
            }
        }

        val isP19 = host.startsWith("p19-")
        if (!isP19) {
            try {
                val res = if (chain != null) chain.proceed(request) else recoveryClient.newCall(request).execute()
                if (!shouldRetryHttp(res.code)) {
                    lastResponse?.close()
                    return res
                }
                lastResponse?.close()
                lastResponse = res
            } catch (error: IOException) {
                if (chain != null && chain.call().isCanceled()) {
                    lastResponse?.close()
                    throw error
                }
                lastError = error
                try {
                    val res2 = recoveryClient.newCall(request).execute()
                    if (!shouldRetryHttp(res2.code)) {
                        lastResponse?.close()
                        return res2
                    }
                    lastResponse?.close()
                    lastResponse = res2
                } catch (error2: IOException) {
                    lastError = error2
                }
            }
        }

        val candidates = buildFastlyCandidates(failedStickyIp)
        val waveSize = 4
        var i = 0
        while (i < candidates.size) {
            if (chain != null && chain.call().isCanceled()) break
            val end = minOf(candidates.size, i + waveSize)
            val wave = candidates.subList(i, end)
            val waveWin = raceFastlyWave(request, wave)
            if (waveWin.winner != null) {
                lastResponse?.close()
                if (waveWin.winningIp != null) {
                    stickyHostIp[host] = waveWin.winningIp
                    Log.i(TAG, "Fastly POP win ${waveWin.winningIp} for $host")
                }
                return waveWin.winner
            }
            if (waveWin.lastError != null) lastError = waveWin.lastError
            i += waveSize
        }

        if (isP19 && (chain == null || !chain.call().isCanceled())) {
            try {
                val res = if (chain != null) chain.proceed(request) else recoveryClient.newCall(request).execute()
                if (!shouldRetryHttp(res.code)) {
                    lastResponse?.close()
                    return res
                }
                lastResponse?.close()
                return res
            } catch (error: IOException) {
                lastError = error
            }
        }

        if (lastResponse != null) return lastResponse
        throw (lastError ?: IOException("All Fastly CDN attempts failed for $host"))
    }

    private data class WaveOutcome(val winner: Response?, val winningIp: String?, val lastError: IOException?)

    private fun raceFastlyWave(request: Request, ips: List<String>): WaveOutcome {
        val won = AtomicBoolean(false)
        val winner = AtomicReference<Response?>()
        val winningIp = AtomicReference<String?>()
        val lastError = AtomicReference<IOException?>()
        val pending = AtomicInteger(ips.size)
        val done = CountDownLatch(1)
        val activeCalls = CopyOnWriteArrayList<Call>()

        for (ip in ips) {
            racePool.execute {
                if (won.get()) {
                    if (pending.decrementAndGet() == 0) done.countDown()
                    return@execute
                }
                val call = pinnedClient(ip).newCall(request)
                activeCalls.add(call)
                try {
                    val res = call.execute()
                    if (!shouldRetryHttp(res.code)) {
                        if (won.compareAndSet(false, true)) {
                            winner.set(res)
                            winningIp.set(ip)
                            done.countDown()
                            for (other in activeCalls) {
                                if (other !== call) other.cancel()
                            }
                        } else {
                            res.close()
                        }
                    } else {
                        if (shouldCooldown(res.code)) markCooldown(ip)
                        res.close()
                        if (pending.decrementAndGet() == 0) done.countDown()
                    }
                } catch (error: IOException) {
                    if (!won.get()) {
                        markCooldown(ip)
                        lastError.compareAndSet(null, error)
                    }
                    if (pending.decrementAndGet() == 0) done.countDown()
                }
            }
        }

        try {
            done.await(9, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return WaveOutcome(winner.get(), winningIp.get(), lastError.get())
    }

    private fun pinnedClient(ip: String): OkHttpClient {
        pinnedClients[ip]?.let { return it }
        val built = recoveryClient.newBuilder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName(ip))
            })
            .build()
        return pinnedClients.putIfAbsent(ip, built) ?: built
    }

    private fun buildFastlyCandidates(excludeIp: String?): List<String> {
        val active = mutableListOf<String>()
        val cooled = mutableListOf<String>()
        for (ip in fastlyIps) {
            if (ip == excludeIp) continue
            if (isInCooldown(ip)) cooled += ip else active += ip
        }
        if (active.isEmpty() && cooled.isNotEmpty()) {
            cooldownUntil.clear()
            return cooled
        }
        return active + cooled
    }

    private fun isInCooldown(ip: String): Boolean {
        val until = cooldownUntil[ip] ?: return false
        if (System.currentTimeMillis() < until) return true
        cooldownUntil.remove(ip, until)
        return false
    }

    private fun markCooldown(ip: String) {
        cooldownUntil[ip] = System.currentTimeMillis() + COOLDOWN_MS
    }

    private fun shouldRetryHttp(code: Int): Boolean = code == 429 || code == 500 || code == 502 || code == 503 || code == 504

    private fun shouldCooldown(code: Int): Boolean = code == 429 || code == 502 || code == 503 || code == 504

    private fun triggerDohDiscoveryOnce() {
        if (!dohStarted.compareAndSet(false, true)) return
        racePool.execute {
            queryDoh("https://dns.google/resolve?name=bytedance.map.fastly.net&type=A", null)
            queryDoh("https://cloudflare-dns.com/dns-query?name=bytedance.map.fastly.net&type=A", "application/dns-json")
        }
    }

    private fun queryDoh(url: String, acceptHeader: String?) {
        try {
            val reqBuilder = Request.Builder().url(url).get()
            if (acceptHeader != null) reqBuilder.header("Accept", acceptHeader)
            dohClient.newCall(reqBuilder.build()).execute().use { res ->
                if (!res.isSuccessful) return
                val body = res.body?.string() ?: return
                val ans = JSONObject(body).optJSONArray("Answer") ?: return
                for (i in 0 until ans.length()) {
                    val rec = ans.optJSONObject(i) ?: continue
                    if (rec.optInt("type", 0) == 1) {
                        val ip = rec.optString("data", "").trim()
                        if (IPV4_REGEX.matches(ip) && ip != BAD_FASTLY_IP && !fastlyIps.contains(ip)) {
                            if (fastlyIps.addIfAbsent(ip)) {
                                Log.i(TAG, "DoH added Fastly POP IP: $ip")
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun discoverPrefix(request: Request): WrapperInfo? {
        val probe = request.newBuilder().header("Range", "bytes=0-4095").build()
        return try {
            executeWithFailover(probe, null).use { response ->
                val body = response.body ?: return null
                if (response.code !in 200..206 ||
                    body.contentType()?.let { it.type == "image" && it.subtype == "png" } != true
                ) return null
                probeWrapper(body.source().peek())
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun Request.withRange(range: ByteRange): Request = newBuilder()
        .header("Range", "bytes=${range.start}-${range.end ?: ""}")
        .build()

    private fun Response.withMediaBody(offset: Long, mediaType: MediaType): Response {
        val body = body ?: return this
        val source = body.source()
        source.skip(offset)
        val remaining = body.contentLength().takeIf { it >= offset }?.minus(offset) ?: -1L
        val builder = newBuilder()
            .header("Content-Type", mediaType.toString())
            .body(object : ResponseBody() {
                override fun contentType() = mediaType
                override fun contentLength() = remaining
                override fun source() = source
            })
        if (remaining >= 0L) {
            builder.header("Content-Length", remaining.toString())
        } else {
            builder.removeHeader("Content-Length")
        }
        header("Content-Range")?.let { header ->
            ContentRange.parse(header)?.let { contentRange ->
                builder.header("Content-Range", contentRange.shiftClamp(-offset).toHeader())
            }
        }
        return builder.build()
    }

    private fun Response.withMediaRange(offset: Long, mediaType: MediaType): Response {
        val range = ContentRange.parse(header("Content-Range")) ?: return this
        val adjusted = range.shiftClamp(-offset)
        return newBuilder()
            .header("Content-Type", mediaType.toString())
            .header("Content-Range", adjusted.toHeader())
            .build()
    }

    // Probe without consuming bytes. Ordinary PNGs and unrecognized data pass through unchanged.
    internal fun segmentOffset(source: BufferedSource): Long? = probeWrapper(source)?.offset

    private fun probeWrapper(source: BufferedSource): WrapperInfo? {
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
                val first4 = box.readInt()
                val boxSize = first4.toLong() and 0xffffffffL
                val second4 = box.readInt()
                if (boxSize >= 8 && second4 in MP4_BOXES) {
                    return WrapperInfo(offset, "video/mp4".toMediaType())
                }
                val tsPeek = source.peek()
                if (tsPeek.request(189)) {
                    val b0 = tsPeek.readByte().toInt() and 0xff
                    tsPeek.skip(187)
                    val b188 = tsPeek.readByte().toInt() and 0xff
                    if (b0 == 0x47 && b188 == 0x47) {
                        return WrapperInfo(offset, "video/mp2t".toMediaType())
                    }
                }
                return null
            }
        }
        return null
    }

    private data class AudioTrackLine(
        val index: Int,
        val line: String,
        val lang: String,
        val channels: Int,
        val isDefault: Boolean,
    )

    internal fun normalizeMasterPlaylist(playlist: String): String {
        val rawLines = playlist.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val hasStreamInf = rawLines.any { it.trim().startsWith("#EXT-X-STREAM-INF:") }
        val hasAudioMedia = rawLines.any {
            val t = it.trim()
            t.startsWith("#EXT-X-MEDIA:") && t.contains("TYPE=AUDIO")
        }
        val cleaned = rawLines.map { line ->
            if (line.trim().startsWith("#")) line.replace(Regex("(?i)\\s*-\\s*FILM4K\\.PL"), "") else line
        }.toMutableList()

        if (!hasStreamInf || !hasAudioMedia) {
            return cleaned.joinToString("\n")
        }

        val aacGroups = mutableSetOf<String>()
        for (line in cleaned) {
            val t = line.trim()
            if (!t.startsWith("#EXT-X-STREAM-INF:")) continue
            val attrs = parseHlsAttrs(t.removePrefix("#EXT-X-STREAM-INF:"))
            val codecs = attrs["CODECS"]
            val audioGroup = attrs["AUDIO"]
            if (!audioGroup.isNullOrEmpty() && codecs?.contains("mp4a.", ignoreCase = true) == true) {
                aacGroups += audioGroup
            }
        }

        val byGroup = linkedMapOf<String, MutableList<AudioTrackLine>>()
        for (i in cleaned.indices) {
            val t = cleaned[i].trim()
            if (!t.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = parseHlsAttrs(t.removePrefix("#EXT-X-MEDIA:"))
            if (!"AUDIO".equals(attrs["TYPE"], ignoreCase = true)) continue
            val groupId = attrs["GROUP-ID"] ?: ""
            val lang = attrs["LANGUAGE"]?.trim()?.lowercase(Locale.US) ?: ""
            val channels = parseChannels(attrs["CHANNELS"])
            val isDefault = "YES".equals(attrs["DEFAULT"], ignoreCase = true)
            byGroup.getOrPut(groupId) { mutableListOf() }.add(AudioTrackLine(i, cleaned[i], lang, channels, isDefault))
        }

        val updated = arrayOfNulls<String>(cleaned.size)
        for (i in cleaned.indices) updated[i] = cleaned[i]
        var changed = false

        for ((groupId, items) in byGroup) {
            val stereo = mutableListOf<AudioTrackLine>()
            val multi = mutableListOf<AudioTrackLine>()
            val stereoLangs = mutableSetOf<String>()
            var hadAnyDefault = false
            for (item in items) {
                if (item.isDefault) hadAnyDefault = true
                if (item.channels <= 2) {
                    stereo += item
                    if (item.lang.isNotEmpty()) stereoLangs += item.lang
                } else {
                    multi += item
                }
            }
            if (stereo.isEmpty() || multi.isEmpty()) continue

            val isAacGroup = aacGroups.contains(groupId)
            val replacement = mutableListOf<String>()
            var stereoHasDefault = false
            for (item in stereo) {
                if (item.isDefault) stereoHasDefault = true
                replacement += item.line
            }
            if (hadAnyDefault && !stereoHasDefault && replacement.isNotEmpty()) {
                var promoted = setHlsAttr(replacement[0], "DEFAULT", "YES")
                promoted = setHlsAttr(promoted, "AUTOSELECT", "YES")
                replacement[0] = promoted
            }
            for (item in multi) {
                if (isAacGroup && (item.lang.isEmpty() || stereoLangs.contains(item.lang))) {
                    continue
                }
                var demoted = setHlsAttr(item.line, "DEFAULT", "NO")
                demoted = setHlsAttr(demoted, "AUTOSELECT", "NO")
                replacement += demoted
            }
            changed = true
            for (k in items.indices) {
                updated[items[k].index] = if (k < replacement.size) replacement[k] else null
            }
        }
        if (changed) Log.i(TAG, "Normalized master audio tracks (preferred stereo AAC)")
        return updated.filterNotNull().joinToString("\n")
    }

    private fun parseHlsAttrs(attrSegment: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (m in HLS_ATTR_REGEX.findAll(attrSegment)) {
            val key = m.groupValues[1]
            val quoted = m.groupValues[3]
            val valStr = if (quoted.isNotEmpty() || m.groupValues[2].startsWith("\"")) quoted else m.groupValues[2]
            map[key] = valStr
        }
        return map
    }

    private fun parseChannels(channelsVal: String?): Int {
        if (channelsVal.isNullOrEmpty()) return 2
        val digits = channelsVal.takeWhile { it in '0'..'9' }
        return digits.toIntOrNull()?.takeIf { it > 0 } ?: 2
    }

    private fun setHlsAttr(line: String, key: String, value: String): String {
        val regex = Regex("([:,])" + Regex.escape(key) + "=(\"[^\"]*\"|[^,]*)")
        val m = regex.find(line)
        return if (m != null) {
            line.replaceRange(m.range, "${m.groupValues[1]}$key=$value")
        } else {
            "$line,$key=$value"
        }
    }

    internal fun cleanWebVtt(raw: String): String {
        val vtt = if (raw.startsWith('\uFEFF')) raw.substring(1) else raw
        val normalized = vtt.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val out = StringBuilder(normalized.length)
        var i = 0
        var wroteHeader = false
        while (i < lines.size) {
            val line = lines[i]
            if (line.contains("-->")) break
            if (i + 1 < lines.size && lines[i + 1].contains("-->") && line.trim().all { it in '0'..'9' } && line.trim().isNotEmpty()) break
            out.append(line).append('\n')
            if (line.trim().isNotEmpty()) wroteHeader = true
            i++
        }
        if (!wroteHeader) {
            out.setLength(0)
            out.append("WEBVTT\n")
        }
        if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
        if (out.length < 2 || out[out.length - 2] != '\n') out.append('\n')

        while (i < lines.size) {
            while (i < lines.size && lines[i].trim().isEmpty()) i++
            if (i >= lines.size) break
            var idLine: String? = null
            val timingLine: String
            if (lines[i].contains("-->")) {
                timingLine = lines[i++]
            } else if (i + 1 < lines.size && lines[i + 1].contains("-->")) {
                idLine = lines[i]
                timingLine = lines[i + 1]
                i += 2
            } else {
                out.append(lines[i++]).append('\n')
                continue
            }

            val payload = StringBuilder()
            while (i < lines.size) {
                val cur = lines[i]
                if (cur.trim().isEmpty()) {
                    i++
                    break
                }
                if (cur.contains("-->")) break
                if (i + 1 < lines.size && lines[i + 1].contains("-->") && cur.trim().all { it in '0'..'9' } && cur.trim().isNotEmpty()) break
                if (payload.isNotEmpty()) payload.append('\n')
                payload.append(cur)
                i++
            }
            val body = payload.toString()
            if (!isPromoCue(body)) {
                if (idLine != null) out.append(idLine).append('\n')
                out.append(timingLine).append('\n')
                if (body.isNotEmpty()) out.append(body).append('\n')
                out.append('\n')
            }
        }
        return out.toString()
    }

    private fun isPromoCue(payload: String): Boolean {
        if (payload.isEmpty()) return false
        val plain = payload.replace(Regex("<[^>]*>"), " ")
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()
        return plain.contains("film4k") ||
            plain.contains("fiml4k") ||
            plain.contains("bạn đang xem phim tại") ||
            plain.contains("ban dang xem phim tai") ||
            plain.contains("chúc bạn xem phim vui vẻ") ||
            plain.contains("chuc ban xem phim vui ve")
    }

    private val FILM4K_HOSTS = listOf("fiml4k.fun", "film4k.net", "film4k.pl")

    private fun isFilm4kHost(host: String): Boolean {
        val clean = host.lowercase(Locale.US).removePrefix("www.")
        return clean in FILM4K_HOSTS
    }

    private fun alternateFilm4kHosts(host: String): List<String> {
        val clean = host.lowercase(Locale.US).removePrefix("www.")
        return FILM4K_HOSTS.filterNot { it == clean }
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
        fun shiftClamp(amount: Long): ContentRange {
            val adjStart = (start + amount).coerceAtLeast(0L)
            val adjEnd = end?.let { (it + amount).coerceAtLeast(adjStart) }
            val adjTotal = total.toLongOrNull()?.let { (it + amount).coerceAtLeast(0L).toString() } ?: total
            return ContentRange(adjStart, adjEnd, adjTotal)
        }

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
    private const val COOLDOWN_MS = 30_000L
    private const val BAD_FASTLY_IP = "140.248.130.73"
    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val HLS_ATTR_REGEX = Regex("([A-Z0-9-]+)=(\"([^\"]*)\"|[^,]*)")
    private val RANGE = Regex("bytes=(\\d+)-(\\d*)")
    private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)")
    private val INITIAL_FASTLY_IPS = listOf(
        "146.75.46.73",
        "146.75.82.73",
        "151.101.2.133",
        "151.101.194.133",
        "146.75.94.73",
        "199.232.70.73",
        "199.232.82.73",
        "199.232.114.73",
        "151.101.66.133",
        "151.101.130.133",
        "146.75.78.73",
    )
    private val recoveryClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private val dohClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }
    private val racePool by lazy {
        Executors.newCachedThreadPool { r ->
            Thread(r, "Film4kFastlyRace").apply { isDaemon = true }
        }
    }
    private const val IEND = 0x49454e44
    private const val MAX_HEADER = 1_048_576L
    private val MP4_BOXES = setOf(0x66747970, 0x73747970, 0x6d6f6f66, 0x6d6f6f76, 0x73696478)
}
