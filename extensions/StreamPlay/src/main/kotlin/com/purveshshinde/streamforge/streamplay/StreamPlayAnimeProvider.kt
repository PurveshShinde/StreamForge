package com.purveshshinde.streamforge.streamplay

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class StreamPlayAnimeProvider : MainAPI() {
    override var mainUrl = "https://anilist.co"
    override var name = "StreamPlayAnime"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "TRENDING_DESC" to "Trending Anime",
        "POPULARITY_DESC" to "Popular Anime",
        "SCORE_DESC" to "Top Rated Anime"
    )

    companion object {
        private const val ANILIST_API = "https://graphql.anilist.co"
    }

    private suspend fun anilistQuery(query: String, variables: JSONObject): JSONObject? {
        val body = JSONObject().apply {
            put("query", query)
            put("variables", variables)
        }.toString()
        val resp = runCatching {
            app.post(
                ANILIST_API,
                headers = mapOf(
                    "User-Agent" to StreamPlayProvider.USER_AGENT,
                    "Content-Type" to "application/json",
                    "Accept" to "application/json"
                ),
                json = body
            ).text
        }.getOrNull() ?: return null
        return runCatching { JSONObject(resp).optJSONObject("data") }.getOrNull()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val gql = """
            query (${"$"}page: Int, ${"$"}sort: [MediaSort]) {
              Page(page: ${"$"}page, perPage: 24) {
                pageInfo { hasNextPage }
                media(type: ANIME, sort: ${"$"}sort, isAdult: false) {
                  id
                  title { english romaji }
                  coverImage { large }
                }
              }
            }
        """.trimIndent()
        val vars = JSONObject().apply {
            put("page", page)
            put("sort", JSONArray().put(request.data))
        }
        val pageObj = anilistQuery(gql, vars)?.optJSONObject("Page") ?: return newHomePageResponse(request.name, emptyList())
        val media = pageObj.optJSONArray("media") ?: JSONArray()
        val items = (0 until media.length()).mapNotNull { i ->
            media.optJSONObject(i)?.toSearchResponse()
        }
        val hasNext = pageObj.optJSONObject("pageInfo")?.optBoolean("hasNextPage", false) ?: false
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

        val canonicalTitle = StreamPlayProvider.fetchImdbCanonicalTitle(cleanQuery)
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
        val gql = """
            query (${"$"}search: String) {
              Page(page: 1, perPage: 20) {
                media(type: ANIME, search: ${"$"}search, isAdult: false) {
                  id
                  title { english romaji }
                  coverImage { large }
                }
              }
            }
        """.trimIndent()
        val vars = JSONObject().apply { put("search", query) }
        val media = anilistQuery(gql, vars)?.optJSONObject("Page")?.optJSONArray("media") ?: return emptyList()
        return (0 until media.length()).mapNotNull { i -> media.optJSONObject(i)?.toSearchResponse() }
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
        val aniId = Regex("""/anime/(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val gql = """
            query (${"$"}id: Int) {
              Media(id: ${"$"}id, type: ANIME) {
                id
                idMal
                format
                seasonYear
                episodes
                description(asHtml: false)
                genres
                title { english romaji }
                coverImage { extraLarge large }
                bannerImage
              }
            }
        """.trimIndent()
        val media = anilistQuery(gql, JSONObject().apply { put("id", aniId) })?.optJSONObject("Media") ?: return null
        val titleObj = media.optJSONObject("title")
        val title = titleObj?.optString("english")?.ifBlank { titleObj.optString("romaji") }?.ifBlank { return null } ?: return null
        val poster = media.optJSONObject("coverImage")?.let { it.optString("extraLarge").ifBlank { it.optString("large") } }
            ?.takeIf { it.startsWith("http") }
        val banner = media.optString("bannerImage").takeIf { it.startsWith("http") }
        val plot = media.optString("description").replace(Regex("<[^>]+>"), "").trim().takeIf { it.isNotBlank() }
        val year = media.optInt("seasonYear", 0).takeIf { it > 1950 }
        val malId = media.optInt("idMal", 0).takeIf { it > 0 }
        val format = media.optString("format")
        val isMovie = format == "MOVIE"
        val epCount = media.optInt("episodes", 12).coerceAtLeast(1)

        // Resolve TMDB ID by searching title on TMDB
        val tmdbType = if (isMovie) "movie" else "tv"
        val encoded = URLEncoder.encode(title, "UTF-8")
        val tmdbJson = runCatching {
            app.get(
                StreamPlayProvider.tmdbUrl("search/$tmdbType", "query=$encoded"),
                headers = mapOf("User-Agent" to StreamPlayProvider.USER_AGENT)
            ).text
        }.getOrNull()
        val tmdbId = tmdbJson?.let {
            runCatching { JSONObject(it).optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) }.getOrNull()
        }?.takeIf { it > 0 } ?: 0

        val episodes = (1..epCount).map { epNum ->
            val epData = JSONObject().apply {
                put("type", if (isMovie) "movie" else "series")
                put("tmdbId", tmdbId)
                put("season", 1)
                put("episode", epNum)
            }.toString()
            newEpisode(epData) {
                this.season = 1
                this.episode = epNum
                this.name = "Episode $epNum"
            }
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.backgroundPosterUrl = banner
            this.plot = plot
            this.year = year
            addAniListId(aniId)
            if (malId != null) addMalId(malId)
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val isSeries = obj.optString("type", "series") == "series"
        val tmdbId = obj.optInt("tmdbId", 0).takeIf { it > 0 } ?: return false
        val season = obj.optInt("season", 1)
        val episode = obj.optInt("episode", 1)
        return StreamPlayProvider.resolveLinksByTmdb(name, tmdbId, null, isSeries, season, episode, subtitleCallback, callback)
    }

    private fun JSONObject.toSearchResponse(): SearchResponse? {
        val id = optInt("id", 0).takeIf { it > 0 } ?: return null
        val tObj = optJSONObject("title")
        val title = tObj?.optString("english")?.ifBlank { tObj.optString("romaji") }?.ifBlank { return null } ?: return null
        val poster = optJSONObject("coverImage")?.optString("large")?.takeIf { it.startsWith("http") }
        return newAnimeSearchResponse(title, "$mainUrl/anime/$id", TvType.Anime) {
            this.posterUrl = poster
        }
    }
}
