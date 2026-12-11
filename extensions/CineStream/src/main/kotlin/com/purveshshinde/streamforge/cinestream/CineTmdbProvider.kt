package com.purveshshinde.streamforge.cinestream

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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class CineTmdbProvider : MainAPI() {
    override var mainUrl = CineStreamShared.TMDB_API
    override var name = "CineTmdb"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "trending/all/week" to "Trending Movies & Series",
        "movie/popular" to "Popular Movies",
        "tv/popular" to "Popular TV Shows",
        "movie/top_rated" to "Top Rated Movies",
        "discover/movie?with_genres=27" to "Horror Movies",
        "discover/tv?with_genres=9648,10765" to "Mystery & Sci-Fi Series",
        "discover/tv?with_genres=16&with_original_language=ja" to "Anime Series"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val extra = if (request.data.startsWith("discover/")) {
            "page=$page&without_genres=99,10764,10767,10763,10766,10768"
        } else {
            "page=$page"
        }
        val text = app.get(
            CineStreamShared.tmdbUrl(request.data, extra),
            headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)
        ).text
        val obj = JSONObject(text)
        val results = obj.optJSONArray("results") ?: JSONArray()
        val filterGenres = request.data == "trending/all/week"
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

        val canonicalTitle = CineStreamShared.fetchImdbCanonicalTitle(cleanQuery)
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
                CineStreamShared.tmdbUrl("search/multi", "query=$encoded&include_adult=false"),
                headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)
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
        val parts = url.removePrefix("$mainUrl/").split("/")
        if (parts.size < 2) return null
        val type = parts[0]
        val tmdbId = parts[1].toIntOrNull() ?: return null
        val isTv = type == "tv"

        val text = app.get(
            CineStreamShared.tmdbUrl("$type/$tmdbId", "append_to_response=credits,videos,recommendations,external_ids"),
            headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)
        ).text
        val obj = JSONObject(text)

        val title = (if (isTv) obj.optString("name") else obj.optString("title")).ifBlank { return null }
        val poster = obj.optString("poster_path").takeIf { it.startsWith("/") }?.let { "${CineStreamShared.TMDB_IMG}/w500$it" }
        val backdrop = obj.optString("backdrop_path").takeIf { it.startsWith("/") }?.let { "${CineStreamShared.TMDB_IMG}/w1280$it" }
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
                val img = c.optString("profile_path").takeIf { it.startsWith("/") }?.let { "${CineStreamShared.TMDB_IMG}/w185$it" }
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
                                CineStreamShared.tmdbUrl("tv/$tmdbId/season/$seNum"),
                                headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)
                            ).text
                            val epArr = JSONObject(sText).optJSONArray("episodes") ?: JSONArray()
                            (0 until epArr.length()).mapNotNull { j ->
                                val epObj = epArr.optJSONObject(j) ?: return@mapNotNull null
                                val epNum = epObj.optInt("episode_number", 0).takeIf { it > 0 } ?: return@mapNotNull null
                                val epName = epObj.optString("name").ifBlank { "Episode $epNum" }
                                val epPoster = epObj.optString("still_path").takeIf { it.startsWith("/") }?.let { "${CineStreamShared.TMDB_IMG}/w500$it" }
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
        val payload = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val isSeries = payload.optString("type", "movie") == "series"
        val tmdbId = payload.optInt("tmdbId", 0).takeIf { it > 0 } ?: return false
        val season = payload.optInt("season", 1)
        val episode = payload.optInt("episode", 1)
        val imdbId = payload.optString("imdbId").takeIf { it.startsWith("tt") }
        return CineStreamShared.invokeMultiSources(
            sourceName = name,
            tmdbId = tmdbId,
            imdbId = imdbId,
            isSeries = isSeries,
            season = season,
            episode = episode,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }

    private fun hasExcludedGenre(obj: JSONObject): Boolean {
        val arr = obj.optJSONArray("genre_ids") ?: return false
        for (i in 0 until arr.length()) {
            if (arr.optInt(i) in CineStreamShared.EXCLUDED_GENRE_IDS) return true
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
        val poster = optString("poster_path").takeIf { it.startsWith("/") }?.let { "${CineStreamShared.TMDB_IMG}/w500$it" }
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
