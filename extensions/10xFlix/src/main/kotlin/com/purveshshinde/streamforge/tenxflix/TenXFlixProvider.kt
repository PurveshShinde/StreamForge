package com.purveshshinde.streamforge.tenxflix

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
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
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

class TenXFlixProvider : MainAPI() {
    override var mainUrl = "https://10xflix.buzz/m"
    override var name = "10xFlix"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "" to "Latest",
        "category/hindi-movies/" to "Bollywood",
        "category/english-movies/" to "Hollywood",
        "category/dual-audio-movies/" to "Dual Audio",
        "category/hindi-dubbed-movies/" to "Hindi Dubbed",
        "category/web-series/" to "Web Series",
        "category/18-adult/" to "18+ Adult"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality[\s-]*TV|Talk[\s-]*Show|18\+|Adult|Brazzers)\b""", RegexOption.IGNORE_CASE)
        private val EPISODE_TEXT_REGEX = Regex("""(?:EPiSODE|Episode|Ep)\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        private val SEASON_REGEX = Regex("""\bS(\d{1,2})\b|Season\s*(\d{1,2})""", RegexOption.IGNORE_CASE)
        private val SERIES_TITLE_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|Episodes?|E\d{2})\b""", RegexOption.IGNORE_CASE)
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        var items = doc.select(".thumb figure").mapNotNull { it.toSearchResponse() }
        if (request.data.isEmpty()) {
            items = items.filterNot { EXCLUDED_CAROUSEL_REGEX.containsMatchIn(it.name) }
        }
        val hasNext = doc.selectFirst("a[href*=page/${page + 1}]") != null
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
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
            val step3 = searchSite(canonicalTitle)
            if (step3.isNotEmpty()) return rankByTokenOverlap(step3, canonicalTitle)
        }

        // Step 4: Keyword safety net (longest word >= 4 chars)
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
        val doc = app.get("$mainUrl/?s=$encoded", headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst(".home-wrapper, .thumbnail-wrapper, main, #content") ?: doc
        return container.select(".thumb figure").mapNotNull { it.toSearchResponse() }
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
        val rawTitle = doc.selectFirst("h1 .material-text, h1.entry-title, h1")?.text()?.trim()
            ?: return null
        val title = rawTitle.replace(Regex("""\s*\|\s*(?:1080p|720p|480p|2160p|4K|ESubs).*""", RegexOption.IGNORE_CASE), "").trim()
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        val posterCandidates = buildList {
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { add(it) }
            doc.select(".post-thumbnail img, .entry-content img, .single-post img, img.aligncenter").forEach { img ->
                listOf("data-src", "data-lazy-src", "src").forEach { attr ->
                    img.attr(attr).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
        }
        val poster = fixUrlNull(posterCandidates.firstOrNull { isRealPoster(it) })

        val recommendations = doc.select(".related-wrapper .thumb figure")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        val episodeMap = linkedMapOf<Int, MutableList<String>>()
        val linkArr = JSONArray()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            val text = a.text().trim()
            if (!href.startsWith("http")) return@forEach
            val lowerHref = href.lowercase()
            val lowerText = text.lowercase()
            if (lowerHref.contains("10xflix.") || lowerHref.contains("t.me/") ||
                lowerHref.contains("themoviesflix") || lowerHref.contains("blogger.googleusercontent")
            ) {
                return@forEach
            }
            val epMatch = EPISODE_TEXT_REGEX.find(text)
            if (epMatch != null && (lowerHref.contains("mobilejsr.me/view/") || lowerHref.contains("hubcloud") || lowerHref.contains("gdflix"))) {
                val epNum = epMatch.groupValues[1].toIntOrNull()
                if (epNum != null && epNum > 0) {
                    episodeMap.getOrPut(epNum) { mutableListOf() }.add(href)
                    return@forEach
                }
            }
            val isExternalHost = lowerHref.startsWith("http") &&
                !lowerHref.contains("10xflix.") &&
                !lowerHref.contains("t.me/") &&
                !lowerHref.contains("telegram.") &&
                !lowerHref.contains("whatsapp.") &&
                !lowerHref.contains("facebook.") &&
                !lowerHref.contains("twitter.") &&
                !lowerHref.contains("instagram.") &&
                !lowerHref.contains("imdb.com")
            if (lowerHref.contains("mobilejsr.") ||
                lowerText.contains("1080") || lowerText.contains("720") ||
                lowerText.contains("480") || lowerText.contains("2160") ||
                lowerText.contains("4k") || isExternalHost
            ) {
                linkArr.put(href)
            }
        }

        if (episodeMap.isNotEmpty()) {
            val seasonNum = SEASON_REGEX.find(rawTitle)?.let { m ->
                m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull()
            } ?: 1
            val episodes = episodeMap.entries.sortedBy { it.key }.map { (epNum, urls) ->
                val epArr = JSONArray().apply { urls.distinct().forEach { put(it) } }
                val epData = JSONObject().apply {
                    put("watchUrl", url)
                    put("links", epArr)
                }.toString()
                newEpisode(epData) {
                    this.season = seasonNum
                    this.episode = epNum
                    this.name = "Episode $epNum"
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.recommendations = recommendations
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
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
        val watchUrl = payload.optString("watchUrl", "$mainUrl/")
        val linksArr = payload.optJSONArray("links") ?: return false
        val rawLinks = (0 until linksArr.length()).mapNotNull { i ->
            linksArr.optString(i).takeIf { it.isNotBlank() }
        }.distinct()

        Log.d("10xFlix", "loadLinks: watchUrl=${watchUrl.substringBefore("?")} rawCount=${rawLinks.size}")

        val resolvedHosts = coroutineScope {
            rawLinks.map { rawUrl ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            if (rawUrl.contains("mobilejsr.", ignoreCase = true) && rawUrl.contains("/view/", ignoreCase = true)) {
                                val unlocked = unlockMobileJsr(rawUrl, watchUrl)
                                Log.d("10xFlix", "Unlocked ${rawUrl.substringBefore("?")} -> ${unlocked.size} hosts")
                                unlocked
                            } else {
                                listOf(rawUrl)
                            }
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.awaitAll()
        }.flatten().distinct()

        Log.d("10xFlix", "Total discovered hosts: ${resolvedHosts.size} -> ${resolvedHosts.map { it.substringAfter("://").substringBefore("/") }.distinct()}")

        val results = coroutineScope {
            resolvedHosts.map { hostUrl ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            val hostDomain = hostUrl.substringAfter("://").substringBefore("/")
                            val ok = loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, callback)
                            if (ok) {
                                Log.d("10xFlix", "loadExtractor OK for $hostDomain")
                                true
                            } else if (hostUrl.substringBefore("?").let {
                                    it.endsWith(".mp4", true) || it.endsWith(".mkv", true) || it.endsWith(".m3u8", true)
                                }) {
                                val linkType = if (hostUrl.substringBefore("?").endsWith(".m3u8", true)) {
                                    ExtractorLinkType.M3U8
                                } else {
                                    ExtractorLinkType.VIDEO
                                }
                                callback.invoke(
                                    newExtractorLink(
                                        source = hostDomain,
                                        name = "$name ($hostDomain)",
                                        url = hostUrl,
                                        type = linkType
                                    ) {
                                        this.referer = "$mainUrl/"
                                    }
                                )
                                Log.d("10xFlix", "Direct media fallback OK for $hostDomain")
                                true
                            } else {
                                Log.d("10xFlix", "loadExtractor returned false for $hostDomain")
                                false
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }

        return results.any { it }
    }

    private suspend fun unlockMobileJsr(viewUrl: String, referer: String): List<String> {
        val resp = app.get(viewUrl, headers = baseHeaders(referer))
        val csrf = resp.document.selectFirst("input[name=_csrf]")?.attr("value")?.trim()
            ?: return emptyList()
        val cookies = resp.cookies

        val postDoc = app.post(
            viewUrl,
            data = mapOf("_csrf" to csrf),
            cookies = cookies,
            headers = baseHeaders(viewUrl)
        ).document

        return postDoc.select("a[href^=http]").mapNotNull { a ->
            val href = a.attr("href").trim()
            val lower = href.lowercase()
            if (lower.contains("mobilejsr.") || lower.contains("google.com") ||
                lower.contains("t.me/") || lower.contains("is.gd/") ||
                lower.contains("favicon.cc") || lower.contains("w3.org")
            ) {
                null
            } else {
                href
            }
        }.distinct()
    }

    private fun isRealPoster(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http") &&
            !lower.contains("logo") &&
            !lower.contains("favicon") &&
            !lower.contains("icon") &&
            !lower.contains("10xflix")
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val anchor = selectFirst("a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val img = selectFirst("img")
        val rawTitle = anchor.attr("title").trim()
            .ifEmpty { img?.attr("alt")?.trim() ?: "" }
            .ifEmpty { anchor.text().trim() }
        if (rawTitle.isEmpty()) return null
        val title = rawTitle.replace(Regex("""\s*\|\s*(?:1080p|720p|480p|2160p|4K|ESubs).*""", RegexOption.IGNORE_CASE), "").trim()
        val imgUrl = listOf("data-src", "data-lazy-src", "src")
            .firstNotNullOfOrNull { attr -> img?.attr(attr)?.trim()?.takeIf { isRealPoster(it) } }
        val poster = fixUrlNull(imgUrl)
        val isTv = SERIES_TITLE_REGEX.containsMatchIn(rawTitle)
        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }
}
