package com.purveshshinde.streamforge.moviesdrive

import com.lagradost.cloudstream3.Episode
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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MoviesDriveProvider : MainAPI() {
    override var mainUrl = "https://new6.moviesdrive.cyou"
    override var name = "MoviesDrive"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.NSFW)

    override val mainPage = mainPageOf(
        "" to "Latest",
        "category/bollywood/" to "Bollywood",
        "category/hollywood/" to "Hollywood",
        "category/south/" to "South Hindi",
        "category/dual-audio/" to "Dual Audio",
        "category/web/" to "Web Series",
        "category/k-drama/" to "K-Drama",
        "category/18/" to "18+ Adult"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val EP_HEADING_REGEX = Regex("""\bEP?\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
        private val SERIES_TITLE_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|Episodes?)\b""", RegexOption.IGNORE_CASE)
        private val SEASON_NUM_REGEX = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders()).document
        val isNsfw = request.data.contains("18")
        val items = doc.select("a:has(.poster-card)").mapNotNull { it.toSearchResponse(isNsfw) }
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
        val text = app.get(
            "$mainUrl/search.php?q=$encoded&page=1",
            headers = baseHeaders()
        ).text
        val hits = runCatching { JSONObject(text).optJSONArray("hits") }.getOrNull() ?: return emptyList()
        return (0 until hits.length()).mapNotNull { idx ->
            val doc = hits.optJSONObject(idx)?.optJSONObject("document") ?: return@mapNotNull null
            val title = doc.optString("post_title").trim().ifEmpty { return@mapNotNull null }
            val permalink = doc.optString("permalink").trim().ifEmpty { return@mapNotNull null }
            val href = fixUrl(permalink)
            val poster = fixUrlNull(doc.optString("post_thumbnail").trim().ifEmpty { null })
            val isTv = SERIES_TITLE_REGEX.containsMatchIn(title)
            if (isTv) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
            }
        }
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
        val doc = app.get(url, headers = baseHeaders()).document
        val rawTitle = doc.selectFirst("h1, .post-title")?.text()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val title = rawTitle.replace("MoviesDrive – ", "").trim()
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".poster-image img, article img, main img")?.attr("src")
        )
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()
        val seasonNum = SEASON_NUM_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1

        val mdriveLinks = doc.select("a[href*=mdrive]")
            .mapNotNull { it.attr("href").trim().takeIf { h -> h.startsWith("http") } }
            .distinct()

        val directHosts = doc.select("a[href]")
            .mapNotNull { it.attr("href").trim() }
            .filter { h ->
                h.contains("hubcloud", true) || h.contains("gdflix", true) ||
                    h.contains("only-apis", true) || h.contains("vcloud", true)
            }
            .distinct()

        val isSeries = SERIES_TITLE_REGEX.containsMatchIn(title) || url.contains("season", true)
        if (isSeries && mdriveLinks.isNotEmpty()) {
            val epMap = linkedMapOf<Int, MutableList<String>>()
            mdriveLinks.amap { mdUrl ->
                runCatching { parseMdriveEpisodes(mdUrl) }.getOrDefault(emptyMap())
            }.forEach { map ->
                map.forEach { (epNum, hosts) ->
                    epMap.getOrPut(epNum) { mutableListOf() }.addAll(hosts)
                }
            }

            if (epMap.isNotEmpty()) {
                val episodes = epMap.entries.sortedBy { it.key }.map { (epNum, hosts) ->
                    val data = JSONObject().apply {
                        put("hosts", JSONArray(hosts.distinct()))
                    }.toString()
                    newEpisode(data) {
                        this.name = "Episode $epNum"
                        this.season = seasonNum
                        this.episode = epNum
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.year = year
                }
            }
        }

        val data = JSONObject().apply {
            put("mdriveLinks", JSONArray(mdriveLinks))
            put("hosts", JSONArray(directHosts))
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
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
        val allHosts = mutableListOf<String>()

        val directArr = payload.optJSONArray("hosts")
        if (directArr != null) {
            for (i in 0 until directArr.length()) {
                directArr.optString(i).takeIf { it.isNotBlank() }?.let { allHosts.add(it) }
            }
        }

        val mdArr = payload.optJSONArray("mdriveLinks")
        if (mdArr != null) {
            val mdUrls = (0 until mdArr.length()).mapNotNull { i ->
                mdArr.optString(i).takeIf { it.isNotBlank() }
            }
            mdUrls.amap { mdUrl ->
                runCatching { parseMdriveMovieLinks(mdUrl) }.getOrDefault(emptyList())
            }.flatten().let { allHosts.addAll(it) }
        }

        val results = allHosts.distinct().amap { hostUrl ->
            runCatching {
                loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, callback)
            }.getOrDefault(false)
        }
        return results.any { it }
    }

    private suspend fun parseMdriveEpisodes(mdUrl: String): Map<Int, List<String>> {
        val doc = app.get(mdUrl, headers = baseHeaders()).document
        val epMap = linkedMapOf<Int, MutableList<String>>()
        var currentEp = 0
        doc.select("h5, a[href]").forEach { el ->
            if (el.tagName() == "h5") {
                val m = EP_HEADING_REGEX.find(el.text())
                if (m != null) {
                    currentEp = m.groupValues[1].toIntOrNull() ?: currentEp
                }
                el.select("a[href]").forEach { a ->
                    val href = a.attr("href").trim()
                    if (currentEp > 0 && isSupportedHost(href)) {
                        epMap.getOrPut(currentEp) { mutableListOf() }.add(href)
                    }
                }
            } else {
                val href = el.attr("href").trim()
                if (currentEp > 0 && isSupportedHost(href)) {
                    epMap.getOrPut(currentEp) { mutableListOf() }.add(href)
                }
            }
        }
        return epMap
    }

    private suspend fun parseMdriveMovieLinks(mdUrl: String): List<String> {
        val doc = app.get(mdUrl, headers = baseHeaders()).document
        return doc.select("a[href]")
            .mapNotNull { it.attr("href").trim().takeIf { h -> isSupportedHost(h) } }
            .distinct()
    }

    private fun isSupportedHost(href: String): Boolean {
        if (!href.startsWith("http")) return false
        val lower = href.lowercase()
        return !lower.contains("mdrive.") && !lower.contains("moviesdrive") &&
            !lower.contains("t.me/") && !lower.contains("wordpress.org") &&
            !lower.contains("michaelvandenberg.com")
    }

    private fun Element.toSearchResponse(isNsfw: Boolean): SearchResponse? {
        val href = fixUrl(attr("href"))
        val title = selectFirst(".poster-title")?.text()?.trim()
            ?: selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val poster = fixUrlNull(selectFirst(".poster-image img")?.attr("src"))
        val isTv = SERIES_TITLE_REGEX.containsMatchIn(title)

        return when {
            isNsfw -> newMovieSearchResponse(title, href, TvType.NSFW) { this.posterUrl = poster }
            isTv -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            else -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
