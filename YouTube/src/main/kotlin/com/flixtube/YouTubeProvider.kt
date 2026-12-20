package com.flixtube

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * YouTube provider for CloudStream.
 *
 * The whole provider speaks to the InnerTube API that the YouTube apps themselves use:
 * search lists videos, the player endpoint resolves a video id into stream URLs and the
 * watch-next endpoint supplies the upload date plus related titles. The home page is a
 * set of curated video searches (live now, trailers, full movies, music and so on)
 * because the signed-out home feed returns no items to anonymous API clients.
 *
 * Streams come in two flavours and both are offered:
 *  - progressive MP4 URLs issued for a device client (small but direct)
 *  - an adaptive HLS manifest issued for the iOS client (every quality up to 4K)
 *
 * The player response collected while opening a video is cached for a few minutes, so
 * pressing play reuses it instead of firing the same burst of requests again.
 *
 * Subtitles are the caption tracks of the player response converted to WebVTT on the fly.
 */
class YouTubeProvider : MainAPI() {

    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie)

    companion object {
        /** InnerTube search filter: single videos, no channels or playlists. */
        private const val FILTER_VIDEOS = "EgIQAQ=="

        /** InnerTube search filter: live streams currently on air. */
        private const val FILTER_LIVE = "EgJAAQ=="

        fun watchUrl(videoId: String) = "https://www.youtube.com/watch?v=$videoId"

        /** Direct thumbnail that always resolves, whatever the feed omitted. */
        fun fallbackPoster(videoId: String) = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        /**
         * Extracts an 11 character video id from any YouTube URL shape:
         * watch?v=, youtu.be/, shorts/, embed/, live/ or a bare id.
         */
        fun videoIdOf(url: String): String? {
            val trimmed = url.trim()
            // A raw id is exactly eleven url-safe characters
            if (Regex("""^[A-Za-z0-9_-]{11}$""").matches(trimmed)) return trimmed
            val query = trimmed.substringAfter('?', "").substringBefore('#')
            for (part in query.split('&')) {
                if (part.startsWith("v=")) {
                    val id = part.substring(2).substringBefore('&')
                    if (Regex("""^[A-Za-z0-9_-]{11}$""").matches(id)) return id
                }
            }
            val patterns = listOf(
                Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""),
                Regex("""youtube\.com/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{11})"""),
            )
            for (p in patterns) {
                val m = p.find(trimmed) ?: continue
                return m.groupValues[1]
            }
            return null
        }
    }

    // ===================== home page =====================

    /** One home page row: a curated search with an optional filter. */
    private class Row(val title: String, val query: String, val params: String?)

    private val rows = listOf(
        Row("Live Now", "", FILTER_LIVE),
        Row("Trending Trailers", "official trailer", FILTER_VIDEOS),
        Row("Full Movies", "full movie", FILTER_VIDEOS),
        Row("Hindi Movies", "full movie hindi", FILTER_VIDEOS),
        Row("Trending Music", "official music video", FILTER_VIDEOS),
        Row("Movie Clips", "best movie scene", FILTER_VIDEOS),
        Row("Anime Episodes", "anime full episode", FILTER_VIDEOS),
        Row("Web Series", "web series full episode", FILTER_VIDEOS),
    )

    private fun rowKey(row: Row): String = "${row.title}|${row.query}|${row.params ?: ""}"

    /**
     * mainPageOf takes pairs of (data, name): the first element is handed back as
     * request.data, the second is the row title shown in the app.
     */
    override val mainPage = mainPageOf(*rows.map { rowKey(it) to it.title }.toTypedArray())

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        // data = "title|query|params"
        val parts = request.data.split('|')
        val query = parts.getOrNull(1).orEmpty()
        val params = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
        return try {
            val root = InnerTubeClient.search(query, params)
            val items = YouTubeParsing.searchResults(root).mapNotNull { it.toSearchResponse() }
            newHomePageResponse(HomePageList(request.name, items), false)
        } catch (e: Exception) {
            newHomePageResponse(emptyList())
        }
    }

    // ===================== search =====================

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    /** Paginated search: every page is fetched from the continuation token of the last one. */
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        return try {
            val root = if (page == 1) {
                val first = InnerTubeClient.search(query, FILTER_VIDEOS)
                rememberContinuation(query, 1, first)
                first
            } else {
                val token = SearchContinuations.take(query, page) ?: return newSearchResponseList(emptyList(), false)
                val next = InnerTubeClient.searchContinuation(token)
                rememberContinuation(query, page, next)
                next
            }
            val items = YouTubeParsing.searchResults(root).mapNotNull { it.toSearchResponse() }
            val hasNext = items.isNotEmpty() && SearchContinuations.take(query, page + 1) != null
            newSearchResponseList(items, hasNext)
        } catch (e: Exception) {
            newSearchResponseList(emptyList(), false)
        }
    }

    /** Stores the continuation token found in a search response, if any. */
    private fun rememberContinuation(query: String, page: Int, root: JsonNode?) {
        val token = YouTubeParsing.searchContinuationToken(root)
        if (token == null) {
            SearchContinuations.clear(query)
        } else {
            SearchContinuations.put(query, page, token)
        }
    }

    /**
     * Continuation tokens are single use and chain page to page, so the token handed
     * out for page N is exactly the one returned by the page N-1 request.
     */
    private object SearchContinuations {
        private val tokens = HashMap<String, Pair<Int, String>>() // query -> (page it was read on, token)

        fun take(query: String, page: Int): String? = synchronized(this) {
            val v = tokens[query] ?: return null
            if (v.first == page - 1) v.second else null
        }

        fun put(query: String, page: Int, token: String) = synchronized(this) {
            tokens[query] = page to token
        }

        fun clear(query: String) = synchronized(this) {
            tokens.remove(query)
        }
    }

    private fun VideoItem.toSearchResponse(): SearchResponse? {
        return newMovieSearchResponse(
            name = title,
            url = watchUrl(videoId),
            type = TvType.Movie,
        ) {
            this.posterUrl = thumbnail ?: fallbackPoster(videoId)
            this.year = yearFromPublished(publishedLabel)
        }
    }

    /** "17 years ago" becomes an approximate release year; anything else is skipped. */
    private fun yearFromPublished(label: String?): Int? {
        val m = Regex("""(\d+)\s+year""").find(label.orEmpty()) ?: return null
        val ago = m.groupValues[1].toIntOrNull() ?: return null
        val now = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        return (now - ago).takeIf { it in 1900..now }
    }

    // ===================== details =====================

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val videoId = videoIdOf(url) ?: return null
            // The response is cached by the client, loadLinks() will reuse it for playback.
            val playerResponse = InnerTubeClient.playablePlayer(videoId)?.playerResponse ?: return null
            val details = playerResponse.path("videoDetails")
            val title = YouTubeParsing.text(details, "title") ?: return null

            val poster = YouTubeParsing.largestThumbnail(details, "thumbnail")
                ?: fallbackPoster(videoId)
            val lengthSeconds = YouTubeParsing.text(details, "lengthSeconds")?.toLongOrNull()

            // One watch-next call provides both the upload date and the related shelf.
            val nextRoot = InnerTubeClient.next(videoId)

            newMovieLoadResponse(
                name = title,
                url = watchUrl(videoId),
                type = TvType.Movie,
                dataUrl = videoId,
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = YouTubeParsing.text(details, "shortDescription")
                this.duration = lengthSeconds?.let { (it / 60).toInt() }
                this.year = YouTubeParsing.publishYear(nextRoot, currentYear())
                this.recommendations = relatedOf(videoId, nextRoot)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun currentYear(): Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

    /** Related videos from the watch-next feed, as CloudStream search responses. */
    private fun relatedOf(videoId: String, nextRoot: JsonNode?): List<SearchResponse> {
        return try {
            YouTubeParsing.relatedVideos(nextRoot)
                .filter { it.videoId != videoId }
                .mapNotNull { it.toSearchResponse() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ===================== links =====================

    /** Progressive qualities by itag, for the rare format without a quality label. */
    private val itagQuality = mapOf(18 to 360, 22 to 720)

    private fun formatQuality(format: JsonNode): Int {
        val label = YouTubeParsing.text(format, "qualityLabel")
        if (label != null) {
            val m = Regex("""(\d{3,4})p""").find(label)
            if (m != null) return m.groupValues[1].toInt()
        }
        val itag = format.path("itag").asInt(0)
        itagQuality[itag]?.let { return it }
        return 360
    }

    /**
     * Highest resolution advertised by the HLS master playlist, so the manifest link
     * shows a sensible quality badge in the player.
     */
    private suspend fun hlsQuality(manifestUrl: String, client: InnerTubeClient.Client): Int {
        return try {
            val body = app.get(manifestUrl, headers = InnerTubeClient.linkHeaders(client)).text
            val heights = Regex("""RESOLUTION=\d+x(\d+)""").findAll(body)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .toList()
            heights.maxOrNull() ?: 1080
        } catch (e: Exception) {
            1080
        }
    }

    /** Accumulator shared by every client loop of one loadLinks call. */
    private class Streams {
        val seen = HashSet<String>()
        var subsDone = false
        var any = false
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            // data = the bare video id from load()
            val videoId = videoIdOf(data) ?: return false
            val acc = Streams()

            // The response cached while opening the video is used first, so pressing
            // play does not hit the player endpoint again with the same identity.
            val cached = InnerTubeClient.playablePlayer(videoId)
            if (cached != null) {
                emitStreams(cached.playerResponse, cached.client, acc, subtitleCallback, callback)
                // The remaining identities are asked for their extra streams (the iOS
                // HLS manifest in particular covers every quality up to 4K).
                for (client in InnerTubeClient.remainingClients(cached.client)) {
                    val playerResponse = InnerTubeClient.player(videoId, client) ?: continue
                    if (YouTubeParsing.playabilityStatus(playerResponse) != "OK") continue
                    emitStreams(playerResponse, client, acc, subtitleCallback, callback)
                }
            }
            acc.any
        } catch (e: Exception) {
            false
        }
    }

    /** Emits every stream one player response carries: captions, muxed files and HLS. */
    private suspend fun emitStreams(
        playerResponse: JsonNode,
        client: InnerTubeClient.Client,
        acc: Streams,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val streaming = playerResponse.path("streamingData")
        if (streaming.isMissingNode || streaming.isNull) return

        // Caption tracks are identical on every client; convert once to WebVTT.
        if (!acc.subsDone) {
            val tracks = YouTubeParsing.captionTracks(playerResponse)
            for (track in tracks) {
                val label = if (track.autoGenerated) "${track.name} (auto)" else track.name
                subtitleCallback.invoke(newSubtitleFile(lang = label, url = track.vttUrl()))
            }
            if (tracks.isNotEmpty()) acc.subsDone = true
        }

        // Progressive streams: audio and video muxed in one file.
        val formats = streaming.path("formats")
        if (formats.isArray) {
            for (format in formats) {
                val url = YouTubeParsing.text(format, "url") ?: continue
                val mime = YouTubeParsing.text(format, "mimeType") ?: continue
                if (!mime.contains("video/")) continue
                val quality = formatQuality(format)
                if (!acc.seen.add("muxed|$quality")) continue
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = url,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.headers = InnerTubeClient.linkHeaders(client)
                        this.quality = quality
                    }
                )
                acc.any = true
            }
        }

        // Adaptive HLS manifest: all qualities in one link, player picks the band.
        val hls = YouTubeParsing.text(streaming, "hlsManifestUrl")
        if (hls != null && acc.seen.add("hls|$hls")) {
            val quality = hlsQuality(hls, client)
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name Auto",
                    url = hls,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.headers = InnerTubeClient.linkHeaders(client)
                    this.quality = quality
                }
            )
            acc.any = true
        }
    }
}
