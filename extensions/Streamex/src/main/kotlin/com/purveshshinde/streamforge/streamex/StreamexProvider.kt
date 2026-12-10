package com.purveshshinde.streamforge.streamex

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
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
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import java.net.URI
import java.net.URLEncoder

class StreamexProvider : MainAPI() {
    override var mainUrl = "https://streamex.ws"
    override var name = "Streamex"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "home" to "Home",
        "free-movies" to "Movies",
        "tv" to "TV Shows"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val EMBEDO_ORIGIN = "https://embedo.cc"

        private val CONFIG_REGEX = Regex("""var\s+C\s*=\s*(\{[^\n]*?\})\s*,\s*P\s*=""")
        private val EMBEDO_CFG_REGEX = Regex("""(\{"api"\s*:\s*"[^"]+"[^<]*\})""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "home") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val doc = app.get("$mainUrl/home", headers = baseHeaders()).document
            val lists = doc.select("section.sx-section").mapNotNull { section ->
                if (section.id() == "sxMsRow") return@mapNotNull null
                val title = section.selectFirst("h2.sx-section-title")?.text()?.trim()
                    ?: return@mapNotNull null
                val items = section.select("article.content-card.sx-card")
                    .mapNotNull { it.toSearchResponse() }
                if (items.isEmpty()) return@mapNotNull null
                HomePageList(title, items)
            }
            return newHomePageResponse(lists, hasNext = false)
        }

        val url = "$mainUrl/${request.data}?page=$page"
        val doc = app.get(url, headers = baseHeaders()).document
        val items = doc.select("article.content-card.sx-card").mapNotNull { it.toSearchResponse() }
        val hasNext = items.isNotEmpty() && (
            doc.selectFirst("a[href*=page=${page + 1}]") != null || items.size >= 30
            )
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
        val doc = app.get("$mainUrl/search?q=$encoded", headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst(".sx-content-grid, main, #content") ?: doc
        return container.select("article.content-card.sx-card").mapNotNull { it.toSearchResponse() }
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
        val targetUrl = fixUrl(url)
        val doc = app.get(targetUrl, headers = baseHeaders()).document
        val title = doc.selectFirst("h2.sx-dp-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        val poster = fixUrlNull(doc.selectFirst(".sx-dp-poster-wrap img")?.attr("src"))
        val backdrop = fixUrlNull(doc.selectFirst(".player-backdrop img")?.attr("src"))
        val plot = doc.selectFirst(".sx-dp-desc p, .dp-description p")?.text()?.trim()
        val year = doc.select(".sx-dp-meta-item").firstOrNull {
            it.selectFirst(".sx-dp-meta-label")?.text()?.trim().equals("Year", ignoreCase = true)
        }?.selectFirst(".sx-dp-meta-value")?.text()?.trim()?.toIntOrNull()
        val tags = doc.select(".sx-dp-genres a.sx-dp-genre-chip")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
        val rating = doc.selectFirst(".sx-dp-rating-badge")?.text()?.trim()
        val actors = doc.select(".sx-dp-cast a.sx-dp-cast-item")
            .mapNotNull { it.text().trim().takeIf { n -> n.isNotEmpty() } }
            .map { Actor(it) }
        val trailer = doc.selectFirst("#sx-trailer-btn")?.attr("data-trailer")?.takeIf { it.isNotBlank() }
        val recommendations = doc.select(".sx-recommended article.content-card.sx-card")
            .mapNotNull { it.toSearchResponse() }

        val episodeElements = doc.select("button.episode-item.sx-ep-row")
        val isTv = url.contains("/watch-tv-") || episodeElements.isNotEmpty()

        return if (isTv) {
            val episodes = episodeElements.mapNotNull { el ->
                val seasonNum = el.attr("data-season").toIntOrNull() ?: return@mapNotNull null
                val epNum = el.attr("data-episode").toIntOrNull() ?: return@mapNotNull null
                val epPath = el.attr("data-episode-url").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val epTitle = el.selectFirst(".sx-ep-row-title, .sx-ep-card-title")?.text()?.trim()
                val epThumb = fixUrlNull(el.selectFirst("img.sx-ep-thumb")?.attr("src"))
                val data = JSONObject().apply {
                    put("type", "tv")
                    put("epUrl", fixUrl(epPath))
                    put("watchUrl", targetUrl)
                }.toString()
                newEpisode(data) {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = epThumb
                }
            }
            newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
            }
        } else {
            val sourcesRaw = doc.selectFirst(".sx-player-container")?.attr("data-sources") ?: "[]"
            val sourcesArray = runCatching { JSONArray(sourcesRaw) }.getOrDefault(JSONArray())
            val data = JSONObject().apply {
                put("type", "movie")
                put("watchUrl", targetUrl)
                put("sources", sourcesArray)
            }.toString()
            newMovieLoadResponse(title, targetUrl, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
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
        val watchUrl = payload.optString("watchUrl", "$mainUrl/")

        val sources: JSONArray = if (payload.optString("type") == "tv") {
            val epUrl = payload.optString("epUrl").takeIf { it.isNotBlank() } ?: return false
            val epResp = runCatching {
                app.get(
                    epUrl,
                    headers = baseHeaders(watchUrl) + ("X-Requested-With" to "XMLHttpRequest")
                ).text
            }.getOrNull() ?: return false
            runCatching { JSONObject(epResp).optJSONArray("playerSources") }.getOrNull() ?: JSONArray()
        } else {
            payload.optJSONArray("sources") ?: JSONArray()
        }

        val streamPaths = (0 until sources.length()).mapNotNull { idx ->
            sources.optJSONObject(idx)?.optString("url")?.takeIf { it.isNotBlank() }
        }

        val embedUrls = coroutineScope {
            streamPaths.map { rawPath ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching { resolveEmbedUrls(rawPath, watchUrl) }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.awaitAll()
        }.flatten().distinct()

        val results = coroutineScope {
            embedUrls.map { embedUrl ->
                async {
                    val isEmbedo = embedUrl.contains("embedo.cc", ignoreCase = true)
                    withTimeoutOrNull(if (isEmbedo) 15_000L else 8_000L) {
                        runCatching {
                            if (isEmbedo) {
                                extractEmbedo(embedUrl, subtitleCallback, callback)
                            } else {
                                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }.awaitAll()
        }

        return results.any { it }
    }

    private suspend fun resolveEmbedUrls(rawPath: String, watchUrl: String): List<String> {
        val targetUrl = fixUrl(rawPath)
        if (rawPath.startsWith("/embed/source")) {
            val text = app.get(targetUrl, headers = baseHeaders(watchUrl)).text.trim()
            return if (text.isNotEmpty() && !text.startsWith("Error:")) listOf(text) else emptyList()
        }

        val iframeHeaders = baseHeaders(watchUrl) + mapOf(
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin"
        )
        val html = app.get(targetUrl, headers = iframeHeaders).text
        val configMatch = CONFIG_REGEX.find(html) ?: return emptyList()
        val configJson = runCatching { JSONObject(configMatch.groupValues[1]) }.getOrNull()
            ?: return emptyList()

        return when (val u = configJson.opt("u")) {
            is String -> listOfNotNull(u.takeIf { it.isNotBlank() })
            is JSONArray -> (0 until u.length()).mapNotNull { i ->
                u.optString(i).takeIf { it.isNotBlank() }
            }
            else -> emptyList()
        }
    }

    private suspend fun extractEmbedo(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHeaders = baseHeaders("$mainUrl/")
        val embedHtml = app.get(embedUrl, headers = embedHeaders).text
        val cfgMatch = EMBEDO_CFG_REGEX.find(embedHtml) ?: return false
        val cfgJson = runCatching { JSONObject(cfgMatch.groupValues[1]) }.getOrNull() ?: return false
        val apiPath = cfgJson.optString("api").takeIf { it.isNotBlank() } ?: return false

        val origin = runCatching {
            val uri = URI(embedUrl)
            "${uri.scheme}://${uri.authority}"
        }.getOrDefault(EMBEDO_ORIGIN)

        val apiHeaders = baseHeaders(embedUrl) + ("Origin" to origin)
        val helloText = app.get("$origin/api/hello", headers = apiHeaders).text
        val helloJson = runCatching { JSONObject(helloText) }.getOrNull() ?: return false
        val token = helloJson.optString("c").takeIf { it.isNotBlank() } ?: return false
        val kPath = helloJson.optString("k").takeIf { it.isNotBlank() } ?: return false
        val word = token.split(".").getOrNull(1)?.takeIf { it.isNotBlank() } ?: return false

        val kUrl = if (kPath.startsWith("http")) kPath else "$origin$kPath"
        val kJs = app.get(kUrl, headers = baseHeaders(embedUrl)).text

        val count = 1
        val tail = "|$count|$apiPath|"
        val (vSig, k1Hex, k2Hex) = evalEmbedoPass(kJs, word, tail) ?: return false
        val xPass = "$token~$count~$vSig"
        val keyBytes = hexToBytes(k1Hex + k2Hex)

        val sourceResp = app.get(
            "$origin$apiPath",
            headers = apiHeaders + ("X-Pass" to xPass)
        ).okhttpResponse

        val rawBytes = sourceResp.body.bytes()
        val isEncrypted = sourceResp.header("X-Enc") == "1"
        val jsonText = if (isEncrypted) {
            chacha20(keyBytes, rawBytes).decodeToString()
        } else {
            rawBytes.decodeToString()
        }

        val sourceJson = runCatching { JSONObject(jsonText) }.getOrNull() ?: return false
        val serverName = sourceJson.optString("name").ifBlank { "Nova" }
        val maxHeight = sourceJson.optInt("maxHeight", 0).takeIf { it > 0 } ?: Qualities.Unknown.value

        val streamUrls = linkedSetOf<String>()
        sourceJson.optString("stream").takeIf { it.isNotBlank() }?.let { streamUrls.add(it) }
        val paths = sourceJson.optJSONArray("paths")
        if (paths != null) {
            for (i in 0 until paths.length()) {
                paths.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() }?.let {
                    streamUrls.add(it)
                }
            }
        }
        sourceJson.optString("fallback").takeIf { it.isNotBlank() }?.let { streamUrls.add(it) }

        if (streamUrls.isEmpty()) return false

        for ((index, streamUrl) in streamUrls.withIndex()) {
            val linkType = if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            val label = if (index == 0) "Streamex Nova ($serverName)" else "Streamex Nova ($serverName #${index + 1})"
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = label,
                    url = streamUrl,
                    type = linkType
                ) {
                    this.referer = "$origin/"
                    this.quality = maxHeight
                }
            )
        }

        val subtitles = sourceJson.optJSONArray("subtitles")
        if (subtitles != null) {
            for (i in 0 until subtitles.length()) {
                val sub = subtitles.optJSONObject(i) ?: continue
                val subPath = sub.optString("url").takeIf { it.isNotBlank() } ?: continue
                val subUrl = if (subPath.startsWith("http")) subPath else "$origin$subPath"
                val subLabel = sub.optString("label").ifBlank {
                    sub.optString("lang").ifBlank { "Subtitle" }
                }
                subtitleCallback.invoke(newSubtitleFile(subLabel, subUrl))
            }
        }

        return true
    }

    private fun evalEmbedoPass(kJs: String, word: String, tail: String): Triple<String, String, String>? {
        val rhino = Context.enter()
        return try {
            rhino.optimizationLevel = -1
            val scope = rhino.initStandardObjects()
            val script = """
                var self = {};
                if (typeof Math.imul !== 'function') {
                    Math.imul = function(a, b) {
                        var aHi = (a >>> 16) & 0xffff;
                        var aLo = a & 0xffff;
                        var bHi = (b >>> 16) & 0xffff;
                        var bLo = b & 0xffff;
                        return ((aLo * bLo) + (((aHi * bLo + aLo * bHi) << 16) >>> 0) | 0);
                    };
                }
                $kJs
                function __pkEval(s) { return self.__pk.f(s); }
            """.trimIndent()
            rhino.evaluateString(scope, script, "k.js", 1, null)
            val fn = scope.get("__pkEval", scope) as? Function ?: return null
            val v = Context.toString(fn.call(rhino, scope, scope, arrayOf("$word|v$tail")))
            val k1 = Context.toString(fn.call(rhino, scope, scope, arrayOf("$word|k1$tail")))
            val k2 = Context.toString(fn.call(rhino, scope, scope, arrayOf("$word|k2$tail")))
            Triple(v, k1, k2)
        } catch (_: Throwable) {
            null
        } finally {
            Context.exit()
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = hex.substring(2 * i, 2 * i + 2).toInt(16).toByte()
        }
        return out
    }

    private fun chacha20(key: ByteArray, data: ByteArray): ByteArray {
        val k = IntArray(8) { i ->
            (key[4 * i].toInt() and 0xff) or
                ((key[4 * i + 1].toInt() and 0xff) shl 8) or
                ((key[4 * i + 2].toInt() and 0xff) shl 16) or
                ((key[4 * i + 3].toInt() and 0xff) shl 24)
        }
        val out = ByteArray(data.size)
        val st = IntArray(16)
        val x = IntArray(16)

        fun qr(a: Int, b: Int, c: Int, d: Int) {
            x[a] += x[b]; x[d] = x[d] xor x[a]; x[d] = (x[d] shl 16) or (x[d] ushr 16)
            x[c] += x[d]; x[b] = x[b] xor x[c]; x[b] = (x[b] shl 12) or (x[b] ushr 20)
            x[a] += x[b]; x[d] = x[d] xor x[a]; x[d] = (x[d] shl 8) or (x[d] ushr 24)
            x[c] += x[d]; x[b] = x[b] xor x[c]; x[b] = (x[b] shl 7) or (x[b] ushr 25)
        }

        var off = 0
        var block = 0
        while (off < data.size) {
            st[0] = 0x61707865
            st[1] = 0x3320646e
            st[2] = 0x79622d32
            st[3] = 0x6b206574
            for (i in 0 until 8) st[4 + i] = k[i]
            st[12] = block
            st[13] = 0
            st[14] = 0
            st[15] = 0
            System.arraycopy(st, 0, x, 0, 16)
            repeat(10) {
                qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
                qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
            }
            for (i in 0 until 16) {
                val v = x[i] + st[i]
                for (b in 0 until 4) {
                    val idx = off + 4 * i + b
                    if (idx >= data.size) break
                    out[idx] = (data[idx].toInt() xor ((v ushr (8 * b)) and 0xff)).toByte()
                }
            }
            off += 64
            block++
        }
        return out
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val anchor = selectFirst("a[href]") ?: return null
        val href = fixUrl(anchor.attr("href"))
        val title = selectFirst("h3.sx-card-title")?.text()?.trim()
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(selectFirst("img")?.attr("src"))
        val typeText = selectFirst("span.sx-card-type")?.text()?.trim()?.uppercase()
        val rating = selectFirst("span.sx-rating-badge")?.text()?.trim()
        val isTv = href.contains("/watch-tv-") || typeText == "TV" || typeText == "SERIES"

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        }
    }
}
