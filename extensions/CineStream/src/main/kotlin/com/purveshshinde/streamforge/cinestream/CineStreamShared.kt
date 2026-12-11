package com.purveshshinde.streamforge.cinestream

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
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
import org.json.JSONObject
import java.net.URLEncoder

internal object CineStreamShared {
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val TMDB_API = "https://api.tmdb.org/3"
    const val TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"
    const val TMDB_IMG = "https://image.tmdb.org/t/p"
    const val STREAM_API = "https://tmdb-embed-api.stayawayx.workers.dev"
    const val PRIMESRC_API = "https://primesrc.me"
    val EXCLUDED_GENRE_IDS = setOf(99, 10764, 10767, 10763, 10766, 10768)

    fun tmdbUrl(path: String, extra: String = ""): String {
        val sep = if (path.contains("?")) "&" else "?"
        val extraPart = if (extra.isNotEmpty()) "&$extra" else ""
        return "$TMDB_API/$path${sep}api_key=$TMDB_KEY$extraPart"
    }

    suspend fun fetchImdbCanonicalTitle(query: String): String? {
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

    suspend fun resolveTmdbIdFromImdb(imdbId: String, isSeries: Boolean): Int? {
        return withTimeoutOrNull(6_000L) {
            runCatching {
                val text = app.get(
                    tmdbUrl("find/$imdbId", "external_source=imdb_id"),
                    headers = mapOf("User-Agent" to USER_AGENT)
                ).text
                val obj = JSONObject(text)
                val arr = if (isSeries) obj.optJSONArray("tv_results") else obj.optJSONArray("movie_results")
                arr?.optJSONObject(0)?.optInt("id", 0)?.takeIf { it > 0 }
            }.getOrNull()
        }
    }

    suspend fun resolveTmdbIdByTitle(title: String, year: Int?, isSeries: Boolean): Int? {
        return withTimeoutOrNull(6_000L) {
            runCatching {
                val mediaType = if (isSeries) "tv" else "movie"
                val encoded = URLEncoder.encode(title, "UTF-8")
                val yParam = if (year != null && year > 1900) {
                    if (isSeries) "&first_air_date_year=$year" else "&year=$year"
                } else ""
                val text = app.get(
                    tmdbUrl("search/$mediaType", "query=$encoded$yParam"),
                    headers = mapOf("User-Agent" to USER_AGENT)
                ).text
                JSONObject(text).optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0)?.takeIf { it > 0 }
            }.getOrNull()
        }
    }

    suspend fun invokeMultiSources(
        sourceName: String,
        tmdbId: Int?,
        imdbId: String?,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var resolvedImdb = imdbId?.takeIf { it.startsWith("tt") }
        val results = coroutineScope {
            val jobs = mutableListOf(
                async {
                    if (tmdbId == null || tmdbId <= 0) return@async false
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            val apiUrl = if (isSeries) {
                                "$STREAM_API/api/streams/series/$tmdbId?season=$season&episode=$episode"
                            } else {
                                "$STREAM_API/api/streams/movie/$tmdbId"
                            }
                            val text = app.get(
                                apiUrl,
                                headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://playapi.cyou/")
                            ).text
                            val root = JSONObject(text)
                            if (resolvedImdb == null) {
                                resolvedImdb = root.optString("imdbId").takeIf { it.startsWith("tt") }
                            }
                            val streams = root.optJSONArray("streams") ?: return@runCatching false
                            var ok = false
                            for (i in 0 until streams.length()) {
                                val item = streams.optJSONObject(i) ?: continue
                                val streamUrl = item.optString("url").takeIf { it.startsWith("http") } ?: continue
                                val sName = item.optString("title").ifBlank { item.optString("name", sourceName) }
                                val headersObj = item.optJSONObject("headers")
                                val hdrs = buildMap {
                                    headersObj?.keys()?.forEach { k -> put(k, headersObj.optString(k)) }
                                }
                                val ref = hdrs["Referer"] ?: hdrs["referer"] ?: "https://playapi.cyou/"
                                val linkType = when {
                                    streamUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                                    streamUrl.contains(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                                    else -> ExtractorLinkType.M3U8
                                }
                                val quality = getQualityFromName(sName).takeIf { it > 0 } ?: Qualities.Unknown.value
                                callback.invoke(
                                    newExtractorLink(
                                        source = sourceName,
                                        name = sName,
                                        url = streamUrl,
                                        type = linkType
                                    ) {
                                        this.referer = ref
                                        this.quality = quality
                                        this.headers = hdrs
                                    }
                                )
                                ok = true
                            }
                            ok
                        }.getOrDefault(false)
                    } ?: false
                },
                async {
                    val tt = resolvedImdb ?: return@async false
                    withTimeoutOrNull(8_000L) {
                        runCatching {
                            val psUrl = if (isSeries) {
                                "$PRIMESRC_API/api/v1/s?imdb=$tt&season=$season&episode=$episode&type=tv"
                            } else {
                                "$PRIMESRC_API/api/v1/s?imdb=$tt&type=movie"
                            }
                            val text = app.get(
                                psUrl,
                                headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$PRIMESRC_API/")
                            ).text
                            val servers = JSONObject(text).optJSONArray("servers") ?: return@runCatching false
                            var ok = false
                            for (i in 0 until minOf(servers.length(), 4)) {
                                val srv = servers.optJSONObject(i) ?: continue
                                val key = srv.optString("key").takeIf { it.isNotBlank() } ?: continue
                                val linkJson = app.get(
                                    "$PRIMESRC_API/api/v1/l?key=$key",
                                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$PRIMESRC_API/")
                                ).text
                                val embedUrl = JSONObject(linkJson).optString("link").takeIf { it.startsWith("http") } ?: continue
                                if (loadExtractor(embedUrl, "$PRIMESRC_API/", subtitleCallback, callback)) {
                                    ok = true
                                }
                            }
                            ok
                        }.getOrDefault(false)
                    } ?: false
                },
                async {
                    val tt = resolvedImdb ?: return@async false
                    withTimeoutOrNull(6_000L) {
                        fetchOpenSubtitles(tt, isSeries, season, episode, subtitleCallback)
                    }
                    false
                }
            )
            jobs.awaitAll()
        }
        return results.any { it }
    }

    suspend fun fetchOpenSubtitles(
        imdbId: String,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        runCatching {
            val subUrl = if (isSeries) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val text = app.get(subUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
            val subs = JSONObject(text).optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                val lang = s.optString("lang", "en")
                subtitleCallback.invoke(newSubtitleFile(lang, u))
            }
        }
    }
}
