package com.kkphim

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*

object KKPhimExtractor {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    suspend fun extractStream(
        mainUrl: String,
        sourceName: String,
        embedUrl: String,
        directM3u8: String = "",
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val hasDirectM3u8 = directM3u8.startsWith("http")
            val hasEmbed = embedUrl.startsWith("http")

            if (hasDirectM3u8) {
                emitLink(
                    sourceName = sourceName,
                    serverName = serverName,
                    url = directM3u8,
                    referer = if (hasEmbed) embedUrl else "https://phimapi.com",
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

                extractSubtitlesFromText(html, embedUrl, host, subtitleCallback)

                if (!hasDirectM3u8) {
                    val mediaRegex = Regex("""https?://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""")
                    val htmlMedia = mediaRegex.find(html)?.value

                    if (!htmlMedia.isNullOrBlank()) {
                        extractSubtitlesFromText(html, htmlMedia, host, subtitleCallback)
                        emitLink(sourceName, serverName, htmlMedia, embedUrl, callback)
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
                    emitLink(sourceName, serverName, interceptedUrl, embedUrl, callback)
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
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val subRegex = Regex("""["']([^"'\s<>\\]+\.(?:vtt|srt)(?:\?[^"'\s<>\\]*)?)["']""")
        val foundUrls = mutableSetOf<String>()
        val baseDir = referenceUrl.substringBeforeLast("/")

        for (match in subRegex.findAll(content)) {
            val rawPath = match.groupValues.getOrNull(1) ?: continue
            val subUrl = when {
                rawPath.startsWith("http") -> rawPath
                rawPath.startsWith("/") -> "$host$rawPath"
                else -> "$baseDir/$rawPath"
            }

            if (foundUrls.add(subUrl)) {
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

    private suspend fun emitLink(
        sourceName: String,
        serverName: String,
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val isM3u8 = url.contains(".m3u8", ignoreCase = true) || !url.contains(".mp4", ignoreCase = true)
        val validReferer = "https://phimapi.com"

        callback.invoke(
            newExtractorLink(
                source = sourceName,
                name = "$sourceName - $serverName",
                url = url,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = validReferer
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*",
                    "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
                    "Referer" to validReferer,
                    "Origin" to "https://phimapi.com",
                    "Connection" to "keep-alive"
                )
                this.quality = Qualities.P1080.value
            }
        )
    }
}
