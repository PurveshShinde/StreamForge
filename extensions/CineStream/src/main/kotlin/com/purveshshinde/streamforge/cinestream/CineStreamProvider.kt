package com.purveshshinde.streamforge.cinestream

import com.lagradost.cloudstream3.Episode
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

class CineStreamProvider : MainAPI() {
    override var mainUrl = "https://v3-cinemeta.strem.io"
    override var name = "CineStream"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "catalog/movie/top.json" to "Popular Movies",
        "catalog/series/top.json" to "Popular Series",
        "catalog/movie/imdbRating.json" to "Top Rated Movies",
        "catalog/series/imdbRating.json" to "Top Rated Series"
    )

    companion object {
        private val EXCLUDED_GENRES = setOf("Documentary", "Reality-TV", "Talk-Show", "News")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val skip = (page - 1) * 20
        val baseUrl = "$mainUrl/${request.data}"
        val url = if (skip > 0) baseUrl.replace(".json", "/skip=$skip.json") else baseUrl
        val text = app.get(url, headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)).text
        val metas = JSONObject(text).optJSONArray("metas") ?: JSONArray()
        val filterCarousel = request.data == "catalog/movie/top.json"
        val items = (0 until metas.length()).mapNotNull { i ->
            val m = metas.optJSONObject(i) ?: return@mapNotNull null
            if (filterCarousel && hasExcludedGenre(m)) return@mapNotNull null
            m.toSearchResponse()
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
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val results = mutableListOf<SearchResponse>()
        for (type in listOf("movie", "series")) {
            runCatching {
                val text = app.get(
                    "$mainUrl/catalog/$type/top/search=$encoded.json",
                    headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)
                ).text
                val metas = JSONObject(text).optJSONArray("metas") ?: return@runCatching
                for (i in 0 until metas.length()) {
                    metas.optJSONObject(i)?.toSearchResponse()?.let { results.add(it) }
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
        val (type, id) = if (url.trim().startsWith("{")) {
            val obj = JSONObject(url)
            obj.optString("type", "movie") to obj.optString("id")
        } else {
            val parts = url.removePrefix("$mainUrl/").removeSuffix(".json").split("/")
            val t = parts.getOrNull(1) ?: "movie"
            val i = parts.getOrNull(2) ?: return null
            t to i
        }
        val metaType = if (type == "tv" || type == "series") "series" else "movie"
        val isSeries = metaType == "series"
        if (!id.startsWith("tt")) return null

        val text = app.get(
            "$mainUrl/meta/$metaType/$id.json",
            headers = mapOf("User-Agent" to CineStreamShared.USER_AGENT)
        ).text
        val meta = JSONObject(text).optJSONObject("meta") ?: return null
        val title = meta.optString("name").ifBlank { return null }
        val poster = meta.optString("poster").takeIf { it.startsWith("http") }
        val backdrop = meta.optString("background").takeIf { it.startsWith("http") }
        val plot = meta.optString("description").takeIf { it.isNotBlank() }
        val year = meta.optString("releaseInfo").take(4).toIntOrNull()
        val rating = meta.optString("imdbRating").toDoubleOrNull()?.let { Score.from10(it) }
        val genres = meta.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        } ?: emptyList()

        val tmdbId = CineStreamShared.resolveTmdbIdFromImdb(id, isSeries)
            ?: CineStreamShared.resolveTmdbIdByTitle(title, year, isSeries)

        if (isSeries) {
            val videos = meta.optJSONArray("videos") ?: JSONArray()
            val episodes = (0 until videos.length()).mapNotNull { i ->
                val v = videos.optJSONObject(i) ?: return@mapNotNull null
                val se = v.optInt("season", 0).takeIf { it > 0 } ?: return@mapNotNull null
                val ep = v.optInt("episode", 0).takeIf { it > 0 } ?: return@mapNotNull null
                val epName = v.optString("name").ifBlank { v.optString("title").ifBlank { "Episode $ep" } }
                val epThumb = v.optString("thumbnail").takeIf { it.startsWith("http") }
                val epPlot = v.optString("overview").takeIf { it.isNotBlank() }
                val epData = JSONObject().apply {
                    put("type", "series")
                    put("imdbId", id)
                    if (tmdbId != null) put("tmdbId", tmdbId)
                    put("season", se)
                    put("episode", ep)
                }.toString()
                newEpisode(epData) {
                    this.season = se
                    this.episode = ep
                    this.name = epName
                    this.posterUrl = epThumb
                    this.description = epPlot
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.score = rating
                this.tags = genres
                addImdbId(id)
            }
        }

        val data = JSONObject().apply {
            put("type", "movie")
            put("imdbId", id)
            if (tmdbId != null) put("tmdbId", tmdbId)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.score = rating
            this.tags = genres
            addImdbId(id)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val type = obj.optString("type", "movie")
        val isSeries = type == "series" || type == "tv"
        val imdbId = obj.optString("imdbId").ifBlank { obj.optString("id") }.takeIf { it.startsWith("tt") }
        var tmdbId = obj.optInt("tmdbId", 0).takeIf { it > 0 }
        if (tmdbId == null && imdbId != null) {
            tmdbId = CineStreamShared.resolveTmdbIdFromImdb(imdbId, isSeries)
        }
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

    private fun hasExcludedGenre(obj: JSONObject): Boolean {
        val arr = obj.optJSONArray("genres") ?: return false
        for (i in 0 until arr.length()) {
            if (arr.optString(i) in EXCLUDED_GENRES) return true
        }
        return false
    }

    private fun JSONObject.toSearchResponse(): SearchResponse? {
        val id = optString("imdb_id").ifBlank { optString("id") }.takeIf { it.startsWith("tt") } ?: return null
        val title = optString("name").ifBlank { return null }
        val type = optString("type", "movie")
        val poster = optString("poster").takeIf { it.startsWith("http") }
        val year = optString("releaseInfo").take(4).toIntOrNull()
        val url = "$mainUrl/meta/$type/$id.json"
        return if (type == "series") {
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
