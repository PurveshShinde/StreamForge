package com.purveshshinde.streamforge.movies4u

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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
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

class Movies4uProvider : MainAPI() {
    override var mainUrl = "https://new11.movies4u.garden"
    override var name = "Movies4u"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "category/bollywood/" to "Bollywood",
        "category/hollywood/" to "Hollywood",
        "category/dual-audio/" to "Dual Audio",
        "category/web-series/" to "Web Series",
        "category/south-hindi/" to "South Hindi",
        "category/anime/" to "Anime"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val QUALITY_REGEX = Regex("""\b(480p|720p|1080p|2160p|4K)\b""", RegexOption.IGNORE_CASE)
        private val SERIES_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|Episodes?)\b""", RegexOption.IGNORE_CASE)
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality[\s-]*TV|Talk[\s-]*Show)\b""", RegexOption.IGNORE_CASE)
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        var items = doc.select("article.post").mapNotNull { it.toSearchResponse() }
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
        val container = doc.selectFirst("main, #content, .search-results, .posts-wrapper") ?: doc
        return container.select("article.post").mapNotNull { it.toSearchResponse() }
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
        val title = doc.selectFirst("h1, .entry-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".post-thumbnail img, .entry-content img")?.attr("src")
        )
        val plot = doc.selectFirst("meta[name=description], meta[property=og:description]")?.attr("content")?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        val recommendations = doc.select("article.post")
            .filter { fixUrl(it.selectFirst("a[href]")?.attr("href") ?: "") != url }
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        val linkArr = JSONArray()
        doc.select("a[href^=http]").forEach { a ->
            val href = a.attr("href").trim()
            val lower = href.lowercase()
            if (lower.contains("m4ulinks.") || lower.contains("hubcloud.") ||
                lower.contains("gdflix.") || lower.contains("vcloud.") ||
                lower.contains("fastdl.") || lower.contains("filebee.")
            ) {
                val q = QUALITY_REGEX.find(a.text())?.value?.uppercase() ?: ""
                linkArr.put(JSONObject().apply {
                    put("url", href)
                    put("q", q)
                })
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
        }.toString()

        val tvType = if (SERIES_REGEX.containsMatchIn(title)) TvType.TvSeries else TvType.Movie
        return newMovieLoadResponse(title, url, tvType, data) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.recommendations = recommendations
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
                            val hosts = if (rawUrl.contains("m4ulinks.", ignoreCase = true)) {
                                resolveM4ulinks(rawUrl, watchUrl)
                            } else {
                                listOf(rawUrl)
                            }
                            hosts.map { it to qLabel }
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.awaitAll()
        }.flatten().distinctBy { it.first }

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

    private suspend fun resolveM4ulinks(url: String, referer: String): List<String> {
        val doc = app.get(url, headers = baseHeaders(referer)).document
        return doc.select("a[href^=http]").mapNotNull { a ->
            val href = a.attr("href").trim()
            val lower = href.lowercase()
            if (lower.contains("hubcloud.") || lower.contains("gdflix.") ||
                lower.contains("vcloud.") || lower.contains("fastdl.") ||
                lower.contains("filebee.") || lower.contains("pixeldrain.")
            ) {
                href
            } else {
                null
            }
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val linkEl = selectFirst("a.post-thumbnail[href], a[href]") ?: return null
        val href = fixUrl(linkEl.attr("href"))
        val title = selectFirst(".entry-title, h2, h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: linkEl.attr("aria-label").trim().takeIf { it.isNotEmpty() }
            ?: linkEl.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val img = selectFirst("img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() }
        )
        val isTv = SERIES_REGEX.containsMatchIn(title)
        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
