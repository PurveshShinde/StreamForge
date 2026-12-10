package com.purveshshinde.streamforge.streamex

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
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

class StreamexProvider : MainAPI() {
    override var mainUrl = "https://streamex.ws"
    override var name = "Streamex"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "home" to "Home",
        "free-movies" to "Movies",
        "tv" to "TV Shows"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val CONFIG_REGEX = Regex("""var\s+C\s*=\s*(\{[^\n]*?\})\s*,\s*P\s*=""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "home") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val doc = app.get("$mainUrl/home", headers = baseHeaders()).document
            val lists = doc.select("section.sx-section").mapNotNull { section ->
                if (section.id() == "sxMsRow") return@mapNotNull null
                val title = section.selectFirst("h2.sx-section-title")?.text()?.trim()
                    ?: return@mapNotNull null
                val items = section.select("article.content-card.sx-card")
                    .mapNotNull { it.toSearchResponse() }
                if (items.isEmpty()) return@mapNotNull null
                HomePageList(title, items)
            }
            return newHomePageResponse(lists, hasNext = false)
        }

        val url = "$mainUrl/${request.data}?page=$page"
        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select("article.content-card.sx-card").mapNotNull { it.toSearchResponse() }
        val hasNext = items.isNotEmpty() && (
            doc.selectFirst("a[href*=page=${page + 1}]") != null || items.size >= 30
            )
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/search?q=$encoded", headers = baseHeaders()).document
        return doc.select("article.content-card.sx-card").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = baseHeaders()).document
        val title = doc.selectFirst("h2.sx-dp-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        val poster = fixUrlNull(doc.selectFirst(".sx-dp-poster-wrap img")?.attr("src"))
        val backdrop = fixUrlNull(doc.selectFirst(".player-backdrop img")?.attr("src"))
        val plot = doc.selectFirst(".sx-dp-desc p, .dp-description p")?.text()?.trim()
        val year = doc.select(".sx-dp-meta-item").firstOrNull {
            it.selectFirst(".sx-dp-meta-label")?.text()?.trim().equals("Year", ignoreCase = true)
        }?.selectFirst(".sx-dp-meta-value")?.text()?.trim()?.toIntOrNull()
        val tags = doc.select(".sx-dp-genres a.sx-dp-genre-chip")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
        val rating = doc.selectFirst(".sx-dp-rating-badge")?.text()?.trim()
        val actors = doc.select(".sx-dp-cast a.sx-dp-cast-item")
            .mapNotNull { it.text().trim().takeIf { n -> n.isNotEmpty() } }
            .map { Actor(it) }
        val trailer = doc.selectFirst("#sx-trailer-btn")?.attr("data-trailer")?.takeIf { it.isNotBlank() }
        val recommendations = doc.select(".sx-recommended article.content-card.sx-card")
            .mapNotNull { it.toSearchResponse() }

        val episodeElements = doc.select("button.episode-item.sx-ep-row")
        val isTv = url.contains("/watch-tv-") || episodeElements.isNotEmpty()

        return if (isTv) {
            val episodes = episodeElements.mapNotNull { el ->
                val seasonNum = el.attr("data-season").toIntOrNull() ?: return@mapNotNull null
                val epNum = el.attr("data-episode").toIntOrNull() ?: return@mapNotNull null
                val epPath = el.attr("data-episode-url").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val epTitle = el.selectFirst(".sx-ep-row-title, .sx-ep-card-title")?.text()?.trim()
                val epThumb = fixUrlNull(el.selectFirst("img.sx-ep-thumb")?.attr("src"))
                val data = JSONObject().apply {
                    put("type", "tv")
                    put("epUrl", fixUrl(epPath))
                    put("watchUrl", url)
                }.toString()
                newEpisode(data) {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = epThumb
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
            }
        } else {
            val sourcesRaw = doc.selectFirst(".sx-player-container")?.attr("data-sources") ?: "[]"
            val sourcesArray = runCatching { JSONArray(sourcesRaw) }.getOrDefault(JSONArray())
            val data = JSONObject().apply {
                put("type", "movie")
                put("watchUrl", url)
                put("sources", sourcesArray)
            }.toString()
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
            }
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

        val sources: JSONArray = if (payload.optString("type") == "tv") {
            val epUrl = payload.optString("epUrl").takeIf { it.isNotBlank() } ?: return false
            val epResp = app.get(
                epUrl,
                headers = baseHeaders(watchUrl) + ("X-Requested-With" to "XMLHttpRequest")
            ).text
            runCatching { JSONObject(epResp).optJSONArray("playerSources") }.getOrNull() ?: JSONArray()
        } else {
            payload.optJSONArray("sources") ?: JSONArray()
        }

        val streamPaths = (0 until sources.length()).mapNotNull { idx ->
            sources.optJSONObject(idx)?.optString("url")?.takeIf { it.isNotBlank() }
        }

        val embedUrls = streamPaths.amap { rawPath ->
            resolveEmbedUrls(rawPath, watchUrl)
        }.flatten().distinct()

        embedUrls.amap { embedUrl ->
            loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)
        }

        return embedUrls.isNotEmpty()
    }

    private suspend fun resolveEmbedUrls(rawPath: String, watchUrl: String): List<String> {
        val targetUrl = fixUrl(rawPath)
        if (rawPath.startsWith("/embed/source")) {
            val text = app.get(targetUrl, headers = baseHeaders(watchUrl)).text.trim()
            return if (text.isNotEmpty() && !text.startsWith("Error:")) listOf(text) else emptyList()
        }

        val iframeHeaders = baseHeaders(watchUrl) + mapOf(
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin"
        )
        val html = app.get(targetUrl, headers = iframeHeaders).text
        val configMatch = CONFIG_REGEX.find(html) ?: return emptyList()
        val configJson = runCatching { JSONObject(configMatch.groupValues[1]) }.getOrNull()
            ?: return emptyList()

        return when (val u = configJson.opt("u")) {
            is String -> listOfNotNull(u.takeIf { it.isNotBlank() })
            is JSONArray -> (0 until u.length()).mapNotNull { i ->
                u.optString(i).takeIf { it.isNotBlank() }
            }
            else -> emptyList()
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val anchor = selectFirst("a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val title = selectFirst("h3.sx-card-title")?.text()?.trim()
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(selectFirst("img")?.attr("src"))
        val typeText = selectFirst("span.sx-card-type")?.text()?.trim()?.uppercase()
        val rating = selectFirst("span.sx-rating-badge")?.text()?.trim()
        val isTv = href.contains("/watch-tv-") || typeText == "TV" || typeText == "SERIES"

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        }
    }
}
