package com.tnb88.fiml4k

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import org.json.JSONArray
import org.json.JSONObject

class Fiml4kProvider : MainAPI() {
    override var name = "Film4K"
    override var mainUrl = "https://fiml4k.fun"
    override var lang = "vi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf(
        "" to "Mới cập nhật",
        "type=movie&sort=updatedAt" to "Phim lẻ mới",
        "type=tv&sort=updatedAt" to "Phim bộ mới",
        "type=movie&sort=views" to "Phim lẻ xem nhiều",
        "type=tv&sort=views" to "Phim bộ xem nhiều",
        "type=movie&sort=score" to "Phim lẻ điểm cao",
        "type=tv&sort=score" to "Phim bộ điểm cao",
        "genre=Phim Hành Động" to "Phim hành động",
        "genre=Phim Hài" to "Phim hài",
        "genre=Phim Chính Kịch" to "Phim chính kịch",
        "genre=Phim Kinh Dị" to "Phim kinh dị",
        "genre=Phim Hoạt Hình" to "Phim hoạt hình",
    )

    private val domainLock = Mutex()
    private var refreshAt = 0L

    private suspend fun origin(): HttpUrl = domainLock.withLock {
        val now = System.currentTimeMillis()
        if (now >= refreshAt) {
            val updated = try {
                val result = app.get(DOMAIN_FILE, timeout = 5)
                if (result.code != 200) null else result.text.trim().toHttpUrlOrNull()?.takeIf {
                    it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
                        it.encodedPath == "/" && it.query == null && it.fragment == null
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            if (updated != null) mainUrl = updated.toString().trimEnd('/')
            refreshAt = now + if (updated == null) 60_000 else 600_000
        }
        mainUrl.toHttpUrl()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val host = origin()
        val url = endpoint(host, "home").newBuilder().addQueryParameter("page", page.toString())
        request.data.split('&').forEach { parameter ->
            val pair = parameter.split('=', limit = 2)
            if (pair.size == 2 && pair[0].isNotBlank()) url.addQueryParameter(pair[0], pair[1])
        }
        val response = fetch(url.build())
        val items = cards(response, host)
        return newHomePageResponse(request.name, items, items.isNotEmpty() && response.optBoolean("more"))
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val host = origin()
        val url = endpoint(host, "home").newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("page", page.toString())
            .build()
        val response = fetch(url)
        val items = cards(response, host)
        return newSearchResponseList(items, items.isNotEmpty() && response.optBoolean("more"))
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = slug(url) ?: return null
        val host = origin()
        val response = fetch(endpoint(host, "title", slug))
        val movie = response.optJSONObject("movie") ?: return null
        val title = movie.localized("title") ?: return null
        val canonical = page(host, "movie", slug)
        val poster = artwork(host, movie.localized("poster"))
        val background = artwork(host, movie.localized("backdrop"))
        val year = movie.positiveInt("year")
        val description = movie.localized("overview")
        val genres = (movie.optJSONObject("genres")?.optJSONArray("vi")
            ?: movie.optJSONObject("genres")?.optJSONArray("en")).strings()
        if (movie.optString("mediaType") == "tv") {
            val episodes = response.optJSONArray("episodes").objects().mapNotNull { info ->
                val number = info.positiveInt("episode") ?: return@mapNotNull null
                val seasonNumber = info.optInt("season", 1).takeIf { it >= 0 } ?: 1
                val episodeUrl = page(host, "watch", slug).toHttpUrl().newBuilder()
                    .addQueryParameter("season", seasonNumber.toString())
                    .addQueryParameter("episode", number.toString())
                    .build().toString()
                newEpisode(episodeUrl, initializer = {
                    name = info.localized("title")
                    episode = number
                    season = seasonNumber
                    posterUrl = artwork(host, info.localized("still")) ?: poster
                    this.description = info.localized("overview")
                }, fix = false)
            }
            return newTvSeriesLoadResponse(title, canonical, TvType.TvSeries, episodes) {
                posterUrl = poster
                backgroundPosterUrl = background
                this.year = year
                plot = description
                tags = genres
            }
        }
        return newMovieLoadResponse(title, canonical, TvType.Movie, page(host, "watch", slug)) {
            posterUrl = poster
            backgroundPosterUrl = background
            this.year = year
            plot = description
            tags = genres
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val slug = slug(data) ?: return false
        val request = data.toHttpUrlOrNull() ?: return false
        val host = origin()
        val response = fetch(endpoint(host, "watch", slug))
        val episodeNumber = request.queryParameter("episode")?.toIntOrNull()
        val seasonNumber = request.queryParameter("season")?.toIntOrNull() ?: 1
        val sources = if (episodeNumber == null) {
            response.optJSONArray("sources")
        } else {
            response.optJSONArray("episodes").objects().firstOrNull {
                it.optInt("season", 1) == seasonNumber && it.optInt("episode") == episodeNumber
            }?.optJSONArray("sources")
        }
        val referer = page(host, "watch", slug)
        var count = 0
        val seen = mutableSetOf<String>()
        for (source in sources.objects()) {
            val stream = artwork(host, source.localized("url")) ?: continue
            val path = stream.toHttpUrl().encodedPath
            val kind = when {
                path.endsWith(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                path.endsWith(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                else -> continue
            }
            if (!seen.add(stream)) continue
            val label = source.localized("label") ?: "Máy chủ ${count + 1}"
            callback(newExtractorLink(name, "$name · $label", stream, kind) {
                this.referer = referer
                quality = Qualities.Unknown.value
            })
            count++
        }
        return count > 0
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor =
        Film4kSegmentInterceptor

    private suspend fun fetch(url: HttpUrl): JSONObject {
        var lastError: Exception? = null
        var lastCode: Int? = null
        try {
            val result = app.get(url.toString(), headers = mapOf("Accept" to "application/json"), timeout = 15)
            if (result.code in 200..299) return JSONObject(result.text)
            lastCode = result.code
            if (result.code != 429 && result.code < 500) {
                throw IllegalStateException("Film4K trả về HTTP ${result.code}")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            lastError = error
        }

        for (altHost in alternateFilm4kHosts(url.host)) {
            try {
                val altUrl = url.newBuilder().host(altHost).build()
                val retry = app.get(altUrl.toString(), headers = mapOf("Accept" to "application/json"), timeout = 15)
                if (retry.code in 200..299) return JSONObject(retry.text)
                lastCode = retry.code
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
            }
        }
        if (lastError != null) throw lastError
        throw IllegalStateException("Film4K trả về HTTP ${lastCode ?: 503}")
    }

    private fun cards(data: JSONObject, host: HttpUrl): List<SearchResponse> =
        data.optJSONArray("list").objects().mapNotNull { movie ->
            val slug = movie.localized("slug")?.takeIf(SLUG::matches) ?: return@mapNotNull null
            val title = movie.localized("title") ?: return@mapNotNull null
            val url = page(host, "movie", slug)
            val poster = artwork(host, movie.localized("poster"))
            val year = movie.positiveInt("year")
            val cardTitle = movie.cardTitle(title)
            val quality = movie.cardQuality()
            if (movie.optString("mediaType") == "tv") {
                newTvSeriesSearchResponse(cardTitle, url, TvType.TvSeries) {
                    posterUrl = poster
                    this.year = year
                    this.quality = quality
                    episodes = movie.positiveInt("epCount") ?: movie.positiveInt("epTotal")
                }
            } else {
                newMovieSearchResponse(cardTitle, url, TvType.Movie) {
                    posterUrl = poster
                    this.year = year
                    this.quality = quality
                }
            }
        }.distinctBy { it.url }

    private fun slug(url: String): String? {
        val path = url.toHttpUrlOrNull()?.pathSegments ?: return null
        if (path.size != 2 || path.first() !in setOf("movie", "watch")) return null
        return path.last().takeIf(SLUG::matches)
    }
}

private const val DOMAIN_FILE = "https://raw.githubusercontent.com/TNB88/FilmFree/main/domainfiml4k.txt"
private val SLUG = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,180}")

private val FILM4K_HOSTS = listOf("fiml4k.fun", "film4k.net", "film4k.pl")

private fun alternateFilm4kHosts(host: String): List<String> {
    val clean = host.lowercase().removePrefix("www.")
    return FILM4K_HOSTS.filterNot { it == clean }
}

private fun endpoint(host: HttpUrl, route: String, slug: String? = null): HttpUrl =
    host.newBuilder().addPathSegment("api").addPathSegment(route).apply {
        if (slug != null) addPathSegment(slug)
    }.build()

private fun page(host: HttpUrl, route: String, slug: String): String =
    host.newBuilder().addPathSegment(route).addPathSegment(slug).build().toString()

private fun artwork(origin: HttpUrl, value: String?): String? =
    value?.let(origin::resolve)?.takeIf { it.isHttps }?.toString()

private fun JSONObject.positiveInt(key: String): Int? = optInt(key).takeIf { it > 0 }

private fun JSONObject.cardTitle(title: String): String {
    val labels = mutableListOf<String>()
    if (optString("viDub") == "true") labels += "Lồng tiếng"
    if (optString("viSubs") == "true") labels += "Phụ đề"
    return if (labels.isEmpty()) title else "$title · ${labels.joinToString(" · ")}"
}

private fun JSONObject.cardQuality(): SearchQuality? = when {
    optString("maxRes").contains("4k", ignoreCase = true) -> SearchQuality.FourK
    (positiveInt("maxHeight") ?: 0) >= 1440 -> SearchQuality.UHD
    (positiveInt("maxHeight") ?: 0) >= 720 || optString("maxRes").contains("1080") -> SearchQuality.HD
    else -> null
}

private fun JSONObject.localized(key: String): String? =
    when (val value = opt(key)) {
        is String -> value.trim().takeIf(String::isNotEmpty)
        is JSONObject -> sequenceOf(value.opt("vi"), value.opt("en"))
            .filterIsInstance<String>().map(String::trim).firstOrNull(String::isNotEmpty)
        else -> null
    }

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

private fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? String }
