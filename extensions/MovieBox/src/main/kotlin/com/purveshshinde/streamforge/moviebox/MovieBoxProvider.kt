package com.purveshshinde.streamforge.moviebox

import android.util.Log
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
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
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class MovieBoxProvider : MainAPI() {
    override var mainUrl = "https://movibox.net"
    override var name = "MovieBox"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "home" to "Home",
        "trending" to "Trending",
        "midnight" to "Midnight"
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val EXCLUDED_GENRE_REGEX =
            Regex("""\b(?:Reality|Talk[\s-]*Show|Variety|Documentary|News|Soap|Game[\s-]*Show|Hotshot|Modern[\s-]*Drama|Short)\b""", RegexOption.IGNORE_CASE)
    }

    private fun apiHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer,
        "Origin" to mainUrl,
        "x-client-info" to """{"timezone":"UTC"}"""
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "home") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val text = app.get("$mainUrl/wefeed-h5api-bff/home", headers = apiHeaders()).text
            val ops = JSONObject(text).optJSONObject("data")?.optJSONArray("operatingList")
                ?: return newHomePageResponse(emptyList(), hasNext = false)

            val lists = mutableListOf<HomePageList>()
            for (i in 0 until ops.length()) {
                val op = ops.optJSONObject(i) ?: continue
                val title = op.optString("title").trim().ifEmpty { continue }
                if (EXCLUDED_GENRE_REGEX.containsMatchIn(title) || title.contains("Short TV", true)) continue
                val subjects = op.optJSONArray("subjects") ?: continue
                val items = (0 until subjects.length()).mapNotNull { idx ->
                    val sub = subjects.optJSONObject(idx) ?: return@mapNotNull null
                    val genre = sub.optString("genre")
                    val st = sub.optInt("subjectType", 1)
                    if (st != 1 && st != 2) return@mapNotNull null
                    if (EXCLUDED_GENRE_REGEX.containsMatchIn(genre)) return@mapNotNull null
                    sub.toSearchResponse()
                }
                if (items.isNotEmpty()) {
                    lists.add(HomePageList(title, items))
                }
            }
            // Ensure first HomePageList is Movies/Series (prefer Trending or Cinema)
            val sorted = lists.sortedByDescending {
                it.name.contains("Trending", true) || it.name.contains("Cinema", true) || it.name.contains("Hollywood", true)
            }
            return newHomePageResponse(sorted, hasNext = false)
        }

        if (request.data == "midnight") {
            val url = if (page <= 1) "https://movieboxwatch.com/web/midnight" else "https://movieboxwatch.com/web/midnight?page=$page"
            val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://movieboxwatch.com/")).document
            val nuxtRaw = doc.selectFirst("script#__NUXT_DATA__")?.data()?.takeIf { it.isNotBlank() }
                ?: return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            val arr = runCatching { JSONArray(nuxtRaw) }.getOrNull()
                ?: return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            val root = resolveNuxt(arr, 0, 0) as? JSONObject
                ?: return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            val ops = extractOperatingListFromNuxt(root)
                ?: return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
            val collected = mutableListOf<SearchResponse>()
            for (i in 0 until ops.length()) {
                val op = ops.optJSONObject(i) ?: continue
                val bannerItems = op.optJSONObject("banner")?.optJSONArray("items")
                if (bannerItems != null) {
                    for (j in 0 until bannerItems.length()) {
                        bannerItems.optJSONObject(j)?.toSearchResponse(requirePoster = true)?.let { collected.add(it) }
                    }
                }
                val subjects = op.optJSONArray("subjects")
                if (subjects != null) {
                    for (j in 0 until subjects.length()) {
                        val sub = subjects.optJSONObject(j) ?: continue
                        val st = sub.optInt("subjectType", 1)
                        val genre = sub.optString("genre")
                        if ((st != 1 && st != 2) || EXCLUDED_GENRE_REGEX.containsMatchIn(genre)) continue
                        sub.toSearchResponse(requirePoster = true)?.let { collected.add(it) }
                    }
                }
            }
            val items = collected.distinctBy { it.url }
            Log.d("MovieBox", "midnight page=$page ops=${ops.length()} collected=${items.size}")
            return newHomePageResponse(HomePageList(request.name, items), hasNext = items.size >= 15)
        }

        val apiPage = (page - 1).coerceAtLeast(0)
        val text = app.get(
            "$mainUrl/wefeed-h5api-bff/subject/trending?page=$apiPage&perPage=18",
            headers = apiHeaders()
        ).text
        val list = JSONObject(text).optJSONObject("data")?.optJSONArray("subjectList")
            ?: JSONArray()
        val items = (0 until list.length()).mapNotNull { idx ->
            val sub = list.optJSONObject(idx) ?: return@mapNotNull null
            val st = sub.optInt("subjectType", 1)
            val genre = sub.optString("genre")
            if ((st != 1 && st != 2) || EXCLUDED_GENRE_REGEX.containsMatchIn(genre)) return@mapNotNull null
            sub.toSearchResponse()
        }
        return newHomePageResponse(HomePageList(request.name, items), hasNext = items.size >= 10)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        searchSite(query.trim())

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        // Step 1: Direct site search
        searchSite(cleanQuery).takeIf { it.isNotEmpty() }?.let { return rankByTokenOverlap(it, cleanQuery) }

        // Step 2: Punctuation stripped
        val normalized = cleanQuery
            .replace(Regex("[':\\-–—]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isNotEmpty() && normalized != cleanQuery) {
            searchSite(normalized).takeIf { it.isNotEmpty() }?.let { return rankByTokenOverlap(it, normalized) }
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
        val doc = app.get(
            "$mainUrl/searchResult?keyword=$encoded",
            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")
        ).document
        val nuxtRaw = doc.selectFirst("script#__NUXT_DATA__")?.data()?.takeIf { it.isNotBlank() }
            ?: return emptyList()
        val arr = runCatching { JSONArray(nuxtRaw) }.getOrNull() ?: return emptyList()
        val root = resolveNuxt(arr, 0, 0) as? JSONObject ?: return emptyList()
        val dataObj = root.optJSONObject("data") ?: return emptyList()

        for (key in dataObj.keys()) {
            val block = dataObj.optJSONObject(key)?.optJSONObject("data") ?: continue
            val items = block.optJSONArray("items") ?: continue
            return (0 until items.length()).mapNotNull { idx ->
                items.optJSONObject(idx)?.toSearchResponse()
            }
        }
        return emptyList()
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
        val subjectId = Regex("""[?&]id=(\d+)""").find(url)?.groupValues?.get(1) ?: return null
        val text = app.get(
            "$mainUrl/wefeed-h5api-bff/detail?subjectId=$subjectId",
            headers = apiHeaders(url)
        ).text
        val dataObj = JSONObject(text).optJSONObject("data") ?: return null
        val subject = dataObj.optJSONObject("subject") ?: return null

        val title = subject.optString("title").trim().ifEmpty { return null }
        val detailPath = subject.optString("detailPath").trim()
        val subjectType = subject.optInt("subjectType", 1)
        val plot = subject.optString("description").trim().ifEmpty { null }
        val poster = subject.optJSONObject("cover")?.optString("url")?.trim()?.ifEmpty { null }
        val year = subject.optString("releaseDate").take(4).toIntOrNull()
        val genres = subject.optString("genre")
            .split(",")
            .mapNotNull { it.trim().takeIf { g -> g.isNotEmpty() } }
        val rating = subject.optString("imdbRatingValue").trim().ifEmpty { null }

        val stars = dataObj.optJSONArray("stars")
        val actors = mutableListOf<ActorData>()
        if (stars != null) {
            for (i in 0 until stars.length()) {
                val star = stars.optJSONObject(i) ?: continue
                val actorName = star.optString("name").trim().ifEmpty { continue }
                val avatar = star.optString("avatarUrl").trim().ifEmpty { null }
                actors.add(ActorData(Actor(actorName, avatar)))
            }
        }

        val recommendations = withTimeoutOrNull(4_000L) {
            runCatching {
                val recText = app.get(
                    "$mainUrl/wefeed-h5api-bff/subject/detail-rec?subjectId=$subjectId&page=0&perPage=12",
                    headers = apiHeaders(url)
                ).text
                val recItems = JSONObject(recText).optJSONObject("data")?.optJSONArray("items")
                    ?: return@runCatching emptyList()
                (0 until recItems.length()).mapNotNull { idx ->
                    recItems.optJSONObject(idx)?.toSearchResponse()
                }.distinctBy { it.url }.filter { it.url != url }
            }.getOrElse { e ->
                Log.d("MovieBox", "detail-rec failed for subjectId=$subjectId: ${e.message}")
                emptyList()
            }
        } ?: emptyList()

        val isTv = subjectType == 2 || subjectType == 7
        return if (isTv) {
            val seasons = dataObj.optJSONObject("resource")?.optJSONArray("seasons") ?: JSONArray()
            val episodes = mutableListOf<Episode>()
            for (i in 0 until seasons.length()) {
                val seasonObj = seasons.optJSONObject(i) ?: continue
                val se = seasonObj.optInt("se", 1)
                val maxEp = seasonObj.optInt("maxEp", 1).coerceAtLeast(1)
                for (ep in 1..maxEp) {
                    val epPayload = JSONObject().apply {
                        put("subjectId", subjectId)
                        put("detailPath", detailPath)
                        put("se", se)
                        put("ep", ep)
                    }.toString()
                    episodes.add(
                        newEpisode(epPayload) {
                            this.season = se
                            this.episode = ep
                            this.name = "Episode $ep"
                        }
                    )
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = Score.from10(rating)
                this.actors = actors
                this.recommendations = recommendations
            }
        } else {
            val moviePayload = JSONObject().apply {
                put("subjectId", subjectId)
                put("detailPath", detailPath)
                put("se", 0)
                put("ep", 0)
            }.toString()
            newMovieLoadResponse(title, url, TvType.Movie, moviePayload) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = Score.from10(rating)
                this.actors = actors
                this.recommendations = recommendations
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
        val subjectId = payload.optString("subjectId").takeIf { it.isNotBlank() } ?: return false
        val detailPath = payload.optString("detailPath").takeIf { it.isNotBlank() } ?: return false
        val se = payload.optInt("se", 0)
        val ep = payload.optInt("ep", 0)

        val headers = apiHeaders("$mainUrl/movies/$detailPath")

        val results = coroutineScope {
            val playTask = async {
                withTimeoutOrNull(8_000L) {
                    runCatching {
                        var emitted = false
                        val playText = app.get(
                            "$mainUrl/wefeed-h5api-bff/subject/play?subjectId=$subjectId&se=$se&ep=$ep&detailPath=$detailPath",
                            headers = headers
                        ).text
                        val playData = JSONObject(playText).optJSONObject("data")
                        val streams = playData?.optJSONArray("streams")
                        val dashArr = playData?.optJSONArray("dash")
                        val hlsArr = playData?.optJSONArray("hls")
                        Log.d(
                            "MovieBox",
                            "play subjectId=$subjectId se=$se ep=$ep -> streams=${streams?.length() ?: 0}, dash=${dashArr?.length() ?: 0}, hls=${hlsArr?.length() ?: 0}"
                        )
                        val seenUrls = HashSet<String>()

                        suspend fun emitArray(arr: JSONArray?, defaultType: ExtractorLinkType, defaultFmt: String) {
                            if (arr == null) return
                            for (i in 0 until arr.length()) {
                                val s = arr.optJSONObject(i) ?: continue
                                val streamUrl = s.optString("url").trim().ifEmpty { continue }
                                if (!seenUrls.add(streamUrl)) continue
                                val res = s.optString("resolutions").trim()
                                val fmt = s.optString("format").trim().ifEmpty { defaultFmt }
                                val codec = s.optString("codecName").trim().uppercase()
                                val quality = getQualityFromName(if (res.isNotEmpty()) "${res}p" else "")
                                val linkType = when {
                                    fmt.equals("DASH", true) || streamUrl.substringBefore("?").endsWith(".mpd", true) -> ExtractorLinkType.DASH
                                    fmt.equals("HLS", true) || streamUrl.substringBefore("?").endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
                                    else -> defaultType
                                }
                                val tagParts = listOfNotNull(
                                    fmt.takeIf { it.isNotEmpty() },
                                    codec.takeIf { it.isNotEmpty() }
                                ).joinToString("/")
                                val label = buildString {
                                    append(name)
                                    if (res.isNotEmpty()) append(" ${res}p")
                                    if (tagParts.isNotEmpty()) append(" [$tagParts]")
                                }
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = label,
                                        url = streamUrl,
                                        type = linkType
                                    ) {
                                        this.referer = "$mainUrl/"
                                        this.quality = quality
                                    }
                                )
                                emitted = true
                            }
                        }

                        emitArray(streams, ExtractorLinkType.VIDEO, "MP4")
                        emitArray(dashArr, ExtractorLinkType.DASH, "DASH")
                        emitArray(hlsArr, ExtractorLinkType.M3U8, "HLS")
                        emitted
                    }.getOrDefault(false)
                } ?: false
            }

            val subTask = async {
                withTimeoutOrNull(8_000L) {
                    runCatching {
                        val dlText = app.get(
                            "$mainUrl/wefeed-h5api-bff/subject/download?subjectId=$subjectId&se=$se&ep=$ep&detailPath=$detailPath",
                            headers = headers
                        ).text
                        val captions = JSONObject(dlText).optJSONObject("data")?.optJSONArray("captions")
                        if (captions != null) {
                            for (i in 0 until captions.length()) {
                                val cap = captions.optJSONObject(i) ?: continue
                                val subUrl = cap.optString("url").trim().ifEmpty { continue }
                                val lanName = cap.optString("lanName").trim()
                                    .ifEmpty { cap.optString("lan").trim().ifEmpty { "Subtitle" } }
                                subtitleCallback.invoke(newSubtitleFile(lanName, subUrl))
                            }
                        }
                    }
                }
                false
            }

            listOf(playTask, subTask).awaitAll()
        }

        return results.any { it }
    }

    private fun JSONObject.toSearchResponse(requirePoster: Boolean = false): SearchResponse? {
        val nestedSubject = optJSONObject("subject")
        val subjectId = optString("subjectId").trim()
            .ifEmpty { nestedSubject?.optString("subjectId")?.trim().orEmpty() }
            .ifEmpty { return null }
        val title = optString("title").trim()
            .ifEmpty { nestedSubject?.optString("title")?.trim().orEmpty() }
            .ifEmpty { return null }
        val subjectType = optInt("subjectType", nestedSubject?.optInt("subjectType", 1) ?: 1)
        if (subjectType != 1 && subjectType != 2 && subjectType != 7) return null

        val poster = optJSONObject("cover")?.optString("url")?.trim()?.ifEmpty { null }
            ?: optJSONObject("image")?.optString("url")?.trim()?.ifEmpty { null }
            ?: nestedSubject?.optJSONObject("cover")?.optString("url")?.trim()?.ifEmpty { null }
        if (requirePoster && poster.isNullOrBlank()) return null

        val detailPath = optString("detailPath").trim()
            .ifEmpty { nestedSubject?.optString("detailPath")?.trim().orEmpty() }
            .ifEmpty { "item" }
        val rating = optString("imdbRatingValue").trim()
            .ifEmpty { nestedSubject?.optString("imdbRatingValue")?.trim().orEmpty() }
            .ifEmpty { null }
        val url = "$mainUrl/detail/$detailPath?id=$subjectId"
        val isTv = subjectType == 2 || subjectType == 7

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

    private fun resolveNuxt(arr: JSONArray, idx: Int, depth: Int): Any? {
        if (depth > 14 || idx < 0 || idx >= arr.length()) return null
        val value = arr.opt(idx)
        return when (value) {
            is JSONArray -> {
                val first = value.opt(0)
                if (value.length() >= 2 && first is String &&
                    (first == "Reactive" || first == "ShallowReactive" || first == "Ref" || first == "ShallowRef")
                ) {
                    val targetIdx = value.optInt(1, -1)
                    if (targetIdx >= 0) resolveNuxt(arr, targetIdx, depth + 1) else value
                } else {
                    val out = JSONArray()
                    for (i in 0 until value.length()) {
                        val el = value.opt(i)
                        if (el is Int) out.put(resolveNuxt(arr, el, depth + 1)) else out.put(el)
                    }
                    out
                }
            }
            is JSONObject -> {
                val out = JSONObject()
                for (key in value.keys()) {
                    val el = value.opt(key)
                    if (el is Int) out.put(key, resolveNuxt(arr, el, depth + 1)) else out.put(key, el)
                }
                out
            }
            else -> value
        }
    }

    private fun extractOperatingListFromNuxt(root: JSONObject): JSONArray? {
        val dataObj = root.optJSONObject("data")
        if (dataObj != null) {
            for (key in dataObj.keys()) {
                val ops = dataObj.optJSONObject(key)?.optJSONObject("data")?.optJSONArray("operatingList")
                if (ops != null && ops.length() > 0) return ops
            }
        }
        return root.optJSONObject("state")?.optJSONObject("\$sresData")?.optJSONArray("operatingList")
    }
}
