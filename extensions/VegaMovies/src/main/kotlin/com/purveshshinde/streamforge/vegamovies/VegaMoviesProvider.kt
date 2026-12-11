package com.purveshshinde.streamforge.vegamovies

import android.util.Base64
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
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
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
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class VegaMoviesProvider : MainAPI() {
    override var mainUrl = "https://vegamoviee.co"
    override var name = "VegaMovies"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "" to "Latest Updates",
        "bollywood/" to "Bollywood",
        "hollywood/" to "Hollywood",
        "south-hindi/" to "South Hindi",
        "dual-audio/" to "Dual Audio",
        "multi-audio/" to "Multi Audio",
        "netflix/" to "Netflix",
        "amazon-prime/" to "AMZN Prime",
        "korean/" to "Korean",
        "web-series/" to "Web Series",
        "18-adult/" to "18+ Adult",
        "anime/" to "Anime",
        "telugu/" to "Telugu",
        "tamil/" to "Tamil",
        "malayalam/" to "Malayalam",
        "kannada/" to "Kannada",
        "punjabi/" to "Punjabi",
        "marathi/" to "Marathi"
    )

    private val cfKiller by lazy { CloudflareKiller() }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val SERIES_TITLE_REGEX = Regex("""\b(?:Season\s*\d+|S\d{1,2}|Web[\s-]*Series|E\d{2}|EP\d{2})\b""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val SHRINKME_URL_REGEX = Regex("""[?&]url=([^&]+)""")
        private val OUT_PHP_REGEX = Regex("""[?&]link=([^&]+)""")
        private val ONCLICK_URL_REGEX = Regex("""(?:window\.open|location\.href)\s*(?:\(|=)\s*['"]([^'"]+)['"]""")
        private val EXCLUDED_CAROUSEL_REGEX = Regex("""\b(?:Documentary|Reality[\s-]*TV|Talk[\s-]*Show)\b""", RegexOption.IGNORE_CASE)
        private val FASTDL_LINK_REGEX = Regex("""dl\.php\?link=([^"'\s<>]+)""")
        private val VCLOUD_ATOB_REGEX = Regex("""var\s+url\s*=\s*atob\(atob\(['"]([A-Za-z0-9+/=]+)['"]\)\)""")
        private val SEASON_NUM_REGEX = Regex("""Season\s*(\d{1,2})|\bS(\d{1,2})\b""", RegexOption.IGNORE_CASE)
        private val EP_NUM_REGEX = Regex("""\bE(?:P)?\s*(\d{1,3})\b|Episode\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        private val QUALITY_REGEX = Regex("""\b(480p|720p|1080p|2160p|4K)\b""", RegexOption.IGNORE_CASE)
        private val NON_SERVER_EXT_REGEX = Regex("""\.(?:css|js|png|jpg|jpeg|webp|gif|svg|ico|woff2?|ttf)(?:\?.*)?$""", RegexOption.IGNORE_CASE)
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Referer", referer)
        VegaMoviesSettings.getSavedCookie()?.let { put("Cookie", it) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) "$mainUrl/" else "$mainUrl/${request.data}"
        val url = if (page <= 1) base else "${base}page/$page/"
        val doc = withTimeoutOrNull(8_000L) {
            runCatching {
                app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
            }.getOrElse { e ->
                Log.d("VegaMovies", "getMainPage failed for ${request.data}: ${e.message}")
                null
            }
        }
        if (doc == null) {
            Log.d("VegaMovies", "getMainPage timeout/null for category=${request.data} page=$page")
            return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }
        doc.select("aside, .sidebar, .widget, footer").remove()
        var items = doc.select("article.short").mapNotNull { it.toSearchResponse() }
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
        val homeResp = runCatching {
            app.get("$mainUrl/", headers = baseHeaders(), interceptor = cfKiller)
        }.getOrNull()
        val cookies = homeResp?.cookies ?: emptyMap()
        val userHash = homeResp?.text?.let {
            Regex("""dle_login_hash\s*=\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1)
        }

        val encoded = URLEncoder.encode(query, "UTF-8")
        val getUrl = "$mainUrl/index.php?do=search&subaction=search&story=$encoded"
        val doc = runCatching {
            app.get(getUrl, cookies = cookies, headers = baseHeaders(), interceptor = cfKiller).document
        }.getOrNull() ?: runCatching {
            val form = buildMap {
                put("do", "search")
                put("subaction", "search")
                put("story", query)
                if (!userHash.isNullOrBlank()) put("user_hash", userHash)
            }
            app.post(
                "$mainUrl/index.php?do=search",
                data = form,
                cookies = cookies,
                headers = baseHeaders(),
                interceptor = cfKiller
            ).document
        }.getOrNull() ?: return emptyList()

        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst("main, #content, .search-results, .movies-list, #dle-content") ?: doc
        return container.select("article.short").mapNotNull { it.toSearchResponse() }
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
        val doc = app.get(url, headers = baseHeaders(), interceptor = cfKiller).document
        val title = doc.selectFirst("h1, .post-title h1, .post-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".post-content img, article img, .thumbnail img")?.attr("src")
        )
        val plot = doc.selectFirst(".post-content p, .story-text p")?.text()?.trim()
        val year = YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        val catUrl = doc.selectFirst("a[rel=category tag], .entry-categories a[href], .post-meta a[href*=/]")
            ?.attr("href")
            ?.let { fixUrl(it) }
            ?: "$mainUrl/"
        val recommendations = withTimeoutOrNull(3_500L) {
            runCatching {
                val recDoc = app.get(catUrl, headers = baseHeaders(), interceptor = cfKiller).document
                recDoc.select("aside, .sidebar, .widget, footer").remove()
                recDoc.select("article.short")
                    .mapNotNull { it.toSearchResponse() }
                    .filter { it.url != url }
                    .distinctBy { it.url }
                    .take(12)
            }.getOrDefault(emptyList())
        } ?: emptyList()

        val linkArr = discoverPageServers(doc, url)
        val videoId = doc.selectFirst("#video-player-module")?.attr("data-videoid")
            ?.trim()?.takeIf { it.isNotEmpty() && !it.contains("xfvalue", ignoreCase = true) } ?: ""
        val playerJsPath = doc.select("script[src]").firstOrNull {
            it.attr("src").contains("player.js", ignoreCase = true)
        }?.attr("src")?.trim()?.let { normalizeServerUrl(it, url) } ?: ""

        Log.d("VegaMovies", "load: url=${url.substringBefore("?")} discovered=${linkArr.length()} videoId=${videoId.ifEmpty { "none" }}")

        val data = JSONObject().apply {
            put("watchUrl", url)
            put("links", linkArr)
            if (videoId.isNotEmpty()) put("videoId", videoId)
            if (playerJsPath.isNotEmpty()) put("playerJs", playerJsPath)
        }.toString()

        val isSeries = SERIES_TITLE_REGEX.containsMatchIn(title) || url.contains("season-", true)
        if (isSeries) {
            val seNum = SEASON_NUM_REGEX.find(title)?.let { m ->
                m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull()
            } ?: 1
            val epNum = EP_NUM_REGEX.find(title)?.let { m ->
                m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull()
            } ?: 1
            val episodes = listOf(
                newEpisode(data) {
                    this.season = seNum
                    this.episode = epNum
                    this.name = "Episode $epNum"
                }
            )
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.plot = plot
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
        val videoId = payload.optString("videoId").trim()
        val playerJsUrl = payload.optString("playerJs").trim()
        val linksArr = payload.optJSONArray("links") ?: JSONArray()
        val rawLinks = (0 until linksArr.length()).mapNotNull { i ->
            val obj = linksArr.optJSONObject(i)
            if (obj != null) {
                val u = obj.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                u to obj.optString("q")
            } else {
                val u = linksArr.optString(i).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                u to ""
            }
        }
        val urlCounts = rawLinks.groupingBy { it.first }.eachCount()
        val uniqueRawLinks = rawLinks.distinctBy { it.first }.map { (u, q) ->
            u to if ((urlCounts[u] ?: 1) > 1) "" else q
        }

        Log.d("VegaMovies", "loadLinks: watchUrl=${watchUrl.substringBefore("?")} rawLinks=${uniqueRawLinks.size} videoId=${videoId.ifEmpty { "none" }}")

        val streamPhpLinks = uniqueRawLinks.filter { (u, _) -> u.contains("stream.php", ignoreCase = true) }
        val nonStreamLinks = uniqueRawLinks.filterNot { (u, _) -> u.contains("stream.php", ignoreCase = true) }

        val resolvedHosts = coroutineScope {
            val hostResolveTasks = nonStreamLinks.map { (rawUrl, qLabel) ->
                async {
                    withTimeoutOrNull(5_000L) {
                        runCatching {
                            when {
                                rawUrl.contains("neodrive.", ignoreCase = true) -> {
                                    val hosts = resolveNeodrive(rawUrl, watchUrl, qLabel)
                                    Log.d("VegaMovies", "Neodrive ${rawUrl.substringBefore("?")} -> ${hosts.size} hosts")
                                    hosts
                                }
                                rawUrl.contains("mobilejsr.", ignoreCase = true) && rawUrl.contains("/view/", ignoreCase = true) -> {
                                    val hosts = unlockMobileJsr(rawUrl, watchUrl, qLabel)
                                    Log.d("VegaMovies", "MobileJsr ${rawUrl.substringBefore("?")} -> ${hosts.size} hosts")
                                    hosts
                                }
                                else -> listOf(unwrapShrinkme(rawUrl) to qLabel)
                            }
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }
            val playerServersTask = async {
                if (videoId.isNotEmpty() && playerJsUrl.isNotEmpty()) {
                    withTimeoutOrNull(5_000L) {
                        runCatching {
                            resolveVegaPlayerServers(playerJsUrl, videoId, watchUrl)
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                } else {
                    emptyList()
                }
            }
            (hostResolveTasks.awaitAll().flatten() + playerServersTask.await()).distinctBy { it.first }
        }

        Log.d("VegaMovies", "Resolved hosts=${resolvedHosts.size}, streamPhp=${streamPhpLinks.size}")

        val seenStreamUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        val dedupCallback: (ExtractorLink) -> Unit = { link ->
            if (seenStreamUrls.add(link.url)) {
                callback.invoke(link)
            }
        }

        val results = coroutineScope {
            val directPlaybackTasks = streamPhpLinks.map { (streamUrl, _) ->
                async {
                    withTimeoutOrNull(5_000L) {
                        runCatching {
                            extractNeodriveStream(streamUrl, watchUrl, dedupCallback)
                        }.getOrDefault(false)
                    } ?: false
                }
            }

            val hostTasks = resolvedHosts.sortedBy { (u, _) ->
                when {
                    u.contains("vcloud.", true) -> 0
                    u.contains("hubcloud.", true) || u.contains("gdflix.", true) -> 1
                    else -> 2
                }
            }.map { (hostUrl, qLabel) ->
                async {
                    withTimeoutOrNull(4_500L) {
                        runCatching {
                            val taggedCallback: (ExtractorLink) -> Unit = { link ->
                                if (qLabel.isNotBlank() && !link.name.contains(qLabel, ignoreCase = true)) {
                                    @Suppress("DEPRECATION")
                                    dedupCallback.invoke(
                                        ExtractorLink(
                                            source = link.source,
                                            name = "${link.name} [$qLabel]",
                                            url = link.url,
                                            referer = link.referer,
                                            quality = getQualityFromName(qLabel).takeIf { it > 0 } ?: link.quality,
                                            type = link.type,
                                            headers = link.headers,
                                            extractorData = link.extractorData
                                        )
                                    )
                                } else {
                                    dedupCallback.invoke(link)
                                }
                            }
                            when {
                                hostUrl.contains("fastdl.", ignoreCase = true) ->
                                    extractFastdl(hostUrl, qLabel, taggedCallback)
                                hostUrl.contains("vcloud.", ignoreCase = true) ->
                                    extractVcloud(hostUrl, qLabel, subtitleCallback, taggedCallback)
                                hostUrl.contains("vegadrive.", ignoreCase = true) ->
                                    extractVegadrive(hostUrl, subtitleCallback, taggedCallback)
                                hostUrl.substringBefore("?").let {
                                    it.endsWith(".mp4", true) || it.endsWith(".mkv", true) || it.endsWith(".m3u8", true)
                                } -> {
                                    val t = if (hostUrl.substringBefore("?").endsWith(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                    val q = getQualityFromName(qLabel).takeIf { it > 0 } ?: Qualities.Unknown.value
                                    taggedCallback.invoke(
                                        newExtractorLink(name, if (qLabel.isNotBlank()) "Direct [$qLabel]" else "Direct", hostUrl, t) {
                                            this.referer = ""
                                            this.quality = q
                                        }
                                    )
                                    true
                                }
                                else ->
                                    loadExtractor(hostUrl, "$mainUrl/", subtitleCallback, taggedCallback)
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }

            (directPlaybackTasks + hostTasks).awaitAll()
        }
        return results.any { it }
    }

    private suspend fun extractFastdl(
        url: String,
        qLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(url, headers = baseHeaders("https://link.neodrive.pro/")).text
        val doc = org.jsoup.Jsoup.parse(html, url)
        val fromDom = doc.select("a[href*=dl.php]").mapNotNull { a ->
            val href = a.attr("href")
            val rawLink = Regex("""[?&]link=([^&]+)""").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            val decoded = if (rawLink.contains("%3A%2F%2F", true) || rawLink.contains("%2F", true)) {
                runCatching { URLDecoder.decode(rawLink, "UTF-8") }.getOrDefault(rawLink)
            } else rawLink
            decoded.trim().takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        }
        val fromRegex = FASTDL_LINK_REGEX.findAll(html).mapNotNull { m ->
            val raw = m.groupValues[1].replace("&amp;", "&").trim()
            val decoded = if (raw.contains("%3A%2F%2F", true) || raw.contains("%2F", true)) {
                runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            } else raw
            decoded.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        }.toList()
        val directUrls = (fromDom + fromRegex).distinct()
        if (directUrls.isEmpty()) return false
        val q = getQualityFromName(qLabel).takeIf { it > 0 } ?: Qualities.Unknown.value
        directUrls.forEachIndexed { idx, streamUrl ->
            val label = buildString {
                append("FastDL")
                if (qLabel.isNotBlank()) append(" [$qLabel]")
                if (directUrls.size > 1) append(" #${idx + 1}")
            }
            callback.invoke(
                newExtractorLink("FastDL", label, streamUrl, ExtractorLinkType.VIDEO) {
                    this.referer = ""
                    this.quality = q
                }
            )
        }
        return true
    }

    private suspend fun extractVcloud(
        url: String,
        qLabel: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(url, headers = baseHeaders("https://link.neodrive.pro/")).text
        val encoded = VCLOUD_ATOB_REGEX.find(html)?.groupValues?.get(1)
        val targetUrl = if (encoded != null) {
            val step1 = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            String(Base64.decode(step1, Base64.DEFAULT), Charsets.UTF_8)
        } else {
            url
        }
        if (!targetUrl.startsWith("http")) return false

        val q = getQualityFromName(qLabel).takeIf { it > 0 } ?: Qualities.Unknown.value
        val qTag = if (qLabel.isNotBlank()) " [$qLabel]" else ""

        if (targetUrl.contains(".mp4", true) || targetUrl.contains(".mkv", true) || targetUrl.contains(".m3u8", true)) {
            val t = if (targetUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback.invoke(
                newExtractorLink("VCloud", "VCloud$qTag", targetUrl, t) {
                    this.referer = url
                    this.quality = q
                }
            )
            return true
        }

        val tokenDoc = app.get(targetUrl, headers = baseHeaders(url)).document
        var emitted = false

        tokenDoc.select("a[href^=http]").forEach { a ->
            val href = a.attr("href").trim()
            val lower = href.lowercase()
            when {
                lower.contains(".r2.dev/") || lower.contains(".workers.dev/") -> {
                    callback.invoke(
                        newExtractorLink("VCloud", "VCloud R2$qTag", href, ExtractorLinkType.VIDEO) {
                            this.referer = ""
                            this.quality = q
                        }
                    )
                    emitted = true
                }
                lower.contains("pixeldrain.") -> {
                    val pdId = Regex("""/u/([A-Za-z0-9]+)""").find(href)?.groupValues?.get(1)
                    var pdEmitted = false
                    if (pdId != null) {
                        val pdHost = runCatching {
                            val u = java.net.URI(href)
                            "${u.scheme}://${u.authority}"
                        }.getOrDefault("https://pixeldrain.com")
                        val apiUrl = "$pdHost/api/file/$pdId"
                        val okRange = runCatching {
                            val resp = app.get(
                                apiUrl,
                                headers = mapOf("User-Agent" to USER_AGENT, "Range" to "bytes=0-15")
                            )
                            val ct = resp.headers["Content-Type"].orEmpty().lowercase()
                            (resp.code == 200 || resp.code == 206) &&
                                !ct.startsWith("application/json") &&
                                !ct.startsWith("text/html")
                        }.getOrDefault(false)
                        if (okRange) {
                            callback.invoke(
                                newExtractorLink("Pixeldrain", "Pixeldrain$qTag", apiUrl, ExtractorLinkType.VIDEO) {
                                    this.referer = ""
                                    this.quality = q
                                }
                            )
                            pdEmitted = true
                            emitted = true
                        }
                    }
                    if (!pdEmitted && loadExtractor(href, targetUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
                lower.contains("hubcloud.") || lower.contains("gdflix.") -> {
                    if (loadExtractor(href, targetUrl, subtitleCallback, callback)) {
                        emitted = true
                    }
                }
            }
        }

        return emitted || loadExtractor(targetUrl, "$mainUrl/", subtitleCallback, callback)
    }

    private suspend fun extractVegadrive(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(url, headers = baseHeaders("https://link.neodrive.pro/")).document
        val subLinks = doc.select("a[href^=http]").mapNotNull { a ->
            val href = a.attr("href").trim()
            val lower = href.lowercase()
            if (lower.contains("/d/") || lower.contains("gofile") || lower.contains("vikingfile") ||
                lower.contains("hubcloud") || lower.contains("gdflix") || lower.contains("pixeldrain")
            ) href else null
        }.distinct()
        val res = coroutineScope {
            subLinks.map { s ->
                async {
                    withTimeoutOrNull(4_000L) {
                        runCatching { loadExtractor(s, url, subtitleCallback, callback) }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }
        return res.any { it }
    }

    private fun discoverPageServers(doc: org.jsoup.nodes.Document, pageUrl: String): JSONArray {
        val contentRoot = (doc.selectFirst("article.full, .entry-content, .post-content, .story-text, main") ?: doc).clone()
        contentRoot.select("header, nav, footer, aside, .sidebar, .widget, .related-post, .entry-meta, .post-meta, .entry-categories, .breadcrumb, .tags").remove()

        val linkArr = JSONArray()
        val seen = HashSet<String>()

        contentRoot.select("a[href], a[data-href], a[data-url], a[data-link], button[data-href], button[data-url], button[data-link], button[onclick], a[onclick], iframe[src], iframe[data-src]").forEach { el ->
            val rawCandidates = buildList {
                listOf("href", "data-href", "data-url", "data-link", "src", "data-src").forEach { attr ->
                    el.attr(attr).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
                el.attr("onclick").trim().takeIf { it.isNotEmpty() }?.let { oc ->
                    ONCLICK_URL_REGEX.find(oc)?.groupValues?.get(1)?.let { add(it) }
                }
            }

            for (raw in rawCandidates) {
                val resolved = normalizeServerUrl(raw, pageUrl) ?: continue
                if (isNavOrJunkUrl(resolved)) continue
                val qLabel = QUALITY_REGEX.find(el.text())?.value?.uppercase()
                    ?: QUALITY_REGEX.find(el.parent()?.text().orEmpty())?.value?.uppercase()
                    ?: ""
                val key = "$resolved|$qLabel"
                if (seen.add(key)) {
                    linkArr.put(JSONObject().apply {
                        put("url", resolved)
                        put("q", qLabel)
                    })
                }
            }
        }
        contentRoot.select("script").forEach { scriptEl ->
            val jsText = scriptEl.data()
            Regex("""https?://[^'"\s]+/stream\.php\?id=[^'"\s]+""").findAll(jsText).forEach { m ->
                val resolved = normalizeServerUrl(m.value, pageUrl) ?: return@forEach
                val key = "$resolved|Stream"
                if (seen.add(key)) {
                    linkArr.put(JSONObject().apply {
                        put("url", resolved)
                        put("q", "Stream")
                    })
                }
            }
        }
        return linkArr
    }

    private suspend fun extractNeodriveStream(
        streamPhpUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(streamPhpUrl, headers = baseHeaders(referer)).text
        val doc = org.jsoup.Jsoup.parse(html, streamPhpUrl)
        val fromDom = doc.select("video source[src], video[src]").mapNotNull { el ->
            normalizeServerUrl(el.attr("src"), streamPhpUrl)
        }
        val unescaped = html.replace("\\/", "/")
        val fromExtRegex = Regex("""https?://[^'"\s<>]+\.(?:mkv|mp4|m3u8)(?:\?[^'"\s<>]*)?""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.value }
            .toList()
        val fromPlayerProp = Regex("""(?:file|src)\s*[:=]\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .mapNotNull { m ->
                val candidate = normalizeServerUrl(m.groupValues[1], streamPhpUrl) ?: return@mapNotNull null
                if (isNavOrJunkUrl(candidate) || candidate.substringBefore("?").endsWith(".html", true)) null else candidate
            }.toList()
        val mediaUrls = (fromDom + fromExtRegex + fromPlayerProp).distinct()
        Log.d("VegaMovies", "stream.php ${streamPhpUrl.substringBefore("?")} -> ${mediaUrls.size} direct media URLs")
        if (mediaUrls.isEmpty()) return false
        mediaUrls.forEachIndexed { idx, mediaUrl ->
            val pathOnly = mediaUrl.substringBefore("?")
            val linkType = if (pathOnly.endsWith(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            val q = getQualityFromName(pathOnly)
            val label = buildString {
                append("Vega Stream")
                if (mediaUrls.size > 1) append(" #${idx + 1}")
            }
            callback.invoke(
                newExtractorLink("Vega Stream", label, mediaUrl, linkType) {
                    this.referer = streamPhpUrl
                    this.quality = q
                }
            )
        }
        return true
    }

    private suspend fun resolveVegaPlayerServers(
        playerJsUrl: String,
        videoId: String,
        referer: String
    ): List<Pair<String, String>> {
        val js = app.get(playerJsUrl, headers = baseHeaders(referer)).text
        val tmplRegex = Regex("""(?:\(?\s*(\w+)\s*\)?\s*=>\s*`([^`]+)`|function\s*\(\s*(\w+)\s*\)\s*\{\s*return\s*['"`]([^'"`]+)['"`]\s*\})""")
        val urls = tmplRegex.findAll(js).mapIndexedNotNull { idx, m ->
            val param = m.groupValues[1].ifEmpty { m.groupValues[3] }
            val tmpl = m.groupValues[2].ifEmpty { m.groupValues[4] }
            val rawUrl = tmpl.replace("\${$param}", videoId)
            val normalized = normalizeServerUrl(rawUrl, playerJsUrl)
            if (normalized != null) normalized to "Server ${idx + 1}" else null
        }.toList()
        Log.d("VegaMovies", "player.js discovered ${urls.size} servers for videoId=$videoId")
        return urls
    }

    private suspend fun unlockMobileJsr(
        viewUrl: String,
        referer: String,
        qLabel: String
    ): List<Pair<String, String>> {
        val resp = app.get(viewUrl, headers = baseHeaders(referer))
        val csrf = resp.document.selectFirst("input[name=_csrf]")?.attr("value")?.trim()
            ?: return emptyList()
        val postDoc = app.post(
            viewUrl,
            data = mapOf("_csrf" to csrf),
            cookies = resp.cookies,
            headers = baseHeaders(viewUrl)
        ).document
        return postDoc.select("a[href^=http]").mapNotNull { a ->
            val href = a.attr("href").trim()
            val lower = href.lowercase()
            if (lower.contains("mobilejsr.") || lower.contains("google.com") ||
                lower.contains("t.me/") || lower.contains("is.gd/") ||
                lower.contains("favicon.cc") || lower.contains("w3.org") ||
                isNavOrJunkUrl(href)
            ) {
                null
            } else {
                href to qLabel
            }
        }.distinctBy { it.first }
    }

    private fun normalizeServerUrl(raw: String, baseUrl: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") ||
            trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("mailto:", ignoreCase = true)
        ) {
            return null
        }
        val abs = when {
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> {
                val baseHost = runCatching { java.net.URI(baseUrl) }.getOrNull()
                if (baseHost != null) "${baseHost.scheme}://${baseHost.authority}$trimmed" else fixUrl(trimmed)
            }
            else -> fixUrl(trimmed)
        }
        val unwrapped = unwrapOutPhp(unwrapShrinkme(abs))
        return unwrapped.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    private fun unwrapOutPhp(url: String): String {
        if (!url.contains("out.php", ignoreCase = true)) return url
        val m = OUT_PHP_REGEX.find(url) ?: return url
        return runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8") }.getOrDefault(url)
    }

    private fun isNavOrJunkUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (NON_SERVER_EXT_REGEX.containsMatchIn(lower)) return true
        return lower.contains("vegamoviee.") || lower.contains("1vegamovie") ||
            lower.contains("t.me/") || lower.contains("telegram.") ||
            lower.contains("whatsapp.") || lower.contains("facebook.") ||
            lower.contains("twitter.") || lower.contains("instagram.") ||
            lower.contains("youtube.com") || lower.contains("imdb.com") ||
            lower.contains("themoviedb.org") || lower.contains("googletagmanager") ||
            lower.contains("bit.ly/") || lower.contains("filebee.")
    }

    private suspend fun resolveNeodrive(neodriveUrl: String, referer: String, fallbackQuality: String): List<Pair<String, String>> {
        val doc = app.get(neodriveUrl, headers = baseHeaders(referer)).document
        val grouped = mutableListOf<Pair<String, String>>()
        doc.select("section.group").forEach { sec ->
            val qText = sec.selectFirst(".quality")?.text()?.trim()?.uppercase() ?: fallbackQuality
            sec.select("a[href], a[data-href], a[data-url]").forEach { a ->
                val raw = a.attr("href").ifBlank { a.attr("data-href").ifBlank { a.attr("data-url") } }
                val resolved = normalizeServerUrl(raw, neodriveUrl) ?: return@forEach
                if (!resolved.contains("neodrive.", ignoreCase = true) && !isNavOrJunkUrl(resolved)) {
                    grouped.add(resolved to qText)
                }
            }
        }
        if (grouped.isNotEmpty()) return grouped

        return doc.select("a[href], a[data-href], a[data-url], iframe[src]").mapNotNull { el ->
            val raw = el.attr("href").ifBlank { el.attr("data-href").ifBlank { el.attr("data-url").ifBlank { el.attr("src") } } }
            val resolved = normalizeServerUrl(raw, neodriveUrl) ?: return@mapNotNull null
            if (resolved.contains("neodrive.", ignoreCase = true) || isNavOrJunkUrl(resolved)) {
                null
            } else {
                resolved to fallbackQuality
            }
        }
    }

    private fun unwrapShrinkme(url: String): String {
        if (!url.contains("shrinkme.", ignoreCase = true)) return url
        val m = SHRINKME_URL_REGEX.find(url) ?: return url
        return runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8") }.getOrDefault(url)
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val linkEl = selectFirst(".post-title a[href], .thumbnail a[href]") ?: return null
        val href = fixUrl(linkEl.attr("href"))
        val title = selectFirst(".post-title h3 a, .post-title a")?.text()?.trim()
            ?: linkEl.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(selectFirst(".thumbnail img")?.attr("src"))
        val isTv = SERIES_TITLE_REGEX.containsMatchIn(title)

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }
}
