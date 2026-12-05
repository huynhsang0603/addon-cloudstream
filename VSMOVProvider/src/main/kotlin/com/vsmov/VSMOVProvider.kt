package com.vsmov

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.vsmov.VSMOVUtils.decodeJsonString
import com.vsmov.VSMOVUtils.extractString
import com.vsmov.VSMOVUtils.parseItemsFromJson
import java.net.URLEncoder

class VSMOVProvider : MainAPI() {
    override var mainUrl = "https://vsmov.com"
    override var name = "VSMOV"
    override val hasMainPage = true
    override var lang = "vi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/api/danh-sach/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/api/danh-sach/subteam" to "Phim Subteam",
        "$mainUrl/api/the-loai/co-trang?limit=20&year=2026&country=trung-quoc&type=series&status=completed" to "Cổ Trang Trung Quốc (2026)",
        "$mainUrl/api/the-loai/hoat-hinh?limit=20&year=2026&type=series&status=completed" to "Phim Hoạt Hình (2026)",
        "$mainUrl/api/quoc-gia/trung-quoc?limit=20&year=2026&country=trung-quoc&type=series&status=completed" to "Phim Bộ Trung Quốc (2026)",
        "$mainUrl/api/quoc-gia/hong-kong?limit=20&year=2026&country=hong-kong&type=series&status=completed" to "Phim Bộ Hồng Kông (2026)",
        "$mainUrl/api/the-loai/tien-hiep?limit=20&year=2026&country=trung-quoc&type=series&status=completed" to "Phim Tiên Hiệp (2026)"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "${request.data}${separator}page=$page"
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        val list = parseItemsFromJson(resText)

        return newHomePageResponse(HomePageList(request.name, list), hasNext = list.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/api/tim-kiem?keyword=$encodedQuery&limit=20&page=1"
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        return parseItemsFromJson(resText)
    }

    override suspend fun load(url: String): LoadResponse? {
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        val movieSection = resText.substringBefore("\"episodes\"")
        val title = extractString(movieSection, "name") ?: return null

        // Lấy riêng 2 trường ảnh: thumb_url (thường là poster dọc) và poster_url (thường là banner ngang)
        val rawThumb = extractString(movieSection, "thumb_url")?.takeIf { it.startsWith("http") }
        val rawPoster = extractString(movieSection, "poster_url")?.takeIf { it.startsWith("http") }

        // Ưu tiên ảnh dọc cho Poster chính, ảnh ngang cho Banner & Thumbnail tập
        val verticalPoster = rawThumb ?: rawPoster
        val horizontalBanner = rawPoster ?: rawThumb

        val content = extractString(movieSection, "content")?.replace(Regex("<[^>]*>"), "") // Xóa thẻ HTML thừa nếu có
        val type = extractString(movieSection, "type")
        val year = Regex("\"year\"\\s*:\\s*(\\d{4})").find(movieSection)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val episodesSection = resText.substringAfter("\"episodes\"", "")
        val serverRegex = Regex("\"server_name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"\\s*,\\s*\"server_data\"\\s*:\\s*\\[(.*?)\\]")
        val epObjectRegex = Regex("\\{([^{}]+)\\}")

        // Lưu thêm ảnh riêng của tập (nếu API từng tập có trường thumb/poster)
        data class EpData(val server: String, val m3u8: String, val embed: String, val epThumb: String?)
        
    // 1. Khai báo 3 Map riêng biệt
val vietsubMap = LinkedHashMap<String, MutableList<EpData>>()
val thuyetMinhMap = LinkedHashMap<String, MutableList<EpData>>()
val longTiengMap = LinkedHashMap<String, MutableList<EpData>>()

// 2. Giữ nguyên vòng lặp Regex của VSMOV (serverRegex & decodeJsonString)
for (sMatch in serverRegex.findAll(episodesSection)) {
    val rawServerName = decodeJsonString(sMatch.groupValues.getOrNull(1) ?: "")
        .ifBlank { "Server" }
    val lowerServer = rawServerName.lowercase()

    // Phân loại vào 3 Map theo điều kiện chuỗi tên server
    val targetMap = when {
        lowerServer.contains("lồng tiếng") || lowerServer.contains("long tieng") -> longTiengMap
        lowerServer.contains("thuyết minh") || lowerServer.contains("thuyet minh") -> thuyetMinhMap
        else -> vietsubMap
    }

    val serverDataPart = sMatch.groupValues.getOrNull(2) ?: ""

    for (epMatch in epRegex.findAll(serverDataPart)) {
        val epObj = epMatch.groupValues.getOrNull(1) ?: continue
        val epName = decodeJsonString(extractString(epObj, "name") ?: "")
        if (epName.isBlank()) continue

        val m3u8Url = decodeJsonString(extractString(epObj, "link_m3u8") ?: "")
        val embedUrl = decodeJsonString(extractString(epObj, "link_embed") ?: "")
        val epSpecificThumb = decodeJsonString(
            extractString(epObj, "thumb_url") ?: extractString(epObj, "poster_url") ?: ""
        )

        if (m3u8Url.startsWith("http") || embedUrl.startsWith("http")) {
            // Truyền đủ 4 tham số vào EpData của VSMOV
            targetMap.getOrPut(epName) { mutableListOf() }
                .add(EpData(rawServerName, m3u8Url, embedUrl, epSpecificThumb))
        }
    }
}
        
        val subEpMap = LinkedHashMap<String, MutableList<EpData>>()
        val dubEpMap = LinkedHashMap<String, MutableList<EpData>>()

        for (sMatch in serverRegex.findAll(episodesSection)) {
            val rawServerName = decodeJsonString(sMatch.groupValues.getOrNull(1) ?: "")
            val serverDataBlock = sMatch.groupValues.getOrNull(2) ?: ""
            val lowerServer = rawServerName.lowercase()

            val isDub = lowerServer.contains("lồng tiếng") || lowerServer.contains("long tieng") ||
                lowerServer.contains("thuyết minh") || lowerServer.contains("thuyet minh") ||
                lowerServer.contains("dub")

            val targetMap = if (isDub) dubEpMap else subEpMap
            for (epObjMatch in epObjectRegex.findAll(serverDataBlock)) {
                val epObj = epObjMatch.groupValues.getOrNull(1) ?: continue
                val epName = extractString(epObj, "name") ?: continue
                val m3u8Url = extractString(epObj, "link_m3u8") ?: ""
                val embedUrl = extractString(epObj, "link_embed") ?: ""
                val epSpecificThumb = extractString(epObj, "thumb_url")?.takeIf { it.startsWith("http") }
                    ?: extractString(epObj, "poster_url")?.takeIf { it.startsWith("http") }

                if (m3u8Url.startsWith("http") || embedUrl.startsWith("http")) {
                    targetMap.getOrPut(epName) { mutableListOf() }
                        .add(EpData(rawServerName, m3u8Url, embedUrl, epSpecificThumb))
                }
            }
        }

        fun buildEpisodes(map: Map<String, List<EpData>>, tag: String): List<Episode> {
            return map.map { (epName, items) ->
                val epNum = epName.filter { it.isDigit() }.toIntOrNull()
                val baseTitle = if (epNum != null) "Tập $epName" else epName
                val payload = items.joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }
                val customThumb = items.firstNotNullOfOrNull { it.epThumb }

                newEpisode(payload) {
                    this.name = "$baseTitle [$tag]"
                    this.season = 1
                    this.episode = epNum
                    // Dùng ảnh riêng của tập nếu có, không thì lấy ảnh banner ngang của phim làm thumbnail tập
                    this.posterUrl = customThumb ?: horizontalBanner
                }
            }
        }

        val subEpisodes = buildEpisodes(subEpMap, "Vietsub")
        val dubEpisodes = buildEpisodes(dubEpMap, "Thuyết minh / Lồng tiếng")

        return if (type == "single" && subEpisodes.size <= 1 && dubEpisodes.size <= 1) {
            val combined = (subEpMap.values.flatten() + dubEpMap.values.flatten())
                .joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }
            newMovieLoadResponse(title, url, TvType.Movie, combined) {
                this.posterUrl = verticalPoster
                this.backgroundPosterUrl = horizontalBanner
                this.year = year
                this.plot = content
            }
        } else {
            newAnimeLoadResponse(title, url, TvType.TvSeries) {
                this.posterUrl = verticalPoster
                this.backgroundPosterUrl = horizontalBanner
                this.year = year
                this.plot = content
                if (subEpisodes.isNotEmpty()) addEpisodes(DubStatus.Subbed, subEpisodes)
                if (dubEpisodes.isNotEmpty()) addEpisodes(DubStatus.Dubbed, dubEpisodes)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        var foundAny = false

        for (entry in data.split(";;")) {
            val parts = entry.split("|", limit = 3)
            val serverName = parts.getOrNull(0) ?: "VSMOV"
            val m3u8Url = parts.getOrNull(1) ?: ""
            val embedUrl = parts.getOrNull(2) ?: ""

            val ok = VSMOVExtractor.extractStream(
                mainUrl = mainUrl,
                sourceName = name,
                embedUrl = embedUrl,
                directM3u8 = m3u8Url,
                serverName = serverName,
                subtitleCallback = subtitleCallback,
                callback = callback
            )
            if (ok) foundAny = true
        }
        return foundAny
    }
}
