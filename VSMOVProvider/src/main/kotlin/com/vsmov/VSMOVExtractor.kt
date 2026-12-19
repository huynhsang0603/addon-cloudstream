package com.vsmov

import android.util.LruCache
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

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

        val embedOrigin = Regex("https?://[^/]+").find(cleanEmbed)?.value ?: "https://vsmov.com"

        // 1. Lấy link trực tiếp cho mọi subdomain (*.streamvsmov.com / *.vsmov.com)
        var validDirectM3u8 = masterUrl?.trim().orEmpty()
        if (!validDirectM3u8.startsWith("http") && cleanEmbed.contains("vsmov.com") && cleanEmbed.contains("/video/")) {
            val candidateUrl = cleanEmbed.substringBefore("?").trimEnd('/')
                .replaceFirst("/video/", "/stream/") + "/master.m3u8"
            try {
                val testRes = app.get(
                    candidateUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Origin" to embedOrigin,
                        "Referer" to "$embedOrigin/"
                    ),
                    timeout = 4L
                ).text

                if (testRes.contains("#EXTM3U")) {
                    validDirectM3u8 = candidateUrl
                }
            } catch (_: Exception) {
            }
        }

        return try {
            var hasEmitted = false

            // 2. NGUỒN 1: Tải đa luồng trực tiếp trên thiết bị
            if (validDirectM3u8.startsWith("http")) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName [Đa luồng]",
                    url = validDirectM3u8,
                    referer = cleanEmbed,
                    useLocalMulti = true,
                    callback = callback
                )
                hasEmitted = true
            }

            // 3. BÓC PHỤ ĐỀ (.vtt / .srt) TỪ TRANG NHÚNG
            val pageHeaders = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )

            try {
                val rawHtml = app.get(cleanEmbed, headers = pageHeaders, timeout = 3L).text
                if (rawHtml.isNotBlank()) {
                    val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                    val html = "$rawHtml\n$unpacked".replace("\\/", "/")
                    extractSubtitlesFromText(html, cleanEmbed, embedOrigin, subtitleCallback, seenSubs)
                }
            } catch (_: Exception) {
            }

            // Thoát ngay nếu đã có link trực tiếp, tránh đợi WebView 12 giây
            if (hasEmitted) return true

            // 4. NGUỒN 2: WebView chạy trực tiếp dự phòng
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?:streamvsmov\.com/stream/[^"'\s]+/master\.m3u8|\.(?:m3u8|mp4|mpd)(?:\?|$))"""),
                useOkhttp = false,
                timeout = 12_000L
            )
            val response = app.get(cleanEmbed, headers = pageHeaders, interceptor = resolver)
            val finalUrl = response.url

            if (finalUrl.isNotBlank() && finalUrl != cleanEmbed &&
                (finalUrl.contains(".m3u8", true) || finalUrl.contains(".mp4", true) || finalUrl.contains(".mpd", true))
            ) {
                val distinctWebViewUrl = if (finalUrl.contains("#")) finalUrl else "$finalUrl#webview"
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName [WebView]",
                    url = distinctWebViewUrl,
                    referer = cleanEmbed,
                    useLocalMulti = false,
                    callback = callback
                )
                return true
            }

            loadExtractor(cleanEmbed, "$mainUrl/", subtitleCallback, callback)
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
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

            val isNew = synchronized(seenSubs) { seenSubs.add(subUrl) }
            if (isNew) {
                val langName = when {
                    subUrl.contains("eng", ignoreCase = true) || subUrl.contains("_en", ignoreCase = true) -> "English"
                    subUrl.contains("chi", ignoreCase = true) || subUrl.contains("zh", ignoreCase = true) -> "Tiếng Trung"
                    subUrl.contains("kor", ignoreCase = true) || subUrl.contains("_ko", ignoreCase = true) -> "Tiếng Hàn"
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
        val embedOrigin = Regex("https?://[^/]+").find(referer.trim())?.value ?: "https://vsmov.com"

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
                "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
                "Origin" to embedOrigin,
                "Referer" to referer.trim(),
                "Connection" to "keep-alive"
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
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 8
            maxRequestsPerHost = 4
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val segmentCache = object : LruCache<String, ByteArray>(16 * 1024 * 1024) {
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
                    val clientSock = socket.accept().apply { tcpNoDelay = true }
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
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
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
        val bytes = fetchBytes(m3u8Url, referer)
        if (bytes == null) {
            sendEmpty(sock, 502)
            return
        }

        val text = String(bytes, Charsets.UTF_8)
        val baseUrl = m3u8Url.substringBeforeLast("/") + "/"
        val originUrl = Regex("https?://[^/]+").find(m3u8Url)?.value ?: ""
        val encR = URLEncoder.encode(referer, "UTF-8")
        val segmentUrls = mutableListOf<String>()

        val rewritten = text.lines().joinToString("\n") { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) {
                rawLine
            } else if (line.startsWith("#")) {
                val uriMatch = Regex("""URI="([^"]+)"""").find(rawLine)
                if (uriMatch != null) {
                    val rawKey = uriMatch.groupValues[1]
                    val absKey = when {
                        rawKey.startsWith("http", ignoreCase = true) -> rawKey
                        rawKey.startsWith("/") -> "$originUrl$rawKey"
                        else -> "$baseUrl$rawKey"
                    }
                    val proxiedKey = "http://127.0.0.1:$localPort/seg?u=${URLEncoder.encode(absKey, "UTF-8")}&r=$encR"
                    rawLine.replace(uriMatch.value, """URI="$proxiedKey"""")
                } else {
                    rawLine
                }
            } else {
                val absUrl = when {
                    line.startsWith("http", ignoreCase = true) -> line
                    line.startsWith("/") -> "$originUrl$line"
                    else -> "$baseUrl$line"
                }
                val encU = URLEncoder.encode(absUrl, "UTF-8")
                if (absUrl.contains(".m3u8", ignoreCase = true)) {
                    "http://127.0.0.1:$localPort/m3u8?u=$encU&r=$encR"
                } else {
                    segmentUrls.add(absUrl)
                    "http://127.0.0.1:$localPort/seg?u=$encU&r=$encR"
                }
            }
        }

                val firstTwo = segmentUrls.take(2)
        cancelStalePrefetches(firstTwo.toSet())
        prefetchJob?.cancel()
        if (firstTwo.isNotEmpty()) {
            prefetchJob = scope.launch {
                firstTwo.forEach { launch { loadShared(it, referer) } }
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
    private fun serveSegment(sock: Socket, segUrl: String, referer: String, rangeHeader: String?) {
       updatePrefetch(segUrl, 1, referer)


        val cached = segmentCache.get(segUrl)
        if (cached != null) {
            writeCachedResponse(sock, cached, rangeHeader)
            return
        }

        val pendingJob = jobs[segUrl]
        if (pendingJob != null) {
            val data = runBlocking { pendingJob.await() }
            if (data != null) {
                writeCachedResponse(sock, data, rangeHeader)
                return
            }
        }

        streamDirectAndCache(sock, segUrl, referer, rangeHeader)
    }

    private fun writeCachedResponse(sock: Socket, data: ByteArray, rangeHeader: String?) {
        val total = data.size
        val start = rangeHeader?.substringAfter("bytes=", "")?.substringBefore("-")?.toIntOrNull() ?: 0
        val endReq = rangeHeader?.substringAfter("-", "")?.toIntOrNull()

        if (start > 0 || endReq != null) {
            val safeStart = start.coerceIn(0, (total - 1).coerceAtLeast(0))
            val safeEnd = (endReq ?: (total - 1)).coerceIn(safeStart, (total - 1).coerceAtLeast(0))
            val slice = data.copyOfRange(safeStart, safeEnd + 1)
            val header = "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Range: bytes $safeStart-$safeEnd/$total\r\n" +
                "Content-Length: ${slice.size}\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Connection: close\r\n\r\n"
            val out = sock.getOutputStream()
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(slice)
            out.flush()
        } else {
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Length: $total\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Connection: close\r\n\r\n"
            val out = sock.getOutputStream()
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(data)
            out.flush()
        }
    }

    private fun streamDirectAndCache(sock: Socket, url: String, referer: String, rangeHeader: String?) {
        try {
                       val cleanOrigin = Regex("https?://[^/]+").find(referer.trim())?.value ?: "https://vsmov.com"
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "*/*")
                .header("Origin", cleanOrigin)
                .header("Referer", "$cleanOrigin/")

            if (!rangeHeader.isNullOrBlank()) {
                reqBuilder.header("Range", rangeHeader)
            }

            client.newCall(reqBuilder.build()).execute().use { res ->
                val body = res.body
                if (!res.isSuccessful || body == null) {
                    sendEmpty(sock, 502)
                    return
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

                val canCache = rangeHeader.isNullOrBlank() && contentLength in 1..(8 * 1024 * 1024)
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
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun loadShared(url: String, referer: String): ByteArray? {
        segmentCache.get(url)?.let { return it }
        val newDeferred = CompletableDeferred<ByteArray?>()
        jobs.putIfAbsent(url, newDeferred)?.let { existing ->
            return existing.await()
        }
        return try {
            val result = fetchBytes(url, referer)
            if (result != null) {
                segmentCache.put(url, result)
            }
            result
        } finally {
            newDeferred.complete(segmentCache.get(url))
            jobs.remove(url)
        }
    }

       private fun updatePrefetch(activeUrl: String, count: Int, ref: String) {
        val m = Regex("""(\d+)(\.(?:ts|png|jpg|m4s).*)$""", RegexOption.IGNORE_CASE).find(activeUrl) ?: return
        val num = m.groupValues[1]
        val next = (1..count).mapNotNull { i ->
            num.toLongOrNull()?.let { "${activeUrl.substring(0, m.range.first)}${(it + i).toString().padStart(num.length, '0')}${m.groupValues[2]}" }
        }
        cancelStalePrefetches((next + activeUrl).toSet())
        prefetchJob?.cancel()
        prefetchJob = scope.launch { next.filter { segmentCache.get(it) == null && !jobs.containsKey(it) }.forEach { launch { loadShared(it, ref) } } }
    }

    private fun cancelStalePrefetches(keepSet: Set<String>) {
        for (call in client.dispatcher.runningCalls() + client.dispatcher.queuedCalls()) {
            val callUrl = call.request().url.toString()
            if (call.request().tag() == "prefetch" && callUrl !in keepSet) call.cancel()
        }
    }


        private fun fetchBytes(url: String, referer: String): ByteArray? {
        return try {
            val cleanOrigin = Regex("https?://[^/]+").find(referer.trim())?.value ?: "https://vsmov.com"
            val req = Request.Builder()
                .url(url)
                .tag("prefetch")
                .header("User-Agent", UA)
                .header("Accept", "*/*")
                .header("Origin", cleanOrigin)
                .header("Referer", "$cleanOrigin/")
                .build()

            client.newCall(req).execute().use { res ->
                if (res.isSuccessful) res.body?.bytes() else null
            }
        } catch (_: Exception) {
            null
        }
    }


    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                k to v
            } else null
        }.toMap()
    }

    private fun sendEmpty(sock: Socket, code: Int) {
        try {
            val resp = "HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
        }
    }
}

