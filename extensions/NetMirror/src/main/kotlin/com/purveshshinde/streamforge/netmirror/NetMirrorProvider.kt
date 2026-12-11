package com.purveshshinde.streamforge.netmirror

import android.util.Log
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
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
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
import java.net.URLEncoder

class NetMirrorProvider : MainAPI() {
    override var mainUrl = "https://netmirror.live"
    override var name = "NetMirror"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movies/" to "Popular Movies",
        "web-series/" to "Web Series",
        "" to "Featured"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val TMDB_API = "https://api.tmdb.org/3"
        private const val TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"
        private const val STREAM_API = "https://tmdb-embed-api.stayawayx.workers.dev"
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val SE_EP_REGEX = Regex("""[?&]se=(\d+)&ep=(\d+)""")
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality|Talk\s*Show)\b""", RegexOption.IGNORE_CASE)
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}?page=$page"
        val doc = app.get(url, headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        var items = doc.select("a[href*=/watch/]")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
        if (request.data == "movies/") {
            items = items.filterNot { EXCLUDED_CAROUSEL_REGEX.containsMatchIn(it.name) }
        }
        val hasNext = doc.selectFirst("a[href*=page=${page + 1}]") != null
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
            app.get("$mainUrl/search?q=$encoded", headers = baseHeaders()).document
        }.getOrNull() ?: return emptyList()
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst("main, #content, .search-results") ?: doc
        return container.select("a[href*=/watch/]")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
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
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val cleanTitle = rawTitle.replace(Regex("""\s+S\d+(?:-S\d+)?$""", RegexOption.IGNORE_CASE), "").trim()
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst("img")?.attr("src")
        )
        val plot = doc.selectFirst("meta[name=description], meta[property=og:description]")?.attr("content")?.trim()
        val year = YEAR_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: YEAR_REGEX.find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        val recommendations = doc.select("a[href*=/watch/]")
            .filter { fixUrl(it.attr("href")) != url }
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        val epLinks = doc.select("a[href*=/play/]")
            .mapNotNull { a ->
                val href = fixUrl(a.attr("href"))
                val m = SE_EP_REGEX.find(href) ?: return@mapNotNull null
                val se = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val ep = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                Triple(se, ep, href)
            }
            .distinctBy { it.first to it.second }

        if (epLinks.isNotEmpty()) {
            val episodes = epLinks.map { (se, ep, playHref) ->
                val data = JSONObject().apply {
                    put("type", "series")
                    put("title", cleanTitle)
                    if (year != null) put("year", year)
                    put("season", se)
                    put("episode", ep)
                    put("playUrl", playHref)
                }.toString()
                newEpisode(data) {
                    this.season = se
                    this.episode = ep
                    this.name = "Episode $ep"
                }
            }
            return newTvSeriesLoadResponse(cleanTitle, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }

        val moviePlayUrl = doc.selectFirst("a[href*=/play/]")?.attr("href")?.let { fixUrl(it) } ?: ""
        val data = JSONObject().apply {
            put("type", "movie")
            put("title", cleanTitle)
            if (year != null) put("year", year)
            if (moviePlayUrl.isNotBlank()) put("playUrl", moviePlayUrl)
        }.toString()

        return newMovieLoadResponse(cleanTitle, url, TvType.Movie, data) {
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
        val type = payload.optString("type", "movie")
        val title = payload.optString("title").takeIf { it.isNotBlank() } ?: return false
        val year = payload.optInt("year", 0)
        val season = payload.optInt("season", 1)
        val episode = payload.optInt("episode", 1)
        val playUrl = payload.optString("playUrl").trim()

        val tmdbType = if (type == "series") "tv" else "movie"
        var tmdbId = 0
        var imdbId: String? = null
        val discoveredEmbeds = mutableListOf<Pair<String, String>>() // label -> embedUrl

        // Step 1: Fetch the actual NetMirror player page if available (or /watch-tmdb/{tmdbId})
        val playDoc = if (playUrl.startsWith("http")) {
            withTimeoutOrNull(8_000L) {
                runCatching {
                    app.get(playUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")).document
                }.getOrNull()
            }
        } else null

        val cfg = playDoc?.selectFirst("#player-config")
        if (cfg != null) {
            tmdbId = cfg.attr("data-tmdbid").trim().toIntOrNull() ?: 0
            imdbId = cfg.attr("data-imdb").trim().takeIf { it.startsWith("tt") }
            val embedsRaw = cfg.attr("data-embeds").trim()
            if (embedsRaw.isNotEmpty() && tmdbId > 0) {
                runCatching {
                    val arr = JSONArray(embedsRaw)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val srvNum = item.optInt("n", i + 1)
                        val tag = item.optString("tag").trim()
                        val tmpl = if (type == "series") {
                            item.optString("t").ifBlank { item.optString("m") }
                        } else {
                            item.optString("m").ifBlank { item.optString("t") }
                        }
                        if (tmpl.isBlank()) continue
                        val resolved = tmpl
                            .replace("{tmdb}", tmdbId.toString())
                            .replace("{se}", season.toString())
                            .replace("{ep}", episode.toString())
                        val srvLabel = if (tag.isNotBlank()) "Server $srvNum ($tag)" else "Server $srvNum"
                        discoveredEmbeds.add(srvLabel to resolved)
                    }
                }
            }
            Log.d("NetMirror", "Player config tmdbId=$tmdbId imdb=$imdbId embeds=${discoveredEmbeds.size}")
        }

        // Fallback TMDB lookup if player page didn't provide tmdbId
        if (tmdbId <= 0) {
            val encodedTitle = URLEncoder.encode(title, "UTF-8")
            val yearParam = if (year > 1900) {
                if (tmdbType == "tv") "&first_air_date_year=$year" else "&year=$year"
            } else ""
            val tmdbSearchJson = withTimeoutOrNull(8_000L) {
                runCatching {
                    app.get(
                        "$TMDB_API/search/$tmdbType?api_key=$TMDB_KEY&query=$encodedTitle$yearParam",
                        headers = mapOf("User-Agent" to USER_AGENT)
                    ).text
                }.getOrNull()
            }
            tmdbId = runCatching {
                JSONObject(tmdbSearchJson ?: "{}").optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) ?: 0
            }.getOrDefault(0)
        }

        // If we had no playUrl earlier but now have tmdbId, fetch /watch-tmdb/{tmdbId} for its data-embeds menu
        if (discoveredEmbeds.isEmpty() && tmdbId > 0) {
            val tmdbWatchUrl = if (type == "series") {
                "$mainUrl/watch-tmdb/$tmdbId?type=tv&se=$season&ep=$episode"
            } else {
                "$mainUrl/watch-tmdb/$tmdbId?type=movie"
            }
            val watchDoc = withTimeoutOrNull(8_000L) {
                runCatching {
                    app.get(tmdbWatchUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")).document
                }.getOrNull()
            }
            val wCfg = watchDoc?.selectFirst("#player-config")
            if (wCfg != null) {
                if (imdbId == null) imdbId = wCfg.attr("data-imdb").trim().takeIf { it.startsWith("tt") }
                val embedsRaw = wCfg.attr("data-embeds").trim()
                if (embedsRaw.isNotEmpty()) {
                    runCatching {
                        val arr = JSONArray(embedsRaw)
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val srvNum = item.optInt("n", i + 1)
                            val tag = item.optString("tag").trim()
                            val tmpl = if (type == "series") {
                                item.optString("t").ifBlank { item.optString("m") }
                            } else {
                                item.optString("m").ifBlank { item.optString("t") }
                            }
                            if (tmpl.isBlank()) continue
                            val resolved = tmpl
                                .replace("{tmdb}", tmdbId.toString())
                                .replace("{se}", season.toString())
                                .replace("{ep}", episode.toString())
                            val srvLabel = if (tag.isNotBlank()) "Server $srvNum ($tag)" else "Server $srvNum"
                            discoveredEmbeds.add(srvLabel to resolved)
                        }
                    }
                }
                Log.d("NetMirror", "watch-tmdb discovered embeds=${discoveredEmbeds.size}")
            }
        }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        val safeCallback: (ExtractorLink) -> Unit = { link ->
            if (seenUrls.add(link.url)) {
                callback.invoke(link)
            }
        }

        val results = coroutineScope {
            val embedTasks = discoveredEmbeds.map { (srvLabel, embedUrl) ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            Log.d("NetMirror", "Trying $srvLabel -> ${embedUrl.substringBefore("?")}")
                            val ok = loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                                @Suppress("DEPRECATION")
                                safeCallback.invoke(
                                    ExtractorLink(
                                        source = link.source,
                                        name = "${link.name} [$srvLabel]",
                                        url = link.url,
                                        referer = link.referer,
                                        quality = link.quality,
                                        type = link.type,
                                        headers = link.headers,
                                        extractorData = link.extractorData
                                    )
                                )
                            }
                            Log.d("NetMirror", "$srvLabel result=$ok")
                            ok
                        }.getOrDefault(false)
                    } ?: false
                }
            }

            val stayawayxTask = async {
                if (tmdbId <= 0) return@async false
                val apiUrl = if (type == "series") {
                    "$STREAM_API/api/streams/series/$tmdbId?season=$season&episode=$episode"
                } else {
                    "$STREAM_API/api/streams/movie/$tmdbId"
                }
                val streamJson = withTimeoutOrNull(8_000L) {
                    runCatching {
                        app.get(
                            apiUrl,
                            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://playapi.cyou/")
                        ).text
                    }.getOrNull()
                } ?: return@async false

                val root = runCatching { JSONObject(streamJson) }.getOrNull() ?: return@async false
                if (imdbId == null) imdbId = root.optString("imdbId").takeIf { it.startsWith("tt") }
                val streams = root.optJSONArray("streams") ?: return@async false
                var localEmitted = false
                for (i in 0 until streams.length()) {
                    val item = streams.optJSONObject(i) ?: continue
                    val streamUrl = item.optString("url").takeIf { it.startsWith("http") } ?: continue
                    val sName = item.optString("title").ifBlank { item.optString("name", "NetMirror") }
                    val headersObj = item.optJSONObject("headers")
                    val hdrs = buildMap {
                        headersObj?.keys()?.forEach { k ->
                            put(k, headersObj.optString(k))
                        }
                    }
                    val ref = hdrs["Referer"] ?: hdrs["referer"] ?: "$mainUrl/"
                    val linkType = when {
                        streamUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                        streamUrl.contains(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                        else -> ExtractorLinkType.M3U8
                    }
                    val quality = getQualityFromName(sName).takeIf { it > 0 } ?: Qualities.Unknown.value
                    safeCallback.invoke(
                        newExtractorLink(
                            source = name,
                            name = sName,
                            url = streamUrl,
                            type = linkType
                        ) {
                            this.referer = ref
                            this.quality = quality
                            this.headers = hdrs
                        }
                    )
                    localEmitted = true
                }
                localEmitted
            }

            val subTask = async {
                if (imdbId != null) {
                    withTimeoutOrNull(6_000L) {
                        fetchOpenSubtitles(imdbId!!, type == "series", season, episode, subtitleCallback)
                    }
                }
                false
            }

            (embedTasks + listOf(stayawayxTask, subTask)).awaitAll()
        }
        return results.any { it }
    }

    private suspend fun fetchOpenSubtitles(
        imdbId: String,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        runCatching {
            val subUrl = if (isSeries) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val text = app.get(subUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
            val subs = JSONObject(text).optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                val lang = s.optString("lang", "en")
                subtitleCallback.invoke(newSubtitleFile(lang, u))
            }
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrl(attr("href"))
        if (!href.contains("/watch/")) return null
        val img = selectFirst("img")
        val title = img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst("h3, h2, .title, span")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() }
        )
        val isTv = title.contains(Regex("""\bS\d+\b|Season""", RegexOption.IGNORE_CASE))
        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
