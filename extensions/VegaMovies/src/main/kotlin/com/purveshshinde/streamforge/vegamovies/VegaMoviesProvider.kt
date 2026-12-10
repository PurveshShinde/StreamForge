package com.purveshshinde.streamforge.vegamovies

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class VegaMoviesProvider : MainAPI() {
    override var mainUrl = "https://1vegamovie.com.in"
    override var name = "VegaMovies"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.NSFW)

    override val mainPage = mainPageOf(
        "" to "Latest Updates",
        "bollywood/" to "Bollywood",
        "hollywood/" to "Hollywood",
        "south-hindi/" to "South Hindi",
        "web-series/" to "Web Series",
        "18-adult/" to "18+ Adult"
    )

    private val cfKiller by lazy { CloudflareKiller() }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val SERIES_TITLE_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|E\d{2}|EP\d{2})\b""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val SHRINKME_URL_REGEX = Regex("""[?&]url=([^&]+)""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
        val isNsfw = request.data.contains("18")
        val items = doc.select("article.short").mapNotNull { it.toSearchResponse(isNsfw) }
        val hasNext = doc.selectFirst("a[href*=page/${page + 1}]") != null
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        searchSite(query.trim())

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        // Step 1: Direct site search
        searchSite(cleanQuery).takeIf { it.isNotEmpty() }?.let { return it }

        // Step 2: Punctuation stripped
        val normalized = cleanQuery
            .replace(Regex("[':\\-–—]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isNotEmpty() && normalized != cleanQuery) {
            searchSite(normalized).takeIf { it.isNotEmpty() }?.let { return it }
        }

        // Step 3: IMDb typo & alternate-title auto-correct
        val canonicalTitle = fetchImdbCanonicalTitle(cleanQuery)
        if (!canonicalTitle.isNullOrBlank() && !canonicalTitle.equals(cleanQuery, ignoreCase = true)) {
            searchSite(canonicalTitle).takeIf { it.isNotEmpty() }?.let { return it }
        }

        // Step 4: Keyword safety net (longest word >= 4 chars)
        val sourceForKeyword = canonicalTitle ?: normalized.ifEmpty { cleanQuery }
        val longestWord = sourceForKeyword
            .split(Regex("[\\s':\\-–—]+"))
            .map { it.trim() }
            .filter { it.length >= 4 }
            .maxByOrNull { it.length }
        if (!longestWord.isNullOrBlank() && !longestWord.equals(cleanQuery, ignoreCase = true)) {
            searchSite(longestWord).takeIf { it.isNotEmpty() }?.let { return it }
        }

        return emptyList()
    }

    private suspend fun searchSite(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/index.php?do=search&subaction=search&story=$encoded"
        val doc = runCatching {
            app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
        }.getOrNull() ?: return emptyList()
        return doc.select("article.short").mapNotNull { it.toSearchResponse(false) }
    }

    private suspend fun fetchImdbCanonicalTitle(query: String): String? {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            val text = app.get(
                "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json",
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
            JSONObject(text).optJSONArray("d")
                ?.optJSONObject(0)
                ?.optString("l")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
        val title = doc.selectFirst("h1, .post-title h1, .post-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".post-content img, article img, .thumbnail img")?.attr("src")
        )
        val plot = doc.selectFirst(".post-content p, .story-text p")?.text()?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        val linkArr = JSONArray()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            if (!href.startsWith("http")) return@forEach
            val lower = href.lowercase()
            if (lower.contains("neodrive.pro/") || lower.contains("vcloud.") ||
                lower.contains("fastdl.") || lower.contains("filebee.") ||
                lower.contains("hubcloud.") || lower.contains("gdflix.") ||
                lower.contains("vegadrive.")
            ) {
                linkArr.put(href)
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
        }.toString()

        val tvType = if (title.contains("18+") || url.contains("18-")) TvType.NSFW else TvType.Movie
        return newMovieLoadResponse(title, url, tvType, data) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val watchUrl = payload.optString("watchUrl", "$mainUrl/")
        val linksArr = payload.optJSONArray("links") ?: return false
        val rawLinks = (0 until linksArr.length()).mapNotNull { i ->
            linksArr.optString(i).takeIf { it.isNotBlank() }
        }.distinct()

        val resolvedHosts = rawLinks.amap { rawUrl ->
            runCatching {
                if (rawUrl.contains("neodrive.pro", ignoreCase = true)) {
                    resolveNeodrive(rawUrl, watchUrl)
                } else {
                    listOf(unwrapShrinkme(rawUrl))
                }
            }.getOrDefault(emptyList())
        }.flatten().distinct()

        val results = resolvedHosts.amap { hostUrl ->
            runCatching {
                loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, callback)
            }.getOrDefault(false)
        }
        return results.any { it }
    }

    private suspend fun resolveNeodrive(neodriveUrl: String, referer: String): List<String> {
        val doc = app.get(neodriveUrl, headers = baseHeaders(referer)).document
        return doc.select("a[href^=http]").mapNotNull { a ->
            val href = unwrapShrinkme(a.attr("href").trim())
            val lower = href.lowercase()
            if (lower.contains("neodrive.pro") || lower.contains("t.me/") ||
                lower.contains("telegram.") || lower.contains("1vegamovie")
            ) {
                null
            } else {
                href
            }
        }
    }

    private fun unwrapShrinkme(url: String): String {
        if (!url.contains("shrinkme.", ignoreCase = true)) return url
        val m = SHRINKME_URL_REGEX.find(url) ?: return url
        return runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8") }.getOrDefault(url)
    }

    private fun Element.toSearchResponse(isNsfw: Boolean): SearchResponse? {
        val linkEl = selectFirst(".post-title a[href], .thumbnail a[href]") ?: return null
        val href = fixUrl(linkEl.attr("href"))
        val title = selectFirst(".post-title h3 a, .post-title a")?.text()?.trim()
            ?: linkEl.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(selectFirst(".thumbnail img")?.attr("src"))
        val isTv = SERIES_TITLE_REGEX.containsMatchIn(title)

        return when {
            isNsfw || title.contains("18+") -> newMovieSearchResponse(title, href, TvType.NSFW) { this.posterUrl = poster }
            isTv -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            else -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
