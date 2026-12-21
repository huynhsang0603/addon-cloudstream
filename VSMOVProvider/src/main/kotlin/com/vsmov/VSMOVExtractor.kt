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
        LocalHlsPool.clear()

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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val KEY_URI_REGEX = Regex("""URI="([^"]+)"""")

    private val isLowRamDevice: Boolean by lazy {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        maxHeapMb <= 192L
    }

    private val client = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = if (isLowRamDevice) 2 else 3 })
        .connectionPool(ConnectionPool(3, 30, TimeUnit.SECONDS))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val cache = object : LruCache<String, ByteArray>(
        if (isLowRamDevice) 5 * 1024 * 1024 else 10 * 1024 * 1024
    ) {
        override fun sizeOf(k: String, v: ByteArray) = v.size
    }

    private val inflight = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()

    private var srv: ServerSocket? = null
    private var port = 0
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    @Synchronized
    private fun ensureStarted(): Int {
        if (srv != null && !srv!!.isClosed && port > 0) return port
        val socket = ServerSocket(0)
        srv = socket
        port = socket.localPort

        scope.launch {
            while (!socket.isClosed) {
                try {
                    val clientSock = socket.accept()
                    launch { handleClient(clientSock) }
                } catch (_: Exception) {
                    break
                }
            }
        }
        return port
    }

        private fun isEveningPeak(): Boolean {
        val cal = java.util.Calendar.getInstance()
        val minutes = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        return minutes >= 18 * 60 + 30
    }

    fun wrapUrl(m3u8Url: String, referer: String, forceProxy: Boolean = true): String {
        if (!forceProxy && !isEveningPeak()) return m3u8Url
        val localPort = ensureStarted()
        val encU = URLEncoder.encode(m3u8Url, "UTF-8")
        val encR = URLEncoder.encode(referer, "UTF-8")
        return "http://127.0.0.1:$localPort/m3u8?u=$encU&r=$encR"
    }
    fun clear() {
        inflight.values.forEach { it.cancel() }
        inflight.clear()
        cache.evictAll()
    }


    private fun handleClient(sock: Socket) {
        sock.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val pathAndQuery = parts[1]
                val params = parseQuery(pathAndQuery.substringAfter("?", ""))
                val targetUrl = params["u"] ?: return
                val referer = params["r"] ?: "https://vsmov.com"

                if (pathAndQuery.startsWith("/m3u8")) {
                    serveM3u8(s, targetUrl, referer)
                } else if (pathAndQuery.startsWith("/seg")) {
                    serveSegment(s, targetUrl, referer)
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
            when {
                line.isEmpty() -> rawLine
                line.startsWith("#") -> {
                    if (rawLine.contains("URI=\"")) {
                        KEY_URI_REGEX.replace(rawLine) { m ->
                            val absKey = resolveRel(m.groupValues[1], baseUrl, originUrl)
                            """URI="http://127.0.0.1:$port/seg?u=${URLEncoder.encode(absKey, "UTF-8")}&r=$encR""""
                        }
                    } else rawLine
                }
                else -> {
                    val absUrl = resolveRel(line, baseUrl, originUrl)
                    val encU = URLEncoder.encode(absUrl, "UTF-8")
                    if (absUrl.contains(".m3u8", ignoreCase = true)) {
                        "http://127.0.0.1:$port/m3u8?u=$encU&r=$encR"
                    } else {
                        segmentUrls.add(absUrl)
                        "http://127.0.0.1:$port/seg?u=$encU&r=$encR"
                    }
                }
            }
        }

        if (segmentUrls.isNotEmpty()) {
            prefetchList(segmentUrls.take(if (isLowRamDevice) 1 else 2), referer)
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

    private fun resolveRel(path: String, baseUrl: String, originUrl: String): String = when {
        path.startsWith("http", ignoreCase = true) -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> "$originUrl$path"
        else -> "$baseUrl$path"
    }

    private suspend fun fetchOrJoin(target: String, ref: String): ByteArray? {
        cache.get(target)?.let { return it }
        val promise = CompletableDeferred<ByteArray?>()
        inflight.putIfAbsent(target, promise)?.let { return it.await() }
        return try {
            fetchBytes(target, ref)?.also { cache.put(target, it) }.also { promise.complete(it) }
        } finally {
            inflight.remove(target)
        }
    }

    private fun serveSegment(sock: Socket, segUrl: String, referer: String) {
        val isJump = cache.get(segUrl) == null && !inflight.containsKey(segUrl)
        if (isJump) {
            inflight.keys.filter { it != segUrl }.forEach { inflight.remove(it)?.cancel() }
            client.dispatcher.cancelAll()
        }
        prefetchNextByPattern(segUrl, if (isLowRamDevice) 1 else 2, referer)

        val data = runBlocking { fetchOrJoin(segUrl, referer) }
        if (data == null) {
            sendEmpty(sock, 502)
            return
        }

        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp2t\r\n" +
            "Content-Length: ${data.size}\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"

        val out = sock.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(data)
        out.flush()
        cache.remove(segUrl)
    }

    private fun prefetchNextByPattern(currentUrl: String, count: Int, referer: String) {
        val match = Regex("""(\d+)(\.(?:ts|png|jpg|m4s).*)$""", RegexOption.IGNORE_CASE).find(currentUrl) ?: return
        val numStr = match.groupValues[1]
        val suffix = match.groupValues[2]
        val prefix = currentUrl.substring(0, match.range.first)
        val currentNum = numStr.toLongOrNull() ?: return

        val nextUrls = (1..count).map { offset ->
            val nextNumStr = (currentNum + offset).toString().padStart(numStr.length, '0')
            "$prefix$nextNumStr$suffix"
        }
        prefetchList(nextUrls, referer)
    }

    private fun prefetchList(urls: List<String>, referer: String) {
        for (url in urls) {
            if (cache.get(url) != null || inflight.containsKey(url)) continue
            scope.launch {
                fetchOrJoin(url, referer)
            }
        }
    }

    private fun fetchBytes(url: String, referer: String): ByteArray? {
        val origin = Regex("https?://[^/]+").find(referer)?.value ?: "https://vsmov.com"
        repeat(2) { attempt ->
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Accept", "*/*")
                    .header("Origin", origin)
                    .header("Referer", if (referer.endsWith("/")) referer else "$referer/")
                    .build()
                client.newCall(req).execute().use { res ->
                    if (res.isSuccessful) {
                        val raw = res.body?.bytes() ?: return null
                        return if (url.contains(".m3u8", ignoreCase = true)) raw else cleanTsBytes(raw)
                    }
                }
            } catch (_: Exception) {
            }
            if (attempt == 0) Thread.sleep(300L)
        }
        return null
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

    private fun cleanTsBytes(data: ByteArray): ByteArray {
        if (data.size < 376 || data[0] == 0x47.toByte()) return data
        for (pos in 1 until minOf(data.size - 188, 4096)) {
            if (data[pos] == 0x47.toByte() && data[pos + 188] == 0x47.toByte()) {
                return data.copyOfRange(pos, data.size)
            }
        }
        return data
    }

    private fun sendEmpty(sock: Socket, code: Int) {
        try {
            val resp = "HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
        }
    }
}

