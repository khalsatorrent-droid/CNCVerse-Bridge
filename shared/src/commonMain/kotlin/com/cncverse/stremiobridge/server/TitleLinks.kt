package com.cncverse.stremiobridge.server

import java.util.concurrent.ConcurrentHashMap

/**
 * Which title (and episode) each link of an answer belongs to, and the other links of that title.
 *
 * The media server uses it for three things a player cannot do by itself:
 *  - failover: a host that refuses or keeps dropping the file mid-video is replaced by another link of the same title that
 *    carries the very same file (same size, same bytes), from the byte reached;
 *  - a fresh link: when none of the other links is the same file (a link that ran out during a long pause), the extension that
 *    gave it is asked again and its new link is checked the same way;
 *  - the next episode: near the end of an episode, the next one is searched and its best link opened ahead of time.
 */
internal object TitleLinks {
    /** Where a link came from: the request's type and id, the extension that found it, and the profile it was asked under. */
    class Ref(val type: String, val id: String, val provider: String?, val ctx: kotlin.coroutines.CoroutineContext, val label: String? = null)

    /** A link an extension gave when it was asked again. [label]: see [labelOf]. */
    class Fresh(val src: MediaSource, val label: String?)

    /** What tells an extension's links of one title apart ("Pahenime 1080p · Hardsub|1080"): the same link asked for again has the same label. */
    fun labelOf(s: com.cncverse.stremiobridge.model.StremioStream): String? =
        s.info?.let { i -> (i.linkName?.trim().orEmpty() + "|" + (i.quality ?: "")).takeIf { it.length > 1 } }

    /** One link of a title: its media-server id when it goes through the media server, and the address the file is fetched from. */
    class Link(val mediaId: String?, val src: MediaSource, val provider: String?)

    private val refs = ConcurrentHashMap<String, Ref>()
    private val groups = ConcurrentHashMap<String, List<Link>>()
    private val groupOrder = java.util.concurrent.ConcurrentLinkedDeque<String>()

    private val MEDIA_ID = Regex("/media/([0-9a-f]{20})/file/")
    /** Every link served from here: files and streams in pieces (HLS), through the media server or the relay. */
    private val SERVED_ID = Regex("/(?:media|relay)/([0-9a-f]{20})/(?:file|f|pl|s|seg)/")

    /** Set by the server: the extension [provider] searched again for [type]/[id], bypassing every saved result. */
    @Volatile var freshLinks: (suspend (Ref) -> List<Fresh>)? = null

    /** Set by the server: the episode after [type]/[id] is searched and its best link opened ahead of time. */
    @Volatile var prepareNext: ((Ref) -> Unit)? = null

    /** Records the links of one prepared answer (best first). */
    fun note(type: String, id: String, streams: List<com.cncverse.stremiobridge.model.StremioStream>, ctx: kotlin.coroutines.CoroutineContext) {
        val key = "$type:$id"
        val links = ArrayList<Link>()
        // The "force refresh" button is an entry of the list too, but no video: a failover that tried it as "another link" removed the
        // title's saved results and started a complete new search in the middle of the video.
        val button = "/refresh/" + java.net.URLEncoder.encode(type, "UTF-8") + "/" + java.net.URLEncoder.encode(id, "UTF-8")
        for (s in streams) {
            val u = s.url ?: continue
            if (u.endsWith(button)) continue
            val provider = s.info?.providerName ?: s.info?.addonName
            SERVED_ID.find(u)?.groupValues?.get(1)?.let { sid ->
                if (refs.size > 20_000) refs.clear()
                refs[sid] = Ref(type, id, provider, ctx, labelOf(s))
            }
            val mid = MEDIA_ID.find(u)?.groupValues?.get(1)
            val src = when {
                mid != null -> MediaServer.sourceFor(mid)
                // a plain link straight to the host (not the bridge's own routes, not a playlist)
                (u.startsWith("http://") || u.startsWith("https://")) && !MediaServer.OWN_PATH.containsMatchIn(u) &&
                    !u.substringBefore('?').endsWith(".m3u8", true) -> MediaSource(u, s.behaviorHints?.proxyHeaders?.request.orEmpty())
                else -> null
            } ?: continue
            links += Link(mid, src, provider)
        }
        if (links.isEmpty()) return
        groups[key] = links
        groupOrder.remove(key); groupOrder.addLast(key)
        while (groupOrder.size > 40) groupOrder.pollFirst()?.let { groups.remove(it) }
    }

    fun refOf(mediaId: String): Ref? = refs[mediaId]

    /** The other links of the title [ref] belongs to, best first, without the address [except] (the failing one). */
    fun siblings(ref: Ref, except: String): List<Link> =
        groups["${ref.type}:${ref.id}"].orEmpty().filter { it.src.url != except }.distinctBy { it.src.url }

    /**
     * The id of the episode after [id] ("tt0944947:1:10" -> "tt0944947:2:1" when season 1 has 10 episodes, per [seasonCounts];
     * "kitsu:1:5" -> "kitsu:1:6"), or null when there is none (the last episode, or not an episode).
     */
    fun nextEpisodeId(id: String, seasonCounts: Map<Int, Int>?): String? {
        val ext = ExternalIds.parse(id) ?: return null
        val ep = ext.episode ?: return null
        val season = ext.season
        val parts = id.split(":")
        if (season == null) return parts.dropLast(1).joinToString(":") + ":" + (ep + 1)
        val head = parts.dropLast(2).joinToString(":")
        val inSeason = seasonCounts?.get(season)
        return when {
            inSeason == null || ep < inSeason -> "$head:$season:${ep + 1}"
            seasonCounts[season + 1] != null -> "$head:${season + 1}:1"
            else -> null
        }
    }
}
