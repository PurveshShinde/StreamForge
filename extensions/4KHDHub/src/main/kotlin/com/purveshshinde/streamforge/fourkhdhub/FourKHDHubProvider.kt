package com.purveshshinde.streamforge.fourkhdhub

import android.util.Base64
import com.lagradost.cloudstream3.Episode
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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

class FourKHDHubProvider : MainAPI() {
    override var mainUrl = "https://4khdhub.one"
    override var name = "4KHDHub"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "category/movies/" to "Latest Movies",
        "category/hindi-movies/" to "Hindi Movies",
        "category/english-movies/" to "English Movies",
        "category/series/" to "Web Series",
        "category/korean-series/" to "Korean Series",
        "category/hindi-series/" to "Hindi Series",
        "category/english-series/" to "English Series",
        "category/netflix/" to "Netflix",
        "category/amazon_prime_video/" to "Amazon Prime",
        "category/anime/" to "Anime",
        "category/2160p-HDR/" to "4K HDR"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val QUALITY_REGEX = Regex("""\b(480p|720p|1080p|2160p|4K)\b""", RegexOption.IGNORE_CASE)
        private val SEASON_EP_REGEX = Regex("""S(\d{1,2})\s*E(\d{1,3})""", RegexOption.IGNORE_CASE)
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality[\s-]*TV|Talk[\s-]*Show)\b""", RegexOption.IGNORE_CASE)
        private val GREENMOTORS_O_REGEX = Regex("""s\(\s*['"]o['"]\s*,\s*['"]([A-Za-z0-9+/=]+)['"]""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}?pagex=$page"
        val doc = app.get(url, headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        var items = doc.select("a.movie-card").mapNotNull { it.toSearchResponse() }
        if (request.data == "category/movies/") {
            items = items.filterNot { EXCLUDED_CAROUSEL_REGEX.containsMatchIn(it.name) }
        }
        val hasNext = doc.selectFirst("a[href*=pagex=${page + 1}]") != null
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        searchSite(query.trim())

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        searchSite(cleanQuery).takeIf { it.isNotEmpty() }?.let { return it }

        val normalized = cleanQuery
            .replace(Regex("[':\\-–—]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isNotEmpty() && normalized != cleanQuery) {
            searchSite(normalized).takeIf { it.isNotEmpty() }?.let { return it }
        }

        val canonicalTitle = fetchImdbCanonicalTitle(cleanQuery)
        if (!canonicalTitle.isNullOrBlank() && !canonicalTitle.equals(cleanQuery, ignoreCase = true)) {
            val step3 = searchSite(canonicalTitle)
            if (step3.isNotEmpty()) return rankByTokenOverlap(step3, canonicalTitle)
        }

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
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = runCatching {
            app.get("$mainUrl/?s=$encoded", headers = baseHeaders()).document
        }.getOrNull() ?: return emptyList()
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst("main, #content, .search-results, .movies-grid") ?: doc
        return container.select("a.movie-card").mapNotNull { it.toSearchResponse() }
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
        val doc = app.get(url, headers = baseHeaders()).document
        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".movie-poster img, main img")?.attr("src")
        )
        val plot = doc.selectFirst("meta[name=description], meta[property=og:description]")?.attr("content")?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        val recommendations = doc.select("a.movie-card")
            .filter { fixUrl(it.attr("href")) != url }
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        val isSeries = url.contains("-series-", ignoreCase = true)
        if (isSeries) {
            val epMap = linkedMapOf<Pair<Int, Int>, MutableList<Pair<String, String>>>()
            doc.select(".download-item").forEach { item ->
                val headerText = item.selectFirst(".download-header")?.text() ?: ""
                val q = QUALITY_REGEX.find(headerText)?.value?.uppercase() ?: ""
                item.select("a[href^=http]").forEach { a ->
                    val href = a.attr("href").trim()
                    if (!isSupportedRedirector(href)) return@forEach
                    val m = SEASON_EP_REGEX.find(a.text() + " " + headerText)
                    val se = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val ep = m?.groupValues?.get(2)?.toIntOrNull() ?: 1
                    epMap.getOrPut(se to ep) { mutableListOf() }.add(href to q)
                }
            }
            if (epMap.isNotEmpty()) {
                val episodes = epMap.entries.map { (key, links) ->
                    val (se, ep) = key
                    val arr = JSONArray()
                    links.distinctBy { it.first }.forEach { (u, q) ->
                        arr.put(JSONObject().apply {
                            put("url", u)
                            put("q", q)
                        })
                    }
                    val data = JSONObject().apply {
                        put("watchUrl", url)
                        put("links", arr)
                    }.toString()
                    newEpisode(data) {
                        this.season = se
                        this.episode = ep
                        this.name = "Episode $ep"
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.recommendations = recommendations
                }
            }
        }

        val linkArr = JSONArray()
        doc.select(".download-item").forEach { item ->
            val headerText = item.selectFirst(".download-header")?.text() ?: ""
            val q = QUALITY_REGEX.find(headerText)?.value?.uppercase() ?: ""
            item.select("a[href^=http]").forEach { a ->
                val href = a.attr("href").trim()
                if (isSupportedRedirector(href)) {
                    linkArr.put(JSONObject().apply {
                        put("url", href)
                        put("q", q)
                    })
                }
            }
        }
        if (linkArr.length() == 0) {
            doc.select("a[href^=http]").forEach { a ->
                val href = a.attr("href").trim()
                if (isSupportedRedirector(href)) {
                    val q = QUALITY_REGEX.find(a.text())?.value?.uppercase() ?: ""
                    linkArr.put(JSONObject().apply {
                        put("url", href)
                        put("q", q)
                    })
                }
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.recommendations = recommendations
        }
    }

    private fun isSupportedRedirector(href: String): Boolean {
        val lower = href.lowercase()
        return lower.contains("greenmotors.") || lower.contains("hubcloud.") ||
            lower.contains("gdflix.") || lower.contains("hubdrive.") ||
            lower.contains("vcloud.") || lower.contains("fastdl.")
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val watchUrl = payload.optString("watchUrl", "$mainUrl/")
        val arr = payload.optJSONArray("links") ?: return false
        val rawLinks = (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val u = obj.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            u to obj.optString("q")
        }.distinctBy { it.first }

        val resolvedHosts = coroutineScope {
            rawLinks.map { (rawUrl, qLabel) ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            val host = if (rawUrl.contains("greenmotors.", ignoreCase = true)) {
                                decodeGreenmotors(rawUrl, watchUrl)
                            } else {
                                rawUrl
                            }
                            if (!host.isNullOrBlank()) host to qLabel else null
                        }.getOrNull()
                    }
                }
            }.awaitAll()
        }.filterNotNull().distinctBy { it.first }

        val results = coroutineScope {
            resolvedHosts.map { (hostUrl, qLabel) ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            val taggedCallback: (ExtractorLink) -> Unit = { link ->
                                if (qLabel.isNotBlank() && !link.name.contains(qLabel, ignoreCase = true)) {
                                    @Suppress("DEPRECATION")
                                    callback.invoke(
                                        ExtractorLink(
                                            source = link.source,
                                            name = "${link.name} [$qLabel]",
                                            url = link.url,
                                            referer = link.referer,
                                            quality = getQualityFromName(qLabel).takeIf { it > 0 } ?: link.quality,
                                            type = link.type,
                                            headers = link.headers,
                                            extractorData = link.extractorData
                                        )
                                    )
                                } else {
                                    callback.invoke(link)
                                }
                            }
                            loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, taggedCallback)
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    private suspend fun decodeGreenmotors(url: String, referer: String): String? {
        val html = app.get(url, headers = baseHeaders(referer)).text
        val encoded = GREENMOTORS_O_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val step1 = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        val step2 = String(Base64.decode(step1, Base64.DEFAULT), Charsets.UTF_8)
        val step3 = rot13(step2)
        val jsonStr = String(Base64.decode(step3, Base64.DEFAULT), Charsets.UTF_8)
        val oVal = JSONObject(jsonStr).optString("o").takeIf { it.isNotBlank() } ?: return null
        return String(Base64.decode(oVal, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun rot13(input: String): String {
        val sb = StringBuilder(input.length)
        for (c in input) {
            sb.append(
                when (c) {
                    in 'a'..'m', in 'A'..'M' -> c + 13
                    in 'n'..'z', in 'N'..'Z' -> c - 13
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrl(attr("href"))
        val img = selectFirst("img")
        val title = selectFirst(".movie-card-title, h3, h2")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: attr("aria-label").removeSuffix(" details").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(img?.attr("src"))
        val isTv = href.contains("-series-", ignoreCase = true)
        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
