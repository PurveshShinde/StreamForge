package com.purveshshinde.streamforge.tenxflix

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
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
        "category/hindi-dubbed-movies/" to "Hindi Dubbed"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select(".thumb figure").mapNotNull { it.toSearchResponse() }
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
        val doc = app.get("$mainUrl/?s=$encoded", headers = baseHeaders()).document
        return doc.select(".thumb figure").mapNotNull { it.toSearchResponse() }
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
        val doc = app.get(url, headers = baseHeaders()).document
        val rawTitle = doc.selectFirst("h1 .material-text, h1.entry-title, h1")?.text()?.trim()
            ?: return null
        val title = rawTitle.replace(Regex("""\s*\|\s*(?:1080p|720p|480p|2160p|4K|ESubs).*""", RegexOption.IGNORE_CASE), "").trim()
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".entry-content img, .single-post img, article img")?.attr("src")
        )

        val linkArr = JSONArray()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            val text = a.text().trim()
            if (!href.startsWith("http")) return@forEach
            val lowerHref = href.lowercase()
            val lowerText = text.lowercase()
            if (lowerHref.contains("10xflix.buzz") || lowerHref.contains("t.me/") ||
                lowerHref.contains("themoviesflix") || lowerHref.contains("blogger.googleusercontent")
            ) {
                return@forEach
            }
            if (lowerHref.contains("mobilejsr.me/view/") ||
                lowerText.contains("1080") || lowerText.contains("720") ||
                lowerText.contains("480") || lowerText.contains("2160") ||
                lowerText.contains("4k") || lowerHref.contains("hubcloud") ||
                lowerHref.contains("gofile") || lowerHref.contains("streamtape")
            ) {
                linkArr.put(href)
            }
        }

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
        }.toString()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.year = year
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

        val resolvedHosts = rawLinks.amap { rawUrl ->
            runCatching {
                if (rawUrl.contains("mobilejsr.me/view/", ignoreCase = true)) {
                    unlockMobileJsr(rawUrl, watchUrl)
                } else {
                    listOf(rawUrl)
                }
            }.getOrDefault(emptyList())
        }.flatten().distinct()

        val results = resolvedHosts.amap { hostUrl ->
            runCatching {
                loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, callback)
            }.getOrDefault(false)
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
            if (lower.contains("mobilejsr.me") || lower.contains("google.com") ||
                lower.contains("t.me/") || lower.contains("is.gd/")
            ) {
                null
            } else {
                href
            }
        }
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
        val poster = fixUrlNull(img?.attr("src"))
        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = poster
        }
    }
}
