package com.purveshshinde.streamforge.onemovies

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.Episode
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
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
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
import java.net.URLDecoder
import java.net.URLEncoder

class OneMoviesProvider : MainAPI() {
    override var mainUrl = "https://1movies.stream"
    override var name = "1Movies"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "watch-movies-online/" to "Featured Movies",
        "watch-series-online/" to "Featured TV Shows",
        "home/" to "Home",
        "genre/action/" to "Action",
        "genre/horror/" to "Horror",
        "genre/fantasy/" to "Fantasy",
        "genre/thriller/" to "Thriller"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val TMDB_API = "https://api.tmdb.org/3"
        private const val TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"

        private val M3U8_REGEX = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
        private val SE_EP_REGEX = Regex("""s(\d+)-e(\d+)""", RegexOption.IGNORE_CASE)
        private val TMDB_EMBED_REGEX = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "home/") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val doc = app.get("$mainUrl/home/", headers = baseHeaders()).document
            val lists = doc.select("section.block_area").mapNotNull { section ->
                val title = section.selectFirst("h2.cat-heading")?.text()?.trim()
                    ?: return@mapNotNull null
                val items = section.select(".flw-item").mapNotNull { it.toSearchResponse() }
                if (items.isEmpty()) return@mapNotNull null
                HomePageList(title, items)
            }
            return newHomePageResponse(lists, hasNext = false)
        }

        val url = "$mainUrl/${request.data}?page=$page"
        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select(".flw-item").mapNotNull { it.toSearchResponse() }
        val hasNext = items.isNotEmpty() && (
            doc.selectFirst("ul.pagination a[href*=page=${page + 1}], a.page-link[title=Next]") != null ||
                items.size >= 24
            )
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
        val doc = app.get("$mainUrl/search?keyword=$encoded", headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst(".film_list-wrap, main, #main-wrapper") ?: doc
        return container.select(".flw-item").mapNotNull { it.toSearchResponse() }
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
        val title = doc.selectFirst(".m_i-d-content h1.heading-name a, h1.heading-name")?.text()?.trim()
            ?: return null

        val posterEl = doc.selectFirst(".m_i-d-poster img")
        val poster = fixUrlNull(
            posterEl?.attr("data-img")?.takeIf { it.isNotBlank() } ?: posterEl?.attr("src")
        )
        val plot = doc.selectFirst(".m_i-d-content .description")?.text()?.trim()
        val rating = doc.selectFirst(".m_i-d-content .stats .item:has(i.fa-star)")?.text()?.trim()

        var year: Int? = null
        val genres = mutableListOf<String>()
        val actors = mutableListOf<Actor>()
        doc.select(".m_i-d-content .elements .row-line").forEach { row ->
            val label = row.selectFirst(".type")?.text()?.trim()?.lowercase() ?: ""
            when {
                label.contains("genre") -> {
                    row.select("a").forEach { a ->
                        a.text().trim().takeIf { it.isNotEmpty() }?.let { genres.add(it) }
                    }
                }
                label.contains("released") -> {
                    year = Regex("""\d{4}""").find(row.text())?.value?.toIntOrNull()
                }
                label.contains("cast") -> {
                    row.select("a").forEach { a ->
                        a.text().trim().takeIf { it.isNotEmpty() }?.let { actors.add(Actor(it)) }
                    }
                }
            }
        }

        val trailerKey = doc.selectFirst("#trailer[data-trailer]")?.attr("data-trailer")?.trim()
        val trailerUrl = trailerKey?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("http")) it else "https://www.youtube.com/watch?v=$it"
        }
        val recommendations = doc.select(".m_i-related .flw-item").mapNotNull { it.toSearchResponse() }

        val epLinks = doc.select("a.eps-item[href]")
        val isTv = url.contains("/watch-series/") || epLinks.isNotEmpty()

        return if (isTv) {
            val episodes = epLinks.mapNotNull { a ->
                val epHref = fixUrl(a.attr("href"))
                val seMatch = SE_EP_REGEX.find(epHref)
                val sNum = seMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val eNum = seMatch?.groupValues?.get(2)?.toIntOrNull() ?: return@mapNotNull null
                val epTitle = a.attr("title").replace(Regex("""^Eps\s*\d+:\s*""", RegexOption.IGNORE_CASE), "").trim()
                    .ifEmpty { "Episode $eNum" }
                val data = JSONObject().apply {
                    put("type", "tv")
                    put("epUrl", epHref)
                }.toString()
                newEpisode(data) {
                    this.name = epTitle
                    this.season = sNum
                    this.episode = eNum
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailerUrl)
            }
        } else {
            val token = doc.selectFirst("#main-wrapper[data-token], .watch_block[data-token]")
                ?.attr("data-token")?.trim() ?: ""
            val data = JSONObject().apply {
                put("type", "movie")
                put("watchUrl", url)
                put("token", token)
            }.toString()
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailerUrl)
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
        var watchUrl = payload.optString("watchUrl", "$mainUrl/")
        val token: String = if (payload.optString("type") == "tv") {
            val epUrl = payload.optString("epUrl").takeIf { it.isNotBlank() } ?: return false
            watchUrl = epUrl
            val epDoc = app.get(epUrl, headers = baseHeaders()).document
            epDoc.selectFirst("#main-wrapper[data-token], .watch_block[data-token]")
                ?.attr("data-token")?.trim() ?: return false
        } else {
            payload.optString("token").takeIf { it.isNotBlank() } ?: return false
        }

        val ajaxText = app.post(
            "$mainUrl/ajax/ajax.php",
            data = mapOf("players" to token),
            headers = baseHeaders(watchUrl) + ("X-Requested-With" to "XMLHttpRequest")
        ).text

        val servers = runCatching { JSONArray(ajaxText) }.getOrNull() ?: return false
        val serverLinks = (0 until servers.length()).mapNotNull { idx ->
            servers.optJSONObject(idx)?.let { obj ->
                val sName = obj.optString("name").ifBlank { "Server ${idx + 1}" }
                val sLink = obj.optString("link").trim().takeIf { it.isNotBlank() } ?: return@let null
                sName to sLink
            }
        }

        // OpenSubtitles v3 fallback when TMDB ID is visible in any embed URL
        val tmdbMatch = serverLinks.firstNotNullOfOrNull { (_, link) -> TMDB_EMBED_REGEX.find(link) }
        if (tmdbMatch != null) {
            emitOpenSubtitlesFallback(
                tmdbMatch.groupValues[1],
                tmdbMatch.groupValues[2],
                tmdbMatch.groupValues[3],
                tmdbMatch.groupValues[4],
                subtitleCallback
            )
        }

        // Extract native subtitles from sub.info / subget query param if present
        serverLinks.firstNotNullOfOrNull { (_, link) ->
            Regex("""(?:sub\.info|subget)=([^&]+)""").find(link)?.groupValues?.get(1)
        }?.let { rawSubUrl ->
            runCatching {
                val subUrl = URLDecoder.decode(rawSubUrl, "UTF-8")
                val subText = app.get(subUrl, headers = baseHeaders()).text
                val arr = JSONArray(subText)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val file = item.optString("file").ifBlank { item.optString("url") }.trim()
                    val label = item.optString("label").ifBlank { item.optString("lang").ifBlank { "Subtitle" } }
                    if (file.isNotBlank()) subtitleCallback.invoke(newSubtitleFile(label, file))
                }
            }
        }

        val results = coroutineScope {
            serverLinks.map { (serverName, link) ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            if (link.contains("kaembed.net", ignoreCase = true) ||
                                link.contains("vidmoly", ignoreCase = true)
                            ) {
                                extractKaembed(serverName, link, callback)
                            } else {
                                loadExtractor(link, "$mainUrl/", subtitleCallback, callback)
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }

        return results.any { it }
    }

    private suspend fun extractKaembed(
        serverName: String,
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(embedUrl, headers = baseHeaders("$mainUrl/")).text
        val unpacked = runCatching { JsUnpacker(html).unpack() }.getOrNull() ?: ""
        val combined = "$html\n$unpacked"
        val m3u8 = M3U8_REGEX.find(combined)?.value ?: return false
        val origin = runCatching {
            val u = URI(embedUrl)
            "${u.scheme}://${u.authority}"
        }.getOrDefault("https://kaembed.net")

        callback.invoke(
            newExtractorLink(
                source = name,
                name = "$name ($serverName)",
                url = m3u8,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$origin/"
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    private suspend fun emitOpenSubtitlesFallback(
        mediaType: String,
        tmdbId: String,
        season: String,
        episode: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        runCatching {
            val extText = app.get(
                "$TMDB_API/$mediaType/$tmdbId/external_ids?api_key=$TMDB_KEY",
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
            val imdbId = JSONObject(extText).optString("imdb_id").takeIf { it.startsWith("tt") }
                ?: return
            val subUrl = if (mediaType == "tv" && season.isNotEmpty() && episode.isNotEmpty()) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val subText = app.get(subUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
            val subs = JSONObject(subText).optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val url = sub.optString("url").trim().ifEmpty { continue }
                val lang = sub.optString("lang").trim().ifEmpty { "en" }
                subtitleCallback.invoke(newSubtitleFile(lang, url))
            }
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val linkEl = selectFirst("h3.film-name a[href], a.film-poster-ahref[href]") ?: return null
        val href = fixUrl(linkEl.attr("href"))
        val title = selectFirst("h3.film-name a")?.text()?.trim()
            ?: linkEl.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val img = selectFirst(".film-poster img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() } ?: img?.attr("src")
        )
        val typeText = selectFirst(".fdi-type")?.text()?.trim()?.lowercase()
        val isTv = href.contains("/watch-series/") || typeText == "tv" || typeText == "series"

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }
}
