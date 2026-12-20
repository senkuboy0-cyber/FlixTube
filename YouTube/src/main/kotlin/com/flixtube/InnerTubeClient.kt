package com.flixtube

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Minimal YouTube InnerTube API client.
 *
 * Every call is a JSON POST against https://www.youtube.com/youtubei/v1/<endpoint>.
 * The API answers to a handful of device profiles ("clients"); the profile sent in the
 * request context decides both the shape of the response and the kind of stream URLs
 * that come back.
 *
 * The playback identities below are ordered by how well their streams behave in real
 * playback, verified against sustained range requests (a player does not fetch a video
 * in one chunk, and some identities hand out URLs that the CDN refuses after the first
 * megabyte):
 *
 *  - IOS           answers with an HLS master manifest whose variant playlists carry
 *                  every quality from 144p up to 2160p, audio muxed in, and the CDN
 *                  serves manifest, variant and segment requests without complaint
 *  - ANDROID_VR    (the older 1.61 build) answers with plain progressive URLs; its
 *                  direct links survive repeated range requests
 *  - ANDROID       same answer shape as ANDROID_VR, kept as an independent identity
 *  - TVHTML5_SIMPLY_EMBEDDED_PLAYER  last resort for embeddable videos
 *
 * Identities that used to work but now hand out URLs the CDN refuses (the current
 * 1.65 headset build) or reject the player request outright (mobile web) are left
 * out on purpose: a URL that dies mid-play is worse than a lower quality one.
 *
 * WEB powers the metadata calls (search and the related-videos feed).
 *
 * Two extras keep the player endpoint happy:
 *  - the visitor id is bootstrapped from the YouTube homepage before the first
 *    player call and then echoed back on every later request, which lowers the
 *    chance of the "confirm you are not a bot" wall
 *  - a short lived cache lets load() and loadLinks() share one player request instead
 *    of firing two identical bursts back to back
 */
object InnerTubeClient {

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private const val API_BASE = "https://www.youtube.com/youtubei/v1"
    private const val ORIGIN = "https://www.youtube.com"

    /** A device profile an InnerTube request is made with. */
    class Client(
        val name: String,
        val version: String,
        val id: String,
        val userAgent: String,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val androidSdkVersion: String? = null,
        val thirdPartyEmbedUrl: String? = null,
    ) {
        /** The "context" object every InnerTube request must carry. */
        fun context(): Map<String, Any> {
            val client = linkedMapOf<String, Any>(
                "clientName" to name,
                "clientVersion" to version,
                "gl" to "US",
                "hl" to "en",
            )
            visitorData?.let { client["visitorData"] = it }
            osName?.let { client["osName"] = it }
            osVersion?.let { client["osVersion"] = it }
            deviceMake?.let { client["deviceMake"] = it }
            deviceModel?.let { client["deviceModel"] = it }
            androidSdkVersion?.let { client["androidSdkVersion"] = it }
            val context = linkedMapOf<String, Any>("client" to client)
            thirdPartyEmbedUrl?.let {
                context["thirdParty"] = linkedMapOf("embedUrl" to it)
            }
            return context
        }
    }

    private const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    /** The desktop browser identity, for plain page endpoints such as oEmbed. */
    fun webUserAgent(): String = UA_WEB

    private val WEB = Client(
        name = "WEB",
        version = "2.20260708.00.00",
        id = "1",
        userAgent = UA_WEB,
    )

    /** Primary playback identity: its HLS manifest covers every quality up to 2160p. */
    private val IOS = Client(
        name = "IOS",
        version = "21.26.4",
        id = "5",
        userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.3.2.22D82",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
    )

    /**
     * First backup: the older headset build still hands out plain progressive URLs
     * whose range requests the CDN keeps serving. The current 1.65 build does not
     * (its URLs are refused past the first chunk), so only 1.61 is used.
     */
    private val ANDROID_VR = Client(
        name = "ANDROID_VR",
        version = "1.61.48",
        id = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.61.48 " +
                "(Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
        osName = "Android",
        osVersion = "12",
        deviceMake = "Oculus",
        deviceModel = "Quest 3",
        androidSdkVersion = "32",
    )

    /** Second backup: an independent device identity with the same plain URLs. */
    private val ANDROID = Client(
        name = "ANDROID",
        version = "21.26.364",
        id = "3",
        userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        osName = "Android",
        osVersion = "11",
        androidSdkVersion = "30",
    )

    /** Embedded TV identity; often still answers when the device ones are flagged. */
    private val TV_EMBEDDED = Client(
        name = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
        version = "2.0",
        id = "85",
        userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
        thirdPartyEmbedUrl = "https://www.google.com/",
    )

    /** Playback identities tried in order when a video is loaded. */
    val playbackClients: List<Client> = listOf(IOS, ANDROID_VR, ANDROID, TV_EMBEDDED)

    // ===================== visitor id =====================

    private var visitorData: String? = null

    /**
     * Makes sure a visitor id exists before the first player call: the homepage is
     * fetched once and the id its HTML embeds is kept. Responses of later API calls
     * refresh it, but having one from the very start lowers the chance that the
     * first player request is answered with a bot check.
     */
    suspend fun ensureVisitorData() {
        if (visitorData != null) return
        try {
            val res = app.get(
                "$ORIGIN/",
                headers = mapOf(
                    "User-Agent" to UA_WEB,
                    "Accept-Language" to "en-US,en;q=0.9",
                    "Referer" to "$ORIGIN/",
                ),
            )
            if (!res.isSuccessful) return
            Regex("\"visitorData\":\"([^\"]+)\"")
                .find(res.text)
                ?.groupValues
                ?.get(1)
                ?.let { visitorData = it }
        } catch (e: Exception) {
            // A missing visitor id is not fatal: responses of every API call also carry one.
        }
    }

    /** Stores the visitor id that travels with every response, if one is present. */
    private fun rememberVisitor(root: JsonNode?) {
        val v = YouTubeParsing.text(root?.path("responseContext"), "visitorData") ?: return
        visitorData = v
    }

    private fun headers(client: Client): Map<String, String> {
        val h = linkedMapOf(
            "Content-Type" to "application/json",
            "User-Agent" to client.userAgent,
            "X-YouTube-Client-Name" to client.id,
            "X-YouTube-Client-Version" to client.version,
            "Origin" to ORIGIN,
            "X-Origin" to ORIGIN,
            "Referer" to "$ORIGIN/",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        visitorData?.let { h["X-Goog-Visitor-Id"] = it }
        return h
    }

    /** Headers the player must present when fetching a URL issued for [client]. */
    fun linkHeaders(client: Client): Map<String, String> = mapOf(
        "User-Agent" to client.userAgent,
        "Referer" to "$ORIGIN/",
    )

    private suspend fun post(endpoint: String, client: Client, body: Map<String, Any>): JsonNode? {
        val payload = linkedMapOf<String, Any>("context" to client.context())
        payload.putAll(body)
        val json = mapper.writeValueAsString(payload)
        // One retry covers temporary network hiccups and throttling.
        for (attempt in 1..2) {
            try {
                val res = app.post(
                    url = "$API_BASE/$endpoint?prettyPrint=false",
                    requestBody = json.toRequestBody("application/json; charset=utf-8".toMediaType()),
                    headers = headers(client),
                )
                if (!res.isSuccessful) continue
                val root = mapper.readTree(res.text)
                rememberVisitor(root)
                return root
            } catch (e: Exception) {
                if (attempt == 2) return null
                delay(400L)
            }
        }
        return null
    }

    // ===================== player response cache =====================

    /** Player response together with the identity it was issued for. */
    class PlayerResult(val playerResponse: JsonNode, val client: Client, val fetchedAtMs: Long)

    private const val PLAYER_CACHE_MS = 10 * 60 * 1000L
    private const val PLAYER_CACHE_SIZE = 12
    private val playerCache = LinkedHashMap<String, PlayerResult>()

    /**
     * Remembers when a video last failed on every playback identity at once. When
     * YouTube answers each identity with a bot check, retrying all of them again
     * right away only deepens the flag; a short memory keeps one play from
     * costing eight player requests, and lets the next attempt start fresh
     * after the wall has lifted.
     */
    private const val FAILURE_MEMORY_MS = 60 * 1000L
    private val totalFailures = HashMap<String, Long>()

    /** True when every playback identity refused [videoId] within the last minute. */
    fun recentlyFailedAll(videoId: String): Boolean = synchronized(totalFailures) {
        val at = totalFailures[videoId] ?: return false
        if (System.currentTimeMillis() - at < FAILURE_MEMORY_MS) return true
        totalFailures.remove(videoId)
        false
    }

    private fun markTotalFailure(videoId: String) = synchronized(totalFailures) {
        totalFailures[videoId] = System.currentTimeMillis()
        if (totalFailures.size > 64) {
            val oldest = totalFailures.entries.minByOrNull { it.value }
            if (oldest != null) totalFailures.remove(oldest.key)
        }
        Unit
    }

    private fun clearTotalFailure(videoId: String) = synchronized(totalFailures) {
        totalFailures.remove(videoId)
        Unit
    }

    /**
     * Player response of the first playback identity that is allowed to play [videoId].
     * A fresh response is reused for ten minutes, so load() and loadLinks() share one
     * request instead of hammering the player endpoint twice in a row; that alone
     * already avoids a good share of the bot checks triggered by rapid re-requests.
     *
     * An "OK" verdict alone is not enough: a response without any stream URL is just
     * as useless as a rejected one, so only identities whose answer actually carries
     * an HLS manifest or plain progressive URLs are accepted.
     */
    suspend fun playablePlayer(videoId: String): PlayerResult? {
        synchronized(playerCache) {
            val hit = playerCache[videoId]
            if (hit != null) {
                if (System.currentTimeMillis() - hit.fetchedAtMs < PLAYER_CACHE_MS) return hit
                playerCache.remove(videoId)
            }
        }
        ensureVisitorData()
        for (client in playbackClients) {
            val response = player(videoId, client) ?: continue
            if (YouTubeParsing.playabilityStatus(response) != "OK") continue
            if (!hasUsableStreams(response)) continue
            val result = PlayerResult(response, client, System.currentTimeMillis())
            synchronized(playerCache) {
                playerCache[videoId] = result
                while (playerCache.size > PLAYER_CACHE_SIZE) {
                    playerCache.remove(playerCache.keys.first())
                }
            }
            clearTotalFailure(videoId)
            return result
        }
        markTotalFailure(videoId)
        return null
    }

    /**
     * True when the player response carries at least one playable source: an HLS
     * manifest, or a format with a plain URL that mixes audio and video.
     */
    fun hasUsableStreams(playerResponse: JsonNode): Boolean {
        val streaming = playerResponse.path("streamingData")
        if (streaming.isMissingNode || streaming.isNull) return false
        val hls = YouTubeParsing.text(streaming, "hlsManifestUrl")
        if (!hls.isNullOrBlank()) return true
        val formats = streaming.path("formats")
        if (formats.isArray) {
            for (f in formats) {
                val url = YouTubeParsing.text(f, "url") ?: continue
                val mime = YouTubeParsing.text(f, "mimeType") ?: continue
                if (url.isNotBlank() && mime.contains("video/")) return true
            }
        }
        return false
    }

    // ===================== endpoints =====================

    /** Player response for [videoId]: details, stream URLs, HLS manifest and captions. */
    suspend fun player(videoId: String, client: Client): JsonNode? =
        post(
            "player",
            client,
            linkedMapOf(
                "videoId" to videoId,
                "contentCheckOk" to true,
                "racyCheckOk" to true,
            ),
        )

    /** Video search. [params] selects a filter, for example videos only or live only. */
    suspend fun search(query: String, params: String?): JsonNode? {
        val body = linkedMapOf<String, Any>("query" to query)
        if (!params.isNullOrBlank()) body["params"] = params
        return post("search", WEB, body)
    }

    /** Next page of a search, addressed by the continuation token of the previous page. */
    suspend fun searchContinuation(token: String): JsonNode? =
        post("search", WEB, linkedMapOf("continuation" to token))

    /** Watch-next feed of [videoId]: the related videos shelf and the upload date. */
    suspend fun next(videoId: String): JsonNode? =
        post("next", WEB, linkedMapOf("videoId" to videoId))
}
