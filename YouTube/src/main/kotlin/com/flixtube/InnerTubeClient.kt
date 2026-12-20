package com.flixtube

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Minimal YouTube InnerTube API client.
 *
 * Every call is a JSON POST against https://www.youtube.com/youtubei/v1/<endpoint>.
 * The API answers to a handful of device profiles ("clients"); the profile sent in the
 * request context decides both the shape of the response and the kind of stream URLs
 * that come back:
 *
 *  - ANDROID_VR  returns progressive stream URLs in the clear (no signature deciphering)
 *  - IOS         returns an HLS master manifest covering every quality up to 4K
 *  - ANDROID     returns progressive stream URLs as a backup identity
 *  - WEB         powers the metadata calls (search and the related-videos feed)
 *
 * Requests are intentionally tiny: context + the fields the endpoint actually needs.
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
    ) {
        /** The "context" object every InnerTube request must carry. */
        fun context(): Map<String, Any> {
            val client = linkedMapOf<String, Any>(
                "clientName" to name,
                "clientVersion" to version,
                "gl" to "US",
                "hl" to "en",
            )
            osName?.let { client["osName"] = it }
            osVersion?.let { client["osVersion"] = it }
            deviceMake?.let { client["deviceMake"] = it }
            deviceModel?.let { client["deviceModel"] = it }
            androidSdkVersion?.let { client["androidSdkVersion"] = it }
            return linkedMapOf("client" to client)
        }
    }

    private const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    private val WEB = Client(
        name = "WEB",
        version = "2.20260708.00.00",
        id = "1",
        userAgent = UA_WEB,
    )

    private val ANDROID_VR = Client(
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
    )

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

    private val ANDROID = Client(
        name = "ANDROID",
        version = "21.26.364",
        id = "3",
        userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        osName = "Android",
        osVersion = "11",
        androidSdkVersion = "30",
    )

    /** Playback identities tried in order when a video is loaded. */
    val playbackClients: List<Client> = listOf(ANDROID_VR, IOS, ANDROID)

    private fun headers(client: Client): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "User-Agent" to client.userAgent,
        "X-YouTube-Client-Name" to client.id,
        "X-YouTube-Client-Version" to client.version,
        "Origin" to ORIGIN,
        "X-Origin" to ORIGIN,
        "Referer" to "$ORIGIN/",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    /** Headers the player must present when fetching a URL issued for [client]. */
    fun linkHeaders(client: Client): Map<String, String> = mapOf(
        "User-Agent" to client.userAgent,
        "Referer" to "$ORIGIN/",
    )

    private suspend fun post(endpoint: String, client: Client, body: Map<String, Any>): JsonNode? {
        return try {
            val payload = linkedMapOf<String, Any>("context" to client.context())
            payload.putAll(body)
            val json = mapper.writeValueAsString(payload)
            val res = app.post(
                url = "$API_BASE/$endpoint?prettyPrint=false",
                requestBody = json.toRequestBody("application/json; charset=utf-8".toMediaType()),
                headers = headers(client),
            )
            if (!res.isSuccessful) return null
            mapper.readTree(res.text)
        } catch (e: Exception) {
            null
        }
    }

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

    /** Watch-next feed of [videoId]: the related videos shelf. */
    suspend fun next(videoId: String): JsonNode? =
        post("next", WEB, linkedMapOf("videoId" to videoId))
}
