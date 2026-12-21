package com.flixtube

import com.fasterxml.jackson.databind.JsonNode

/**
 * Response parsing for the InnerTube payloads the provider consumes.
 *
 * YouTube nests its renderers deeply and keeps reshuffling the tree, so the readers
 * below walk the whole document instead of fixed paths. Anything that carries the
 * data is picked up no matter where the API decided to put it this week.
 */
object YouTubeParsing {

    // ===================== generic JSON helpers =====================

    fun text(node: JsonNode?, field: String): String? {
        val v = node?.path(field) ?: return null
        if (v.isMissingNode || v.isNull || !v.isTextual) return null
        return v.asText().trim().takeIf { it.isNotEmpty() }
    }

    /** Text of a renderer title: either {"runs":[{"text":..}]} or {"simpleText":..}. */
    fun runsText(node: JsonNode?, field: String): String? {
        val holder = node?.path(field) ?: return null
        if (holder.isMissingNode || holder.isNull) return null
        val runs = holder.path("runs")
        if (runs.isArray) {
            val joined = runs.asSequence()
                .mapNotNull { text(it, "text") }
                .filter { it.isNotEmpty() }
                .joinToString("")
            if (joined.isNotBlank()) return joined
        }
        return text(holder, "simpleText")
    }

    /** Largest image of a {"thumbnails":[{url,width,height}]} block. */
    fun largestThumbnail(node: JsonNode?, field: String): String? {
        val list = node?.path(field)?.path("thumbnails") ?: return null
        if (!list.isArray || list.size() == 0) return null
        var best: JsonNode = list[0]
        for (i in 1 until list.size()) {
            val w = list[i].path("width").asInt(0)
            if (w > best.path("width").asInt(0)) best = list[i]
        }
        return text(best, "url")
    }

    /**
     * Largest image of a {"image":{"sources":[{url,width,height}]}} block, the shape
     * used by the thumbnail view models of the watch-next feed.
     */
    fun largestSource(node: JsonNode?): String? {
        val list = node?.path("image")?.path("sources") ?: return null
        if (!list.isArray || list.size() == 0) return null
        var best: JsonNode = list[0]
        for (i in 1 until list.size()) {
            if (list[i].path("width").asInt(0) > best.path("width").asInt(0)) best = list[i]
        }
        return text(best, "url")
    }

    // ===================== tree walking =====================

    /**
     * Collects every object stored under [key] anywhere in the document, e.g. every
     * "videoRenderer" or "lockupViewModel" of a search or watch-next response.
     */
    fun collect(node: JsonNode?, key: String, out: MutableList<JsonNode>) {
        if (node == null || node.isNull || node.isMissingNode) return
        if (node.isObject) {
            val child = node.path(key)
            if (child.isObject) out.add(child)
            node.fields().forEach { (_, v) -> collect(v, key, out) }
        } else if (node.isArray) {
            node.forEach { collect(it, key, out) }
        }
    }

    // ===================== search =====================

    /** Videos of a search page (first page or continuation page). */
    fun searchResults(root: JsonNode?): List<VideoItem> {
        if (root == null) return emptyList()
        val renderers = mutableListOf<JsonNode>()
        collect(root, "videoRenderer", renderers)
        val seen = HashSet<String>()
        val out = mutableListOf<VideoItem>()
        for (vr in renderers) {
            val id = text(vr, "videoId") ?: continue
            val title = runsText(vr, "title") ?: continue
            if (!seen.add(id)) continue
            val author = runsText(vr, "ownerText")
                ?: runsText(vr, "longBylineText")
                ?: runsText(vr, "shortBylineText")
            val length = runsText(vr, "lengthText")
            val views = runsText(vr, "shortViewCountText")
                ?: runsText(vr, "viewCountText")
            val published = runsText(vr, "publishedTimeText")
            out.add(
                VideoItem(
                    videoId = id,
                    title = title,
                    author = author,
                    lengthLabel = length,
                    viewsLabel = views,
                    publishedLabel = published,
                    thumbnail = largestThumbnail(vr, "thumbnail"),
                    isLive = vr.path("badges").toString().contains("LIVE_NOW"),
                )
            )
        }
        return out
    }

    /** Continuation token that points at the next search or browse page, when there is one. */
    fun searchContinuationToken(root: JsonNode?): String? {
        if (root == null) return null
        val commands = mutableListOf<JsonNode>()
        collect(root, "continuationCommand", commands)
        for (c in commands) {
            val token = text(c, "token") ?: continue
            val request = text(c, "request")
            if (request == null ||
                request == "CONTINUATION_REQUEST_TYPE_SEARCH" ||
                request == "CONTINUATION_REQUEST_TYPE_BROWSE"
            ) return token
        }
        return null
    }

    /**
     * Videos of any browse layout, search/grid renderers and the newer lockup
     * view models alike, deduplicated in document order. Used by the channel
     * categories, whose grids are reshaped by YouTube fairly often.
     */
    fun videosFromAnyLayout(root: JsonNode?): List<VideoItem> {
        if (root == null) return emptyList()
        val out = mutableListOf<VideoItem>()
        val seen = HashSet<String>()
        for (item in searchResults(root)) {
            if (seen.add(item.videoId)) out.add(item)
        }
        for (item in relatedVideos(root)) {
            if (seen.add(item.videoId)) out.add(item)
        }
        for (item in shortLockupVideos(root)) {
            if (seen.add(item.videoId)) out.add(item)
        }
        return out
    }

    /**
     * Shorts of a channel page, carried by the shorts lockup view models. The
     * video id hides in the reel watch command of the tap action (with the shelf
     * item entity id as a spare), and the title is the accessibility label minus
     * its trailing view count.
     */
    fun shortLockupVideos(root: JsonNode?): List<VideoItem> {
        if (root == null) return emptyList()
        val lockups = mutableListOf<JsonNode>()
        collect(root, "shortsLockupViewModel", lockups)
        val out = mutableListOf<VideoItem>()
        for (sl in lockups) {
            val watch = sl.path("onTap").path("innertubeCommand").path("reelWatchEndpoint")
            val id = text(watch, "videoId")
                ?: text(sl, "entityId")?.removePrefix("shorts-shelf-item-")
                ?: continue
            if (!Regex("""^[A-Za-z0-9_-]{11}$""").matches(id)) continue
            val title = text(sl, "accessibilityText")
                ?.replace(Regex(""",\s*[^,]*\s*-\s*play Short$"""), "")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: "Shorts"
            out.add(
                VideoItem(
                    videoId = id,
                    title = title,
                    author = null,
                    lengthLabel = null,
                    viewsLabel = null,
                    publishedLabel = null,
                    thumbnail = largestThumbnail(watch, "thumbnail"),
                    isLive = false,
                )
            )
        }
        return out
    }

    // ===================== watch next (related videos) =====================

    /**
     * Approximate upload year of the video a watch-next response was fetched for.
     * The feed carries the absolute date ("Oct 24, 2009") and a relative one
     * ("17 years ago"); the absolute date wins when both are present.
     */
    fun publishYear(root: JsonNode?, currentYear: Int): Int? {
        if (root == null) return null
        val dates = mutableListOf<JsonNode>()
        collect(root, "dateText", dates)
        for (d in dates) {
            val label = text(d, "simpleText") ?: continue
            val m = Regex("(\\d{4})").find(label) ?: continue
            val year = m.groupValues[1].toIntOrNull() ?: continue
            if (year in 1900..currentYear) return year
        }
        val relatives = mutableListOf<JsonNode>()
        collect(root, "relativeDateText", relatives)
        for (r in relatives) {
            val label = text(r, "simpleText") ?: continue
            val m = Regex("(\\d+)\\s+year").find(label) ?: continue
            val ago = m.groupValues[1].toIntOrNull() ?: continue
            val year = currentYear - ago
            if (year in 1900..currentYear) return year
        }
        return null
    }

    /** Related videos of the watch-next feed, built from the lockup view models. */
    fun relatedVideos(root: JsonNode?): List<VideoItem> {
        if (root == null) return emptyList()
        val lockups = mutableListOf<JsonNode>()
        collect(root, "lockupViewModel", lockups)
        val seen = HashSet<String>()
        val out = mutableListOf<VideoItem>()
        for (lk in lockups) {
            val id = text(lk, "contentId") ?: continue
            val type = text(lk, "contentType")
            if (type != null && type != "LOCKUP_CONTENT_TYPE_VIDEO") continue
            if (!seen.add(id)) continue
            val meta = lk.path("metadata").path("lockupMetadataViewModel")
            val title = text(meta.path("title"), "content") ?: continue
            var author: String? = null
            var views: String? = null
            val rows = meta.path("metadata").path("contentMetadataViewModel").path("metadataRows")
            if (rows.isArray) {
                val parts = mutableListOf<String>()
                rows.forEach { row ->
                    row.path("metadataParts").forEach { part ->
                        text(part.path("text"), "content")?.let { parts.add(it) }
                    }
                }
                // First row is the channel, later rows carry views and age
                if (parts.isNotEmpty()) author = parts.first()
                views = parts.lastOrNull { it.contains("view") }
            }
            out.add(
                VideoItem(
                    videoId = id,
                    title = title,
                    author = author,
                    lengthLabel = lockupDuration(lk),
                    viewsLabel = views,
                    publishedLabel = null,
                    thumbnail = largestSource(lk.path("contentImage").path("thumbnailViewModel")),
                    isLive = lk.toString().contains("LIVE"),
                )
            )
        }
        return out
    }

    /** Duration badge ("3:24") drawn on the thumbnail of a related video. */
    private fun lockupDuration(lockup: JsonNode): String? {
        val badges = lockup.path("contentImage").path("thumbnailViewModel").path("overlays")
        if (!badges.isArray) return null
        var found: String? = null
        badges.forEach { overlay ->
            overlay.path("thumbnailBottomOverlayViewModel").path("badges").forEach { badge ->
                val t = text(badge, "text")
                if (t != null && t.contains(':')) found = t
            }
        }
        return found
    }

    // ===================== watch next: primary video =====================

    /**
     * Title of the video a watch-next response was fetched for. The feed answers
     * even when the player endpoint refuses with a bot check, so this keeps the
     * details page populated while playback is unavailable.
     */
    fun primaryTitle(root: JsonNode?): String? {
        if (root == null) return null
        val infos = mutableListOf<JsonNode>()
        collect(root, "videoPrimaryInfoRenderer", infos)
        for (info in infos) {
            val t = runsText(info, "title")
            if (t != null) return t
        }
        return null
    }

    /**
     * Description of the primary video of a watch-next response, carried by the
     * attributed description block of the secondary info renderer.
     */
    fun primaryDescription(root: JsonNode?): String? {
        if (root == null) return null
        val infos = mutableListOf<JsonNode>()
        collect(root, "videoSecondaryInfoRenderer", infos)
        for (info in infos) {
            val desc = info.path("attributedDescription")
            val content = text(desc, "content")
            if (content != null) return content
        }
        return null
    }

    /** playabilityStatus.status of a player response ("OK", "LOGIN_REQUIRED", ...). */
    fun playabilityStatus(playerResponse: JsonNode?): String =
        playerResponse?.path("playabilityStatus")?.path("status")?.asText("ERROR") ?: "ERROR"

    /** Every caption track of a player response, deduplicated by language and kind. */
    fun captionTracks(playerResponse: JsonNode?): List<CaptionTrack> {
        val tracks = playerResponse
            ?.path("captions")
            ?.path("playerCaptionsTracklistRenderer")
            ?.path("captionTracks")
        if (tracks == null || !tracks.isArray) return emptyList()
        val seen = HashSet<String>()
        val out = mutableListOf<CaptionTrack>()
        for (t in tracks) {
            val baseUrl = text(t, "baseUrl") ?: continue
            val lang = text(t, "languageCode") ?: "en"
            val name = runsText(t, "name") ?: text(t, "title") ?: lang
            val kind = text(t, "kind") ?: ""
            if (!seen.add("$lang|$kind|$name")) continue
            out.add(CaptionTrack(name = name, languageCode = lang, autoGenerated = kind == "asr", baseUrl = baseUrl))
        }
        return out
    }
}

/** One video as it appears in search results or in the related-videos shelf. */
data class VideoItem(
    val videoId: String,
    val title: String,
    val author: String?,
    val lengthLabel: String?,
    val viewsLabel: String?,
    val publishedLabel: String?,
    val thumbnail: String?,
    val isLive: Boolean,
)

/** One subtitle track of a video. */
data class CaptionTrack(
    val name: String,
    val languageCode: String,
    val autoGenerated: Boolean,
    val baseUrl: String,
) {
    /**
     * The timedtext endpoint answers WebVTT when the fmt parameter says so; the raw
     * baseUrl may already carry a different fmt, so it is replaced instead of appended.
     */
    fun vttUrl(): String = baseUrl.replace(Regex("&fmt=[^&]*"), "") + "&fmt=vtt"
}
