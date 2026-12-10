package com.purveshshinde.streamforge.moviesmod

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class MoviesModProvider : MainAPI() {
    override var mainUrl = "https://moviesmod.free"
    override var name = "MoviesMod"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.NSFW)

    override val mainPage = mainPageOf(
        "" to "Latest",
        "movies/latest-released/" to "Latest Released",
        "dual-audio/" to "Dual Audio",
        "movies/hindi-movies/" to "Bollywood",
        "korean-series/" to "K-Drama",
        "web-series/" to "Web Series",
        "movies/adult-movies/" to "18+ Adult"
    )

    private val cfKiller by lazy { CloudflareKiller() }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val SERIES_TITLE_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|Episodes?)\b""", RegexOption.IGNORE_CASE)
        private val SEASON_NUM_REGEX = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val EP_NUM_REGEX = Regex("""Episode\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality[\s-]*TV|Talk[\s-]*Show)\b""", RegexOption.IGNORE_CASE)
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    private var resolvedMainUrl: String? = null

    private suspend fun activeMainUrl(): String {
        resolvedMainUrl?.let { return it }
        val finalUrl = runCatching {
            app.get("$mainUrl/", headers = baseHeaders(), interceptor = cfKiller).url
        }.getOrNull()
        val origin = finalUrl?.let {
            runCatching {
                val u = URI(it)
                "${u.scheme}://${u.authority}"
            }.getOrNull()
        } ?: mainUrl
        resolvedMainUrl = origin
        return origin
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val origin = activeMainUrl()
        val base = if (request.data.isEmpty()) "$origin/" else "$origin/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders(origin), interceptor = cfKiller).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val isNsfw = request.data.contains("adult")
        var items = doc.select("article.latestPost").mapNotNull { it.toSearchResponse(isNsfw) }
        if (request.data.isEmpty()) {
            items = items.filterNot { EXCLUDED_CAROUSEL_REGEX.containsMatchIn(it.name) }
        }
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
            val step3 = searchSite(canonicalTitle)
            if (step3.isNotEmpty()) return rankByTokenOverlap(step3, canonicalTitle)
        }

        // Step 4: Keyword safety net (longest word >= 4 chars)
        val sourceForKeyword = canonicalTitle ?: normalized.ifEmpty { cleanQuery }
        val longestWord = sourceForKeyword
            .split(Regex("[\\s':\\-–—]+"))
            .map { it.trim() }
            .filter { it.length >= 4 }
            .maxByOrNull { it.length }
        if (!longestWord.isNullOrBlank() && !longestWord.equals(cleanQuery, ignoreCase = true)) {
            val step4 = searchSite(longestWord)
            if (step4.isNotEmpty()) return rankByTokenOverlap(step4, sourceForKeyword)
        }

        return emptyList()
    }

    private suspend fun searchSite(query: String): List<SearchResponse> {
        val origin = activeMainUrl()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$origin/?s=$encoded", headers = baseHeaders(origin), interceptor = cfKiller).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst("#content_box, main, #content, .latestPost-container") ?: doc
        return container.select("article.latestPost").mapNotNull { it.toSearchResponse(false) }
    }

    private suspend fun fetchImdbCanonicalTitle(query: String): String? {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            val text = app.get(
                "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json",
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
            val arr = JSONObject(text).optJSONArray("d") ?: return null
            val allowed = setOf("movie", "tvSeries", "tvMiniSeries")
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val qid = item.optString("qid")
                if (qid.isNotEmpty() && qid !in allowed) continue
                val title = item.optString("l").trim()
                if (title.isNotEmpty()) return title
            }
            null
        }.getOrNull()
    }

    private fun rankByTokenOverlap(results: List<SearchResponse>, target: String): List<SearchResponse> {
        val tokens = target.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.toSet()
        if (tokens.isEmpty()) return results
        return results.sortedByDescending { item ->
            val words = item.name.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.toSet()
            tokens.intersect(words).size
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
        val title = doc.selectFirst("h1.title, h1.single-title, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".thecontent img, article img")?.attr("src")
        )
        val plot = doc.selectFirst(".thecontent p")?.text()?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()
        val seasonNum = SEASON_NUM_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1

        val modproLinks = doc.select("a[href*=modpro.blog/archives/]")
            .mapNotNull { it.attr("href").trim().takeIf { h -> h.startsWith("http") } }
            .distinct()

        val epArchiveLinks = modproLinks.filter { it.contains("episodes.modpro.blog", ignoreCase = true) }
        val isSeries = SERIES_TITLE_REGEX.containsMatchIn(title) || epArchiveLinks.isNotEmpty()

        if (isSeries && modproLinks.isNotEmpty()) {
            val epMap = linkedMapOf<Int, MutableList<String>>()
            coroutineScope {
                (epArchiveLinks.ifEmpty { modproLinks }).map { archUrl ->
                    async {
                        withTimeoutOrNull(8_000L) {
                            runCatching { parseModproEpisodes(archUrl, url) }.getOrDefault(emptyMap())
                        } ?: emptyMap()
                    }
                }.awaitAll()
            }.forEach { map ->
                map.forEach { (epNum, hosts) ->
                    epMap.getOrPut(epNum) { mutableListOf() }.addAll(hosts)
                }
            }

            if (epMap.isNotEmpty()) {
                val episodes = epMap.entries.sortedBy { it.key }.map { (epNum, hosts) ->
                    val data = JSONObject().apply {
                        put("watchUrl", url)
                        put("links", JSONArray(hosts.distinct()))
                    }.toString()
                    newEpisode(data) {
                        this.name = "Episode $epNum"
                        this.season = seasonNum
                        this.episode = epNum
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                }
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("modproLinks", JSONArray(modproLinks))
        }.toString()

        val tvType = if (title.contains("18+") || url.contains("adult", true)) TvType.NSFW else TvType.Movie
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
        val rawTargets = mutableListOf<String>()

        val modproArr = payload.optJSONArray("modproLinks")
        if (modproArr != null) {
            val urls = (0 until modproArr.length()).mapNotNull { i ->
                modproArr.optString(i).takeIf { it.isNotBlank() }
            }
            coroutineScope {
                urls.map { archUrl ->
                    async {
                        withTimeoutOrNull(8_000L) {
                            runCatching { parseModproMovieLinks(archUrl, watchUrl) }.getOrDefault(emptyList())
                        } ?: emptyList()
                    }
                }.awaitAll()
            }.flatten().let { rawTargets.addAll(it) }
        }

        val linksArr = payload.optJSONArray("links")
        if (linksArr != null) {
            for (i in 0 until linksArr.length()) {
                linksArr.optString(i).takeIf { it.isNotBlank() }?.let { rawTargets.add(it) }
            }
        }

        val resolvedHosts = coroutineScope {
            rawTargets.distinct().map { targetUrl ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            if (targetUrl.contains("urlflix.", ignoreCase = true)) {
                                resolveUrlflix(targetUrl, watchUrl)
                            } else {
                                listOf(targetUrl)
                            }
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.awaitAll()
        }.flatten().distinct()

        val results = coroutineScope {
            resolvedHosts.map { hostUrl ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, callback)
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    private suspend fun parseModproMovieLinks(archUrl: String, referer: String): List<String> {
        val doc = app.get(archUrl, headers = baseHeaders(referer)).document
        return doc.select("a[href^=http]").mapNotNull { a ->
            val href = a.attr("href").trim()
            if (isResolvableLink(href)) href else null
        }.distinct()
    }

    private suspend fun parseModproEpisodes(archUrl: String, referer: String): Map<Int, List<String>> {
        val doc = app.get(archUrl, headers = baseHeaders(referer)).document
        val epMap = linkedMapOf<Int, MutableList<String>>()
        doc.select("a[href^=http]").forEach { a ->
            val href = a.attr("href").trim()
            val epMatch = EP_NUM_REGEX.find(a.text()) ?: return@forEach
            val epNum = epMatch.groupValues[1].toIntOrNull() ?: return@forEach
            if (isResolvableLink(href)) {
                epMap.getOrPut(epNum) { mutableListOf() }.add(href)
            }
        }
        return epMap
    }

    private suspend fun resolveUrlflix(urlflixUrl: String, referer: String): List<String> {
        val doc = app.get(urlflixUrl, headers = baseHeaders(referer)).document
        return doc.select("#text-url a[href^=http], .view_tab a[href^=http]")
            .mapNotNull { it.attr("href").trim().takeIf { h -> h.isNotBlank() } }
            .distinct()
    }

    private fun isResolvableLink(href: String): Boolean {
        val lower = href.lowercase()
        return !lower.contains("modpro.blog") && !lower.contains("mmodlist.") &&
            !lower.contains("modlist.") && !lower.contains("moviesmod.") &&
            !lower.contains("t.me/") && !lower.contains("wordpress.org") &&
            !lower.contains("templatelens.com") && !lower.contains("thenaukriadda.")
    }

    private fun Element.toSearchResponse(isNsfw: Boolean): SearchResponse? {
        val anchor = selectFirst("a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val title = selectFirst("h2.title a, h2.title")?.text()?.trim()
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(selectFirst("img")?.attr("src"))
        val isTv = SERIES_TITLE_REGEX.containsMatchIn(title)

        return when {
            isNsfw -> newMovieSearchResponse(title, href, TvType.NSFW) { this.posterUrl = poster }
            isTv -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            else -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
