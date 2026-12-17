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
        if (!embedUrl.startsWith("http")) return false

        return try {
            var emittedFastMaster = false

            // 1. ƯU TIÊN CAO NHẤT: Tự chuyển đổi nhanh link https://streamvsmov.com sang master.m3u8
            if (embedUrl.contains("streamvsmov.com", ignoreCase = true) &&
                embedUrl.contains("/video/", ignoreCase = true)
            ) {
                val fastM3u8 = embedUrl
                    .substringBefore("?")
                    .trimEnd('/')
                    .replace("/video/", "/stream/") + "/master.m3u8"

                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName (Master)",
                    url = fastM3u8,
                    referer = "https://vsmov.com",
                    callback = callback
                )
                emittedFastMaster = true
            }

            // 2. DỰ PHÒNG (EMBED) & QUÉT PHỤ ĐỀ
            val host = Regex("https?://[^/]+").find(embedUrl)?.value ?: mainUrl
            val headers = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "User-Agent" to USER_AGENT
            )

            val rawHtml = try {
                app.get(embedUrl, headers = headers, timeout = 5L).text
            } catch (_: Exception) {
                ""
            }

            if (rawHtml.isNotBlank()) {
                val unpacked = JsUnpacker(rawHtml).unpack() ?: ""
                val html = "$rawHtml\n$unpacked".replace("\\/", "/")

                extractSubtitlesFromText(html, embedUrl, host, subtitleCallback, seenSubs)

                val mediaRegex = Regex("""https?://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""")
                val allMedia = mediaRegex.findAll(html).map { it.value }.toList()

                val fallbackMedia = allMedia.firstOrNull {
                    it.contains("1080", true) || it.contains("fhd", true) ||
                    it.contains("master", true) || it.contains("index", true)
                } ?: allMedia.firstOrNull()

                if (!fallbackMedia.isNullOrBlank()) {
                    val fastUrlCheck = embedUrl.substringBefore("?").trimEnd('/').replace("/video/", "/stream/") + "/master.m3u8"
                    if (!emittedFastMaster || fallbackMedia != fastUrlCheck) {
                        emitLink(
                            sourceName = sourceName,
                            serverName = if (emittedFastMaster) "$serverName (Dự phòng)" else serverName,
                            url = fallbackMedia,
                            referer = embedUrl,
                            callback = callback
                        )
                    }
                    return true
                }
            }

            if (emittedFastMaster) return true

            // 3. DỰ PHÒNG CUỐI CÙNG: WebViewResolver nếu không bắt được từ HTML
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(?:streamvsmov\.com/stream/[^"'\s]+/master\.m3u8|\.(?:m3u8|mp4|mpd)(?:\?|$))"""),
                useOkhttp = false,
                timeout = 12_000L
            )
            val response = app.get(embedUrl, headers = headers, interceptor = resolver)
            val finalUrl = response.url

            if (finalUrl.isNotBlank() && finalUrl != embedUrl &&
                (finalUrl.contains(".m3u8", true) || finalUrl.contains(".mp4", true) || finalUrl.contains(".mpd", true))
            ) {
                emitLink(
                    sourceName = sourceName,
                    serverName = "$serverName (Embed)",
                    url = finalUrl,
                    referer = embedUrl,
                    callback = callback
                )
                return true
            }

            loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)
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

        val isStreamVsMov = cleanUrl.contains("streamvsmov.com", ignoreCase = true)
        val validReferer = when {
            isStreamVsMov -> "https://vsmov.com"
            referer.startsWith("http") -> referer
            else -> "https://vsmov.com"
        }

        val streamHeaders = if (isStreamVsMov) {
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "*/*",
                "Referer" to validReferer
            )
        } else {
            val originHost = Regex("https?://[^/]+").find(validReferer)?.value ?: "https://vsmov.com"
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "*/*",
                "Referer" to validReferer,
                "Origin" to originHost
            )
        }
        // ✅ DÁN ĐOẠN NÀY VÀO THAY THẾ:
        if (isExplicitMp4) {
            val qualityValue = when {
                cleanUrl.contains("1080", ignoreCase = true) || cleanUrl.contains("fhd", ignoreCase = true) -> Qualities.P1080.value
                cleanUrl.contains("720", ignoreCase = true) || cleanUrl.contains("hd", ignoreCase = true) -> Qualities.P720.value
                else -> Qualities.Unknown.value
            }

            callback.invoke(
                newExtractorLink(
                    source = sourceName,
                    name = "$sourceName - $serverName",
                    url = cleanUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = validReferer
                    this.headers = streamHeaders
                    this.quality = qualityValue
                }
            )
            return
        }

        var generatedLinks: List<ExtractorLink> = emptyList()
        for (attempt in 1..3) {
            generatedLinks = try {
                val checkRes = app.get(cleanUrl, headers = streamHeaders, timeout = 5L)
                if (checkRes.isSuccessful && checkRes.text.contains("#EXTM3U")) {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = cleanUrl,
                        referer = validReferer,
                        headers = streamHeaders
                    )
                } else {
                    emptyList()
                }
            } catch (_: Exception) {
                emptyList()
            }

            if (generatedLinks.isNotEmpty()) break
            kotlinx.coroutines.delay(400L * attempt)
        }

        if (generatedLinks.isNotEmpty()) {
            generatedLinks.forEach { link ->
                callback.invoke(
                    newExtractorLink(
                        source = sourceName,
                        name = "$sourceName - $serverName (${Qualities.getStringByInt(link.quality)})",
                        url = link.url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = validReferer
                        this.headers = streamHeaders
                        this.quality = link.quality
                    }
                )
            }
        } else {
            val qualityValue = when {
                cleanUrl.contains("1080", ignoreCase = true) || cleanUrl.contains("fhd", ignoreCase = true) -> Qualities.P1080.value
                cleanUrl.contains("720", ignoreCase = true) || cleanUrl.contains("hd", ignoreCase = true) -> Qualities.P720.value
                else -> Qualities.Unknown.value
            }

            callback.invoke(
                newExtractorLink(
                    source = sourceName,
                    name = "$sourceName - $serverName",
                    url = cleanUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = validReferer
                    this.headers = streamHeaders
                    this.quality = qualityValue
                }
            )
        }
          }
}
        
  
