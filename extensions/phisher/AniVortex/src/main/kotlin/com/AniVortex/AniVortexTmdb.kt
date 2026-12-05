/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

object AniVortexTmdb {

    private const val TMDB_API = "https://api.themoviedb.org/3"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p"

    private fun tmdbKey(): String = BuildConfig.TMDB_KEY.trim()

    private fun cleanSearchTitle(title: String): String =
        title
            .replace(Regex("\\((?:19|20)\\d{2}\\)"), "")
            .replace(Regex("(?i)\\b(?:season|s)\\s*\\d+.*"), "")
            .replace(Regex("(?i)\\b(?:hindi|english|tamil|telugu|dub|dubbed|sub|subbed|multi|dual\\s*audio)\\b.*"), "")
            .replace(Regex("\\[.*?]|\\(.*?\\)|\\{.*?\\}"), "")
            .trim()

    suspend fun fetchMetadata(
        title: String,
        originalTitle: String? = null,
        year: Int? = null,
        isMovie: Boolean = false,
        explicitTmdbId: Int? = null,
        explicitImdbId: String? = null
    ): TmdbMetadata? {
        if (tmdbKey().isBlank()) return null
        val type = if (isMovie) "movie" else "tv"

        val tmdbId = explicitTmdbId
            ?: explicitImdbId?.takeIf { it.isNotBlank() }?.let { findTmdbIdByImdb(it, isMovie) }
            ?: searchTmdbId(cleanSearchTitle(title), year, type)
            ?: originalTitle?.takeIf { it.isNotBlank() }?.let { searchTmdbId(cleanSearchTitle(it), year, type) }
            ?: return null

        return fetchDetails(tmdbId, type)
    }

    private suspend fun searchTmdbId(query: String, year: Int?, type: String): Int? {
        if (query.isBlank()) return null
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val yearParam = if (year != null) {
                if (type == "movie") "&year=$year" else "&first_air_date_year=$year"
            } else ""
            val url = "$TMDB_API/search/$type?api_key=${tmdbKey()}&query=$encoded$yearParam"
            val obj = JSONObject(app.get(url).text)
            val results = obj.optJSONArray("results") ?: return null
            if (results.length() == 0) return null
            results.getJSONObject(0).optInt("id").takeIf { it > 0 }
        }.getOrNull()
    }

    private suspend fun findTmdbIdByImdb(imdbId: String, isMovie: Boolean): Int? {
        return runCatching {
            val url = "$TMDB_API/find/$imdbId?api_key=${tmdbKey()}&external_source=imdb_id"
            val obj = JSONObject(app.get(url).text)
            val key = if (isMovie) "movie_results" else "tv_results"
            val arr = obj.optJSONArray(key) ?: return null
            if (arr.length() == 0) return null
            arr.getJSONObject(0).optInt("id").takeIf { it > 0 }
        }.getOrNull()
    }

    private suspend fun fetchDetails(tmdbId: Int, type: String): TmdbMetadata? {
        return runCatching {
            val url = "$TMDB_API/$type/$tmdbId?api_key=${tmdbKey()}&append_to_response=credits,images,videos"
            val obj = JSONObject(app.get(url).text)

            val posterPath = obj.optString("poster_path").takeIf { it.isNotBlank() && it != "null" }
            val backdropPath = obj.optString("backdrop_path").takeIf { it.isNotBlank() && it != "null" }

            val genres = buildList {
                val arr = obj.optJSONArray("genres")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }

            val actors = buildList {
                val castArr = obj.optJSONObject("credits")?.optJSONArray("cast")
                if (castArr != null) {
                    for (i in 0 until minOf(castArr.length(), 15)) {
                        val c = castArr.optJSONObject(i) ?: continue
                        val actorName = c.optString("name").takeIf { it.isNotBlank() } ?: continue
                        val role = c.optString("character").takeIf { it.isNotBlank() }
                        val profile = c.optString("profile_path")
                            .takeIf { it.isNotBlank() && it != "null" }
                            ?.let { "$TMDB_IMG/w500$it" }
                        add(Actor(actorName, profile) to role)
                    }
                }
            }

            val trailerUrl = run {
                val vids = obj.optJSONObject("videos")?.optJSONArray("results")
                var found: String? = null
                if (vids != null) {
                    for (i in 0 until vids.length()) {
                        val v = vids.optJSONObject(i) ?: continue
                        if (v.optString("site").equals("YouTube", ignoreCase = true) &&
                            v.optString("type").equals("Trailer", ignoreCase = true)
                        ) {
                            val key = v.optString("key").takeIf { it.isNotBlank() }
                            if (key != null) {
                                found = "https://www.youtube.com/watch?v=$key"
                                break
                            }
                        }
                    }
                }
                found
            }

            TmdbMetadata(
                tmdbId = tmdbId,
                imdbId = obj.optString("imdb_id").takeIf { it.isNotBlank() && it != "null" },
                overview = obj.optString("overview").takeIf { it.isNotBlank() && it != "null" },
                posterUrl = posterPath?.let { "$TMDB_IMG/w500$it" },
                backdropUrl = backdropPath?.let { "$TMDB_IMG/original$it" },
                logoUrl = extractLogoUrl(obj.optJSONObject("images")),
                rating = obj.optDouble("vote_average").takeIf { !it.isNaN() && it > 0.0 },
                genres = genres,
                trailerUrl = trailerUrl,
                actors = actors
            )
        }.getOrNull()
    }

    private fun extractLogoUrl(imagesObj: JSONObject?): String? {
        val logos = imagesObj?.optJSONArray("logos") ?: return null
        if (logos.length() == 0) return null
        var bestPath: String? = null
        for (i in 0 until logos.length()) {
            val item = logos.optJSONObject(i) ?: continue
            val path = item.optString("file_path").takeIf { it.isNotBlank() } ?: continue
            val lang = item.optString("iso_639_1").lowercase(Locale.ROOT)
            if (lang == "en") {
                bestPath = path
                break
            }
            if (bestPath == null) bestPath = path
        }
        return bestPath?.let { "$TMDB_IMG/w500$it" }
    }
}
