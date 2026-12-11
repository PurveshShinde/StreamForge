package com.purveshshinde.streamforge.goojara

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
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class GoojaraProvider : MainAPI() {
    override var mainUrl = "https://ww1.goojara.to"
    override var name = "Goojara"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "watch-movies-popular" to "Popular Movies",
        "watch-series-popular" to "Popular Series",
        "watch-movies" to "Movies",
        "watch-series" to "TV Series",
        "watch-movies-recent" to "Recent Movies"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val YEAR_REGEX = Regex("""\((\d{4})\)""")
        private val CHK_REGEX = Regex("""_3chk\('([^']+)','([^']+)'\)""")
        private val INS_REGEX = Regex("""id="shd"[^>]*data-ins="(\d+)"""")
        private val X_REGEX = Regex("""x=([0-9a-f]+)&q=""")
        private val VD_REGEX = Regex("""var\s+vd\s*=\s*["']([^"']+)["']""")
        private val TK_REGEX = Regex("""tk\s*=\s*["']([^"']+)["']""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}?p=$page"
        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select(".dflex a[href^=/m], .dflex a[href^=/e], .dflex a[href^=/s]")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a[href*=?p=${page + 1}], a[href*=&p=${page + 1}]") != null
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
        val homeResp = runCatching { app.get("$mainUrl/", headers = baseHeaders()) }.getOrNull() ?: return emptyList()
        val html = homeResp.text
        val cookies = homeResp.cookies.toMutableMap()
        CHK_REGEX.find(html)?.let { m ->
            cookies[m.groupValues[1]] = m.groupValues[2]
        }
        val ins = INS_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val xVal = X_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()

        val respHtml = runCatching {
            app.post(
                "$mainUrl/xmre.php",
                headers = baseHeaders("$mainUrl/"),
                cookies = cookies,
                data = mapOf("z" to ins, "x" to xVal, "q" to query)
            ).text
        }.getOrNull() ?: return emptyList()

        val doc: Document = org.jsoup.Jsoup.parse(respHtml)
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("href").trim()
            if (href.isEmpty() || href.startsWith("#")) return@mapNotNull null
            val fullUrl = fixUrl(href)
            val title = a.text().trim().ifEmpty { a.attr("title").trim() }.ifEmpty { return@mapNotNull null }
            val isTv = href.startsWith("/e") || href.startsWith("/s") || title.contains("Season", true)
            if (isTv) {
                newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries)
            } else {
                newMovieSearchResponse(title, fullUrl, TvType.Movie)
            }
        }.distinctBy { it.url }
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
        val title = doc.selectFirst("h1, #wai a:last-child")?.text()?.trim()
            ?: doc.selectFirst("title")?.text()?.trim()
            ?: return null
        val poster = fixUrlNull(doc.selectFirst("img[src*=md.goojara.to], .imgg img")?.attr("src"))
        val plotEl: Element? = doc.selectFirst(".fimm p, p.desc, meta[name=description]")
        val plot = plotEl?.let {
            it.text().ifBlank { it.attr("content") }
        }?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        val epLinks = doc.select("div.seho a[href], .eplist a[href]")
        if (epLinks.isNotEmpty()) {
            val episodes = epLinks.mapIndexedNotNull { idx, a ->
                val epUrl = fixUrl(a.attr("href"))
                val epName = a.text().trim().ifEmpty { "Episode ${idx + 1}" }
                val epNum = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: (idx + 1)
                newEpisode(epUrl) {
                    this.season = 1
                    this.episode = epNum
                    this.name = epName
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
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
        val resp = app.get(data, headers = baseHeaders())
        val html = resp.text
        val doc: Document = resp.document
        val cookies = resp.cookies.toMutableMap()
        CHK_REGEX.find(html)?.let { m ->
            cookies[m.groupValues[1]] = m.groupValues[2]
        }

        val candidates = mutableListOf<String>()
        doc.select("a[href*=go.php]").forEach { a ->
            val href = fixUrl(a.attr("href").trim())
            if (href.startsWith("http")) candidates.add(href)
        }
        doc.select("iframe[src]").forEach { ifr ->
            val src = ifr.attr("src").trim()
            if (src.startsWith("http")) candidates.add(src)
        }

        val results = coroutineScope {
            candidates.distinct().map { cand ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            val targetUrl = if (cand.contains("go.php")) {
                                val r = app.get(cand, headers = baseHeaders(data), cookies = cookies, allowRedirects = false)
                                r.headers["location"] ?: r.headers["Location"] ?: cand
                            } else {
                                cand
                            }
                            if (targetUrl.contains("wootly.", ignoreCase = true)) {
                                extractWootly(targetUrl, data, callback)
                            } else {
                                loadExtractor(targetUrl, data, subtitleCallback, callback)
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    private suspend fun extractWootly(
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val iframe = app.get(url, headers = baseHeaders(referer)).document.selectFirst("iframe")?.attr("src")
            ?: return false
        val iframeHtml = app.post(
            iframe,
            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to url),
            data = mapOf("qdfx" to "1")
        ).text
        val vd = VD_REGEX.find(iframeHtml)?.groupValues?.get(1) ?: return false
        val tk = TK_REGEX.find(iframeHtml)?.groupValues?.get(1) ?: return false
        val streamUrl = app.get(
            "https://web.wootly.ch/grabm?t=$tk&id=$vd",
            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to iframe)
        ).text.trim()
        if (streamUrl.isBlank() || !streamUrl.startsWith("http")) return false

        callback.invoke(
            newExtractorLink(name, "Wootly", streamUrl, ExtractorLinkType.VIDEO) {
                this.referer = referer
            }
        )
        return true
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrl(attr("href").trim())
        val img = selectFirst("img")
        val title = selectFirst(".mtl")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: attr("title").trim().takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.contains("noimg.png") }
        )
        val isTv = attr("href").startsWith("/e") || attr("href").startsWith("/s")
        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
