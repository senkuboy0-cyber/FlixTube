package com.flixtube

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * A tiny localhost HTTP server that fixes and relays YouTube HLS playback.
 *
 * Two jobs:
 *
 *  1. Audio fix. A demuxed master manifest (the iOS style answer) lists every
 *     quality as a video-only variant playlist; the audio lives in separate
 *     #EXT-X-MEDIA groups that only the master references. A variant URL played
 *     on its own therefore has no sound. This server serves each pinned quality
 *     as a "mini master" (one video variant plus its audio group) and a full
 *     rewritten master, so every link the provider emits plays with audio.
 *
 *  2. Geo relay. When a session is marked geo, every request it serves - the
 *     master, the variant playlists, the media segments - is fetched through
 *     the upstream India proxy instead of directly. That keeps the whole
 *     playback consistent with the IP the player response was issued for.
 *
 * The provider registers a session per playback and hands out links like
 * http://127.0.0.1:<port>/<sid>/master.m3u8. CloudStream allows cleartext
 * traffic, so ExoPlayer talks to this server directly; the server never needs
 * to run long: playlists are rewritten on the fly, segments stream through.
 */
object HlsProxy {

    /**
     * Upstream proxy used for geo-locked content, e.g. the Muse India
     * category. Format: "http://host:port" or "http://user:pass@host:port".
     * Null or blank = no explicit proxy; the free pool below then supplies one.
     */
    @Volatile
    var indiaProxyUrl: String? = null

    /** True when an explicit proxy is set or the free pool has a verified one. */
    fun indiaProxyConfigured(): Boolean {
        indiaProxyUrl?.takeIf { it.isNotBlank() }?.let { return true }
        maybePrefetchPool()
        synchronized(poolLock) { return poolVerified.isNotEmpty() }
    }

    // ===================== http clients =====================

    private val directClient: OkHttpClient by lazy { buildClient(null) }

    @Volatile
    private var indiaClientCache: Pair<String, OkHttpClient>? = null

    /** An OkHttp client bound to the configured India proxy (or a direct one). */
    fun indiaClient(): OkHttpClient {
        val url = indiaProxyUrl ?: pooledIndiaProxy() ?: return directClient
        indiaClientCache?.let { if (it.first == url) return it.second }
        synchronized(this) {
            indiaClientCache?.let { if (it.first == url) return it.second }
            val built = buildClient(url)
            indiaClientCache = url to built
            return built
        }
    }

    private fun buildClient(proxyUrl: String?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
        if (proxyUrl != null) {
            try {
                val uri = URI(proxyUrl.trim())
                val port = if (uri.port > 0) uri.port else 80
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(uri.host, port)))
                val info = uri.userInfo
                if (info != null) {
                    val idx = info.indexOf(':')
                    val user = if (idx >= 0) info.substring(0, idx) else info
                    val pass = if (idx >= 0) info.substring(idx + 1) else ""
                    builder.proxyAuthenticator { _, response ->
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(user, pass))
                            .build()
                    }
                }
            } catch (e: Exception) {
                // a malformed proxy address falls back to direct requests
            }
        }
        return builder.build()
    }

    // ===================== free proxy pool =====================

    /**
     * Fresh India proxies from free-proxy-list.net. The site rotates its
     * freshest proxies every minute; the pool re-scrapes when stale, verifies
     * every candidate against YouTube and records the country YouTube itself
     * assigns to the exit IP. An IN exit wins; cloud ranges that verify fine
     * but end up classified non-India cannot unlock the geo wall and are only
     * used as a relay fallback. Candidates are checked on a background thread
     * so home page loading never waits on them.
     */

    private const val FPL_INDIA_URL = "https://free-proxy-list.net/india-proxy.html"
    private const val FPL_URL = "https://free-proxy-list.net/"
    private const val FPL_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    private const val POOL_TTL_MS = 90_000L

    private val poolLock = Object()
    private var poolFetchedAt = 0L
    private val poolVerified = mutableListOf<Pair<String, String?>>() // addr to YouTube country
    private val poolDead = HashSet<String>()

    @Volatile
    private var poolPrefetching = false

    private fun maybePrefetchPool() {
        if (indiaProxyUrl != null) return
        synchronized(poolLock) {
            if (poolPrefetching) return
            if (System.currentTimeMillis() - poolFetchedAt <= POOL_TTL_MS) return
            poolPrefetching = true
        }
        thread(name = "FlixTubeProxyPool", isDaemon = true) {
            try {
                refreshPool()
            } catch (e: Exception) {
                // a failed scrape just leaves the pool empty for this cycle
            } finally {
                synchronized(poolLock) { poolPrefetching = false }
            }
        }
    }

    private fun refreshPool() {
        val addrs = scrapePool().filter { addr ->
            synchronized(poolLock) { addr !in poolDead }
        }
        val verifiedNow = mutableListOf<Pair<String, String?>>()
        for (addr in addrs) {
            if (!verifyProxy(addr)) {
                synchronized(poolLock) { poolDead.add(addr) }
                continue
            }
            val country = ytCountry(addr)
            verifiedNow.add(addr to country)
            if (country == "IN") break // good enough, stop verifying
        }
        synchronized(poolLock) {
            poolFetchedAt = System.currentTimeMillis()
            poolVerified.clear()
            poolVerified.addAll(verifiedNow)
        }
    }

    /** The pool's pick: an IN exit first, then any verified non-US relay. */
    private fun pooledIndiaProxy(): String? {
        synchronized(poolLock) {
            poolVerified.firstOrNull { it.second == "IN" }?.let { return "http://" + it.first }
            poolVerified.firstOrNull { it.second != "US" }?.let { return "http://" + it.first }
            return null
        }
    }

    /** India entries of the freshest batches on both free-proxy-list pages. */
    private fun scrapePool(): List<String> {
        val found = LinkedHashSet<String>()
        for (url in listOf(FPL_INDIA_URL, FPL_URL)) {
            val body = try {
                directClient.newCall(
                    Request.Builder().url(url).header("User-Agent", FPL_UA).build()
                ).execute().use { res ->
                    if (!res.isSuccessful) null else res.body?.string()
                }
            } catch (e: Exception) {
                null
            } ?: continue
            for (m in Regex("<tr><td class='hd-ip'>([\\d.]+:\\d+)</td><td>([A-Z]{2})</td>").findAll(body)) {
                if (m.groupValues[2] == "IN") found.add(m.groupValues[1])
            }
            for (m in Regex("<tr><td class='hd-ip'>([\\d.]+:\\d+)</td><td>(?:HTTP|HTTPS|SOCKS[45]?)</td>").findAll(body)) {
                found.add(m.groupValues[1])
            }
        }
        return found.toList()
    }

    private fun verifyProxy(addr: String): Boolean {
        return try {
            val client = buildClient("http://$addr").newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url("https://www.youtube.com/robots.txt")
                .header("User-Agent", FPL_UA)
                .header("Accept-Encoding", "identity")
                .build()
            client.newCall(req).execute().use { res -> res.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    /** The country code YouTube stamps on its own homepage for this exit IP. */
    private fun ytCountry(addr: String): String? {
        return try {
            val client = buildClient("http://$addr").newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url("https://www.youtube.com/?hl=en&gl=US")
                .header("User-Agent", FPL_UA)
                .header("Accept-Encoding", "identity")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body?.string() ?: return null
                Regex("id=\"country-code\"[^>]*>([A-Z]{2})<").find(body)?.groupValues?.get(1)
                    ?: Regex("\"countryCode\":\\s*\"([A-Z]{2})\"").find(body)?.groupValues?.get(1)
            }
        } catch (e: Exception) {
            null
        }
    }

    // ===================== session registry =====================

    class Session(val id: String, val src: String, val ua: String, val viaIndia: Boolean) {
        val lock = Object()
        var masterBody: String? = null
        var masterAt: Long = 0
    }

    /** One registered playback: hands out the localhost URLs of its documents. */
    class Handle internal constructor(val baseUrl: String, private val session: Session) {
        private val lock = Object()

        @Volatile
        private var cachedHeights: List<Int>? = null

        /** The rewritten full master: every quality, audio groups attached. */
        fun masterUrl(): String = "$baseUrl/master.m3u8"

        /** A pinned quality as a mini master with its audio rendition. */
        fun qualityUrl(height: Int): String = "$baseUrl/q$height.m3u8"

        /** Any media URL (segment, muxed file, caption) relayed by the session. */
        fun mediaUrl(target: String): String = "$baseUrl/media?u=" + b64e(target)

        /** Distinct heights of the master manifest, tallest first. */
        fun heights(): List<Int> {
            cachedHeights?.let { return it }
            synchronized(lock) {
                cachedHeights?.let { return it }
                val doc = masterDoc(session) ?: return emptyList()
                val hs = doc.variants.mapNotNull { heightOf(it.first) }.distinct().sortedDescending()
                cachedHeights = hs
                return hs
            }
        }

        fun bestHeight(): Int = heights().maxOrNull() ?: 1080
    }

    private const val MAX_SESSIONS = 24
    private const val MASTER_TTL_MS = 60_000L
    private val sessions = LinkedHashMap<String, Session>()
    private val idCounter = AtomicLong(System.currentTimeMillis())

    /**
     * Registers a playback session and makes sure the server runs.
     * Returns null only when no local port could be bound, in which case the
     * provider falls back to raw links.
     */
    fun register(src: String, ua: String, viaIndia: Boolean): Handle? {
        val port = start()
        if (port == 0) return null
        val id = "s" + idCounter.incrementAndGet().toString(36)
        val session = Session(id, src, ua, viaIndia)
        synchronized(sessions) {
            sessions[id] = session
            while (sessions.size > MAX_SESSIONS) {
                sessions.remove(sessions.keys.first())
            }
        }
        return Handle("http://127.0.0.1:$port/$id", session)
    }

    // ===================== server =====================

    @Volatile
    private var serverPort = 0

    private fun start(): Int {
        if (serverPort != 0) return serverPort
        synchronized(this) {
            if (serverPort != 0) return serverPort
            for (port in 8619..8649) {
                try {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress("127.0.0.1", port))
                    serverPort = port
                    thread(name = "FlixTubeHlsProxy", isDaemon = true) {
                        while (true) {
                            try {
                                val sock = ss.accept()
                                thread(name = "FlixTubeHlsConn", isDaemon = true) { handleConnection(sock) }
                            } catch (e: Exception) {
                                break
                            }
                        }
                    }
                    return port
                } catch (e: Exception) {
                    // port taken, try the next one
                }
            }
            return 0
        }
    }

    private fun readRequest(sock: Socket): Pair<String, Map<String, String>>? {
        val input = sock.getInputStream()
        val buf = ByteArray(8192)
        val sb = StringBuilder()
        while (sb.indexOf("\r\n\r\n") < 0 && sb.length < 32768) {
            val n = input.read(buf)
            if (n <= 0) break
            sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
        }
        val text = sb.toString()
        val idx = text.indexOf("\r\n\r\n")
        if (idx < 0) return null
        val lines = text.substring(0, idx).split("\r\n")
        val first = lines.firstOrNull() ?: return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val c = lines[i].indexOf(':')
            if (c > 0) headers[lines[i].substring(0, c).trim().lowercase()] = lines[i].substring(c + 1).trim()
        }
        return first to headers
    }

    private fun handleConnection(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            val (first, headers) = readRequest(sock) ?: return
            if (!first.startsWith("GET ")) return
            val path = first.split(" ").getOrNull(1) ?: return

            val sid = path.trimStart('/').substringBefore('/')
            val session = sessions[sid]
            when {
                path.matches(Regex("^/[^/?]+/master\\.m3u8$")) -> {
                    if (session == null) return respond(sock, 404, "application/json", "{\"error\":\"unknown session\"}".toByteArray())
                    val doc = fullDoc(session)
                        ?: return respond(sock, 502, "application/json", "{\"error\":\"master fetch failed\"}".toByteArray())
                    respond(sock, 200, "application/vnd.apple.mpegurl", doc.toByteArray(Charsets.UTF_8))
                }
                path.matches(Regex("^/[^/?]+/q\\d+\\.m3u8$")) -> {
                    if (session == null) return respond(sock, 404, "application/json", "{\"error\":\"unknown session\"}".toByteArray())
                    val height = Regex("q(\\d+)\\.m3u8").find(path)?.groupValues?.get(1)?.toIntOrNull()
                        ?: return respond(sock, 400, "application/json", "{\"error\":\"bad height\"}".toByteArray())
                    val doc = miniDoc(session, height)
                        ?: return respond(sock, 404, "application/json", "{\"error\":\"no such quality\"}".toByteArray())
                    respond(sock, 200, "application/vnd.apple.mpegurl", doc.toByteArray(Charsets.UTF_8))
                }
                path.matches(Regex("^/[^/?]+/media\\?.+$")) -> {
                    if (session == null) return respond(sock, 404, "application/json", "{\"error\":\"unknown session\"}".toByteArray())
                    val u = path.substringAfter("u=", "")
                    if (u.isEmpty()) return respond(sock, 400, "application/json", "{\"error\":\"missing u\"}".toByteArray())
                    val target = try {
                        b64d(u)
                    } catch (e: Exception) {
                        null
                    } ?: return respond(sock, 400, "application/json", "{\"error\":\"bad u\"}".toByteArray())
                    serveMedia(sock, session, target, headers["range"])
                }
                else -> respond(sock, 404, "application/json", "{\"error\":\"not found\"}".toByteArray())
            }
        } catch (e: Exception) {
            // a dropped connection is not an error worth reporting
        } finally {
            try {
                sock.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        502 -> "Bad Gateway"
        else -> "Status"
    }

    private fun respond(sock: Socket, code: Int, ctype: String, body: ByteArray) {
        val head = "HTTP/1.1 $code ${statusText(code)}\r\n" +
            "Content-Type: $ctype\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    /** Streams bytes through, forwarding the upstream Content-Length when known. */
    private fun respondStream(sock: Socket, code: Int, ctype: String, contentLength: Long?, head: ByteArray, input: InputStream) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
        sb.append("Content-Type: ").append(ctype).append("\r\n")
        if (contentLength != null) sb.append("Content-Length: ").append(contentLength).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n\r\n")
        val out = sock.getOutputStream()
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (head.isNotEmpty()) out.write(head)
        val buf = ByteArray(65536)
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        } catch (e: Exception) {
            // client walked away mid-segment
        } finally {
            try {
                input.close()
            } catch (e: Exception) {
            }
        }
    }

    // ===================== endpoints =====================

    /** The rewritten master of a session: every variant with its audio group. */
    private fun fullDoc(session: Session): String? {
        val doc = masterDoc(session) ?: return null
        val out = mutableListOf<String>()
        out.addAll(doc.headers)
        for ((attrs, uri) in doc.variants) {
            val a = LinkedHashMap(attrs)
            if (!a.containsKey("AUDIO") && doc.audio.isNotEmpty()) {
                Regex("GROUP-ID=\"([^\"]+)\"").find(doc.audio.last())?.let { a["AUDIO"] = it.groupValues[1] }
            }
            out.add("#EXT-X-STREAM-INF:" + serializeAttrs(a))
            out.add(mediaPath(session.id, resolveUri(session.src, uri)))
        }
        for (line in doc.audio) {
            out.add(rewriteUriInPlace(line, session.id, session.src))
        }
        return out.joinToString("\n") + "\n"
    }

    /** One pinned quality as a mini master: the variant plus its audio group. */
    private fun miniDoc(session: Session, height: Int): String? {
        val doc = masterDoc(session) ?: return null
        val matches = doc.variants.filter { heightOf(it.first) == height }
        if (matches.isEmpty()) return null
        val (attrs, uri) = matches.maxByOrNull { it.first["BANDWIDTH"]?.toIntOrNull() ?: 0 } ?: return null
        val group = attrs["AUDIO"]
        val audioLines = if (group != null) doc.audio.filter { it.contains("GROUP-ID=\"$group\"") } else doc.audio
        val out = mutableListOf<String>()
        out.add("#EXTM3U")
        out.addAll(doc.headers.filter { it.startsWith("#EXT-X-VERSION") || it.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") })
        for (line in audioLines) {
            out.add(rewriteUriInPlace(line, session.id, session.src))
        }
        val a = LinkedHashMap(attrs)
        if (!a.containsKey("AUDIO") && audioLines.isNotEmpty()) {
            Regex("GROUP-ID=\"([^\"]+)\"").find(audioLines.first())?.let { a["AUDIO"] = it.groupValues[1] }
        }
        out.add("#EXT-X-STREAM-INF:" + serializeAttrs(a))
        out.add(mediaPath(session.id, resolveUri(session.src, uri)))
        return out.joinToString("\n") + "\n"
    }

    /**
     * Relays a playlist (recursively rewritten so its own URIs stay inside the
     * proxy) or any media bytes, with the identity the session was issued for.
     */
    private fun serveMedia(sock: Socket, session: Session, target: String, range: String?) {
        val client = if (session.viaIndia) indiaClient() else directClient
        val builder = Request.Builder()
            .url(target)
            .header("User-Agent", session.ua)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Accept-Encoding", "identity")
        if (range != null) builder.header("Range", range)
        try {
            client.newCall(builder.build()).execute().use { res ->
                if (!res.isSuccessful) {
                    val bytes = res.body?.bytes() ?: ByteArray(0)
                    respond(sock, res.code, res.header("Content-Type") ?: "text/plain", bytes)
                    return
                }
                val body = res.body ?: return respond(sock, 502, "text/plain", "no body".toByteArray())
                val ctype = res.header("Content-Type") ?: "application/octet-stream"
                val input = body.byteStream()
                val peek = ByteArray(8)
                var peeked = 0
                while (peeked < peek.size) {
                    val n = input.read(peek, peeked, peek.size - peeked)
                    if (n <= 0) break
                    peeked += n
                }
                val looksPlaylist = ctype.contains("mpegurl") ||
                    String(peek, 0, peeked, Charsets.UTF_8).startsWith("#EXTM3U")
                if (looksPlaylist) {
                    val text = String(peek, 0, peeked, Charsets.UTF_8) + String(input.readBytes(), Charsets.UTF_8)
                    respond(
                        sock, 200, "application/vnd.apple.mpegurl",
                        rewritePlaylist(text, session.id, target).toByteArray(Charsets.UTF_8)
                    )
                } else {
                    respondStream(
                        sock, res.code,
                        if (ctype.isEmpty()) "application/octet-stream" else ctype,
                        res.header("Content-Length")?.toLongOrNull(),
                        peek.copyOf(peeked), input
                    )
                }
            }
        } catch (e: Exception) {
            try {
                respond(sock, 502, "application/json", "{\"error\":\"upstream fetch failed\"}".toByteArray())
            } catch (e2: Exception) {
            }
        }
    }

    // ===================== master parsing =====================

    class MasterDoc(val headers: List<String>, val audio: List<String>, val variants: List<Pair<Map<String, String>, String>>)

    private fun masterDoc(session: Session): MasterDoc? {
        synchronized(session.lock) {
            val now = System.currentTimeMillis()
            if (session.masterBody == null || now - session.masterAt > MASTER_TTL_MS) {
                val client = if (session.viaIndia) indiaClient() else directClient
                val request = Request.Builder()
                    .url(session.src)
                    .header("User-Agent", session.ua)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Accept-Encoding", "identity")
                    .build()
                try {
                    client.newCall(request).execute().use { res ->
                        if (!res.isSuccessful) return null
                        val text = res.body?.string() ?: return null
                        session.masterBody = text
                        session.masterAt = now
                    }
                } catch (e: Exception) {
                    return null
                }
            }
            val body = session.masterBody ?: return null
            return parseMaster(body)
        }
    }

    private fun parseMaster(text: String): MasterDoc {
        val headers = mutableListOf<String>()
        val audio = mutableListOf<String>()
        val variants = mutableListOf<Pair<Map<String, String>, String>>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            when {
                line.startsWith("#EXT-X-MEDIA:") && line.uppercase().contains("TYPE=AUDIO") -> audio.add(line)
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) j++
                    val uri = lines.getOrNull(j)?.trim().orEmpty()
                    if (uri.isNotEmpty()) variants.add(parseAttrs(line.substringAfter(':')) to uri)
                    i = j
                }
                line.startsWith("#EXTM3U") || line.startsWith("#EXT-X-VERSION") ||
                    line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") -> headers.add(line)
            }
            i++
        }
        return MasterDoc(headers, audio, variants)
    }

    private fun parseAttrs(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var key = ""
        val buf = StringBuilder()
        var inQuotes = false
        for (ch in body) {
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                    buf.append(ch)
                }
                ch == ',' && !inQuotes -> {
                    if (key.isNotEmpty()) out[key] = unquote(buf.toString())
                    key = ""
                    buf.setLength(0)
                }
                ch == '=' && !inQuotes && key.isEmpty() -> {
                    key = buf.toString()
                    buf.setLength(0)
                }
                else -> buf.append(ch)
            }
        }
        if (key.isNotEmpty()) out[key] = unquote(buf.toString())
        return out
    }

    private fun unquote(v: String): String = if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) v.substring(1, v.length - 1) else v

    /** CODECS carries commas and AUDIO is a group id; both are quoted in HLS. */
    private fun serializeAttrs(attrs: Map<String, String>): String =
        attrs.entries.joinToString(",") { (k, v) ->
            if (k == "CODECS" || k == "AUDIO") "$k=\"$v\"" else "$k=$v"
        }

    private fun heightOf(attrs: Map<String, String>): Int? {
        val res = attrs["RESOLUTION"] ?: return null
        val h = res.substringAfter('x', "")
        return h.toIntOrNull()?.takeIf { it > 0 }
    }

    // ===================== rewriting helpers =====================

    private fun resolveUri(base: String, uri: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        if (uri.startsWith("/")) {
            val m = Regex("^(https?://[^/]+)").find(base)
            return (m?.groupValues?.get(1) ?: "") + uri
        }
        return base.substringBeforeLast('/') + "/" + uri
    }

    private fun mediaPath(sid: String, target: String): String = "/$sid/media?u=" + b64e(target)

    private fun rewriteUriInPlace(line: String, sid: String, base: String): String {
        val m = Regex("URI=\"([^\"]+)\"").find(line) ?: return line
        val target = resolveUri(base, m.groupValues[1])
        return line.substring(0, m.range.first) +
            "URI=\"" + mediaPath(sid, target) + "\"" +
            line.substring(m.range.last + 1)
    }

    private fun rewritePlaylist(text: String, sid: String, base: String): String {
        val out = mutableListOf<String>()
        for (line0 in text.split('\n')) {
            var line = line0.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                out.add(mediaPath(sid, resolveUri(base, trimmed)))
                continue
            }
            val m = Regex("URI=\"([^\"]+)\"").find(line)
            if (m != null) {
                val target = resolveUri(base, m.groupValues[1])
                line = line.substring(0, m.range.first) +
                    "URI=\"" + mediaPath(sid, target) + "\"" +
                    line.substring(m.range.last + 1)
            }
            out.add(line)
        }
        return out.joinToString("\n") + "\n"
    }

    private fun b64e(s: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun b64d(s: String): String {
        val padded = s + "=".repeat((4 - s.length % 4) % 4)
        return String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
    }
}
