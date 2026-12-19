package com.vsmov

import android.util.LruCache
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object VSMOVExtractor {
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 9; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    suspend fun extractStream(
        mainUrl: String,
        sourceName: String,
        masterUrl: String? = null,
        embedUrl: String?,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seenSubs: MutableSet<String> = mutableSetOf()
    ): Boolean {
        val cleanEmbed = embedUrl?.trim().orEmpty()
        if (!cleanEmbed.startsWith("http")) return false

        val embedOrigin = extractOrigin(cleanEmbed)

        var validDirectM3u8 = masterUrl?.trim().orEmpty()
        if (!validDirectM3u8.startsWith("http") && cleanEmbed.contains("vsmov.com") && cleanEmbed.contains("/video/")) {
            val candidateUrl = cleanEmbed.substringBefore("?").trimEnd('/')
                .replaceFirst("/video/", "/stream/") + "/master.m3u8"
            try {
                val res = app.get(
                    candidateUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Origin" to embedOrigin,
                        "Referer" to cleanEmbed
                    ),
                    timeout = 5L
                )
                if (res.code == 200 && res.text.contains("#EXTM3U")) {
                    validDirectM3u8 = res.url.takeIf { it.startsWith("http") } ?: candidateUrl
                }
            } catch (_: Exception) {
            }
        }

        return try {
            var hasEmitted = false

            if (validDirectM3u8.startsWith("http")) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName [Proxy Tối Ưu]",
                    url = validDirectM3u8,
                    referer = cleanEmbed,
                    useLocalMulti = true,
                    callback = callback
                )
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName [Gốc]",
                    url = validDirectM3u8,
                    referer = cleanEmbed,
                    useLocalMulti = false,
                    callback = callback
                )
                hasEmitted = true
            }

            val pageHeaders = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )

            try {
                val rawHtml = app.get(cleanEmbed, headers = pageHeaders, timeout = 4L).text
                if (rawHtml.isNotBlank() && rawHtml.length < 300_000) {
                    val unpacked = if (rawHtml.contains("eval(function(p,a,c,k,e,d)")) {
                        JsUnpacker(rawHtml).unpack() ?: ""
                    } else ""
                    val combined = if (unpacked.isNotEmpty()) "$rawHtml\n$unpacked" else rawHtml
                    extractSubtitlesFromText(
                        combined.replace("\\/", "/"),
                        cleanEmbed,
                        embedOrigin,
                        subtitleCallback,
                        seenSubs
                    )
                }
            } catch (_: Exception) {
            }

            if (hasEmitted) return true

            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?:streamvsmov\.com/stream/[^"'\s]+/master\.m3u8|\.(?:m3u8|mp4|mpd)(?:\?|$))"""),
                useOkhttp = false,
                timeout = 10_000L
            )
            val response = app.get(cleanEmbed, headers = pageHeaders, interceptor = resolver)
            val finalUrl = response.url

            if (finalUrl.isNotBlank() && finalUrl != cleanEmbed &&
                (finalUrl.contains(".m3u8", true) || finalUrl.contains(".mp4", true) || finalUrl.contains(".mpd", true))
            ) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName [Proxy]",
                    url = finalUrl,
                    referer = cleanEmbed,
                    useLocalMulti = !finalUrl.contains(".mp4", true),
                    callback = callback
                )
                return true
            }

            loadExtractor(cleanEmbed, "$mainUrl/", subtitleCallback, callback)
        } catch (e: Exception) {
            false
        }
    }

    private fun extractOrigin(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd == -1) return "https://vsmov.com"
        val pathStart = url.indexOf('/', schemeEnd + 3)
        return if (pathStart == -1) url else url.substring(0, pathStart)
    }

    private suspend fun extractSubtitlesFromText(
        content: String,
        referenceUrl: String,
        host: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        seenSubs: MutableSet<String>
    ) {
        val subRegex = Regex("""["']([^"'\s<>\\]+\.(?:vtt|srt)(?:\?[^"'\s<>\\]*)?)["']""", RegexOption.IGNORE_CASE)
        val embedBase = referenceUrl.substringBefore("?").trimEnd('/')

        for (match in subRegex.findAll(content)) {
            val rawPath = match.groupValues.getOrNull(1)?.trim() ?: continue
            val subUrl = when {
                rawPath.startsWith("http", ignoreCase = true) -> rawPath
                rawPath.startsWith("//") -> "https:$rawPath"
                rawPath.startsWith("/") -> "$host$rawPath"
                else -> "$embedBase/$rawPath"
            }

            if (synchronized(seenSubs) { seenSubs.add(subUrl) }) {
                val langName = when {
                    subUrl.contains("eng", true) || subUrl.contains("_en", true) -> "English"
                    subUrl.contains("chi", true) || subUrl.contains("zh", true) -> "Tiếng Trung"
                    subUrl.contains("kor", true) || subUrl.contains("_ko", true) -> "Tiếng Hàn"
                    else -> "Tiếng Việt"
                }
                subtitleCallback.invoke(newSubtitleFile(lang = langName, url = subUrl))
            }
        }
    }

    private suspend fun emitLink(
        sourceName: String,
        serverName: String,
        url: String,
        referer: String,
        useLocalMulti: Boolean,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http")) return

        val isExplicitMp4 = cleanUrl.contains(".mp4", ignoreCase = true)
        val linkType = if (isExplicitMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
        val embedOrigin = extractOrigin(referer.trim())

        val finalStreamUrl = if (useLocalMulti && !isExplicitMp4) {
            LocalHlsPool.wrapUrl(cleanUrl, referer.trim())
        } else {
            cleanUrl
        }

        val streamHeaders = if (useLocalMulti && !isExplicitMp4) {
            mapOf("User-Agent" to USER_AGENT)
        } else {
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "*/*",
                "Origin" to embedOrigin,
                "Referer" to referer.trim()
            )
        }

        callback.invoke(
            newExtractorLink(
                source = sourceName,
                name = "$sourceName - $serverName",
                url = finalStreamUrl,
                type = linkType
            ) {
                this.referer = if (useLocalMulti && !isExplicitMp4) "" else referer.trim()
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }
}

object LocalHlsPool {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 9; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private const val MAX_RAM_CACHE_BYTES = 2 * 1024 * 1024 + 512 * 1024
    private const val MAX_SINGLE_SEG_CACHE = 1536 * 1024
    private const val MIN_SPLIT_SIZE = 300 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 6
            maxRequestsPerHost = 4
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(3, 20, TimeUnit.SECONDS))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val segmentCache = object : LruCache<String, ByteArray>(MAX_RAM_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    private val jobs = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()
    private var prefetchJob: Job? = null
    private var serverSocket: ServerSocket? = null
    private var localPort: Int = 0

    @Synchronized
    private fun ensureStarted(): Int {
        if (serverSocket != null && !serverSocket!!.isClosed && localPort > 0) {
            return localPort
        }
        val socket = ServerSocket(0)
        serverSocket = socket
        localPort = socket.localPort

        scope.launch {
            while (!socket.isClosed) {
                try {
                    val clientSock = socket.accept().apply {
                        tcpNoDelay = true
                        soTimeout = 15_000
                    }
                    launch { handleClient(clientSock) }
                } catch (_: Exception) {
                    break
                }
            }
        }
        return localPort
    }

    fun wrapUrl(m3u8Url: String, referer: String): String {
        val port = ensureStarted()
        val encU = URLEncoder.encode(m3u8Url, "UTF-8")
        val encR = URLEncoder.encode(referer, "UTF-8")
        return "http://127.0.0.1:$port/m3u8?u=$encU&r=$encR"
    }

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream()), 2048)
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                var rangeHeader: String? = null
                var line: String?
                while (reader.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                    if (line!!.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line!!.substringAfter(":").trim()
                    }
                }

                val pathAndQuery = parts[1]
                val queryStr = pathAndQuery.substringAfter("?", "")
                val params = parseQuery(queryStr)
                val targetUrl = params["u"] ?: return
                val referer = params["r"] ?: "https://vsmov.com"

                if (pathAndQuery.startsWith("/m3u8")) {
                    serveM3u8(s, targetUrl, referer)
                } else if (pathAndQuery.startsWith("/seg")) {
                    serveSegment(s, targetUrl, referer, rangeHeader)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun serveM3u8(sock: Socket, m3u8Url: String, referer: String) {
        val fetched = fetchWithFinalUrl(m3u8Url, referer, retries = 2)
        if (fetched == null) {
            sendEmpty(sock, 502)
            return
        }

        val (bytes, actualUrl) = fetched
        val text = String(bytes, Charsets.UTF_8)
        if (!text.contains("#EXTM3U")) {
            sendEmpty(sock, 502)
            return
        }

        val baseUrl = actualUrl.substringBeforeLast("/") + "/"
        val originUrl = extractOrigin(actualUrl)
        val encR = URLEncoder.encode(referer, "UTF-8")
        val segmentUrls = mutableListOf<String>()

        val rewritten = text.lines().joinToString("\n") { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) {
                rawLine
            } else if (line.startsWith("#")) {
                val uriIdx = rawLine.indexOf("URI=\"")
                if (uriIdx != -1) {
                    val endIdx = rawLine.indexOf('"', uriIdx + 5)
                    if (endIdx != -1) {
                        val rawKey = rawLine.substring(uriIdx + 5, endIdx)
                        val absKey = resolveUrl(rawKey, baseUrl, originUrl)
                        val proxiedKey = "http://127.0.0.1:$localPort/seg?u=${URLEncoder.encode(absKey, "UTF-8")}&r=$encR"
                        rawLine.substring(0, uriIdx + 5) + proxiedKey + rawLine.substring(endIdx)
                    } else rawLine
                } else rawLine
            } else {
                val absUrl = resolveUrl(line, baseUrl, originUrl)
                val encU = URLEncoder.encode(absUrl, "UTF-8")
                if (absUrl.contains(".m3u8", ignoreCase = true)) {
                    "http://127.0.0.1:$localPort/m3u8?u=$encU&r=$encR"
                } else {
                    segmentUrls.add(absUrl)
                    "http://127.0.0.1:$localPort/seg?u=$encU&r=$encR"
                }
            }
        }

        val firstOne = segmentUrls.take(1)
        cancelStalePrefetches(firstOne.toSet())
        prefetchJob?.cancel()
        if (firstOne.isNotEmpty()) {
            prefetchJob = scope.launch {
                loadShared(firstOne[0], referer)
            }
        }

        val outBytes = rewritten.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/vnd.apple.mpegurl\r\n" +
            "Content-Length: ${outBytes.size}\r\n" +
            "Connection: close\r\n\r\n"

        val out = sock.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(outBytes)
        out.flush()
    }

    private fun resolveUrl(path: String, baseUrl: String, originUrl: String): String {
        return when {
            path.startsWith("http", ignoreCase = true) -> path
            path.startsWith("//") -> "https:$path"
            path.startsWith("/") -> "$originUrl$path"
            else -> "$baseUrl$path"
        }
    }

    private fun serveSegment(sock: Socket, segUrl: String, referer: String, rangeHeader: String?) {
        updatePrefetch(segUrl, 1, referer)

        val cached = segmentCache.get(segUrl)
        if (cached != null) {
            writeCachedResponse(sock, cached, rangeHeader)
            return
        }

        val pendingJob = jobs[segUrl]
        if (pendingJob != null) {
            val data = runBlocking { withTimeoutOrNull(8000) { pendingJob.await() } }
            if (data != null) {
                writeCachedResponse(sock, data, rangeHeader)
                return
            }
        }

        if (rangeHeader.isNullOrBlank()) {
            val multiData = runBlocking { loadShared(segUrl, referer) }
            if (multiData != null) {
                writeCachedResponse(sock, multiData, null)
                return
            }
        }

        streamDirectFallback(sock, segUrl, referer, rangeHeader)
    }
    private fun writeCachedResponse(sock: Socket, data: ByteArray, rangeHeader: String?) {
        val total = data.size
        val start = rangeHeader?.substringAfter("bytes=", "")?.substringBefore("-")?.toIntOrNull() ?: 0
        val endReq = rangeHeader?.substringAfter("-", "")?.toIntOrNull()

        val out = sock.getOutputStream()
        if (start > 0 || endReq != null) {
            val safeStart = start.coerceIn(0, (total - 1).coerceAtLeast(0))
            val safeEnd = (endReq ?: (total - 1)).coerceIn(safeStart, (total - 1).coerceAtLeast(0))
            val length = safeEnd - safeStart + 1
            val header = "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Range: bytes $safeStart-$safeEnd/$total\r\n" +
                "Content-Length: $length\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(data, safeStart, length)
        } else {
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Length: $total\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(data)
        }
        out.flush()
    }

    private suspend fun downloadSegmentMultiRange(url: String, referer: String): ByteArray? = coroutineScope {
        val origin = extractOrigin(referer)
        try {
            val probeReq = Request.Builder()
                .url(url)
                .tag("active")
                .header("User-Agent", UA)
                .header("Origin", origin)
                .header("Referer", referer)
                .header("Range", "bytes=0-0")
                .build()

            var totalSize = -1
            var supportsRange = false

            client.newCall(probeReq).execute().use { res ->
                if (res.code == 206) {
                    val cr = res.header("Content-Range")
                    totalSize = cr?.substringAfterLast("/")?.toIntOrNull() ?: -1
                    supportsRange = totalSize > 0
                } else if (res.isSuccessful) {
                    val len = res.body?.contentLength()?.toInt() ?: -1
                    if (len in 1..MAX_SINGLE_SEG_CACHE) {
                        return@coroutineScope res.body?.bytes()
                    }
                    return@coroutineScope null
                }
            }

            if (supportsRange && totalSize in MIN_SPLIT_SIZE..MAX_SINGLE_SEG_CACHE) {
                val mid = totalSize / 2
                val part1Deferred = async(Dispatchers.IO) {
                    fetchRangePart(url, referer, origin, 0, mid - 1)
                }
                val part2Deferred = async(Dispatchers.IO) {
                    fetchRangePart(url, referer, origin, mid, totalSize - 1)
                }

                val p1 = part1Deferred.await()
                val p2 = part2Deferred.await()

                if (p1 != null && p2 != null && (p1.size + p2.size) == totalSize) {
                    val merged = ByteArray(totalSize)
                    System.arraycopy(p1, 0, merged, 0, p1.size)
                    System.arraycopy(p2, 0, merged, p1.size, p2.size)
                    return@coroutineScope merged
                }
            }
        } catch (_: Exception) {
        }

        return@coroutineScope fetchWithFinalUrl(url, referer, retries = 2)?.first
    }

    private fun fetchRangePart(url: String, referer: String, origin: String, start: Int, end: Int): ByteArray? {
        for (attempt in 0..1) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .tag("active")
                    .header("User-Agent", UA)
                    .header("Origin", origin)
                    .header("Referer", referer)
                    .header("Range", "bytes=$start-$end")
                    .build()

                client.newCall(req).execute().use { res ->
                    if (res.code == 206 || res.isSuccessful) {
                        return res.body?.bytes()
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun streamDirectFallback(sock: Socket, url: String, referer: String, rangeHeader: String?) {
        val origin = extractOrigin(referer)
        for (attempt in 0..1) {
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .tag("active")
                    .header("User-Agent", UA)
                    .header("Accept", "*/*")
                    .header("Origin", origin)
                    .header("Referer", referer)

                if (!rangeHeader.isNullOrBlank()) {
                    reqBuilder.header("Range", rangeHeader)
                }

                client.newCall(reqBuilder.build()).execute().use { res ->
                    val body = res.body
                    if (!res.isSuccessful || body == null) {
                        if (attempt == 1) sendEmpty(sock, 502)
                        return@use
                    }

                    val statusLine = if (res.code == 206) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n"
                    val contentLength = body.contentLength()
                    val contentRange = res.header("Content-Range")

                    val headerBuilder = StringBuilder(statusLine)
                        .append("Content-Type: video/mp2t\r\n")
                        .append("Accept-Ranges: bytes\r\n")
                    if (contentRange != null) headerBuilder.append("Content-Range: $contentRange\r\n")
                    if (contentLength >= 0) headerBuilder.append("Content-Length: $contentLength\r\n")
                    headerBuilder.append("Connection: close\r\n\r\n")

                    val out = sock.getOutputStream()
                    out.write(headerBuilder.toString().toByteArray(Charsets.UTF_8))
                    out.flush()

                    val canCache = rangeHeader.isNullOrBlank() && contentLength in 1..MAX_SINGLE_SEG_CACHE
                    val cacheBuffer = if (canCache) ByteArrayOutputStream(contentLength.toInt()) else null

                    body.byteStream().use { input ->
                        val buf = ByteArray(16384)
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read)
                            cacheBuffer?.write(buf, 0, read)
                        }
                        out.flush()
                    }

                    if (cacheBuffer != null) {
                        segmentCache.put(url, cacheBuffer.toByteArray())
                    }
                    return
                }
            } catch (_: Exception) {
                if (attempt == 1) sendEmpty(sock, 502)
            }
        }
    }

        private suspend fun loadShared(url: String, referer: String): ByteArray? {
        segmentCache.get(url)?.let { return it }
        val newDeferred = CompletableDeferred<ByteArray?>()
        jobs.putIfAbsent(url, newDeferred)?.let { existing ->
            return existing.await()
        }
        return try {
            val result = downloadSegmentMultiRange(url, referer)
            if (result != null && result.size <= MAX_SINGLE_SEG_CACHE) {
                segmentCache.put(url, result)
            }
            newDeferred.complete(result)
            result
        } catch (_: Exception) {
            newDeferred.complete(null)
            null
        } finally {
            jobs.remove(url)
        }
    }

    private fun updatePrefetch(activeUrl: String, count: Int, ref: String) {
        val m = Regex("""(\d+)(\.(?:ts|png|jpg|m4s).*)$""", RegexOption.IGNORE_CASE).find(activeUrl) ?: return
        val num = m.groupValues[1]
        val next = (1..count).mapNotNull { i ->
            num.toLongOrNull()?.let {
                "${activeUrl.substring(0, m.range.first)}${(it + i).toString().padStart(num.length, '0')}${m.groupValues[2]}"
            }
        }
        cancelStalePrefetches((next + activeUrl).toSet())
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            for (nextUrl in next) {
                if (segmentCache.get(nextUrl) == null && !jobs.containsKey(nextUrl)) {
                    loadShared(nextUrl, ref)
                }
            }
        }
    }

    private fun cancelStalePrefetches(keepSet: Set<String>) {
        for (call in client.dispatcher.runningCalls() + client.dispatcher.queuedCalls()) {
            val callUrl = call.request().url.toString()
            if (call.request().tag() == "prefetch" && callUrl !in keepSet) {
                call.cancel()
            }
        }
    }

    private fun fetchWithFinalUrl(url: String, referer: String, retries: Int = 1): Pair<ByteArray, String>? {
        val origin = extractOrigin(referer)
        for (attempt in 0..retries) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .tag("prefetch")
                    .header("User-Agent", UA)
                    .header("Accept", "*/*")
                    .header("Origin", origin)
                    .header("Referer", referer)
                    .build()

                client.newCall(req).execute().use { res ->
                    if (res.isSuccessful) {
                        val bytes = res.body?.bytes()
                        if (bytes != null && bytes.isNotEmpty()) {
                            return bytes to res.request.url.toString()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun extractOrigin(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd == -1) return "https://vsmov.com"
        val pathStart = url.indexOf('/', schemeEnd + 3)
        return if (pathStart == -1) url else url.substring(0, pathStart)
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val result = HashMap<String, String>(2)
        var start = 0
        while (start < query.length) {
            val amp = query.indexOf('&', start)
            val end = if (amp == -1) query.length else amp
            val eq = query.indexOf('=', start)
            if (eq in (start + 1) until end) {
                val k = URLDecoder.decode(query.substring(start, eq), "UTF-8")
                val v = URLDecoder.decode(query.substring(eq + 1, end), "UTF-8")
                result[k] = v
            }
            start = end + 1
        }
        return result
    }

    private fun sendEmpty(sock: Socket, code: Int) {
        try {
            val resp = "HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
            sock.getOutputStream().flush()
        } catch (_: Exception) {
        }
    }
}

