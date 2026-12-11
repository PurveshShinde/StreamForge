package com.purveshshinde.streamforge.cinestream

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class CineSimklProvider : MainAPI() {
    override var mainUrl = "https://simkl.com"
    override var name = "CineSimkl"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "movies/trending" to "Trending Movies",
        "tv/trending" to "Trending TV Shows",
        "anime/trending" to "Trending Anime",
        "movies/best/voted" to "Top Rated Movies",
        "tv/best/voted" to "Top Rated TV Shows"
    )

    companion object {
        private const val API_URL = "https://api.simkl.com"
        private const val IMG_URL = "https://simkl.in/posters"
        private const val FANART_URL = "https://simkl.in/fanart"
    }

    private fun simklHeaders(): Map<String, String> = mapOf(
        "User-Agent" to CineStreamShared.USER_AGENT,
        "Content-Type" to "application/json"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val clientId = BuildConfig.SIMKL_CLIENT_ID
        val url = "$API_URL/${request.data}?extended=full&client_id=$clientId&page=$page&limit=20"
        val text = app.get(url, headers = simklHeaders()).text
        val arr = JSONArray(text)
        val simklType = when {
            request.data.startsWith("movies") -> "movie"
            request.data.startsWith("anime") -> "anime"
            else -> "tv"
        }
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.toSearchResponse(simklType)
        }
        return newHomePageResponse(HomePageList(request.name, items), hasNext = items.size >= 15)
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
        val clientId = BuildConfig.SIMKL_CLIENT_ID
        val encoded = URLEncoder.encode(query, "UTF-8")
        val results = mutableListOf<SearchResponse>()
        for (type in listOf("movie", "tv", "anime")) {
            runCatching {
                val text = app.get(
                    "$API_URL/search/$type?q=$encoded&page=1&limit=10&extended=full&client_id=$clientId",
                    headers = simklHeaders()
                ).text
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.toSearchResponse(type)?.let { results.add(it) }
                }
            }
        }
        return results.distinctBy { it.url }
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
        val simklType = parts.getOrNull(0) ?: return null
        val simklId = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val clientId = BuildConfig.SIMKL_CLIENT_ID

        val endpointType = if (simklType == "movie") "movies" else if (simklType == "anime") "anime" else "tv"
        val text = app.get(
            "$API_URL/$endpointType/$simklId?client_id=$clientId&extended=full",
            headers = simklHeaders()
        ).text
        val obj = JSONObject(text)

        val title = obj.optString("title").ifBlank { return null }
        val poster = obj.optString("poster").takeIf { it.isNotBlank() }?.let { "${IMG_URL}/${it}_m.jpg" }
        val fanart = obj.optString("fanart").takeIf { it.isNotBlank() }?.let { "${FANART_URL}/${it}_medium.jpg" }
        val plot = obj.optString("overview").takeIf { it.isNotBlank() }
        val year = obj.optInt("year", 0).takeIf { it > 1900 }
        val rating = obj.optJSONObject("ratings")?.optJSONObject("imdb")?.optDouble("rating", 0.0)
            ?.takeIf { it > 0.0 }?.let { Score.from10(it) }
        val ids = obj.optJSONObject("ids")
        val imdbId = ids?.optString("imdb")?.takeIf { it.startsWith("tt") }
        val tmdbId = ids?.optString("tmdb")?.toIntOrNull()
            ?: if (imdbId != null) CineStreamShared.resolveTmdbIdFromImdb(imdbId, simklType != "movie") else null
        val genres = obj.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        } ?: emptyList()

        if (simklType != "movie") {
            val epsJson = app.get(
                "$API_URL/$endpointType/episodes/$simklId?client_id=$clientId&extended=full",
                headers = simklHeaders()
            ).text
            val epsArr = runCatching { JSONArray(epsJson) }.getOrDefault(JSONArray())
            val episodes = (0 until epsArr.length()).mapNotNull { i ->
                val epObj = epsArr.optJSONObject(i) ?: return@mapNotNull null
                val epNum = epObj.optInt("episode", 0).takeIf { it > 0 } ?: return@mapNotNull null
                val seNum = epObj.optInt("season", 1).coerceAtLeast(1)
                val epName = epObj.optString("title").ifBlank { "Episode $epNum" }
                val epThumb = epObj.optString("img").takeIf { it.isNotBlank() }?.let { "https://simkl.in/episodes/${it}_c.jpg" }
                val epPlot = epObj.optString("description").takeIf { it.isNotBlank() }
                val epData = JSONObject().apply {
                    put("type", "series")
                    if (tmdbId != null) put("tmdbId", tmdbId)
                    if (imdbId != null) put("imdbId", imdbId)
                    put("season", seNum)
                    put("episode", epNum)
                }.toString()
                newEpisode(epData) {
                    this.season = seNum
                    this.episode = epNum
                    this.name = epName
                    this.posterUrl = epThumb
                    this.description = epPlot
                }
            }
            val tvType = if (simklType == "anime") TvType.Anime else TvType.TvSeries
            return newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = fanart
                this.plot = plot
                this.year = year
                this.score = rating
                this.tags = genres
                if (imdbId != null) addImdbId(imdbId)
            }
        }

        val data = JSONObject().apply {
            put("type", "movie")
            if (tmdbId != null) put("tmdbId", tmdbId)
            if (imdbId != null) put("imdbId", imdbId)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.backgroundPosterUrl = fanart
            this.plot = plot
            this.year = year
            this.score = rating
            this.tags = genres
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
        val isSeries = obj.optString("type", "movie") == "series"
        val tmdbId = obj.optInt("tmdbId", 0).takeIf { it > 0 }
        val imdbId = obj.optString("imdbId").takeIf { it.startsWith("tt") }
        val season = obj.optInt("season", 1)
        val episode = obj.optInt("episode", 1)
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

    private fun JSONObject.toSearchResponse(type: String): SearchResponse? {
        val title = optString("title").ifBlank { return null }
        val ids = optJSONObject("ids") ?: return null
        val id = ids.optInt("simkl_id", 0).takeIf { it > 0 }
            ?: ids.optInt("simkl", 0).takeIf { it > 0 }
            ?: return null
        val poster = optString("poster").takeIf { it.isNotBlank() }?.let { "${IMG_URL}/${it}_m.jpg" }
        val year = optInt("year", 0).takeIf { it > 1900 }
        val url = "$mainUrl/$type/$id"
        return when (type) {
            "movie" -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
            "anime" -> newTvSeriesSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }
}
