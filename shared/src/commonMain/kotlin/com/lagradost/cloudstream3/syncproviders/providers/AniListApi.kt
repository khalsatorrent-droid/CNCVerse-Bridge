package com.lagradost.cloudstream3.syncproviders.providers

import com.lagradost.cloudstream3.syncproviders.SyncAPI

/**
 * The parts of AniList's answers that extensions (Anichi, StreamPlay, TorraStream...) use as types of their own data classes.
 * Without one of them their whole answer could not be read ("NoClassDefFoundError"), so such an extension found nothing.
 */
open class AniListApi : SyncAPI() {
    data class CoverImage(
        val large: String? = null,
        val medium: String? = null,
        val extraLarge: String? = null,
        val color: String? = null,
    )
    data class Title(val english: String? = null, val romaji: String? = null)
    data class MediaTitle(val romaji: String? = null, val english: String? = null, val native: String? = null, val userPreferred: String? = null)
    data class MediaCoverImage(val extraLarge: String? = null, val large: String? = null, val medium: String? = null, val color: String? = null)
    data class LikePageInfo(val total: Int? = null, val currentPage: Int? = null, val lastPage: Int? = null, val perPage: Int? = null, val hasNextPage: Boolean? = null)
    data class SeasonNextAiringEpisode(val episode: Int? = null, val timeUntilAiring: Int? = null)
    data class RecommendedMedia(val id: Int? = null, val title: MediaTitle? = null, val coverImage: MediaCoverImage? = null)
    data class Recommendation(val mediaRecommendation: RecommendedMedia? = null)
    data class RecommendationEdge(val node: Recommendation = Recommendation())
    data class RecommendationConnection(val edges: List<RecommendationEdge> = emptyList(), val nodes: List<Recommendation> = emptyList())
    data class MediaTrailer(val id: String? = null, val site: String? = null, val thumbnail: String? = null)
}
open class MalApi : SyncAPI()
open class KitsuApi : SyncAPI()
