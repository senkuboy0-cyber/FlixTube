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
 * Playback is built from the player response that proved easiest to play end to end:
 *
 *  - an adaptive HLS master manifest (every quality from 144p up to 2160p, audio
 *    muxed in) is offered once as an automatic band and once per fixed quality,
 *    so the picker can pin a resolution: each variant playlist is a real link.
 *    It is the whole playback offer on its own, so once it exists no further
 *    player request is made
 *  - plain progressive MP4 URLs (audio and video in one file) follow as a
 *    lower quality fallback for players that prefer a single direct file,
 *    and as the only offer for the rare video no identity grants a manifest
 *
 * The playback identities are asked one at a time and only as long as something is
 * still missing, so pressing play costs at most a couple of player requests instead
 * of a burst, which keeps the bot checks away.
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

    /**
     * One home page row: either a curated search (query + optional filter) or a
     * channel category (channelId), which lists the videos tab of that channel.
     */
    private class Row(val title: String, val query: String, val params: String?, val channelId: String? = null)

    /**
     * Muse India (@museindiachannel) is geo-locked: its videos tab, uploads
     * playlist and the videos themselves only exist for Indian networks. When
     * HlsProxy.indiaProxyUrl names an upstream proxy, listing and playback for
     * this category flow through it; without one the category falls back to the
     * channel RSS feed (latest 15 videos, never geo-blocked).
     */
    private const val MUSE_INDIA_CHANNEL = "UCYYhAzgWuxPauRXdPpLAX3Q"

    /** InnerTube browse params of the Videos tab of a channel (newest first). */
    private const val PARAMS_VIDEOS_TAB = "EgZ2aWRlb3PyBgQKAjoA"

    private val rows = listOf(
        Row("Live Now", "", FILTER_LIVE),
        Row("Trending Trailers", "official trailer", FILTER_VIDEOS),
        Row("Full Movies", "full movie", FILTER_VIDEOS),
        Row("Hindi Movies", "full movie hindi", FILTER_VIDEOS),
        Row("Trending Music", "official music video", FILTER_VIDEOS),
        Row("Movie Clips", "best movie scene", FILTER_VIDEOS),
        Row("Anime Episodes", "anime full episode", FILTER_VIDEOS),
        Row("Web Series", "web series full episode", FILTER_VIDEOS),
        Row("Muse India", "", null, MUSE_INDIA_CHANNEL),
    )

    private fun rowKey(row: Row): String =
        "${row.title}|${row.query}|${row.params ?: ""}|${row.channelId ?: ""}"

    /**
     * mainPageOf takes pairs of (data, name): the first element is handed back as
     * request.data, the second is the row title shown in the app.
     */
    override val mainPage = mainPageOf(*rows.map { rowKey(it) to it.title }.toTypedArray())

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // data = "title|query|params|channelId"
        val parts = request.data.split('|')
        val title = parts.getOrNull(0) ?: request.name
        val query = parts.getOrNull(1).orEmpty()
        val params = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
        val channelId = parts.getOrNull(3)?.takeIf { it.isNotBlank() }
        return try {
            val items = if (channelId != null) {
                channelPageItems(request.data, channelId, page)
            } else {
                searchRowItems(request.data, query, params, page)
            }
            if (items.isEmpty()) {
                newHomePageResponse(emptyList(), false)
            } else {
                val hasNext = HomeContinuations.take(request.data, page + 1) != null
                newHomePageResponse(HomePageList(title, items), hasNext)
            }
        } catch (e: Exception) {
            newHomePageResponse(emptyList())
        }
    }

    /** One page of a curated search row, chained through its continuation token. */
    private suspend fun searchRowItems(key: String, query: String, params: String?, page: Int): List<SearchResponse> {
        val root = if (page == 1) {
            val first = InnerTubeClient.search(query, params)
            rememberHomeContinuation(key, 1, first)
            first
        } else {
            val token = HomeContinuations.take(key, page) ?: return emptyList()
            val next = InnerTubeClient.searchContinuation(token)
            rememberHomeContinuation(key, page, next)
            next
        }
        return YouTubeParsing.searchResults(root).mapNotNull { it.toSearchResponse() }
    }

    /**
     * One page of a channel category: the videos tab of the channel. Geo-locked
     * channels are read through the India proxy when one is configured, and fall
     * back to the RSS feed (latest 15 videos, no pagination) when the listing
     * comes back empty without one.
     */
    private suspend fun channelPageItems(key: String, channelId: String, page: Int): List<SearchResponse> {
        if (page == 1) {
            val first = if (HlsProxy.indiaProxyConfigured()) {
                InnerTubeClient.browseViaIndia(channelId, PARAMS_VIDEOS_TAB)
                    ?: InnerTubeClient.browse(channelId, PARAMS_VIDEOS_TAB)
            } else {
                InnerTubeClient.browse(channelId, PARAMS_VIDEOS_TAB)
            }
            rememberHomeContinuation(key, 1, first)
            val items = YouTubeParsing.videosFromAnyLayout(first)
            if (items.isNotEmpty()) return items.mapNotNull { it.toSearchResponse(museCategory = true) }
            return rssVideos(channelId).mapNotNull { it.toSearchResponse(museCategory = true) }
        }
        val token = HomeContinuations.take(key, page) ?: return emptyList()
        val next = if (HlsProxy.indiaProxyConfigured()) {
            InnerTubeClient.browseContinuationViaIndia(token)
                ?: InnerTubeClient.browseContinuation(token)
        } else {
            InnerTubeClient.browseContinuation(token)
        }
        rememberHomeContinuation(key, page, next)
        return YouTubeParsing.videosFromAnyLayout(next).mapNotNull { it.toSearchResponse(museCategory = true) }
    }

    /** Latest uploads of a channel from its RSS feed; 15 entries, never geo-blocked. */
    private suspend fun rssVideos(channelId: String): List<VideoItem> {
        return try {
            val res = app.get(
                "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId",
                headers = mapOf("User-Agent" to InnerTubeClient.webUserAgent()),
            )
            if (!res.isSuccessful) return emptyList()
            val body = res.text
            val ids = Regex("<yt:videoId>([^<]+)</yt:videoId>").findAll(body).map { it.groupValues[1] }.toList()
            val titles = Regex("<media:title>([^<]+)</media:title>").findAll(body).map { it.groupValues[1] }.toList()
            ids.mapIndexed { i, id ->
                VideoItem(
                    videoId = id,
                    title = titles.getOrNull(i)?.replace("&amp;", "&") ?: id,
                    author = "Muse India",
                    lengthLabel = null,
                    viewsLabel = null,
                    publishedLabel = null,
                    thumbnail = fallbackPoster(id),
                    isLive = false,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Stores the continuation token found in a home page response, if any. */
    private fun rememberHomeContinuation(key: String, page: Int, root: JsonNode?) {
        val token = YouTubeParsing.searchContinuationToken(root)
        if (token == null) {
            HomeContinuations.clear(key)
        } else {
            HomeContinuations.put(key, page, token)
        }
    }

    /**
     * Continuation tokens are single use and chain page to page, so the token
     * handed out for page N is exactly the one returned by the page N-1 request.
     * Search rows and channel categories each carry their own chain.
     */
    private object HomeContinuations {
        private val tokens = HashMap<String, Pair<Int, String>>()

        fun take(key: String, page: Int): String? = synchronized(this) {
            val v = tokens[key] ?: return null
            if (v.first == page - 1) v.second else null
        }

        fun put(key: String, page: Int, token: String) = synchronized(this) {
            tokens[key] = page to token
        }

        fun clear(key: String) = synchronized(this) {
            tokens.remove(key)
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

    /**
     * Videos the Muse India category served. Their playback must ride the India
     * proxy together with the rest of the category, so load() prefixes their
     * dataUrl and loadLinks() routes the links accordingly.
     */
    private val museVideos = object : LinkedHashMap<String, Boolean>(0, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean = size > 256
    }

    private fun markMuse(videoId: String) = synchronized(museVideos) {
        museVideos[videoId] = true
        Unit
    }

    private fun isMuse(videoId: String): Boolean = synchronized(museVideos) {
        museVideos.containsKey(videoId)
    }

    private fun VideoItem.toSearchResponse(museCategory: Boolean = false): SearchResponse? {
        if (museCategory) markMuse(videoId)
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
        val videoId = videoIdOf(url) ?: return null
        // Muse India videos: listing and playback both ride the India proxy.
        val viaIndia = isMuse(videoId)

        // Preferred path: the player response gives the title, the description and
        // the length in one call, and loadLinks() reuses it for playback.
        try {
            val playerResponse = if (viaIndia) {
                InnerTubeClient.playablePlayerIndia(videoId)?.playerResponse
            } else {
                InnerTubeClient.playablePlayer(videoId)?.playerResponse
            }
            if (playerResponse != null) {
                val details = playerResponse.path("videoDetails")
                val title = YouTubeParsing.text(details, "title")
                if (title != null) {
                    val poster = YouTubeParsing.largestThumbnail(details, "thumbnail")
                        ?: fallbackPoster(videoId)
                    val lengthSeconds = YouTubeParsing.text(details, "lengthSeconds")?.toLongOrNull()
                    val nextRoot = InnerTubeClient.next(videoId)
                    return newMovieLoadResponse(
                        name = title,
                        url = watchUrl(videoId),
                        type = TvType.Movie,
                        dataUrl = if (viaIndia) "muse|$videoId" else videoId,
                    ) {
                        this.posterUrl = poster
                        this.backgroundPosterUrl = poster
                        this.plot = YouTubeParsing.text(details, "shortDescription")
                        this.duration = lengthSeconds?.let { (it / 60).toInt() }
                        this.year = YouTubeParsing.publishYear(nextRoot, currentYear())
                        this.recommendations = relatedOf(videoId, nextRoot)
                    }
                }
            }
        } catch (e: Exception) {
            // fall through to the metadata fallbacks below
        }

        // The player endpoint refused (a bot check does this to every device identity
        // at once). The watch-next feed and oEmbed still answer, so the details page
        // is built from them instead of going empty; playback stays unavailable
        // until the wall lifts.
        return try {
            val nextRoot = InnerTubeClient.next(videoId)
            val title = YouTubeParsing.primaryTitle(nextRoot)
                ?: oEmbedTitle(videoId)
                ?: return null
            newMovieLoadResponse(
                name = title,
                url = watchUrl(videoId),
                type = TvType.Movie,
                dataUrl = if (viaIndia) "muse|$videoId" else videoId,
            ) {
                this.posterUrl = fallbackPoster(videoId)
                this.backgroundPosterUrl = fallbackPoster(videoId)
                this.plot = YouTubeParsing.primaryDescription(nextRoot)
                this.year = YouTubeParsing.publishYear(nextRoot, currentYear())
                this.recommendations = relatedOf(videoId, nextRoot)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Title of a video from the oEmbed endpoint, which needs no InnerTube call. */
    private suspend fun oEmbedTitle(videoId: String): String? {
        return try {
            val encoded = java.net.URLEncoder.encode(watchUrl(videoId), "UTF-8")
            val res = app.get(
                "https://www.youtube.com/oembed?url=$encoded&format=json",
                headers = mapOf("User-Agent" to InnerTubeClient.webUserAgent()),
            )
            if (!res.isSuccessful) return null
            Regex("\"title\":\"((?:[^\"\\\\]|\\\\.)*)\"")
                .find(res.text)
                ?.groupValues
                ?.get(1)
                ?.let { it.replace("\\\"", "\"").replace("\\\\", "") }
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

    /** One fixed-quality playlist of an HLS master manifest. */
    private class HlsVariant(val height: Int, val url: String)

    /**
     * Turns a variant playlist reference into an absolute URL. Master manifests
     * usually carry absolute https URLs, but a path-only reference is resolved
     * against the manifest location so the link works either way.
     */
    private fun resolveHlsUri(manifestUrl: String, uri: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        val scheme = manifestUrl.substringBefore("://")
        val host = manifestUrl.substringAfter("://").substringBefore('/')
        return if (uri.startsWith("/")) {
            "$scheme://$host$uri"
        } else {
            manifestUrl.substringBeforeLast('/') + "/" + uri
        }
    }

    /**
     * Fixed-quality variants of an HLS master manifest, tallest first and capped
     * so the picker stays readable. Each entry is a playlist URL of its own that
     * the player can pin to one resolution.
     */
    private fun parseHlsVariants(manifestUrl: String, body: String): List<HlsVariant> {
        val lines = body.split('\n')
        val out = mutableListOf<HlsVariant>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val uri = lines.getOrNull(i + 1)?.trim().orEmpty()
                if (uri.isNotEmpty() && !uri.startsWith("#")) {
                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                        ?: 0
                    if (height > 0) out.add(HlsVariant(height, resolveHlsUri(manifestUrl, uri)))
                    i += 2
                    continue
                }
            }
            i++
        }
        return out.distinctBy { it.height }.sortedByDescending { it.height }.take(8)
    }

    /** Accumulator shared by every client loop of one loadLinks call. */
    private class Streams {
        val seen = HashSet<String>()
        var subsDone = false
        var hasHls = false
        var any = false
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            // data = the bare video id from load(); Muse India entries carry the
            // "muse|" prefix, so their playback rides the India proxy as well.
            val viaIndia = data.startsWith("muse|")
            val videoId = videoIdOf(if (viaIndia) data.removePrefix("muse|") else data) ?: return false
            val acc = Streams()
            val asked = HashSet<String>()

            // The response cached while opening the video is used first, so pressing
            // play does not hit the player endpoint again with the same identity.
            val cached = if (viaIndia) {
                InnerTubeClient.playablePlayerIndia(videoId)
            } else {
                InnerTubeClient.playablePlayer(videoId)
            }
            if (cached != null) {
                asked.add(cached.client.name)
                emitStreams(cached.playerResponse, cached.client, acc, viaIndia, subtitleCallback, callback)
            }

            // The remaining identities are asked one at a time, each only while the
            // manifest that carries every quality is still missing. Once it exists
            // the offer is complete and asking further identities would only cost
            // requests and deepen any bot flag. When every identity was just
            // refused for this video, the burst is skipped entirely so the flag
            // is not deepened by hammering.
            if (!acc.hasHls && (viaIndia || !InnerTubeClient.recentlyFailedAll(videoId))) {
                for (client in InnerTubeClient.playbackClients) {
                    if (!asked.add(client.name)) continue
                    val playerResponse = if (viaIndia) {
                        InnerTubeClient.playerIndia(videoId, client)
                    } else {
                        InnerTubeClient.player(videoId, client)
                    } ?: continue
                    if (YouTubeParsing.playabilityStatus(playerResponse) != "OK") continue
                    if (!InnerTubeClient.hasUsableStreams(playerResponse)) continue
                    emitStreams(playerResponse, client, acc, viaIndia, subtitleCallback, callback)
                    if (acc.hasHls) break
                }
            }
            acc.any
        } catch (e: Exception) {
            false
        }
    }

    /** Emits every stream one player response carries: HLS, captions and muxed files. */
    private suspend fun emitStreams(
        playerResponse: JsonNode,
        client: InnerTubeClient.Client,
        acc: Streams,
        viaIndia: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val streaming = playerResponse.path("streamingData")
        if (streaming.isMissingNode || streaming.isNull) return

        val linkHeaders = InnerTubeClient.linkHeaders(client)
        var handle: HlsProxy.Handle? = null

        // Adaptive HLS manifest: served through the local proxy, which attaches the
        // audio rendition to every fixed quality (raw variant playlists are video
        // only) and, for India sessions, relays the whole tree through the geo
        // proxy so the player never touches a URL bound to a foreign IP. When the
        // local server cannot run, the raw links of the old behaviour remain.
        val hls = YouTubeParsing.text(streaming, "hlsManifestUrl")
        if (hls != null && !acc.hasHls) {
            val registered = HlsProxy.register(hls, client.userAgent, viaIndia)
            handle = registered
            if (registered != null && (viaIndia || registered.heights().isNotEmpty())) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name Auto",
                        url = registered.masterUrl(),
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.headers = linkHeaders
                        this.quality = registered.bestHeight()
                    }
                )
                for (height in registered.heights()) {
                    if (!acc.seen.add("hls|$height")) continue
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$name ${height}p",
                            url = registered.qualityUrl(height),
                            type = ExtractorLinkType.M3U8,
                        ) {
                            this.headers = linkHeaders
                            this.quality = height
                        }
                    )
                }
                acc.hasHls = true
                acc.any = true
            } else {
                handle = null
                val body = try {
                    app.get(hls, headers = linkHeaders).text
                } catch (e: Exception) {
                    null
                }
                val variants = if (body != null) parseHlsVariants(hls, body) else emptyList()
                val bestHeight = variants.maxOfOrNull { it.height } ?: 1080

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name Auto",
                        url = hls,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.headers = linkHeaders
                        this.quality = bestHeight
                    }
                )
                for (variant in variants) {
                    if (!acc.seen.add("hls|${variant.height}")) continue
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$name ${variant.height}p",
                            url = variant.url,
                            type = ExtractorLinkType.M3U8,
                        ) {
                            this.headers = linkHeaders
                            this.quality = variant.height
                        }
                    )
                }
                acc.hasHls = true
                acc.any = true
            }
        }

        // Caption tracks are identical on every client; convert once to WebVTT.
        // India sessions relay the caption URLs too: the timedtext endpoint is
        // public, but consistency with the rest of the playback is cheaper here.
        if (!acc.subsDone) {
            try {
                val tracks = YouTubeParsing.captionTracks(playerResponse)
                for (track in tracks) {
                    val label = if (track.autoGenerated) "${track.name} (auto)" else track.name
                    val url = if (viaIndia && handle != null) handle.mediaUrl(track.vttUrl()) else track.vttUrl()
                    subtitleCallback.invoke(newSubtitleFile(lang = label, url = url))
                }
                if (tracks.isNotEmpty()) acc.subsDone = true
            } catch (e: Exception) {
                // subtitles are optional; streams go on
            }
        }

        // Progressive streams: audio and video muxed in one file. Formats without
        // audio (the adaptive ones) are skipped: a video-only file cannot play on
        // its own. Each URL carries a playback nonce, as the apps put on their
        // own media requests. India sessions relay the files through the proxy:
        // their URLs are bound to the proxy IP, not to this device.
        val formats = streaming.path("formats")
        if (formats.isArray) {
            val nonce = InnerTubeClient.newPlaybackNonce()
            for (format in formats) {
                val rawUrl = YouTubeParsing.text(format, "url") ?: continue
                val mime = YouTubeParsing.text(format, "mimeType") ?: continue
                if (!mime.contains("video/")) continue
                val quality = formatQuality(format)
                if (!acc.seen.add("muxed|$quality")) continue
                val url = if (viaIndia && handle != null) {
                    handle.mediaUrl(InnerTubeClient.withPlaybackNonce(rawUrl, nonce))
                } else {
                    InnerTubeClient.withPlaybackNonce(rawUrl, nonce)
                }
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = url,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.headers = if (viaIndia && handle != null) emptyMap() else linkHeaders
                        this.quality = quality
                    }
                )
                acc.any = true
            }
        }
    }
}
