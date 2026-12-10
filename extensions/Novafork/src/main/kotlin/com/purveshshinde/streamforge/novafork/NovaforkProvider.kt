package com.purveshshinde.streamforge.novafork

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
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
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class NovaforkProvider : MainAPI() {
    override var mainUrl = "https://novafork.watch"
    override var name = "Novafork"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "trending/movie/week" to "Trending Movies",
        "trending/tv/week" to "Trending TV Shows",
        "movie/popular" to "Popular Movies",
        "tv/popular" to "Popular TV Shows",
        "movie/top_rated" to "Top Rated Movies",
        "tv/top_rated" to "Top Rated TV Shows"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val TMDB_API = "https://api.tmdb.org/3"
        private const val TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"
        private const val TMDB_IMG = "https://image.tmdb.org/t/p"
    }

    private fun tmdbUrl(path: String, extra: String = ""): String {
        val sep = if (path.contains("?")) "&" else "?"
        val tail = if (extra.isNotEmpty()) "&$extra" else ""
        return "$TMDB_API/$path${sep}api_key=$TMDB_KEY&language=en-US$tail"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val typeHint = if (request.data.contains("tv")) "tv" else "movie"
        val text = app.get(
            tmdbUrl(request.data, "page=$page"),
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text
        val json = JSONObject(text)
        val results = json.optJSONArray("results") ?: JSONArray()
        val items = (0 until results.length()).mapNotNull { idx ->
            results.optJSONObject(idx)?.toSearchResponse(typeHint)
        }
        val totalPages = json.optInt("total_pages", 1)
        return newHomePageResponse(HomePageList(request.name, items), hasNext = page < totalPages)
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
            tmdbUrl("search/multi", "query=$encoded&include_adult=false"),
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text
        val results = JSONObject(text).optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { idx ->
            val obj = results.optJSONObject(idx) ?: return@mapNotNull null
            val mt = obj.optString("media_type")
            if (mt != "movie" && mt != "tv") return@mapNotNull null
            obj.toSearchResponse(mt)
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
        val match = Regex("""/(?:details|play)/(movie|tv)/(\d+)""").find(url) ?: return null
        val mediaType = match.groupValues[1]
        val tmdbId = match.groupValues[2]

        val text = app.get(
            tmdbUrl("$mediaType/$tmdbId", "append_to_response=external_ids,credits,recommendations,videos"),
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text
        val json = JSONObject(text)

        val title = json.optString(if (mediaType == "tv") "name" else "title").trim().ifEmpty { return null }
        val imdbId = json.optString("imdb_id").takeIf { it.startsWith("tt") }
            ?: json.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }
        val poster = json.optString("poster_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w500$it" }
        val backdrop = json.optString("backdrop_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w1280$it" }
        val plot = json.optString("overview").trim().ifEmpty { null }
        val dateStr = json.optString(if (mediaType == "tv") "first_air_date" else "release_date")
        val year = dateStr.take(4).toIntOrNull()
        val rating = json.optDouble("vote_average", 0.0).takeIf { it > 0.0 }?.toString()

        val genresArr = json.optJSONArray("genres") ?: JSONArray()
        val genres = (0 until genresArr.length()).mapNotNull {
            genresArr.optJSONObject(it)?.optString("name")?.trim()?.takeIf { g -> g.isNotEmpty() }
        }

        val castArr = json.optJSONObject("credits")?.optJSONArray("cast") ?: JSONArray()
        val actors = (0 until minOf(castArr.length(), 15)).mapNotNull {
            val c = castArr.optJSONObject(it) ?: return@mapNotNull null
            val actorName = c.optString("name").trim().ifEmpty { return@mapNotNull null }
            val profile = c.optString("profile_path").takeIf { p -> p.startsWith("/") }?.let { p -> "$TMDB_IMG/w185$p" }
            ActorData(Actor(actorName, profile))
        }

        val videosArr = json.optJSONObject("videos")?.optJSONArray("results") ?: JSONArray()
        val trailerUrl = (0 until videosArr.length()).firstNotNullOfOrNull {
            val v = videosArr.optJSONObject(it) ?: return@firstNotNullOfOrNull null
            if (v.optString("site").equals("YouTube", true) && v.optString("type").equals("Trailer", true)) {
                v.optString("key").takeIf { k -> k.isNotBlank() }?.let { k -> "https://www.youtube.com/watch?v=$k" }
            } else null
        }

        val recsArr = json.optJSONObject("recommendations")?.optJSONArray("results") ?: JSONArray()
        val recs = (0 until recsArr.length()).mapNotNull {
            recsArr.optJSONObject(it)?.toSearchResponse(mediaType)
        }

        return if (mediaType == "tv") {
            val seasonsArr = json.optJSONArray("seasons") ?: JSONArray()
            val seasonNumbers = (0 until seasonsArr.length()).mapNotNull {
                val s = seasonsArr.optJSONObject(it) ?: return@mapNotNull null
                val sNum = s.optInt("season_number", 0)
                if (sNum > 0) sNum else null
            }

            val episodes = seasonNumbers.amap { sNum ->
                runCatching {
                    val sText = app.get(
                        tmdbUrl("tv/$tmdbId/season/$sNum"),
                        headers = mapOf("User-Agent" to USER_AGENT)
                    ).text
                    val epArr = JSONObject(sText).optJSONArray("episodes") ?: JSONArray()
                    (0 until epArr.length()).mapNotNull { idx ->
                        val epObj = epArr.optJSONObject(idx) ?: return@mapNotNull null
                        val epNum = epObj.optInt("episode_number", 0)
                        if (epNum <= 0) return@mapNotNull null
                        val epData = JSONObject().apply {
                            put("tmdbId", tmdbId)
                            put("imdbId", imdbId ?: "")
                            put("type", "tv")
                            put("season", sNum)
                            put("episode", epNum)
                        }.toString()
                        newEpisode(epData) {
                            this.name = epObj.optString("name").trim().ifEmpty { "Episode $epNum" }
                            this.season = sNum
                            this.episode = epNum
                            this.description = epObj.optString("overview").trim().ifEmpty { null }
                            this.posterUrl = epObj.optString("still_path")
                                .takeIf { it.startsWith("/") }
                                ?.let { "$TMDB_IMG/w300$it" }
                        }
                    }
                }.getOrDefault(emptyList<Episode>())
            }.flatten()

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = Score.from10(rating)
                this.actors = actors
                this.recommendations = recs
                addTrailer(trailerUrl)
            }
        } else {
            val movieData = JSONObject().apply {
                put("tmdbId", tmdbId)
                put("imdbId", imdbId ?: "")
                put("type", "movie")
            }.toString()

            newMovieLoadResponse(title, url, TvType.Movie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = Score.from10(rating)
                this.actors = actors
                this.recommendations = recs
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
        val tmdbId = payload.optString("tmdbId").takeIf { it.isNotBlank() } ?: return false
        val imdbId = payload.optString("imdbId").takeIf { it.startsWith("tt") }
        val isTv = payload.optString("type") == "tv"
        val season = payload.optInt("season", 1)
        val episode = payload.optInt("episode", 1)

        // OpenSubtitles v3 multi-language subtitle fallback
        if (imdbId != null) {
            runCatching {
                val subEndpoint = if (isTv) {
                    "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
                } else {
                    "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
                }
                val subText = app.get(subEndpoint, headers = mapOf("User-Agent" to USER_AGENT)).text
                val subs = JSONObject(subText).optJSONArray("subtitles") ?: JSONArray()
                for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i) ?: continue
                    val subUrl = sub.optString("url").trim().ifEmpty { continue }
                    val subLang = sub.optString("lang").trim().ifEmpty { "en" }
                    subtitleCallback.invoke(newSubtitleFile(subLang, subUrl))
                }
            }
        }

        val embedUrls = buildList {
            if (isTv) {
                add("https://moviesapi.club/tv/$tmdbId-$season-$episode")
                add("https://vidlink.pro/tv/$tmdbId/$season/$episode")
                if (imdbId != null) add("https://vidsrc-embed.ru/embed/tv/$imdbId-$season-$episode")
                add("https://player.videasy.net/tv/$tmdbId/$season/$episode")
                add("https://111movies.com/tv/$tmdbId/$season/$episode")
                add("https://player.vidzee.wtf/embed/tv/$tmdbId/$season/$episode")
                add("https://vidsrc.to/embed/tv/$tmdbId/$season/$episode")
                add("https://www.2embed.cc/embedtv/$tmdbId&s=$season&e=$episode")
                add("https://mapple.uk/watch/tv/$tmdbId-$season-$episode")
                if (imdbId != null) add("https://primesrc.me/embed/tv?imdb=$imdbId&season=$season&episode=$episode")
                add("https://multiembed.mov/?video_id=$tmdbId&tmdb=1&s=$season&e=$episode")
                add("https://player.autoembed.cc/embed/tv/$tmdbId/$season/$episode")
            } else {
                add("https://moviesapi.club/movie/$tmdbId")
                add("https://vidlink.pro/movie/$tmdbId")
                if (imdbId != null) add("https://vidsrc-embed.ru/embed/movie/$imdbId")
                add("https://player.videasy.net/movie/$tmdbId")
                add("https://111movies.com/movie/$tmdbId")
                add("https://player.vidzee.wtf/embed/movie/$tmdbId")
                add("https://vidsrc.to/embed/movie/$tmdbId")
                add("https://www.2embed.cc/embed/$tmdbId")
                add("https://mapple.uk/watch/movie/$tmdbId")
                add("https://primesrc.me/embed/movie?tmdb=$tmdbId")
                add("https://multiembed.mov/?video_id=$tmdbId&tmdb=1")
                add("https://player.autoembed.cc/embed/movie/$tmdbId")
            }
        }

        val results = embedUrls.amap { embedUrl ->
            runCatching {
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)
            }.getOrDefault(false)
        }

        return results.any { it }
    }

    private fun JSONObject.toSearchResponse(mediaType: String): SearchResponse? {
        val id = optInt("id", 0)
        if (id <= 0) return null
        val isTv = mediaType == "tv"
        val title = optString(if (isTv) "name" else "title").trim().ifEmpty { return null }
        val poster = optString("poster_path").takeIf { it.startsWith("/") }?.let { "$TMDB_IMG/w342$it" }
        val rating = optDouble("vote_average", 0.0).takeIf { it > 0.0 }?.toString()
        val url = "$mainUrl/details/$mediaType/$id"

        return if (isTv) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        }
    }
}
