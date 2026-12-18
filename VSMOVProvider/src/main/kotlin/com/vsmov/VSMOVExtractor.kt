package com.vsmov

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*

object VSMOVExtractor {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    suspend fun extractStream(
        mainUrl: String,
        sourceName: String,
        embedUrl: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seenSubs: MutableSet<String> = mutableSetOf()
    ): Boolean {
        val cleanUrl = embedUrl.trim()
        if (!cleanUrl.startsWith("http")) return false

        return try {
            // 1. NẾU ĐÃ LÀ LINK M3U8 / MP4 TRỰC TIẾP: Xuất thẳng luôn, không mở WebView
            if (cleanUrl.contains(".m3u8", ignoreCase = true) ||
                cleanUrl.contains(".mp4", ignoreCase = true) ||
                cleanUrl.contains(".mpd", ignoreCase = true)
            ) {
                emitLink(
                    sourceName = sourceName,
                    serverName = serverName,
                    url = cleanUrl,
                    referer = cleanUrl,
                    callback = callback
                )
                return true
            }

            // 2. DỰ PHÒNG KHI LÀ LINK EMBED (/video/...): Tách phụ đề + chạy WebViewResolver
            val embedHost = Regex("https?://[^/]+").find(cleanUrl)?.value ?: mainUrl
            val pageHeaders = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )

            try {
                val rawHtml = app.get(cleanUrl, headers = pageHeaders, timeout = 5L).text
                if (rawHtml.isNotBlank()) {
                    val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                    val html = "$rawHtml\n$unpacked".replace("\\/", "/")
                    extractSubtitlesFromText(html, cleanUrl, embedHost, subtitleCallback, seenSubs)
                }
            } catch (_: Exception) {
            }

            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?:streamvsmov\.com/stream/[^"'\s]+/master\.m3u8|\.(?:m3u8|mp4|mpd)(?:\?|$))"""),
                useOkhttp = false,
                timeout = 12_000L
            )
            val response = app.get(cleanUrl, headers = pageHeaders, interceptor = resolver)
            val finalUrl = response.url

            if (finalUrl.isNotBlank() && finalUrl != cleanUrl &&
                (finalUrl.contains(".m3u8", true) || finalUrl.contains(".mp4", true) || finalUrl.contains(".mpd", true))
            ) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName (Embed)",
                    url = finalUrl,
                    referer = cleanUrl,
                    callback = callback
                )
                return true
            }

            loadExtractor(cleanUrl, "$mainUrl/", subtitleCallback, callback)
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
        val subRegex = Regex("""["']([^"'\s<>\\]+\.(?:vtt|srt)(?:\?[^"'\s<>\\]*)?)["']""")
        val baseDir = referenceUrl.substringBeforeLast("/")

        for (match in subRegex.findAll(content)) {
            val rawPath = match.groupValues.getOrNull(1) ?: continue
            val subUrl = when {
                rawPath.startsWith("http") -> rawPath
                rawPath.startsWith("/") -> "$host$rawPath"
                else -> "$baseDir/$rawPath"
            }

            val isNew = synchronized(seenSubs) { seenSubs.add(subUrl) }
            if (isNew) {
                val langName = when {
                    subUrl.contains("eng", ignoreCase = true) || subUrl.contains("_en", ignoreCase = true) -> "English"
                    subUrl.contains("chi", ignoreCase = true) || subUrl.contains("zh", ignoreCase = true) -> "Tiếng Trung"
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
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http")) return

        val isExplicitMp4 = cleanUrl.contains(".mp4", ignoreCase = true)
        val linkType = if (isExplicitMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8

        val streamOrigin = Regex("https?://[^/]+").find(cleanUrl)?.value
            ?: Regex("https?://[^/]+").find(referer.trim())?.value
            ?: "https://vsmov.com"

        val streamHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
            "Origin" to streamOrigin,
            "Connection" to "keep-alive"
        )

        callback.invoke(
            newExtractorLink(
                source = sourceName,
                name = "$sourceName - $serverName",
                url = cleanUrl,
                type = linkType
            ) {
                this.referer = ""
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }
}
