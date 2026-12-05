/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import com.lagradost.api.Log
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class AniVortexProvider : MainAPI() {

    override var mainUrl = "https://api.anivortex.in"
    override var name = "AniVortex"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasQuickSearch = true
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.TvSeries,
        TvType.Movie
    )

    override val mainPage = mainPageOf(
        "home:movie_series" to "Movies & Series",
        "section:anime:latest_anime" to "Latest Anime",
        "section:movie_series:recent_movies" to "Recent Movies",
        "section:movie_series:recent_series" to "Recent TV Series",
        "section:anime:top_rated_anime" to "Top Rated Anime",
        "section:movie_series:popular_series" to "Popular TV Series",
        "ott:netflix" to "Netflix",
        "ott:primevideo" to "Prime Video",
        "ott:jiohotstar" to "JioHotstar",
        "ott:crunchyroll" to "Crunchyroll",
        "ott:sonyliv" to "SonyLiv",
        "ott:zee5" to "Zee5",
        "ott:mxplayer" to "MX Player",
        "ott:showmax" to "Showmax"
    )

    private val ottCursorMap = ConcurrentHashMap<String, String>()

    private suspend fun apiGet(url: String, headers: Map<String, String>): NiceResponse {
        val response = app.get(url, headers = headers)
        if (response.code != 401) return response

        Log.w(name, "Got 401, triggering re-registration and retry...")
        if (!AniVortexRegistration.reRegister()) return response

        val pathAndQuery = url.removePrefix(mainUrl)
        val qIdx = pathAndQuery.indexOf('?')
        val path = if (qIdx >= 0) pathAndQuery.substring(0, qIdx) else pathAndQuery
        val queryMap = if (qIdx >= 0 && qIdx + 1 < pathAndQuery.length) {
            pathAndQuery.substring(qIdx + 1).split('&').mapNotNull { pair ->
                val parts = pair.split('=', limit = 2)
                if (parts.size == 2) parts[0] to java.net.URLDecoder.decode(parts[1], "UTF-8") else null
            }.toMap()
        } else emptyMap()

        val (sortedQuery, freshHeaders) = AniVortexAuth.buildHeaders("GET", path, queryMap)
        val retryUrl = if (sortedQuery.isNotEmpty()) "$mainUrl$path?$sortedQuery" else "$mainUrl$path"
        return app.get(retryUrl, headers = freshHeaders)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (!AniVortexRegistration.ensureRegistered()) {
            Log.e(name, "Registration not ready: ${AniVortexRegistration.lastFailure}")
            return null
        }

        val data = request.data
        return when {
            data == "home:all" -> coroutineScope {
                val movieDef = async { fetchCatalogHome("movie_series") }
                val animeDef = async { fetchCatalogHome("anime") }
                val ottDef = async {
                    val platforms = listOf(
                        "netflix" to "Netflix",
                        "primevideo" to "Prime Video",
                        "jiohotstar" to "JioHotstar",
                        "crunchyroll" to "Crunchyroll",
                        "sonyliv" to "SonyLiv",
                        "zee5" to "Zee5",
                        "mxplayer" to "MX Player",
                        "showmax" to "Showmax"
                    )
                    platforms.map { (slug, title) -> async { fetchOttSection(slug, title) } }
                        .awaitAll()
                        .filterNotNull()
                }
                val combined = mergeAndSortHomeSections(movieDef.await(), animeDef.await(), ottDef.await())
                newHomePageResponse(combined, hasNext = false)
            }

            data.startsWith("home:") -> {
                val catalog = data.removePrefix("home:")
                val sections = fetchCatalogHome(catalog)
                newHomePageResponse(sections, hasNext = false)
            }

            data.startsWith("section:") -> {
                val parts = data.removePrefix("section:").split(":", limit = 2)
                val catalog = parts.getOrElse(0) { "movie_series" }
                val key = parts.getOrElse(1) { "" }
                val query = mapOf("catalog" to catalog, "include_adult" to "false")
                val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", "/api/v1/catalog/home", query)
                val res = apiGet("$mainUrl/api/v1/catalog/home?$sortedQuery", headers)
                val parsed = runCatching { parseJson<CatalogHomeResponse>(res.text) }.getOrNull()
                val matched = parsed?.sections?.firstOrNull {
                    it.key.equals(key, ignoreCase = true) ||
                        it.title?.contains(key.replace("_", " "), ignoreCase = true) == true
                }
                val items = matched?.items?.mapNotNull { it.toSearchResponse() }.orEmpty()
                val isHorizontal = matched?.presentation.equals("hero", ignoreCase = true)
                newHomePageResponse(HomePageList(request.name, items, isHorizontal), hasNext = false)
            }

            data.startsWith("explore:") -> {
                val catalog = data.removePrefix("explore:")
                val query = mapOf(
                    "catalog" to catalog,
                    "page" to page.toString(),
                    "limit" to "24",
                    "include_adult" to "false"
                )
                val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", "/api/v1/catalog/explore", query)
                val res = apiGet("$mainUrl/api/v1/catalog/explore?$sortedQuery", headers)
                val parsed = runCatching { parseJson<CatalogExploreResponse>(res.text) }.getOrNull()
                val items = parsed?.items?.mapNotNull { it.toSearchResponse() }.orEmpty()
                newHomePageResponse(HomePageList(request.name, items), hasNext = parsed?.hasMore == true)
            }

            data.startsWith("ott:") -> {
                val slug = data.removePrefix("ott:")
                val path = "/api/v1/catalog/ott-platforms/$slug/titles"
                val query = buildMap {
                    put("sort", "popular")
                    put("include_adult", "false")
                    put("limit", "24")
                    if (page > 1) {
                        ottCursorMap[slug]?.let { put("cursor", it) }
                    }
                }
                val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", path, query)
                val res = apiGet("$mainUrl$path?$sortedQuery", headers)
                val parsed = runCatching { parseJson<OttTitlesResponse>(res.text) }.getOrNull()
                val nextCursor = parsed?.page?.nextCursor
                if (!nextCursor.isNullOrBlank()) {
                    ottCursorMap[slug] = nextCursor
                } else {
                    ottCursorMap.remove(slug)
                }
                val items = parsed?.items?.mapNotNull { it.toSearchResponse() }.orEmpty()
                newHomePageResponse(HomePageList(request.name, items), hasNext = parsed?.page?.hasMore == true)
            }

            else -> null
        }
    }

    private suspend fun fetchOttSection(slug: String, title: String): HomePageList? {
        return runCatching {
            val path = "/api/v1/catalog/ott-platforms/$slug/titles"
            val query = mapOf("sort" to "popular", "include_adult" to "false", "limit" to "20")
            val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", path, query)
            val res = apiGet("$mainUrl$path?$sortedQuery", headers)
            val parsed = parseJson<OttTitlesResponse>(res.text)
            val items = parsed.items?.mapNotNull { it.toSearchResponse() }.orEmpty()
            if (items.isEmpty()) null else HomePageList(title, items)
        }.onFailure {
            Log.e(name, "Failed to fetch OTT section $slug: ${it.message}")
        }.getOrNull()
    }

    private suspend fun fetchCatalogHome(catalog: String): List<HomePageList> {
        val query = mapOf("catalog" to catalog, "include_adult" to "false")
        val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", "/api/v1/catalog/home", query)
        val res = apiGet("$mainUrl/api/v1/catalog/home?$sortedQuery", headers)
        val parsed = runCatching { parseJson<CatalogHomeResponse>(res.text) }
            .onFailure { Log.e(name, "Failed to parse catalog home response for $catalog: ${it.message}") }
            .getOrNull() ?: return emptyList()

        return parsed.sections.orEmpty().mapNotNull { section ->
            val items = section.items?.mapNotNull { it.toSearchResponse() }.orEmpty()
            if (items.isEmpty()) return@mapNotNull null
            val title = cleanSectionTitle(section.title ?: section.key ?: "Featured", catalog)
            val isHero = section.presentation.equals("hero", ignoreCase = true)
            HomePageList(title, items, isHorizontalImages = isHero)
        }
    }

    private fun cleanSectionTitle(title: String, catalog: String): String {
        var clean = title.trim()
        if (clean.contains("_")) {
            clean = clean.split("_").joinToString(" ") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            }
        }
        if (catalog == "anime") {
            clean = when {
                clean.equals("Latest", true) -> "Latest Anime"
                clean.equals("Recently Added", true) -> "Recently Added Anime"
                clean.equals("Top Rated", true) -> "Top Rated Anime"
                clean.equals("Popular", true) -> "Popular Anime"
                clean.equals("Action", true) -> "Action Anime"
                clean.equals("Romance", true) -> "Romance Anime"
                clean.equals("Comedy", true) -> "Comedy Anime"
                else -> clean
            }
        } else {
            clean = when {
                clean.equals("Popular", true) -> "Popular Series"
                clean.equals("Action", true) -> "Action Movies"
                else -> clean
            }
        }
        return clean.replace("On Imdb", "on IMDb", ignoreCase = true)
            .replace("Imdb", "IMDb", ignoreCase = true)
    }

    private fun mergeAndSortHomeSections(
        movieSections: List<HomePageList>,
        animeSections: List<HomePageList>,
        ottSections: List<HomePageList>
    ): List<HomePageList> {
        val result = mutableListOf<HomePageList>()
        val used = linkedSetOf<String>()

        fun addMatching(source: List<HomePageList>, predicate: (HomePageList) -> Boolean) {
            val item = source.firstOrNull { predicate(it) && !used.contains(it.name) }
            if (item != null) {
                result.add(item)
                used.add(item.name)
            }
        }

        addMatching(movieSections) { it.isHorizontalImages }
        if (result.isEmpty()) addMatching(animeSections) { it.isHorizontalImages }
        addMatching(animeSections) { it.name.contains("latest", true) }
        addMatching(movieSections) { it.name.contains("recent", true) && it.name.contains("movie", true) }
        addMatching(movieSections) { it.name.contains("recent", true) && (it.name.contains("series", true) || it.name.contains("tv", true)) }
        addMatching(ottSections) { it.name.contains("netflix", true) }
        addMatching(ottSections) { it.name.contains("prime", true) }
        addMatching(ottSections) { it.name.contains("hotstar", true) }
        addMatching(ottSections) { it.name.contains("crunchyroll", true) }
        addMatching(movieSections) { it.name.contains("week", true) && it.name.contains("movie", true) }
        addMatching(movieSections) { it.name.contains("week", true) && (it.name.contains("series", true) || it.name.contains("tv", true)) }
        addMatching(ottSections) { it.name.contains("sonyliv", true) }
        addMatching(ottSections) { it.name.contains("zee5", true) }
        addMatching(animeSections) { it.name.contains("top", true) || it.name.contains("rated", true) }
        addMatching(movieSections) { it.name.contains("imdb", true) && it.name.contains("movie", true) }
        addMatching(movieSections) { it.name.contains("imdb", true) && (it.name.contains("series", true) || it.name.contains("tv", true)) }
        addMatching(movieSections) { it.name.contains("popular", true) }
        addMatching(animeSections) { it.name.contains("popular", true) }
        ottSections.filterNot { used.contains(it.name) }.forEach { result.add(it); used.add(it.name) }
        addMatching(animeSections) { it.name.contains("action", true) }
        addMatching(movieSections) { it.name.contains("action", true) }
        animeSections.filterNot { used.contains(it.name) || it.isHorizontalImages }.forEach { result.add(it); used.add(it.name) }
        movieSections.filterNot { used.contains(it.name) || it.isHorizontalImages }.forEach { result.add(it); used.add(it.name) }
        return result
    }

    private fun formatScore(rating: Double?): Score? {
        if (rating == null || rating <= 0.0) return null
        return Score.from10(String.format(Locale.US, "%.1f", rating))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        if (!AniVortexRegistration.ensureRegistered()) {
            Log.e(name, "Registration not ready: ${AniVortexRegistration.lastFailure}")
            return null
        }
        val params = mapOf("q" to query)
        val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", "/api/v1/search", params)
        val res = apiGet("$mainUrl/api/v1/search?$sortedQuery", headers)
        val parsed = runCatching { parseJson<AniVortexSearchResponse>(res.text) }.getOrNull() ?: return null
        return parsed.items?.mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        if (!AniVortexRegistration.ensureRegistered()) {
            Log.e(name, "Registration not ready: ${AniVortexRegistration.lastFailure}")
            return null
        }

        val titleId = url.trimEnd('/').substringAfterLast('/').toIntOrNull() ?: return null
        val detailPath = "/api/v1/titles/$titleId"
        val query = mapOf("include_adult" to "false")
        val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", detailPath, query)
        val detailRes = apiGet("$mainUrl$detailPath?$sortedQuery", headers)
        val detail = runCatching { parseJson<TitleDetail>(detailRes.text) }.getOrNull() ?: return null

        val contentType = detail.contentType?.lowercase(Locale.ROOT)
        val isMovie = contentType == "movie" || contentType == "anime_movie"
        val isAnime = contentType == "anime" || contentType == "anime_movie"
        val titleName = detail.title ?: detail.originalTitle ?: "Untitled"

        val tmdb = AniVortexTmdb.fetchMetadata(
            title = titleName,
            originalTitle = detail.originalTitle,
            year = detail.releaseYear,
            isMovie = isMovie,
            explicitTmdbId = detail.tmdbId,
            explicitImdbId = detail.imdbId
        )

        val finalPoster = detail.posterUrl ?: tmdb?.posterUrl
        val finalBackdrop = detail.backdropUrl ?: tmdb?.backdropUrl
        val finalPlot = detail.overview?.takeIf { it.isNotBlank() } ?: tmdb?.overview
        val finalScore = formatScore(detail.rating ?: tmdb?.rating)
        val finalTags = detail.genres?.takeIf { it.isNotEmpty() } ?: tmdb?.genres.orEmpty()
        val recommendations = detail.recommendations?.mapNotNull { it.toSearchResponse() }.orEmpty()

        if (isMovie) {
            val data = EpisodeDataPayload(titleId = titleId, isMovie = true).toJson()
            return newMovieLoadResponse(titleName, url, if (isAnime) TvType.AnimeMovie else TvType.Movie, data) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalBackdrop
                this.year = detail.releaseYear
                this.plot = finalPlot
                this.score = finalScore
                this.tags = finalTags
                this.recommendations = recommendations
                (detail.imdbId ?: tmdb?.imdbId)?.let { addImdbId(it) }
                tmdb?.trailerUrl?.let { addTrailer(it) }
                tmdb?.actors?.takeIf { it.isNotEmpty() }?.let { addActors(it) }
            }
        }

        val watchPath = "/api/v1/titles/$titleId/watch"
        val (watchQuery, watchHeaders) = AniVortexAuth.buildHeaders("GET", watchPath, query)
        val watchRes = apiGet("$mainUrl$watchPath?$watchQuery", watchHeaders)
        val watch = runCatching { parseJson<TitleWatchResponse>(watchRes.text) }.getOrNull()

        val episodes = mutableListOf<Episode>()
        watch?.seasons.orEmpty().forEach { season ->
            val seasonId = season.id ?: return@forEach
            val epPath = "/api/v1/seasons/$seasonId/episodes"
            val (epQuery, epHeaders) = AniVortexAuth.buildHeaders("GET", epPath, query)
            val epRes = apiGet("$mainUrl$epPath?$epQuery", epHeaders)
            val epResp = runCatching { parseJson<SeasonEpisodesResponse>(epRes.text) }.getOrNull()
            epResp?.episodes.orEmpty().forEach { ep ->
                val epId = ep.id ?: return@forEach
                val epPayload = EpisodeDataPayload(titleId = titleId, episodeId = epId, isMovie = false).toJson()
                episodes.add(newEpisode(epPayload) {
                    this.name = ep.title ?: "Episode ${ep.episodeNumber ?: 1}"
                    this.episode = ep.episodeNumber
                    this.season = ep.seasonNumber ?: season.seasonNumber
                    this.posterUrl = ep.thumbnailUrl ?: finalPoster
                    this.description = ep.description
                    this.runTime = ep.durationSeconds?.div(60)
                    addDate(ep.releaseDate)
                })
            }
        }

        return if (isAnime) {
            newAnimeLoadResponse(titleName, url, TvType.Anime) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalBackdrop
                this.year = detail.releaseYear
                this.plot = finalPlot
                this.score = finalScore
                this.tags = finalTags
                this.recommendations = recommendations
                (detail.imdbId ?: tmdb?.imdbId)?.let { addImdbId(it) }
                tmdb?.trailerUrl?.let { addTrailer(it) }
                tmdb?.actors?.takeIf { it.isNotEmpty() }?.let { addActors(it) }
                addEpisodes(com.lagradost.cloudstream3.DubStatus.Subbed, episodes)
            }
        } else {
            newTvSeriesLoadResponse(titleName, url, TvType.TvSeries, episodes) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalBackdrop
                this.year = detail.releaseYear
                this.plot = finalPlot
                this.score = finalScore
                this.tags = finalTags
                this.recommendations = recommendations
                (detail.imdbId ?: tmdb?.imdbId)?.let { addImdbId(it) }
                tmdb?.trailerUrl?.let { addTrailer(it) }
                tmdb?.actors?.takeIf { it.isNotEmpty() }?.let { addActors(it) }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!AniVortexRegistration.ensureRegistered()) {
            Log.e(name, "Registration not ready: ${AniVortexRegistration.lastFailure}")
            return false
        }

        val payload = runCatching { parseJson<EpisodeDataPayload>(data) }.getOrNull() ?: return false
        val path = "/api/v1/titles/${payload.titleId}/playback"
        val query = buildMap {
            put("include_adult", "false")
            if (!payload.isMovie && payload.episodeId != null) {
                put("episode_id", payload.episodeId.toString())
            }
        }
        val (sortedQuery, headers) = AniVortexAuth.buildHeaders("GET", path, query)
        val res = apiGet("$mainUrl$path?$sortedQuery", headers)
        val playback = runCatching { parseJson<PlaybackResponse>(res.text) }.getOrNull() ?: return false

        var emittedAny = false

        suspend fun emitServer(server: PlaybackServer?) {
            if (server == null) return
            val serverLabel = server.name ?: server.key ?: "Default"
            server.languages.orEmpty().forEach { langObj ->
                val langLabel = langObj.name ?: langObj.code ?: ""
                langObj.playback?.qualities.orEmpty().forEach { q ->
                    val streamUrl = q.url?.takeIf { it.isNotBlank() } ?: return@forEach
                    val qualityLabel = q.quality ?: "Auto"
                    val linkName = "$name $serverLabel ${langLabel.trim()} [$qualityLabel] (HLS)".trim()
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = linkName,
                            url = streamUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.quality = getQualityInt(q.quality)
                        }
                    )
                    emittedAny = true
                }
                langObj.downloadOptions.orEmpty().forEach { dl ->
                    val dlUrl = dl.url?.takeIf { it.isNotBlank() } ?: return@forEach
                    val qualityLabel = dl.quality ?: "Auto"
                    val linkName = "$name $serverLabel ${langLabel.trim()} [$qualityLabel]".trim()
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = linkName,
                            url = dlUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = getQualityInt(dl.quality)
                        }
                    )
                    emittedAny = true
                }
            }
            server.subtitles.orEmpty().forEach { sub ->
                val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@forEach
                subtitleCallback.invoke(
                    newSubtitleFile(
                        lang = sub.label ?: sub.language ?: "Subtitle",
                        url = subUrl
                    )
                )
            }
        }

        emitServer(playback.server)
        return emittedAny
    }

    private fun CatalogItem.toSearchResponse(): SearchResponse? {
        val titleId = id ?: return null
        val itemTitle = title ?: return null
        val href = "$mainUrl/api/v1/titles/$titleId"
        val image = posterUrl ?: backdropUrl
        val itemScore = formatScore(rating)
        return when (contentType?.lowercase(Locale.ROOT)) {
            "anime_movie" -> newAnimeSearchResponse(itemTitle, href, TvType.AnimeMovie) {
                this.posterUrl = image
                this.year = releaseYear
                this.score = itemScore
            }
            "anime" -> newAnimeSearchResponse(itemTitle, href, TvType.Anime) {
                this.posterUrl = image
                this.year = releaseYear
                this.score = itemScore
            }
            "movie" -> newMovieSearchResponse(itemTitle, href, TvType.Movie) {
                this.posterUrl = image
                this.year = releaseYear
                this.score = itemScore
            }
            else -> newTvSeriesSearchResponse(itemTitle, href, TvType.TvSeries) {
                this.posterUrl = image
                this.year = releaseYear
                this.score = itemScore
            }
        }
    }

    private fun getQualityInt(quality: String?): Int = when (quality?.lowercase(Locale.ROOT)) {
        "2160p", "4k" -> Qualities.P2160.value
        "1080p", "fhd" -> Qualities.P1080.value
        "720p", "hd" -> Qualities.P720.value
        "480p", "sd" -> Qualities.P480.value
        "360p" -> Qualities.P360.value
        "240p" -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }
}
