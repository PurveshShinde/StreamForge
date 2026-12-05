package com.megix

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbUrl
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class BollyflixProvider : MainAPI() {
    override var mainUrl = "https://bollyflix.frl"
    override var name = "BollyFlix"
    override val hasMainPage = true
    override var lang = "hi"
    val cinemeta_url = "https://aiometadata.elfhosted.com/stremio/9197a4a9-2f5b-4911-845e-8704c520bdf7/meta"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime
    )

    @Volatile
    private var domainResolved = false

    private suspend fun ensureMainUrl() {
        if (domainResolved) return
        val resolved = withTimeoutOrNull(4000L) {
            runCatching {
                val json = app.get("https://raw.githubusercontent.com/SaurabhKaperwan/Utils/refs/heads/main/urls.json").text
                JSONObject(json).optString("bollyflix").takeIf { it.isNotBlank() }
            }.getOrNull()
        }
        if (!resolved.isNullOrBlank()) {
            mainUrl = resolved.trimEnd('/')
        }
        domainResolved = true
    }

    private val cfKiller by lazy { CloudflareKiller() }

    private suspend fun fetchDoc(url: String): org.jsoup.nodes.Document {
        val res = app.get(url)
        return if (res.code in listOf(403, 503)) {
            app.get(url, interceptor = cfKiller).document
        } else {
            res.document
        }
    }

    override val mainPage = mainPageOf(
        "" to "Home",
        "/movies/bollywood/" to "Bollywood Movies",
        "/movies/hollywood/" to "Hollywood Movies",
        "/anime/" to "Anime"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        ensureMainUrl()
        val url = if (page == 1) {
            "${mainUrl}${request.data}"
        } else {
            "${mainUrl}${request.data}page/$page"
        }
        val document = fetchDoc(url)
        val home = document.select("div.post-cards > article").mapNotNull {
            it.toSearchResult()
        }
        return newHomePageResponse(request.name, home)
    }

    private suspend fun bypass(id: String): String {
        return withTimeoutOrNull(5000L) {
            val url = "https://web.sidexfee.com/?id=$id"
            val document = app.get(url).text
            val encodeUrl = Regex("""link":"([^"]+)""").find(document)?.groupValues?.get(1) ?: ""
            base64Decode(encodeUrl.replace("\\/", "/"))
        }.orEmpty()
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.select("a").attr("title").replace("Download ", "")
        val href = this.select("a").attr("href")
        val posterUrl = this.select("img").attr("src")
    
        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        ensureMainUrl()
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val document = fetchDoc("$mainUrl/search/$encoded/page/$page/")
        val results = document.select("div.post-cards > article").mapNotNull { it.toSearchResult() }
        val hasNext = results.isNotEmpty()
        return newSearchResponseList(results, hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        ensureMainUrl()
        val document = fetchDoc(url)
        var title = document.selectFirst("title")?.text()?.replace("Download ", "").toString()
        var posterUrl = document.selectFirst("meta[property=og:image]")?.attr("content").toString()
        var description = document.selectFirst("span#summary")?.text().toString()
        val tvtype = if(title.contains("Series") || url.contains("web-series")) {
            "series"
        }
        else {
            "movie"
        }
        val imdbUrl = document.selectFirst("div.imdb_left > a")?.attr("href")
        val responseData = if (!imdbUrl.isNullOrEmpty()) {
            withTimeoutOrNull(4000L) {
                try {
                    val imdbId = imdbUrl.substringAfter("title/").substringBefore("/")
                    app.get("$cinemeta_url/$tvtype/$imdbId.json").parsedSafe<ResponseData>()
                } catch (e: Exception) {
                    null
                }
            }
        } else {
            null
        }

        var cast: List<String> = emptyList()
        var genre: List<String> = emptyList()
        var imdbRating: String = ""
        var year: String = ""
        var background: String = posterUrl

        if(responseData != null) {
            description = responseData.meta?.description ?: description
            cast = responseData.meta?.cast ?: emptyList()
            title = responseData.meta?.name ?: title
            genre = responseData.meta?.genre ?: emptyList()
            imdbRating = responseData.meta?.imdbRating ?: ""
            year = responseData.meta?.year ?: ""
            posterUrl = responseData.meta?.poster ?: posterUrl
            background = responseData.meta?.background ?: background
        }

        if (tvtype == "series") {
            val tvSeriesEpisodes = mutableListOf<Episode>()
            val episodesMap: MutableMap<Pair<Int, Int>, MutableList<String>> = mutableMapOf()
            val buttons = document.select("a.maxbutton-download-links, a.dl, a.btnn")

            supervisorScope {
                buttons.map { button ->
                    async {
                        try {
                            var link = button.attr("href")

                            if (!link.contains("fastdlserver") && link.contains("?id=")) {
                                val id = button.attr("href").substringAfterLast("id=")
                                link = bypass(id)
                            }

                            val seasonText = button.parent()?.previousElementSibling()?.text().orEmpty()
                            val realSeasonRegex = Regex("""(?:Season |S)(\d+)""")
                            val realSeason = realSeasonRegex.find(seasonText)?.groupValues?.get(1)?.toIntOrNull() ?: 0

                            val seasonDoc = app.get(link).document
                            val epLinks = seasonDoc.select("h3 > a")
                                .filter { !it.text().contains("Zip", ignoreCase = true) }

                            synchronized(episodesMap) {
                                var e = 1
                                for (epLink in epLinks) {
                                    val epUrl = epLink.attr("href")
                                    val key = Pair(realSeason, e)
                                    episodesMap.getOrPut(key) { mutableListOf() }.add(epUrl)
                                    e++
                                }
                            }
                        } catch (e: Exception) {
                        }
                    }
                }.awaitAll()
            }

            for ((key, value) in episodesMap) {
                val episodeInfo = responseData?.meta?.videos?.find {
                    it.season == key.first && it.episode == key.second
                }

                val data = value.map { source ->
                    EpisodeLink(source)
                }

                tvSeriesEpisodes.add(
                    newEpisode(data) {
                        this.name = episodeInfo?.name ?: episodeInfo?.title
                        this.season = key.first
                        this.episode = key.second
                        this.posterUrl = episodeInfo?.thumbnail
                        this.description = episodeInfo?.overview
                    }
                )
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, tvSeriesEpisodes) {
                this.posterUrl = posterUrl
                this.plot = description
                this.tags = genre
                this.score = Score.from10(imdbRating)
                this.year = year.toIntOrNull()
                this.backgroundPosterUrl = background
                addActors(cast)
                addImdbUrl(imdbUrl)
            }
        } else {
            val data = supervisorScope {
                document.select("a.dl").map { link ->
                    async {
                        try {
                            var decodeUrl = link.attr("href")
                            if(!decodeUrl.contains("fastdlserver")) {
                                val id = link.attr("href").substringAfterLast("id=")
                                decodeUrl = bypass(id)
                            }
                            EpisodeLink(decodeUrl)
                        } catch (e: Exception) {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            return newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = posterUrl
                this.plot = description
                this.tags = genre
                this.score = Score.from10(imdbRating)
                this.year = year.toIntOrNull()
                this.backgroundPosterUrl = background
                addActors(cast)
                addImdbUrl(imdbUrl)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sources = parseJson<ArrayList<EpisodeLink>>(data)
        sources.amap {
            val source = it.source
            if (source.isBlank()) return@amap
            withTimeoutOrNull(15_000L) {
                runCatching {
                    when {
                        source.contains("gdflix") || source.contains("gdlink") ->
                            GDFlix().getUrl(source, "", subtitleCallback, callback)
                        source.contains("fastdlserver") ->
                            fastdlserver().getUrl(source, "", subtitleCallback, callback)
                        else ->
                            loadExtractor(source, "", subtitleCallback, callback)
                    }
                }
            }
        }
        return true
    }

    data class Meta(
        val id: String?,
        val imdb_id: String?,
        val type: String?,
        val poster: String?,
        val logo: String?,
        val background: String?,
        val moviedb_id: Int?,
        val name: String?,
        val description: String?,
        val genre: List<String>?,
        val releaseInfo: String?,
        val status: String?,
        val runtime: String?,
        val cast: List<String>?,
        val language: String?,
        val country: String?,
        val imdbRating: String?,
        val slug: String?,
        val year: String?,
        val videos: List<EpisodeDetails>?
    )

    data class EpisodeDetails(
        val id: String?,
        val name: String?,
        val title: String?,
        val season: Int?,
        val episode: Int?,
        val released: String?,
        val overview: String?,
        val thumbnail: String?,
        val moviedb_id: Int?
    )

    data class ResponseData(
        val meta: Meta?
    )

    data class EpisodeLink(
        val source: String
    )
}
