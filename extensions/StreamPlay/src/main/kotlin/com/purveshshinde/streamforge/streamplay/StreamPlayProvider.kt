package com.purveshshinde.streamforge.streamplay

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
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
import java.net.URLEncoder

class StreamPlayProvider : MainAPI() {
    override var mainUrl = "https://api.tmdb.org/3"
    override var name = "StreamPlay"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "trending/all/day" to "Trending Today",
        "movie/popular" to "Popular Movies",
        "tv/popular" to "Popular TV Shows",
        "movie/now_playing" to "Now Playing",
        "discover/movie?with_genres=27" to "Horror Movies",
        "discover/tv?with_genres=10765,9648" to "Sci-Fi & Mystery Series"
    )

    companion object {
        internal const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        internal const val TMDB_API = "https://api.tmdb.org/3"
        internal const val TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"
        internal const val TMDB_IMG = "https://image.tmdb.org/t/p"
        internal const val STREAM_API = "https://tmdb-embed-api.stayawayx.workers.dev"
        internal const val PRIMESRC_API = "https://primesrc.me"
        internal val EXCLUDED_GENRE_IDS = setOf(99, 10764, 10767, 10763, 10766, 10768)

        internal fun tmdbUrl(path: String, extra: String = ""): String {
            val sep = if (path.contains("?")) "&" else "?"
            val extraPart = if (extra.isNotEmpty()) "&$extra" else ""
            return "$TMDB_API/$path${sep}api_key=$TMDB_KEY$extraPart"
        }

        internal suspend fun fetchImdbCanonicalTitle(query: String): String? {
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

        internal suspend fun resolveLinksByTmdb(
            sourceName: String,
            tmdbId: Int,
            imdbId: String?,
            isSeries: Boolean,
            season: Int,
            episode: Int,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit
        ): Boolean {
            var resolvedImdb = imdbId?.takeIf { it.startsWith("tt") }
            val results = coroutineScope {
                listOf(
                    async {
                        withTimeoutOrNull(8_000L) {
                            runCatching {
                                val apiUrl = if (isSeries) {
                                    "$STREAM_API/api/streams/series/$tmdbId?season=$season&episode=$episode"
                                } else {
                                    "$STREAM_API/api/streams/movie/$tmdbId"
                                }
                                val text = app.get(
                                    apiUrl,
                                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://playapi.cyou/")
                                ).text
                                val root = JSONObject(text)
                                if (resolvedImdb == null) {
                                    resolvedImdb = root.optString("imdbId").takeIf { it.startsWith("tt") }
                                }
                                val streams = root.optJSONArray("streams") ?: return@runCatching false
                                var ok = false
                                for (i in 0 until streams.length()) {
                                    val item = streams.optJSONObject(i) ?: continue
                                    val streamUrl = item.optString("url").takeIf { it.startsWith("http") } ?: continue
                                    val sName = item.optString("title").ifBlank { item.optString("name", sourceName) }
                                    val headersObj = item.optJSONObject("headers")
                                    val hdrs = buildMap {
                                        headersObj?.keys()?.forEach { k -> put(k, headersObj.optString(k)) }
                                    }
                                    val ref = hdrs["Referer"] ?: hdrs["referer"] ?: "https://playapi.cyou/"
                                    val linkType = when {
                                        streamUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                                        streamUrl.contains(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                                        else -> ExtractorLinkType.M3U8
                                    }
                                    val quality = getQualityFromName(sName).takeIf { it > 0 } ?: Qualities.Unknown.value
                                    callback.invoke(
                                        newExtractorLink(
                                            source = sourceName,
                                            name = sName,
                                            url = streamUrl,
                                            type = linkType
                                        ) {
                                            this.referer = ref
                                            this.quality = quality
                                            this.headers = hdrs
                                        }
                                    )
                                    ok = true
                                }
                                ok
                            }.getOrDefault(false)
                        } ?: false
                    },
                    async {
                        val tt = resolvedImdb ?: return@async false
                        withTimeoutOrNull(8_000L) {
                            runCatching {
                                val psUrl = if (isSeries) {
                                    "$PRIMESRC_API/api/v1/s?imdb=$tt&season=$season&episode=$episode&type=tv"
                                } else {
                                    "$PRIMESRC_API/api/v1/s?imdb=$tt&type=movie"
                                }
                                val text = app.get(
                                    psUrl,
                                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$PRIMESRC_API/")
                                ).text
                                val servers = JSONObject(text).optJSONArray("servers") ?: return@runCatching false
                                var ok = false
                                for (i in 0 until minOf(servers.length(), 4)) {
                                    val srv = servers.optJSONObject(i) ?: continue
                                    val key = srv.optString("key").takeIf { it.isNotBlank() } ?: continue
                                    val linkJson = app.get(
                                        "$PRIMESRC_API/api/v1/l?key=$key",
                                        headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$PRIMESRC_API/")
                                    ).text
                                    val embedUrl = JSONObject(linkJson).optString("link").takeIf { it.startsWith("http") } ?: continue
                                    if (loadExtractor(embedUrl, "$PRIMESRC_API/", subtitleCallback, callback)) {
                                        ok = true
                                    }
                                }
                                ok
                            }.getOrDefault(false)
                        } ?: false
                    },
                    async {
                        val tt = resolvedImdb ?: return@async false
                        withTimeoutOrNull(6_000L) {
                            runCatching {
                                val subUrl = if (isSeries) {
                                    "https://opensubtitles-v3.strem.io/subtitles/series/$tt:$season:$episode.json"
                                } else {
                                    "https://opensubtitles-v3.strem.io/subtitles/movie/$tt.json"
                                }
                                val text = app.get(subUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
                                val subs = JSONObject(text).optJSONArray("subtitles") ?: return@runCatching
                                for (i in 0 until subs.length()) {
                                    val s = subs.optJSONObject(i) ?: continue
                                    val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                                    val lang = s.optString("lang", "en")
                                    subtitleCallback.invoke(newSubtitleFile(lang, u))
                                }
                            }
                        }
                        false
                    }
                ).awaitAll()
            }
            return results.any { it }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val extra = if (request.data.startsWith("discover/")) {
            "page=$page&without_genres=99,10764,10767,10763,10766,10768"
        } else {
            "page=$page"
        }
        val text = app.get(tmdbUrl(request.data, extra), headers = mapOf("User-Agent" to USER_AGENT)).text
        val obj = JSONObject(text)
        val results = obj.optJSONArray("results") ?: JSONArray()
        val filterGenres = request.data == "trending/all/day"
        val items = (0 until results.length()).mapNotNull { i ->
            val item = results.optJSONObject(i) ?: return@mapNotNull null
            if (filterGenres && hasExcludedGenre(item)) return@mapNotNull null
            item.toSearchResponse()
        }
        val totalPages = obj.optInt("total_pages", 1)
        return newHomePageResponse(HomePageList(request.name, items), hasNext = page < totalPages)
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
        val text = runCatching {
            app.get(
                tmdbUrl("search/multi", "query=$encoded&include_adult=false"),
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
        }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONObject(text).optJSONArray("results") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.toSearchResponse()
        }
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
        val (type, tmdbId) = if (url.trim().startsWith("{")) {
            val obj = JSONObject(url)
            val t = obj.optString("type", "movie")
            val normT = if (t == "tv" || t == "series") "tv" else "movie"
            normT to obj.optInt("id", 0)
        } else {
            val parts = url.removePrefix("$mainUrl/").split("/")
            (parts.getOrNull(0) ?: "movie") to (parts.getOrNull(1)?.toIntOrNull() ?: 0)
        }
        if (tmdbId <= 0) return null
        val isTv = type == "tv"

        val text = app.get(
            tmdbUrl("$type/$tmdbId", "append_to_response=credits,videos,recommendations,external_ids"),
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text
        val obj = JSONObject(text)

        val title = (if (isTv) obj.optString("name") else obj.optString("title")).ifBlank { return null }
        val poster = obj.optString("poster_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w500$it" }
        val backdrop = obj.optString("backdrop_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w1280$it" }
        val plot = obj.optString("overview").takeIf { it.isNotBlank() }
        val dateStr = if (isTv) obj.optString("first_air_date") else obj.optString("release_date")
        val year = dateStr.take(4).toIntOrNull()
        val rating = obj.optDouble("vote_average", 0.0).takeIf { it > 0.0 }?.let { Score.from10(it) }
        val imdbId = obj.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }

        val genres = obj.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() } }
        } ?: emptyList()

        val actors = obj.optJSONObject("credits")?.optJSONArray("cast")?.let { arr ->
            (0 until minOf(arr.length(), 15)).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = c.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val img = c.optString("profile_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w185$it" }
                ActorData(Actor(name, img), roleString = c.optString("character"))
            }
        } ?: emptyList()

        val trailer = obj.optJSONObject("videos")?.optJSONArray("results")?.let { arr ->
            (0 until arr.length()).firstNotNullOfOrNull { i ->
                val v = arr.optJSONObject(i) ?: return@firstNotNullOfOrNull null
                if (v.optString("site") == "YouTube" && v.optString("type") == "Trailer") {
                    "https://www.youtube.com/watch?v=${v.optString("key")}"
                } else null
            }
        }

        val recs = obj.optJSONObject("recommendations")?.optJSONArray("results")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.toSearchResponse(if (isTv) "tv" else "movie")
            }
        } ?: emptyList()

        if (isTv) {
            val seasons = obj.optJSONArray("seasons") ?: JSONArray()
            val seasonNumbers = (0 until seasons.length()).mapNotNull { i ->
                seasons.optJSONObject(i)?.optInt("season_number")?.takeIf { it > 0 }
            }
            val episodes = coroutineScope {
                seasonNumbers.map { seNum ->
                    async {
                        runCatching {
                            val sText = app.get(
                                tmdbUrl("tv/$tmdbId/season/$seNum"),
                                headers = mapOf("User-Agent" to USER_AGENT)
                            ).text
                            val epArr = JSONObject(sText).optJSONArray("episodes") ?: JSONArray()
                            (0 until epArr.length()).mapNotNull { j ->
                                val epObj = epArr.optJSONObject(j) ?: return@mapNotNull null
                                val epNum = epObj.optInt("episode_number", 0).takeIf { it > 0 } ?: return@mapNotNull null
                                val epName = epObj.optString("name").ifBlank { "Episode $epNum" }
                                val epPoster = epObj.optString("still_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w500$it" }
                                val epPlot = epObj.optString("overview").takeIf { it.isNotBlank() }
                                val epData = JSONObject().apply {
                                    put("type", "series")
                                    put("tmdbId", tmdbId)
                                    put("season", seNum)
                                    put("episode", epNum)
                                    if (imdbId != null) put("imdbId", imdbId)
                                }.toString()
                                newEpisode(epData) {
                                    this.season = seNum
                                    this.episode = epNum
                                    this.name = epName
                                    this.posterUrl = epPoster
                                    this.description = epPlot
                                }
                            }
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.score = rating
                this.tags = genres
                this.actors = actors
                this.recommendations = recs
                addTrailer(trailer)
                if (imdbId != null) addImdbId(imdbId)
            }
        }

        val data = JSONObject().apply {
            put("type", "movie")
            put("tmdbId", tmdbId)
            if (imdbId != null) put("imdbId", imdbId)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.score = rating
            this.tags = genres
            this.actors = actors
            this.recommendations = recs
            addTrailer(trailer)
            if (imdbId != null) addImdbId(imdbId)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val isSeries = obj.optString("type", "movie").let { it == "series" || it == "tv" }
        val tmdbId = obj.optInt("tmdbId", obj.optInt("id", 0)).takeIf { it > 0 } ?: return false
        val imdbId = obj.optString("imdbId").takeIf { it.startsWith("tt") }
        val season = obj.optInt("season", 1)
        val episode = obj.optInt("episode", 1)
        return resolveLinksByTmdb(name, tmdbId, imdbId, isSeries, season, episode, subtitleCallback, callback)
    }

    private fun hasExcludedGenre(obj: JSONObject): Boolean {
        val arr = obj.optJSONArray("genre_ids") ?: return false
        for (i in 0 until arr.length()) {
            if (arr.optInt(i) in EXCLUDED_GENRE_IDS) return true
        }
        return false
    }

    private fun JSONObject.toSearchResponse(forcedType: String? = null): SearchResponse? {
        val mediaType = forcedType ?: optString("media_type").ifBlank {
            if (has("first_air_date") || has("name")) "tv" else "movie"
        }
        if (mediaType != "movie" && mediaType != "tv") return null
        val id = optInt("id", 0).takeIf { it > 0 } ?: return null
        val title = (if (mediaType == "tv") optString("name") else optString("title")).ifBlank { return null }
        val poster = optString("poster_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w500$it" }
        val dateStr = if (mediaType == "tv") optString("first_air_date") else optString("release_date")
        val year = dateStr.take(4).toIntOrNull()
        val url = "$mainUrl/$mediaType/$id"
        return if (mediaType == "tv") {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }
}
