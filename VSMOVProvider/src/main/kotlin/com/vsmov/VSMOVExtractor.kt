package com.vsmov

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder

object VSMOVExtractor {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    // THAY ĐƯỜNG DẪN RENDER CỦA BẠN VÀO ĐÂY (giữ nguyên đuôi /proxy)
    private const val RENDER_PROXY = "https://hsl-chong-lag.onrender.com/proxy"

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

        // 1. Lấy link trực tiếp (ưu tiên masterUrl truyền vào, hoặc tự ghép từ /video/ -> /stream/)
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
                        "Referer" to cleanEmbed
                    ),
                    timeout = 5L
                ).text
                if (testRes.contains("#EXTM3U")) {
                    validDirectM3u8 = candidateUrl
                }
            } catch (_: Exception) {
            }
        }

        return try {
            var hasEmitted = false

            // 2. NGUỒN 1 (Chính - Hút đa luồng qua Render Proxy): Kèm đầy đủ Origin & Referer
            if (validDirectM3u8.startsWith("http")) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName [Render]",
                    url = validDirectM3u8,
                    referer = cleanEmbed,
                    useRenderProxy = true,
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
                val rawHtml = app.get(cleanEmbed, headers = pageHeaders, timeout = 4L).text
                if (rawHtml.isNotBlank()) {
                    val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                    val html = "$rawHtml\n$unpacked".replace("\\/", "/")
                    extractSubtitlesFromText(html, cleanEmbed, embedOrigin, subtitleCallback, seenSubs)
                }
            } catch (_: Exception) {
            }

            // 4. NGUỒN 2 (Dự phòng - WebView): Giữ lại để chuyển qua lại khi Render đang ngủ hoặc lỗi
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?:vsmov\.com/stream/[^"'\s]+/master\.m3u8|\.(?:m3u8|mp4|mpd)(?:\?|$))"""),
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
                    useRenderProxy = false,
                    callback = callback
                )
                return true
            }

            if (hasEmitted) return true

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
        useRenderProxy: Boolean,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http")) return

        val isExplicitMp4 = cleanUrl.contains(".mp4", ignoreCase = true)
        val linkType = if (isExplicitMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8

        val embedOrigin = Regex("https?://[^/]+").find(referer.trim())?.value ?: "https://vsmov.com"

        // Nếu bật Render Proxy -> Bọc URL kèm Origin & Referer để Python hút đa luồng
        val finalStreamUrl = if (useRenderProxy && RENDER_PROXY.startsWith("http")) {
            val encU = URLEncoder.encode(cleanUrl, "UTF-8")
            val encO = URLEncoder.encode(embedOrigin, "UTF-8")
            val encR = URLEncoder.encode(referer.trim(), "UTF-8")
            "$RENDER_PROXY?u=$encU&o=$encO&r=$encR"
        } else {
            cleanUrl
        }

        val streamHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
            "Origin" to embedOrigin,
            "Referer" to referer.trim(),
            "Connection" to "keep-alive"
        )

        callback.invoke(
            newExtractorLink(
                source = sourceName,
                name = "$sourceName - $serverName",
                url = finalStreamUrl,
                type = linkType
            ) {
                this.referer = referer.trim()
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }
}
