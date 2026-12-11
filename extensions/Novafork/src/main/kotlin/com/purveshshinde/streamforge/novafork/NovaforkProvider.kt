package com.purveshshinde.streamforge.novafork

import android.util.Log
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
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import java.net.URI
import java.net.URLEncoder

class NovaforkProvider : MainAPI() {
    override var mainUrl = "https://novafork.watch"
    override var name = "Novafork"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "discover/movie" to "Trending Movies",
        "discover/tv" to "Trending TV Shows",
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
        private const val EMBEDO_ORIGIN = "https://embedo.cc"
        private const val WITHOUT_GENRES = "99,10764,10767,10763,10766,10768"
        private val EXCLUDED_GENRE_IDS = setOf(99, 10764, 10767, 10763, 10766, 10768)
        private const val EMBEDO_CFG_REGEX_STR = ""
        private const val STREAM_API = "https://tmdb-embed-api.stayawayx.workers.dev"
        private val EMBEDO_CFG_REGEX = Regex("""(\{"api"\s*:\s*"[^"]+"[^<]*\})""")
        private val LANG_TAG_REGEX = Regex("""\b(Original|English|Hindi|Tamil|Telugu|Malayalam|Kannada|Dual Audio|Multi Audio|Spanish|French|Japanese|Korean)\b""", RegexOption.IGNORE_CASE)
    }

    private fun tmdbUrl(path: String, extra: String = ""): String {
        val sep = if (path.contains("?")) "&" else "?"
        val tail = if (extra.isNotEmpty()) "&$extra" else ""
        return "$TMDB_API/$path${sep}api_key=$TMDB_KEY&language=en-US$tail"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val typeHint = if (request.data.contains("tv")) "tv" else "movie"
        val extra = if (request.data.startsWith("discover/")) {
            "page=$page&sort_by=popularity.desc&without_genres=$WITHOUT_GENRES"
        } else {
            "page=$page"
        }
        val text = app.get(
            tmdbUrl(request.data, extra),
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text
        val json = JSONObject(text)
        val results = json.optJSONArray("results") ?: JSONArray()
        val items = (0 until results.length()).mapNotNull { idx ->
            val obj = results.optJSONObject(idx) ?: return@mapNotNull null
            val gIds = obj.optJSONArray("genre_ids")
            if (gIds != null) {
                for (g in 0 until gIds.length()) {
                    if (gIds.optInt(g) in EXCLUDED_GENRE_IDS) return@mapNotNull null
                }
            }
            obj.toSearchResponse(typeHint)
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

            val episodes = coroutineScope {
                seasonNumbers.map { sNum ->
                    async {
                        withTimeoutOrNull(8_000L) {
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
                        } ?: emptyList()
                    }
                }.awaitAll()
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

        val embedoUrl = if (isTv) {
            "$EMBEDO_ORIGIN/embed/tv/$tmdbId/$season/$episode"
        } else {
            "$EMBEDO_ORIGIN/embed/movie/$tmdbId"
        }

        val sources = discoverNovaforkSources(tmdbId, imdbId, isTv, season, episode)
        Log.d("Novafork", "loadLinks tmdb=$tmdbId isTv=$isTv imdb=$imdbId -> discovered ${sources.size} sources")

        val results = coroutineScope {
            val subTask = async {
                withTimeoutOrNull(8_000L) {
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
                    false
                } ?: false
            }

            val stayawayxTask = async {
                withTimeoutOrNull(8_000L) {
                    runCatching { extractStayawayx(tmdbId, isTv, season, episode, subtitleCallback, callback) }.getOrDefault(false)
                } ?: false
            }

            val embedoTask = async {
                withTimeoutOrNull(8_000L) {
                    runCatching { extractEmbedo(embedoUrl, subtitleCallback, callback) }.getOrDefault(false)
                } ?: false
            }

            val hostTasks = sources.map { (srvName, embedUrl) ->
                async {
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            Log.d("Novafork", "Trying $srvName -> ${embedUrl.substringBefore("?")}")
                            val ok = loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                                @Suppress("DEPRECATION")
                                callback.invoke(
                                    ExtractorLink(
                                        source = link.source,
                                        name = "${link.name} [$srvName]",
                                        url = link.url,
                                        referer = link.referer,
                                        quality = link.quality,
                                        type = link.type,
                                        headers = link.headers,
                                        extractorData = link.extractorData
                                    )
                                )
                            }
                            Log.d("Novafork", "$srvName result=$ok")
                            ok
                        }.getOrDefault(false)
                    } ?: false
                }
            }

            (listOf(subTask, stayawayxTask, embedoTask) + hostTasks).awaitAll()
        }

        return results.any { it }
    }

    private fun formatServerLabel(serverName: String, title: String, explicitLang: String = ""): String {
        val detectedLang = explicitLang.trim().takeIf { it.isNotBlank() }
            ?: LANG_TAG_REGEX.find(title)?.groupValues?.get(1)?.replaceFirstChar { it.uppercase() }
            ?: "Original"
        val cleanTitle = title.ifBlank { serverName }
        return if (cleanTitle.contains(detectedLang, ignoreCase = true)) {
            cleanTitle
        } else {
            "$cleanTitle [$detectedLang]"
        }
    }

    private suspend fun extractStayawayx(
        tmdbId: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val apiUrl = if (isTv) {
            "$STREAM_API/api/streams/series/$tmdbId?season=$season&episode=$episode"
        } else {
            "$STREAM_API/api/streams/movie/$tmdbId"
        }
        val text = app.get(
            apiUrl,
            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://playapi.cyou/")
        ).text
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return false
        val streams = root.optJSONArray("streams") ?: return false
        var emitted = false
        for (i in 0 until streams.length()) {
            val item = streams.optJSONObject(i) ?: continue
            val streamUrl = item.optString("url").takeIf { it.startsWith("http") } ?: continue
            val srvName = item.optString("name").ifBlank { "Novafork" }
            val rawTitle = item.optString("title").ifBlank { srvName }
            val lang = item.optString("language").ifBlank { item.optString("lang") }
            val displayName = formatServerLabel(srvName, rawTitle, lang)
            val headersObj = item.optJSONObject("headers")
            val hdrs = buildMap {
                headersObj?.keys()?.forEach { k -> put(k, headersObj.optString(k)) }
            }
            val ref = hdrs["Referer"] ?: hdrs["referer"] ?: "https://playapi.cyou/"
            val linkType = when {
                streamUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                streamUrl.contains(".mp4", ignoreCase = true) || streamUrl.contains(".mkv", ignoreCase = true) -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.M3U8
            }
            val q = com.lagradost.cloudstream3.utils.getQualityFromName(rawTitle).takeIf { it > 0 } ?: Qualities.Unknown.value
            callback.invoke(
                newExtractorLink(
                    source = srvName,
                    name = displayName,
                    url = streamUrl,
                    type = linkType
                ) {
                    this.referer = ref
                    this.quality = q
                    this.headers = hdrs
                }
            )
            emitted = true
        }
        return emitted
    }

    private suspend fun extractEmbedo(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHtml = app.get(embedUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")).text
        val cfgMatch = EMBEDO_CFG_REGEX.find(embedHtml) ?: return false
        val cfgJson = runCatching { JSONObject(cfgMatch.groupValues[1]) }.getOrNull() ?: return false
        val apiPath = cfgJson.optString("api").takeIf { it.isNotBlank() } ?: return false

        val origin = runCatching {
            val uri = URI(embedUrl)
            "${uri.scheme}://${uri.authority}"
        }.getOrDefault(EMBEDO_ORIGIN)

        val apiHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to embedUrl, "Origin" to origin)
        val helloText = app.get("$origin/api/hello", headers = apiHeaders).text
        val helloJson = runCatching { JSONObject(helloText) }.getOrNull() ?: return false
        val token = helloJson.optString("c").takeIf { it.isNotBlank() } ?: return false
        val kPath = helloJson.optString("k").takeIf { it.isNotBlank() } ?: return false
        val word = token.split(".").getOrNull(1)?.takeIf { it.isNotBlank() } ?: return false

        val kUrl = if (kPath.startsWith("http")) kPath else "$origin$kPath"
        val kJs = app.get(kUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to embedUrl)).text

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
        val serverName = formatServerLabel(sourceJson.optString("name").ifBlank { "Nova" }, sourceJson.optString("name").ifBlank { "Nova" })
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

    private data class JsProviderDef(
        val id: String,
        val name: String,
        val imdbRequired: Boolean,
        val pTmdb: String,
        val pImdb: String,
        val pSe: String,
        val pEp: String,
        val tvTemplate: String,
        val movieTemplate: String
    ) {
        fun buildUrl(tmdbId: String, imdbId: String?, isTv: Boolean, season: Int, episode: Int): String? {
            if (imdbRequired && imdbId.isNullOrBlank()) return null
            val raw = if (isTv) tvTemplate else movieTemplate
            if (raw.isBlank()) return null
            return raw
                .replace("\${$pTmdb}", tmdbId)
                .replace("\${$pImdb}", imdbId ?: "")
                .replace("\${$pSe}", season.toString())
                .replace("\${$pEp}", episode.toString())
                .takeIf { it.startsWith("http") }
        }
    }

    @Volatile
    private var cachedBundleProviders: List<JsProviderDef>? = null

    private suspend fun discoverNovaforkSources(
        tmdbId: String,
        imdbId: String?,
        isTv: Boolean,
        season: Int,
        episode: Int
    ): List<Pair<String, String>> {
        val defs = cachedBundleProviders ?: runCatching {
            val playPath = if (isTv) "$mainUrl/play/tv/$tmdbId/$season/$episode" else "$mainUrl/play/movie/$tmdbId"
            val html = withTimeoutOrNull(8_000L) {
                app.get(playPath, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")).text
            } ?: return@runCatching emptyList()

            val scriptPath = Regex("""<script[^>]+src=["']([^"']*index-[^"']+\.js)["']""")
                .find(html)?.groupValues?.get(1) ?: return@runCatching emptyList()
            val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "$mainUrl$scriptPath"
            val js = withTimeoutOrNull(8_000L) {
                app.get(scriptUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")).text
            } ?: return@runCatching emptyList()

            val anchorIdx = js.indexOf("id:\"moviesapi\"").takeIf { it >= 0 }
                ?: js.indexOf("id:\"vidlink\"").takeIf { it >= 0 }
                ?: return@runCatching emptyList()
            val arrStart = js.lastIndexOf('[', anchorIdx)
            val arrEnd = js.indexOf(']', anchorIdx)
            if (arrStart < 0 || arrEnd <= arrStart) return@runCatching emptyList()
            val slice = js.substring(arrStart, arrEnd + 1)

            val entryRegex = Regex(
                """\{id:"([^"]+)",name:"([^"]+)"([^}]*?)getUrl:\((\w+),(\w+),(\w+),(\w+)\)=>([^}]+)\}"""
            )
            entryRegex.findAll(slice).mapNotNull { m ->
                val id = m.groupValues[1]
                val pName = m.groupValues[2]
                val extra = m.groupValues[3]
                val pTmdb = m.groupValues[4]
                val pImdb = m.groupValues[5]
                val pSe = m.groupValues[6]
                val pEp = m.groupValues[7]
                val body = m.groupValues[8].trim()
                val imdbReq = extra.contains("imdbRequired:!0") || extra.contains("imdbRequired:true")

                val ternary = Regex("""^$pSe\?`([^`]+)`:`([^`]+)`$""").find(body)
                val (tvTmpl, movieTmpl) = if (ternary != null) {
                    ternary.groupValues[1] to ternary.groupValues[2]
                } else {
                    val single = body.removeSurrounding("`")
                    val nestedCond = Regex("""\$\{$pSe\?`([^`]+)`:""\}""")
                    val tvStr = nestedCond.replace(single) { it.groupValues[1] }
                    val mvStr = nestedCond.replace(single, "")
                    tvStr to mvStr
                }
                JsProviderDef(id, pName, imdbReq, pTmdb, pImdb, pSe, pEp, tvTmpl, movieTmpl)
            }.toList()
        }.getOrDefault(emptyList()).also {
            if (it.isNotEmpty()) cachedBundleProviders = it
        }

        Log.d("Novafork", "Live JS bundle yielded ${defs.size} provider definitions")
        return defs.mapNotNull { def ->
            def.buildUrl(tmdbId, imdbId, isTv, season, episode)?.let { url -> def.name to url }
        }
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
