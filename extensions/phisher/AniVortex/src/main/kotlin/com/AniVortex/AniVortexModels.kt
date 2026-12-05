/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.AniVortex

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.Actor

data class CatalogItem(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("release_year") val releaseYear: Int? = null,
    @JsonProperty("rating") val rating: Double? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("backdrop_url") val backdropUrl: String? = null,
    @JsonProperty("newly_added") val newlyAdded: Boolean? = null
)

data class CatalogSection(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("presentation") val presentation: String? = null,
    @JsonProperty("has_more") val hasMore: Boolean? = null,
    @JsonProperty("items") val items: List<CatalogItem>? = null
)

data class CatalogHomeResponse(
    @JsonProperty("catalog") val catalog: String? = null,
    @JsonProperty("sections") val sections: List<CatalogSection>? = null
)

data class CatalogExploreResponse(
    @JsonProperty("catalog") val catalog: String? = null,
    @JsonProperty("has_more") val hasMore: Boolean? = null,
    @JsonProperty("items") val items: List<CatalogItem>? = null
)

data class OttPageInfo(
    @JsonProperty("has_more") val hasMore: Boolean? = null,
    @JsonProperty("next_cursor") val nextCursor: String? = null
)

data class OttPlatform(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("logo_url") val logoUrl: String? = null
)

data class OttTitlesResponse(
    @JsonProperty("catalog") val catalog: String? = null,
    @JsonProperty("sort") val sort: String? = null,
    @JsonProperty("platform") val platform: OttPlatform? = null,
    @JsonProperty("page") val page: OttPageInfo? = null,
    @JsonProperty("items") val items: List<CatalogItem>? = null
)

data class AniVortexSearchResponse(
    @JsonProperty("query") val query: String? = null,
    @JsonProperty("items") val items: List<CatalogItem>? = null
)

data class CastMember(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("profile_url") val profileUrl: String? = null
)

data class TitleDetail(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("release_year") val releaseYear: Int? = null,
    @JsonProperty("rating") val rating: Double? = null,
    @JsonProperty("votes_label") val votesLabel: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("backdrop_url") val backdropUrl: String? = null,
    @JsonProperty("country") val country: String? = null,
    @JsonProperty("genres") val genres: List<String>? = null,
    @JsonProperty("languages") val languages: List<String>? = null,
    @JsonProperty("is_adult") val isAdult: Boolean? = null,
    @JsonProperty("tmdb_id") val tmdbId: Int? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    @JsonProperty("cast") val cast: List<CastMember>? = null,
    @JsonProperty("recommendations") val recommendations: List<CatalogItem>? = null
)

data class TitleWatchInfo(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("release_year") val releaseYear: Int? = null,
    @JsonProperty("rating") val rating: Double? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("is_adult") val isAdult: Boolean? = null
)

data class SeasonInfo(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null
)

data class TitleWatchResponse(
    @JsonProperty("title") val title: TitleWatchInfo? = null,
    @JsonProperty("seasons") val seasons: List<SeasonInfo>? = null,
    @JsonProperty("recommendations") val recommendations: List<CatalogItem>? = null
)

data class EpisodeInfo(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("season_id") val seasonId: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("thumbnail_url") val thumbnailUrl: String? = null,
    @JsonProperty("duration_seconds") val durationSeconds: Int? = null,
    @JsonProperty("release_date") val releaseDate: String? = null
)

data class SeasonEpisodesResponse(
    @JsonProperty("season_id") val seasonId: Int? = null,
    @JsonProperty("episodes") val episodes: List<EpisodeInfo>? = null
)

data class EpisodeRef(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("season_id") val seasonId: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null
)

data class ServerOption(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("downloads_enabled") val downloadsEnabled: Boolean? = null
)

data class QualityStream(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("fallback_urls") val fallbackUrls: List<String>? = null,
    @JsonProperty("file_size_bytes") val fileSizeBytes: Long? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null
)

data class DownloadOption(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("fallback_urls") val fallbackUrls: List<String>? = null,
    @JsonProperty("file_size_bytes") val fileSizeBytes: Long? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null
)

data class PlaybackStreams(
    @JsonProperty("qualities") val qualities: List<QualityStream>? = null
)

data class PlaybackLanguage(
    @JsonProperty("code") val code: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("playback") val playback: PlaybackStreams? = null,
    @JsonProperty("download_options") val downloadOptions: List<DownloadOption>? = null
)

data class SubtitleInfo(
    @JsonProperty("language") val language: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("url") val url: String? = null
)

data class PlaybackServer(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("languages") val languages: List<PlaybackLanguage>? = null,
    @JsonProperty("subtitles") val subtitles: List<SubtitleInfo>? = null
)

data class PlaybackResponse(
    @JsonProperty("title_id") val titleId: Int? = null,
    @JsonProperty("selected_server_key") val selectedServerKey: String? = null,
    @JsonProperty("episode") val episode: EpisodeRef? = null,
    @JsonProperty("server_options") val serverOptions: List<ServerOption>? = null,
    @JsonProperty("server") val server: PlaybackServer? = null
)

data class EpisodeDataPayload(
    @JsonProperty("title_id") val titleId: Int,
    @JsonProperty("episode_id") val episodeId: Int? = null,
    @JsonProperty("is_movie") val isMovie: Boolean = false
)

data class TmdbMetadata(
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val rating: Double? = null,
    val genres: List<String> = emptyList(),
    val trailerUrl: String? = null,
    val actors: List<Pair<Actor, String?>> = emptyList()
)
