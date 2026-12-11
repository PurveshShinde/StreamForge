package com.purveshshinde.streamforge.anivortex

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSubtitleFile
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

class AniVortexProvider : MainAPI() {
    override var mainUrl = "https://api.anivortex.in"
    override var name = "AniVortex"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Anime, TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "popular" to "Popular Anime",
        "latest" to "Latest Releases",
        "hindi" to "Hindi Dubbed",
        "movies" to "Anime Movies"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val ANIZONE_URL = "https://anizone.to"
    }

    private fun apiHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer,
        "Accept" to "application/json"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val apiResp = runCatching {
            app.get(
                "$mainUrl/api/v1/titles?sort=${request.data}&page=$page&perPage=24",
                headers = apiHeaders()
            )
        }.getOrNull()

        if (apiResp != null && apiResp.code in 200..299) {
            val items = parseApiTitles(apiResp.text)
            if (items.isNotEmpty()) {
                return newHomePageResponse(HomePageList(request.name, items), hasNext = items.size >= 20)
            }
        }

        // Fallback to AniZone catalog when api.anivortex.in requires installation signature
        val doc = app.get("$ANIZONE_URL/anime?page=$page", headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("a[href*=/anime/]").mapNotNull { a ->
            val href = a.attr("href").trim()
            if (!href.contains("/anime/")) return@mapNotNull null
            val fullUrl = if (href.startsWith("http")) href else "$ANIZONE_URL$href"
            val title = a.attr("title").trim().ifEmpty { a.text().trim() }.ifEmpty { return@mapNotNull null }
            val poster = fixUrlNull(a.selectFirst("img")?.attr("src"))
            newAnimeSearchResponse(title, fullUrl, TvType.Anime) {
                this.posterUrl = poster
            }
        }.distinctBy { it.url }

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
        val apiResp = runCatching {
            app.get("$mainUrl/api/v1/titles?q=$encoded&perPage=24", headers = apiHeaders())
        }.getOrNull()
        if (apiResp != null && apiResp.code in 200..299) {
            val items = parseApiTitles(apiResp.text)
            if (items.isNotEmpty()) return items
        }

        val doc = runCatching {
            app.get("$ANIZONE_URL/anime?search=$encoded", headers = mapOf("User-Agent" to USER_AGENT)).document
        }.getOrNull() ?: return emptyList()

        return doc.select("a[href*=/anime/]").mapNotNull { a ->
            val href = a.attr("href").trim()
            val fullUrl = if (href.startsWith("http")) href else "$ANIZONE_URL$href"
            val title = a.attr("title").trim().ifEmpty { a.text().trim() }.ifEmpty { return@mapNotNull null }
            val poster = fixUrlNull(a.selectFirst("img")?.attr("src"))
            newAnimeSearchResponse(title, fullUrl, TvType.Anime) {
                this.posterUrl = poster
            }
        }.distinctBy { it.url }
    }

    private fun parseApiTitles(jsonText: String): List<SearchResponse> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("data")
            ?: root.optJSONArray("titles")
            ?: root.optJSONArray("items")
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optInt("id", 0).takeIf { it > 0 } ?: return@mapNotNull null
            val title = obj.optString("title").ifBlank { obj.optString("name") }.ifBlank { return@mapNotNull null }
            val poster = obj.optString("poster").ifBlank { obj.optString("posterUrl") }.takeIf { it.startsWith("http") }
            newAnimeSearchResponse(title, "$mainUrl/api/v1/titles/$id", TvType.Anime) {
                this.posterUrl = poster
            }
        }
    }

    private suspend fun fetchImdbCanonicalTitle(query: String): String? {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            val text = app.get(
                "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json",
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
            val arr = JSONObject(text).optJSONArray("d") ?: return null
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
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
        if (url.startsWith(mainUrl)) {
            val resp = runCatching { app.get(url, headers = apiHeaders()) }.getOrNull()
            if (resp != null && resp.code in 200..299) {
                val obj = runCatching { JSONObject(resp.text) }.getOrNull()
                val titleObj = obj?.optJSONObject("data") ?: obj?.optJSONObject("title") ?: obj
                if (titleObj != null) {
                    val title = titleObj.optString("title").ifBlank { titleObj.optString("name") }.ifBlank { return null }
                    val poster = titleObj.optString("poster").takeIf { it.startsWith("http") }
                    val plot = titleObj.optString("overview").ifBlank { titleObj.optString("description") }.takeIf { it.isNotBlank() }
                    val epsArr = titleObj.optJSONArray("episodes") ?: JSONArray()
                    val episodes = (0 until epsArr.length()).mapNotNull { i ->
                        val ep = epsArr.optJSONObject(i) ?: return@mapNotNull null
                        val epNum = ep.optInt("episodeNumber", ep.optInt("episode", i + 1))
                        val seNum = ep.optInt("seasonNumber", ep.optInt("season", 1))
                        val epName = ep.optString("title").ifBlank { "Episode $epNum" }
                        val epData = JSONObject().apply {
                            put("streams", ep.optJSONArray("streams") ?: titleObj.optJSONArray("streams") ?: JSONArray())
                        }.toString()
                        newEpisode(epData) {
                            this.season = seNum
                            this.episode = epNum
                            this.name = epName
                        }
                    }
                    return newAnimeLoadResponse(title, url, TvType.Anime) {
                        this.posterUrl = poster
                        this.plot = plot
                        if (episodes.isNotEmpty()) addEpisodes(com.lagradost.cloudstream3.DubStatus.Subbed, episodes)
                    }
                }
            }
            return null
        }

        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val title = doc.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = fixUrlNull(doc.selectFirst("meta[property=og:image]")?.attr("content") ?: doc.selectFirst("img")?.attr("src"))
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val episodes = doc.select("a[href*=/anime/]").mapNotNull { a ->
            val href = a.attr("href").trim()
            val epMatch = Regex("""/(\d+)$""").find(href) ?: return@mapNotNull null
            val epNum = epMatch.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val fullUrl = if (href.startsWith("http")) href else "$ANIZONE_URL$href"
            newEpisode(fullUrl) {
                this.episode = epNum
                this.name = "Episode $epNum"
            }
        }.distinctBy { it.data }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            if (episodes.isNotEmpty()) addEpisodes(com.lagradost.cloudstream3.DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.trim().startsWith("{")) {
            val streams = runCatching { JSONObject(data).optJSONArray("streams") }.getOrNull() ?: return false
            val streamList = (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }
            val results = coroutineScope {
                streamList.map { s ->
                    async {
                        withTimeoutOrNull(8_000L) {
                            val streamUrl = s.optString("url").takeIf { it.startsWith("http") } ?: return@withTimeoutOrNull false
                            val label = s.optString("name").ifBlank { s.optString("language", name) }
                            if (streamUrl.contains(".m3u8", true) || streamUrl.contains(".mp4", true)) {
                                val linkType = if (streamUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                callback.invoke(
                                    newExtractorLink(name, label, streamUrl, linkType) {
                                        this.referer = "$mainUrl/"
                                        this.quality = getQualityFromName(label).takeIf { it > 0 } ?: Qualities.Unknown.value
                                    }
                                )
                                true
                            } else {
                                loadExtractor(streamUrl, "$mainUrl/", subtitleCallback, callback)
                            }
                        } ?: false
                    }
                }.awaitAll()
            }
            return results.any { it }
        }

        val doc = app.get(data, headers = mapOf("User-Agent" to USER_AGENT)).document
        val sources = doc.select("media-player[src], source[src], iframe[src]")
            .mapNotNull { it.attr("src").trim().takeIf { u -> u.startsWith("http") } }
            .distinct()
        val tracks = doc.select("track[src]").mapNotNull { t ->
            val src = t.attr("src").trim().takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val label = t.attr("label").ifBlank { t.attr("srclang").ifBlank { "English" } }
            label to src
        }
        tracks.forEach { (label, src) -> subtitleCallback.invoke(newSubtitleFile(label, src)) }

        val results = coroutineScope {
            sources.map { src ->
                async {
                    withTimeoutOrNull(8_000L) {
                        if (src.contains(".m3u8", true) || src.contains(".mp4", true)) {
                            val linkType = if (src.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            callback.invoke(
                                newExtractorLink(name, name, src, linkType) {
                                    this.referer = "$ANIZONE_URL/"
                                }
                            )
                            true
                        } else {
                            loadExtractor(src, "$ANIZONE_URL/", subtitleCallback, callback)
                        }
                    } ?: false
                }
            }.awaitAll()
        }
        return results.any { it }
    }
}
