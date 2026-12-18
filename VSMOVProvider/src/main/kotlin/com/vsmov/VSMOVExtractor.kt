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
        masterUrl: String? = null,
        embedUrl: String?,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seenSubs: MutableSet<String> = mutableSetOf()
    ): Boolean {
        val cleanEmbed = embedUrl?.trim().orEmpty()
        if (!cleanEmbed.startsWith("http")) return false

                      val cleanEmbed = embedUrl?.trim().orEmpty()
        if (!cleanEmbed.startsWith("http")) return false

        // 1. Kiểm tra nhanh link master.m3u8 tự ghép (tối đa 2 giây)
        var validDirectM3u8 = ""
        if (cleanEmbed.contains("https://streamvsmov.com")) {
            val candidateUrl = cleanEmbed.substringBefore("?").trimEnd('/')
                .replaceFirst("/video/", "/stream/") + "/master.m3u8"
            val streamOrigin = Regex("https?://[^/]+").find(candidateUrl)?.value ?: "https://vsmov.com"
            try {
                val testRes = app.get(
                    candidateUrl,
                    headers = mapOf("User-Agent" to USER_AGENT, "Origin" to streamOrigin),
                    timeout = 2L
                ).text
                if (testRes.contains("#EXTM3U")) {
                    validDirectM3u8 = candidateUrl
                }
            } catch (_: Exception) {
            }
        }

        return try {
            var hasEmitted = false

            // 2. ƯU TIÊN CHÍNH: Phát trực tiếp luồng master.m3u8 nếu kiểm tra hợp lệ
            if (validDirectM3u8.startsWith("http")) {
                emitLink(
                    sourceName = sourceName,
                    serverName = serverName,
                    url = validDirectM3u8,
                    referer = cleanEmbed,
                    callback = callback
                )
                hasEmitted = true
            }



        return try {
            var hasEmitted = false

            // 1. ƯU TIÊN CHÍNH: Phát trực tiếp luồng master.m3u8 vừa chuyển đổi
            if (directStreamUrl.startsWith("http")) {
                emitLink(
                    sourceName = sourceName,
                    serverName = serverName,
                    url = directStreamUrl,
                    referer = cleanEmbed,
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

            try {
                val embedHost = Regex("https?://[^/]+").find(cleanEmbed)?.value ?: mainUrl
                val rawHtml = app.get(cleanEmbed, headers = pageHeaders, timeout = 6L).text
                if (rawHtml.isNotBlank()) {
                    val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                    val html = "$rawHtml\n$unpacked".replace("\\/", "/")
                    extractSubtitlesFromText(html, cleanEmbed, embedHost, subtitleCallback, seenSubs)
                }
            } catch (_: Exception) {
            }

            // Đã phát trực tiếp rồi thì dừng luôn, tuyệt đối không mở WebViewResolver
            if (hasEmitted) return true

            // 3. DỰ PHÒNG: Chỉ chạy WebViewResolver khi gặp domain lạ không tự đổi link được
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
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName (Embed)",
                    url = finalUrl,
                    referer = cleanEmbed,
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
        // Giữ nguyên URL trang /video/<id> làm gốc để ghép đúng đường dẫn tương đối subtitle/vie_xxx.vtt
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
