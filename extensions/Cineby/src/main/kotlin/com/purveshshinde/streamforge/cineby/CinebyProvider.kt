package com.purveshshinde.streamforge.cineby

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

class CinebyProvider : MainAPI() {
    override var mainUrl = "https://cineby.ws"
    override var name = "Cineby"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movies" to "Trending Movies",
        "tv" to "Trending TV Shows",
        "movies/genre/action" to "Action Movies",
        "movies/genre/horror" to "Horror Movies",
        "movies/genre/sci-fi" to "Sci-Fi Movies",
        "tv/genre/drama" to "Drama Series",
        "tv/genre/action-adventure" to "Action & Adventure Series"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val EMBEDO_ORIGIN = "https://embedo.cc"
        private const val TMDB_API = "https://api.tmdb.org/3"
        private const val TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"

        private val CINEBY_CFG_REGEX = Regex("""\}\)\s*\(\s*(\{"src"\s*:.*?\})\s*\)\s*;""")
        private val EMBEDO_CFG_REGEX = Regex("""(\{"api"\s*:\s*"[^"]+"[^<]*\})""")
        private val EMBED_TMDB_REGEX = Regex("""/embed/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
    }

    private fun baseHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get("$mainUrl/${request.data}?page=$page", headers = baseHeaders()).document
        val items = doc.select("article.content-card").mapNotNull { it.toSearchResponse() }
        val hasNext = items.isNotEmpty() && (
            doc.selectFirst("a[href*=page=${page + 1}]") != null || items.size >= 24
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
        val doc = app.get("$mainUrl/search?q=$encoded&type=all", headers = baseHeaders()).document
        doc.select("aside, .sidebar, .widget, footer").remove()
        val container = doc.selectFirst(".content-grid, main, #main-content") ?: doc
        return container.select("article.content-card").mapNotNull { it.toSearchResponse() }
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
        val title = doc.selectFirst("h1.dp-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        val poster = fixUrlNull(doc.selectFirst(".dp-poster img")?.attr("src"))
        val backdrop = fixUrlNull(doc.selectFirst(".player-backdrop img")?.attr("src"))
        val plot = doc.selectFirst(".dp-description p")?.text()?.trim()
        val year = doc.select(".dp-meta a.dp-meta-tag")
            .firstNotNullOfOrNull { it.text().trim().toIntOrNull() }
        val tags = doc.select(".dp-genres a.dp-genre")
            .mapNotNull { it.text().trim().takeIf { g -> g.isNotEmpty() } }
        val rating = doc.selectFirst(".dp-rating")?.text()?.trim()
        val trailer = doc.selectFirst("#cb-trailer-btn, #cb-trailer-btn2")
            ?.attr("data-trailer")?.takeIf { it.isNotBlank() }
        val recommendations = doc.select("article.content-card")
            .mapNotNull { it.toSearchResponse() }

        val episodeElements = doc.select("button.episode-item[data-episode-url]")
        val isTv = url.contains("/tv/") || episodeElements.isNotEmpty()

        return if (isTv) {
            val seasonNums = episodeElements.mapNotNull { it.attr("data-season").toIntOrNull() }.distinct()
            val tmdbEpMeta = fetchTmdbSeasonMeta(title, year, seasonNums)

            val episodes = episodeElements.mapNotNull { el ->
                val seasonNum = el.attr("data-season").toIntOrNull() ?: return@mapNotNull null
                val epNum = el.attr("data-episode").toIntOrNull() ?: return@mapNotNull null
                val epPath = el.attr("data-episode-url").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val meta = tmdbEpMeta[seasonNum to epNum]
                val epTitle = el.selectFirst(".episode-title, .ep-title")?.text()?.trim()?.ifEmpty { null }
                    ?: meta?.first
                    ?: "Episode $epNum"
                val data = JSONObject().apply {
                    put("type", "tv")
                    put("epUrl", fixUrl(epPath))
                    put("watchUrl", url)
                }.toString()
                newEpisode(data) {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = meta?.second
                    this.description = meta?.third
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                addTrailer(trailer)
            }
        } else {
            val serverUrls = JSONArray()
            doc.select(".server-tab[data-url]").forEach { tab ->
                val u = tab.attr("data-url").trim()
                if (u.isNotEmpty()) serverUrls.put(u)
            }
            val data = JSONObject().apply {
                put("type", "movie")
                put("watchUrl", url)
                put("servers", serverUrls)
            }.toString()
            newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating)
                this.recommendations = recommendations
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

        val serverPaths: List<String> = if (payload.optString("type") == "tv") {
            val epUrl = payload.optString("epUrl").takeIf { it.isNotBlank() } ?: return false
            val epResp = runCatching {
                app.get(
                    epUrl,
                    headers = baseHeaders(watchUrl) + ("X-Requested-With" to "XMLHttpRequest")
                ).text
            }.getOrNull() ?: return false
            val ps = runCatching { JSONObject(epResp).optJSONArray("playerSources") }.getOrNull()
                ?: JSONArray()
            (0 until ps.length()).mapNotNull { i ->
                ps.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() }
            }
        } else {
            val arr = payload.optJSONArray("servers") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        }

        val embedUrls = coroutineScope {
            serverPaths.map { rawPath ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching { resolveEmbedUrls(rawPath, watchUrl) }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.awaitAll()
        }.flatten().distinct()

        // Keyless OpenSubtitles v3 fallback when TMDB ID is present in embed URL
        val tmdbMatch = embedUrls.firstNotNullOfOrNull { EMBED_TMDB_REGEX.find(it) }
        if (tmdbMatch != null) {
            val mType = tmdbMatch.groupValues[1]
            val tmdbId = tmdbMatch.groupValues[2]
            val sNum = tmdbMatch.groupValues[3]
            val eNum = tmdbMatch.groupValues[4]
            emitOpenSubtitlesFallback(mType, tmdbId, sNum, eNum, subtitleCallback)
        }

        val results = coroutineScope {
            embedUrls.map { embedUrl ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            if (embedUrl.contains("embedo.cc", ignoreCase = true)) {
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

    private suspend fun fetchTmdbSeasonMeta(
        title: String,
        year: Int?,
        seasonNumbers: List<Int>
    ): Map<Pair<Int, Int>, Triple<String?, String?, String?>> {
        if (seasonNumbers.isEmpty()) return emptyMap()
        return runCatching {
            val q = URLEncoder.encode(title, "UTF-8")
            val yParam = if (year != null) "&first_air_date_year=$year" else ""
            val searchText = app.get(
                "$TMDB_API/search/tv?api_key=$TMDB_KEY&language=en-US&query=$q$yParam",
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
            val tmdbId = JSONObject(searchText).optJSONArray("results")
                ?.optJSONObject(0)?.optInt("id", 0)?.takeIf { it > 0 } ?: return emptyMap()

            val out = mutableMapOf<Pair<Int, Int>, Triple<String?, String?, String?>>()
            coroutineScope {
                seasonNumbers.map { sNum ->
                    async {
                        withTimeoutOrNull(5_000L) {
                            runCatching {
                                val sText = app.get(
                                    "$TMDB_API/tv/$tmdbId/season/$sNum?api_key=$TMDB_KEY&language=en-US",
                                    headers = mapOf("User-Agent" to USER_AGENT)
                                ).text
                                val epArr = JSONObject(sText).optJSONArray("episodes") ?: return@runCatching
                                for (i in 0 until epArr.length()) {
                                    val ep = epArr.optJSONObject(i) ?: continue
                                    val eNum = ep.optInt("episode_number", 0)
                                    if (eNum <= 0) continue
                                    val epName = ep.optString("name").trim().ifEmpty { null }
                                    val still = ep.optString("still_path")
                                        .takeIf { it.startsWith("/") }
                                        ?.let { "https://image.tmdb.org/t/p/w300$it" }
                                    val overview = ep.optString("overview").trim().ifEmpty { null }
                                    out[sNum to eNum] = Triple(epName, still, overview)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            out
        }.getOrDefault(emptyMap())
    }

    private suspend fun emitOpenSubtitlesFallback(
        mediaType: String,
        tmdbId: String,
        season: String,
        episode: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        runCatching {
            val extText = app.get(
                "$TMDB_API/$mediaType/$tmdbId/external_ids?api_key=$TMDB_KEY",
                headers = mapOf("User-Agent" to USER_AGENT)
            ).text
            val imdbId = JSONObject(extText).optString("imdb_id").takeIf { it.startsWith("tt") }
                ?: return
            val subUrl = if (mediaType == "tv" && season.isNotEmpty() && episode.isNotEmpty()) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val subText = app.get(subUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
            val subs = JSONObject(subText).optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val url = sub.optString("url").trim().ifEmpty { continue }
                val lang = sub.optString("lang").trim().ifEmpty { "en" }
                subtitleCallback.invoke(newSubtitleFile(lang, url))
            }
        }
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
        val cfgMatch = CINEBY_CFG_REGEX.find(html) ?: return emptyList()
        val cfgJson = runCatching { JSONObject(cfgMatch.groupValues[1]) }.getOrNull()
            ?: return emptyList()
        val srcArr = cfgJson.optJSONArray("src") ?: return emptyList()
        return (0 until srcArr.length()).mapNotNull { i ->
            srcArr.optString(i).takeIf { it.isNotBlank() }
        }
    }

    private suspend fun extractEmbedo(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHtml = app.get(embedUrl, headers = baseHeaders("$mainUrl/")).text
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
        val jsonText = if (sourceResp.header("X-Enc") == "1") {
            chacha20(keyBytes, rawBytes).decodeToString()
        } else {
            rawBytes.decodeToString()
        }

        val sourceJson = runCatching { JSONObject(jsonText) }.getOrNull() ?: return false
        val serverName = sourceJson.optString("name").ifBlank { "Beta" }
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
            val label = if (index == 0) "$name ($serverName)" else "$name ($serverName #${index + 1})"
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
        val title = selectFirst("h3.card-title")?.text()?.trim()
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = fixUrlNull(selectFirst("img")?.attr("src"))
        val rating = selectFirst("span.rating-badge")?.text()?.replace("★", "")?.trim()
        val isTv = href.contains("/tv/")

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
