package com.kkphim

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*

object KKPhimExtractor {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    // Hàm chuyên biệt: Chỉ lấy phụ đề từ trang embed (dùng khi đã có link m3u8 trực tiếp)
    suspend fun extractSubtitlesOnly(
        mainUrl: String,
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        seenSubs: MutableSet<String> = mutableSetOf()
    ) {
        if (!embedUrl.startsWith("http")) return
        try {
            val host = Regex("https?://[^/]+").find(embedUrl)?.value ?: mainUrl
            val headers = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )
            val rawHtml = app.get(embedUrl, headers = headers, timeout = 5L).text
            if (rawHtml.isNotBlank()) {
                val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                val html = "$rawHtml\n$unpacked".replace("\\/", "/")
                extractSubtitlesFromText(html, embedUrl, host, subtitleCallback, seenSubs)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun extractStream(
        mainUrl: String,
        sourceName: String,
        embedUrl: String,
        directM3u8: String = "",
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seenSubs: MutableSet<String> = mutableSetOf()
    ): Boolean {
        return try {
            val hasDirectM3u8 = directM3u8.startsWith("http")
            val hasEmbed = embedUrl.startsWith("http")

            if (hasDirectM3u8) {
                emitHighestQualityLink(
                    sourceName = sourceName,
                    serverName = serverName,
                    url = directM3u8,
                    referer = if (hasEmbed) embedUrl else "$mainUrl/",
                    callback = callback
                )
            }

            if (!hasEmbed) {
                return hasDirectM3u8
            }

            val host = Regex("https?://[^/]+").find(embedUrl)?.value ?: mainUrl
            val headers = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )

            val rawHtml = try {
                app.get(embedUrl, headers = headers, timeout = 5L).text
            } catch (e: Exception) {
                ""
            }

            if (rawHtml.isNotBlank()) {
                val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                val html = "$rawHtml\n$unpacked".replace("\\/", "/")

                extractSubtitlesFromText(html, embedUrl, host, subtitleCallback, seenSubs)

                if (!hasDirectM3u8) {
                    val mediaRegex = Regex("""https?://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""")
                    val allMedia = mediaRegex.findAll(html).map { it.value }.toList()

                    val bestMedia = allMedia.firstOrNull {
                        it.contains("1080", true) || it.contains("fhd", true) ||
                        it.contains("master", true) || it.contains("index", true)
                    } ?: allMedia.firstOrNull()

                    if (!bestMedia.isNullOrBlank()) {
                        extractSubtitlesFromText(html, bestMedia, host, subtitleCallback, seenSubs)
                        emitHighestQualityLink(sourceName, serverName, bestMedia, embedUrl, callback)
                        return true
                    }
                }
            }

            if (!hasDirectM3u8) {
                val resolver = WebViewResolver(
                    interceptUrl = Regex("""\.(m3u8|mp4)(\?|$)|/playlist/|/master/"""),
                    useOkhttp = false,
                    timeout = 10_000L
                )
                val response = app.get(embedUrl, headers = headers, interceptor = resolver)
                val interceptedUrl = response.url.toString()

                if (interceptedUrl.isNotBlank() && interceptedUrl != embedUrl) {
                    emitHighestQualityLink(sourceName, serverName, interceptedUrl, embedUrl, callback)
                    return true
                }
                return loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)
            }

            true
        } catch (e: Exception) {
            e.printStackTrace()
            directM3u8.startsWith("http")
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
                subtitleCallback.invoke(
                    newSubtitleFile(
                        lang = langName,
                        url = subUrl
                    )
                )
            }
        }
    }

    private suspend fun emitHighestQualityLink(
        sourceName: String,
        serverName: String,
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val isM3u8 = url.contains(".m3u8", ignoreCase = true) || !url.contains(".mp4", ignoreCase = true)
        val validReferer = if (referer.startsWith("http")) referer else "https://phimapi.com"
        val streamHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Origin" to "https://phimapi.com",
            "Referer" to validReferer
        )

        if (isM3u8) {
            val m3u8Links = try {
                M3u8Helper.generateM3u8(
                    source = "$sourceName - $serverName",
                    streamUrl = url,
                    referer = validReferer,
                    headers = streamHeaders
                )
            } catch (e: Exception) {
                emptyList()
            }

            if (m3u8Links.isNotEmpty()) {
                m3u8Links.forEach(callback)
                return
            }
        }

        callback.invoke(
            newExtractorLink(
                source = sourceName,
                name = "$sourceName - $serverName",
                url = url,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = validReferer
                this.headers = streamHeaders
                this.quality = Qualities.P1080.value
            }
        )
    }
}
