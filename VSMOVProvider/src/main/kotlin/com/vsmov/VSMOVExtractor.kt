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
        masterUrl: String?,
        embedUrl: String?,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seenSubs: MutableSet<String> = mutableSetOf()
    ): Boolean {
        val cleanMaster = masterUrl?.trim().orEmpty()
        val cleanEmbed = embedUrl?.trim().orEmpty()

        // Xác định URL trang /video/<id> để tải HTML bóc phụ đề (ưu tiên embedUrl, nếu thiếu thì suy từ masterUrl)
        val effectiveEmbed = when {
            cleanEmbed.startsWith("http") -> cleanEmbed
            cleanMaster.contains("/stream/") -> cleanMaster
                .substringBefore("?")
                .substringBeforeLast("/master.m3u8")
                .replaceFirst("/stream/", "/video/")
            else -> ""
        }

        if (!cleanMaster.startsWith("http") && !effectiveEmbed.startsWith("http")) return false

        return try {
            var hasEmitted = false

            // 1. ƯU TIÊN CHÍNH: Phát thẳng masterUrl nếu có
            if (cleanMaster.startsWith("http")) {
                emitLink(
                    sourceName = sourceName,
                    serverName = serverName,
                    url = cleanMaster,
                    referer = effectiveEmbed.ifBlank { cleanMaster },
                    callback = callback
                )
                hasEmitted = true
            }

            // 2. BÓC PHỤ ĐỀ (.vtt / .srt) TỪ TRANG /video/<id>
            val pageHeaders = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )

            if (effectiveEmbed.startsWith("http")) {
                try {
                    val embedHost = Regex("https?://[^/]+").find(effectiveEmbed)?.value ?: mainUrl
                    val rawHtml = app.get(effectiveEmbed, headers = pageHeaders, timeout = 6L).text
                    if (rawHtml.isNotBlank()) {
                        val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                        val html = "$rawHtml\n$unpacked".replace("\\/", "/")
                        extractSubtitlesFromText(html, effectiveEmbed, embedHost, subtitleCallback, seenSubs)
                    }
                } catch (_: Exception) {
                }
            }

            // Nếu đã phát bằng masterUrl thì kết thúc luôn, bỏ qua WebViewResolver
            if (hasEmitted) return true

            // 3. DỰ PHÒNG: Chỉ chạy WebViewResolver khi masterUrl bị trống
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?:streamvsmov\.com/stream/[^"'\s]+/master\.m3u8|\.(?:m3u8|mp4|mpd)(?:\?|$))"""),
                useOkhttp = false,
                timeout = 12_000L
            )
            val response = app.get(effectiveEmbed, headers = pageHeaders, interceptor = resolver)
            val finalUrl = response.url

            if (finalUrl.isNotBlank() && finalUrl != effectiveEmbed &&
                (finalUrl.contains(".m3u8", true) || finalUrl.contains(".mp4", true) || finalUrl.contains(".mpd", true))
            ) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName (Embed)",
                    url = finalUrl,
                    referer = effectiveEmbed,
                    callback = callback
                )
                return true
            }

            loadExtractor(effectiveEmbed, "$mainUrl/", subtitleCallback, callback)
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
