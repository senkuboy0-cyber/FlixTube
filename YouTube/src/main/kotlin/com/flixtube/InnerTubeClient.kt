package com.flixtube

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Minimal YouTube InnerTube API client.
 *
 * Every call is a JSON POST against https://<host>/youtubei/v1/<endpoint>. The host
 * and the device profile ("client") sent in the request context decide both the
 * shape of the response and the kind of stream URLs that come back:
 *
 *  - the desktop host (www.youtube.com) answers to browser and phone profiles
 *  - the dedicated app host (music.youtube.com) answers to a few app-store
 *    device profiles and is far less likely to put a "confirm you are not a
 *    bot" wall between the caller and the video; the profiles it hosts ask
 *    for their player response there, not on the desktop host
 *
 * Playback identities, ordered by how complete the playback they offer is:
 *
 *  - IOS          answers with an HLS master manifest whose variant playlists carry
 *                 every quality from 144p up to 2160p, audio muxed in, and the CDN
 *                 serves manifest, variant and segment requests without complaint
 *                 as long as they arrive under the same agent that asked for the
 *                 manifest
 *  - VISIONOS     a headset profile hosted on the dedicated host, same HLS answer
 *  - ANDROID_VR   two headset builds on the dedicated host that hand out plain
 *                 progressive URLs (audio and video in one file)
 *  - ANDROID      a phone build on the desktop host with the same plain URLs
 *  - WEB_EMBEDDED_PLAYER  an iframe profile for videos that are playable embedded
 *
 * Details that measurably change what YouTube answers with, and that all go
 * through here so every request is shaped the same way:
 *
 *  - the visitor id is bootstrapped from the YouTube homepage before the first
 *    player call, then echoed both in the context JSON and in a header
 *  - phone and headset profiles repeat their user agent inside the context JSON,
 *    not only in the HTTP header
 *  - desktop-host player requests carry the extra content flag the dedicated-host
 *    ones reject; an embedded request declares the embed page it plays in
 *  - every request declares the API format version header
 *  - a short lived cache lets load() and loadLinks() share one player request
 *    instead of firing two identical bursts back to back
 */
object InnerTubeClient {

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private const val ORIGIN_WWW = "https://www.youtube.com"
    private const val ORIGIN_MUSIC = "https://music.youtube.com"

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
        /** Repeat the user agent inside the context JSON, as app profiles do. */
        val userAgentInContext: Boolean = false,
        /** Ask the dedicated app host instead of the desktop host. */
        val musicHost: Boolean = false,
        /** Third-party iframe profile; the request declares an embed page. */
        val embed: Boolean = false,
    ) {
        /** The host this profile's endpoints live on. */
        fun origin(): String = if (musicHost) ORIGIN_MUSIC else ORIGIN_WWW

        /** The "context" object every InnerTube request must carry. */
        fun context(): Map<String, Any> {
            val client = linkedMapOf<String, Any>(
                "clientName" to name,
                "clientVersion" to version,
                "gl" to "US",
                "hl" to "en",
            )
            visitorData?.let { client["visitorData"] = it }
            if (userAgentInContext) client["userAgent"] = userAgent
            osName?.let { client["osName"] = it }
            osVersion?.let { client["osVersion"] = it }
            deviceMake?.let { client["deviceMake"] = it }
            deviceModel?.let { client["deviceModel"] = it }
            androidSdkVersion?.let { client["androidSdkVersion"] = it }
            return linkedMapOf<String, Any>("client" to client)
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
        userAgentInContext = true,
    )

    /** Second HLS identity, hosted on the dedicated app host. */
    private val VISIONOS = Client(
        name = "VISIONOS",
        version = "1.02",
        id = "101",
        userAgent =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        osName = "visionOS",
        osVersion = "26.5.23O471",
        deviceMake = "Apple",
        deviceModel = "RealityDevice17,1",
        musicHost = true,
    )

    /** First direct-file identity: the current headset build on the dedicated host. */
    private val ANDROID_VR_165 = Client(
        name = "ANDROID_VR",
        version = "1.65.10",
        id = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 " +
                "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        osName = "Android",
        osVersion = "12L",
        deviceMake = "Oculus",
        deviceModel = "Quest 3",
        androidSdkVersion = "32",
        userAgentInContext = true,
        musicHost = true,
    )

    /** Second direct-file identity: the older headset build on the dedicated host. */
    private val ANDROID_VR_161 = Client(
        name = "ANDROID_VR",
        version = "1.61.48",
        id = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.61.48 " +
                "(Linux; U; Android 12; en_US; Oculus Quest 3; " +
                "Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
        osName = "Android",
        osVersion = "12",
        deviceMake = "Oculus",
        deviceModel = "Oculus Quest 3",
        androidSdkVersion = "32",
        userAgentInContext = true,
        musicHost = true,
    )

    /** Third direct-file identity: a phone build on the desktop host. */
    private val ANDROID = Client(
        name = "ANDROID",
        version = "21.26.364",
        id = "3",
        userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        osName = "Android",
        osVersion = "11",
        androidSdkVersion = "30",
        userAgentInContext = true,
    )

    /** Last resort for videos that are playable embedded. */
    private val WEB_EMBEDDED = Client(
        name = "WEB_EMBEDDED_PLAYER",
        version = "2.20260708.00.00",
        id = "56",
        userAgent = UA_WEB,
        embed = true,
    )

    /** Playback identities tried in order when a video is loaded. */
    val playbackClients: List<Client> =
        listOf(IOS, VISIONOS, ANDROID_VR_165, ANDROID_VR_161, ANDROID, WEB_EMBEDDED)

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
                "$ORIGIN_WWW/",
                headers = mapOf(
                    "User-Agent" to UA_WEB,
                    "Accept-Language" to "en-US,en;q=0.9",
                    "Referer" to "$ORIGIN_WWW/",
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
        val origin = client.origin()
        val h = linkedMapOf(
            "Content-Type" to "application/json",
            "User-Agent" to client.userAgent,
            "X-YouTube-Client-Name" to client.id,
            "X-YouTube-Client-Version" to client.version,
            "X-Goog-Api-Format-Version" to "1",
            "Origin" to origin,
            "X-Origin" to origin,
            "Referer" to "$origin/",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        visitorData?.let { h["X-Goog-Visitor-Id"] = it }
        return h
    }

    /**
     * Headers a player must present when fetching a URL issued for [client]. The
     * manifest of a link and its variant playlists and segments are only served
     * when they arrive under the agent that asked for them, so the agent of the
     * issuing identity travels with every link.
     */
    fun linkHeaders(client: Client): Map<String, String> = linkedMapOf(
        "User-Agent" to client.userAgent,
    )

    // ===================== playback nonce =====================

    private val NONCE_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"

    /** A random playback nonce, the same shape the apps put on their media URLs. */
    fun newPlaybackNonce(): String {
        val rnd = java.security.SecureRandom()
        return buildString(16) {
            repeat(16) { append(NONCE_ALPHABET[rnd.nextInt(NONCE_ALPHABET.length)]) }
        }
    }

    /**
     * Appends the playback nonce to a media URL served from the video CDN, the way
     * the apps themselves do for every playback. Idempotent, and left alone when
     * the URL is not a CDN media URL.
     */
    fun withPlaybackNonce(url: String, nonce: String): String {
        if (nonce.length != 16) return url
        if (!url.contains(".googlevideo.com/") && !url.contains("//googlevideo.com/")) return url
        val before = url.substringBefore('#')
        val fragment = url.substring(before.length)
        if (Regex("[?&]cpn=").containsMatchIn(before)) return url
        val separator = if ('?' in before) "&" else "?"
        return before + separator + "cpn=" + nonce + fragment
    }

    private suspend fun post(endpoint: String, client: Client, body: Map<String, Any>): JsonNode? {
        val origin = client.origin()
        val payload = linkedMapOf<String, Any>("context" to client.context())
        payload.putAll(body)
        val json = mapper.writeValueAsString(payload)
        // One retry covers temporary network hiccups and throttling.
        for (attempt in 1..2) {
            try {
                val res = app.post(
                    url = "$origin/youtubei/v1/$endpoint?prettyPrint=false",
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
        // A wall this deep usually travels with a burned visitor id; forget the
        // current one so the next attempt bootstraps a fresh one from the homepage.
        visitorData = null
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
     * as useless as a rejected one (several identities answer OK with stream
     * metadata but no playable URLs of their own), so only identities whose answer
     * actually carries an HLS manifest or plain progressive URLs are accepted.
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

    /**
     * Player response for [videoId]: details, stream URLs, HLS manifest and captions.
     *
     * The desktop-host profiles carry the extra content flag and, when embedded,
     * declare the embed page they play in; the dedicated-host profiles reject both
     * extras, so they are left off there.
     */
    /** Body every player request carries, desktop host or dedicated one. */
    private fun playerBody(videoId: String, client: Client): Map<String, Any> {
        val body = linkedMapOf<String, Any>(
            "videoId" to videoId,
            "contentCheckOk" to true,
            "racyCheckOk" to true,
        )
        if (!client.musicHost) body["videoCheckOk"] = true
        if (client.embed) {
            body["thirdParty"] = linkedMapOf("embedUrl" to "$ORIGIN_WWW/embed/$videoId")
            body["playbackContext"] = linkedMapOf(
                "contentPlaybackContext" to linkedMapOf("html5Preference" to "HTML5_PREF_WANTS"),
            )
        }
        return body
    }

    suspend fun player(videoId: String, client: Client): JsonNode? =
        post("player", client, playerBody(videoId, client))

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

    /** Channel browse. [params] selects a tab, e.g. the videos tab of the channel. */
    suspend fun browse(browseId: String, params: String?): JsonNode? {
        val body = linkedMapOf<String, Any>("browseId" to browseId)
        if (!params.isNullOrBlank()) body["params"] = params
        return post("browse", WEB, body)
    }

    /** Next page of a channel browse, addressed by the continuation token of the last page. */
    suspend fun browseContinuation(token: String): JsonNode? =
        post("browse", WEB, linkedMapOf("continuation" to token))

    // ===================== geo proxy (Muse India) =====================

    /**
     * Same endpoints, but carried over the upstream proxy configured in
     * [HlsProxy.indiaProxyUrl]. The videos tab, the uploads playlist and the
     * player answers of geo-locked channels (Muse India) only exist for Indian
     * networks; when no proxy is configured these fall back to the direct
     * client, which keeps working for users already inside the allowed region.
     */

    private suspend fun postWithClient(endpoint: String, client: Client, body: Map<String, Any>, ok: OkHttpClient): JsonNode? {
        val origin = client.origin()
        val payload = linkedMapOf<String, Any>("context" to client.context())
        payload.putAll(body)
        val json = mapper.writeValueAsString(payload)
        return try {
            val builder = Request.Builder()
                .url("$origin/youtubei/v1/$endpoint?prettyPrint=false")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            for ((k, v) in headers(client)) builder.header(k, v)
            ok.newCall(builder.build()).execute().use { res ->
                if (!res.isSuccessful) return null
                val text = res.body?.string() ?: return null
                val root = mapper.readTree(text)
                rememberVisitor(root)
                root
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Channel browse through the India proxy, for the geo-locked category. */
    suspend fun browseViaIndia(browseId: String, params: String?): JsonNode? {
        val body = linkedMapOf<String, Any>("browseId" to browseId)
        if (!params.isNullOrBlank()) body["params"] = params
        return postWithClient("browse", WEB, body, HlsProxy.indiaClient())
    }

    /** Channel browse continuation through the India proxy. */
    suspend fun browseContinuationViaIndia(token: String): JsonNode? =
        postWithClient("browse", WEB, linkedMapOf("continuation" to token), HlsProxy.indiaClient())

    /** One player response of [videoId] through the India proxy. */
    suspend fun playerIndia(videoId: String, client: Client): JsonNode? =
        postWithClient("player", client, playerBody(videoId, client), HlsProxy.indiaClient())

    private const val INDIA_CACHE_MS = 10 * 60 * 1000L
    private const val INDIA_CACHE_SIZE = 8
    private val indiaCache = LinkedHashMap<String, PlayerResult>()

    /**
     * Player response of the first identity that allows [videoId] under the India
     * proxy, cached on its own so the geo path never mixes with the direct one.
     */
    suspend fun playablePlayerIndia(videoId: String): PlayerResult? {
        synchronized(indiaCache) {
            val hit = indiaCache[videoId]
            if (hit != null) {
                if (System.currentTimeMillis() - hit.fetchedAtMs < INDIA_CACHE_MS) return hit
                indiaCache.remove(videoId)
            }
        }
        ensureVisitorData()
        for (client in playbackClients) {
            val response = playerIndia(videoId, client) ?: continue
            if (YouTubeParsing.playabilityStatus(response) != "OK") continue
            if (!hasUsableStreams(response)) continue
            val result = PlayerResult(response, client, System.currentTimeMillis())
            synchronized(indiaCache) {
                indiaCache[videoId] = result
                while (indiaCache.size > INDIA_CACHE_SIZE) {
                    indiaCache.remove(indiaCache.keys.first())
                }
            }
            return result
        }
        return null
    }
}
