package com.purveshshinde.streamforge.hdhub4u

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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class HDHub4uProvider : MainAPI() {
    override var mainUrl = "https://hdhed.com"
    override var name = "HDHub4u"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.NSFW)

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "bollywood-hindi-movies/" to "Bollywood",
        "hollywood-hindi-movies/" to "Hollywood Dual Audio",
        "south-hindi-dubbed-movie/" to "South Hindi Dubbed",
        "web-series/" to "Web Series",
        "hq-dubbed-movies-uncut/" to "UnCut",
        "category/adult/" to "18+ Adult"
    )

    private val cfKiller by lazy { CloudflareKiller() }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val SERIES_TITLE_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|Episode\s*\d+|EP?\d{2})\b""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val QUALITY_REGEX = Regex("""\b(480p|720p|1080p|2160p|4K)\b""", RegexOption.IGNORE_CASE)
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality[\s-]*TV|Talk[\s-]*Show)\b""", RegexOption.IGNORE_CASE)
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val isNsfw = request.data.contains("adult", true) || request.data.contains("uncut", true)
        var items = doc.select("li.thumb").mapNotNull { it.toSearchResponse(isNsfw) }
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
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = runCatching {
            app.get("$mainUrl/?s=$encoded", headers = baseHeaders(), interceptor = cfKiller).document
        }.getOrNull() ?: runCatching {
            app.post(
                "$mainUrl/",
                data = mapOf("do" to "search", "subaction" to "search", "story" to query),
                headers = baseHeaders(),
                interceptor = cfKiller
            ).document
        }.getOrNull() ?: return emptyList()

        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst("main, #content, .recent-movies, .grid-wrapper") ?: doc
        return container.select("li.thumb").mapNotNull { it.toSearchResponse(false) }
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
        val title = doc.selectFirst("h1 .material-text, h1.entry-title, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".entry-content img, main img")?.attr("src")
        )
        val plot = doc.selectFirst(".entry-content p")?.text()?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        val linkArr = JSONArray()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            if (!href.startsWith("http")) return@forEach
            val lower = href.lowercase()
            if (lower.contains("hubcdn.") || lower.contains("hubcloud.") ||
                lower.contains("gdflix.") || lower.contains("vcloud.") ||
                lower.contains("pixeldrain.") || lower.contains("hblinks.")
            ) {
                val qLabel = QUALITY_REGEX.find(a.text())?.value?.uppercase() ?: ""
                linkArr.put(JSONObject().apply {
                    put("url", href)
                    put("q", qLabel)
                })
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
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
        val linksArr = payload.optJSONArray("links") ?: return false
        val rawLinks = (0 until linksArr.length()).mapNotNull { i ->
            val obj = linksArr.optJSONObject(i) ?: return@mapNotNull null
            val u = obj.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            u to obj.optString("q")
        }.distinctBy { it.first }

        val results = coroutineScope {
            rawLinks.map { (rawUrl, qLabel) ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            if (rawUrl.contains("hubcdn.", ignoreCase = true)) {
                                resolveHubCdn(rawUrl, qLabel, watchUrl, subtitleCallback, callback)
                            } else {
                                loadExtractor(rawUrl, "$mainUrl/", subtitleCallback, callback)
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }

        return results.any { it }
    }

    private suspend fun resolveHubCdn(
        hubUrl: String,
        qLabel: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(hubUrl, headers = baseHeaders(referer)).document
        val origin = runCatching {
            val u = URI(hubUrl)
            "${u.scheme}://${u.authority}"
        }.getOrDefault("https://hubcdn.io")

        val buttons = doc.select(".download-buttons a[href], a.dl-btn[href]")
        val directPaths = buttons.mapNotNull { a ->
            val href = a.attr("href").trim()
            val text = a.text().trim()
            if (text.contains("Telegram", true) || text.contains("GDFLIX", true)) return@mapNotNull null
            val full = if (href.startsWith("http")) href else "$origin$href"
            full to text
        }.distinctBy { it.first }.take(4)

        val quality = getQualityFromName(qLabel)
        val qTag = if (qLabel.isNotBlank()) " $qLabel" else ""

        val emitted = coroutineScope {
            directPaths.map { (btnUrl, btnText) ->
                async {
                    withTimeoutOrNull(6_000L) {
                        runCatching {
                            val resp = app.get(
                                btnUrl,
                                headers = baseHeaders(hubUrl),
                                allowRedirects = false
                            ).okhttpResponse
                            val loc = resp.header("Location")?.trim()
                            if (!loc.isNullOrBlank() && loc.startsWith("http")) {
                                if (loc.contains(".r2.dev", true) || loc.contains("workers.dev", true) ||
                                    loc.contains(".mp4", true) || loc.contains(".mkv", true)
                                ) {
                                    callback.invoke(
                                        newExtractorLink(
                                            source = name,
                                            name = "$name$qTag (Direct)",
                                            url = loc,
                                            type = ExtractorLinkType.VIDEO
                                        ) {
                                            this.referer = "$origin/"
                                            this.quality = quality
                                        }
                                    )
                                    true
                                } else {
                                    loadExtractor(loc, "$origin/", subtitleCallback, callback)
                                }
                            } else {
                                false
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }
        return emitted.any { it }
    }

    private fun Element.toSearchResponse(isNsfw: Boolean): SearchResponse? {
        val anchor = selectFirst("figcaption a[href], figure a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val img = selectFirst("figure img")
        val title = selectFirst("figcaption p")?.text()?.trim()
            ?: img?.attr("alt")?.trim()
            ?: img?.attr("title")?.trim()
            ?: return null
        val poster = fixUrlNull(
            listOf("data-src", "src").firstNotNullOfOrNull { attr ->
                img?.attr(attr)?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("data:") }
            }
        )
        val isTv = SERIES_TITLE_REGEX.containsMatchIn(title)

        return when {
            isNsfw || title.contains("18+") -> newMovieSearchResponse(title, href, TvType.NSFW) { this.posterUrl = poster }
            isTv -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            else -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
