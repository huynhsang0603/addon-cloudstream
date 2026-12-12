package com.vsmov

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.vsmov.VSMOVUtils.decodeJsonString
import com.vsmov.VSMOVUtils.extractString
import com.vsmov.VSMOVUtils.parseItemsFromJson
import java.net.URLEncoder

class VSMOVProvider : MainAPI() {
    override var mainUrl = "https://vsmov.com"
    private val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    override var name = "VSMOV"
    override val hasMainPage = true
    override var lang = "vi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/api/danh-sach/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/api/danh-sach/subteam" to "Phim Subteam",
        "$mainUrl/api/the-loai/co-trang?year=$currentYear&country=trung-quoc&type=series" to "Cổ Trang Trung Quốc ($currentYear)",
        "$mainUrl/api/the-loai/tien-hiep?country=trung-quoc" to "Phim Tiên Hiệp",
        "$mainUrl/api/quoc-gia/trung-quoc?country=trung-quoc&type=series" to "Phim Bộ Trung Quốc",
        "$mainUrl/api/quoc-gia/hong-kong?country=hong-kong&type=series" to "Phim Bộ Hồng Kông",
        "$mainUrl/api/the-loai/kiem-hiep?country=trung-quoc" to "Phim Kiếm Hiệp"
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

    // Đã sửa: dùng đúng biến epObjectRegex thay vì epRegex
    for (epMatch in epObjectRegex.findAll(serverDataPart)) {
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

// 3. Hàm chuyển đổi từng Map sang List<Episode> giữ nguyên ảnh từng tập (posterUrl)
fun buildEpisodesFromMap(
    map: LinkedHashMap<String, MutableList<EpData>>,
    seasonNum: Int
): List<Episode> {
    return map.entries.mapIndexed { index, (epName, epDataList) ->
        val epNumber = Regex("\\d+").find(epName)?.value?.toIntOrNull() ?: (index + 1)
        
        // Đã sửa: dùng đúng thuộc tính epThumb (kiểu String?) của EpData
        val thumbUrl = epDataList.firstOrNull { !it.epThumb.isNullOrBlank() }?.epThumb
            ?: horizontalBanner

        // Đã sửa: đóng gói chuỗi theo chuẩn "server|m3u8|embed;;..." để hàm loadLinks phía dưới đọc được
        val encodedData = epDataList.joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }

        newEpisode(encodedData) {
            this.name = if (epName.all { it.isDigit() }) "Tập $epName" else epName
            this.season = seasonNum
            this.episode = epNumber
            if (!thumbUrl.isNullOrBlank()) {
                this.posterUrl = thumbUrl
            }
        }
    }
}

// 4. Gom danh sách Episode từ 3 Map và tạo SeasonData tương ứng
val allEpisodes = mutableListOf<Episode>()
val seasonNames = mutableListOf<SeasonData>()

if (vietsubMap.isNotEmpty()) {
    allEpisodes.addAll(buildEpisodesFromMap(vietsubMap, 1))
    seasonNames.add(SeasonData(1, "Vietsub"))
}

if (thuyetMinhMap.isNotEmpty()) {
    allEpisodes.addAll(buildEpisodesFromMap(thuyetMinhMap, 2))
    seasonNames.add(SeasonData(2, "Thuyết Minh"))
}

if (longTiengMap.isNotEmpty()) {
    allEpisodes.addAll(buildEpisodesFromMap(longTiengMap, 3))
    seasonNames.add(SeasonData(3, "Lồng Tiếng"))
}

// 5. Trả về đúng biến title, url, verticalPoster, content, type của VSMOV
val isMovie = type == "single" || type == "movie"

return if (isMovie && allEpisodes.size == 1) {
    newMovieLoadResponse(title, url, TvType.Movie, allEpisodes.first().data) {
        this.posterUrl = verticalPoster
        this.backgroundPosterUrl = horizontalBanner
        this.year = year
        this.plot = content
    }
} else {
    newTvSeriesLoadResponse(title, url, TvType.TvSeries, allEpisodes) {
        this.posterUrl = verticalPoster
        this.backgroundPosterUrl = horizontalBanner
        this.year = year
        this.plot = content
        this.seasonNames = seasonNames
    }
}
} // <-- Dấu ngoặc nhọn đóng hàm override suspend fun load(url: String)
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        val seenSubs = mutableSetOf<String>()

        val results = data.split(";;")
            .filter { it.isNotBlank() }
            .amap { entry ->
                val parts = entry.split("|", limit = 3)
                val serverName = parts.getOrNull(0)?.trim().takeUnless { it.isNullOrEmpty() } ?: "VSMOV"
                val m3u8Url = parts.getOrNull(1)?.trim() ?: ""
                val embedUrl = parts.getOrNull(2)?.trim() ?: ""

                if (m3u8Url.startsWith("http")) {
                    if (embedUrl.startsWith("http")) {
                        VSMOVExtractor.extractSubtitlesOnly(
                            mainUrl = mainUrl,
                            embedUrl = embedUrl,
                            subtitleCallback = subtitleCallback,
                            seenSubs = seenSubs
                        )
                    }

                    val cdnHost = Regex("https?://[^/]+").find(m3u8Url)?.value ?: mainUrl
                    val m3u8Links = try {
                        M3u8Helper.generateM3u8(
                            source = "$name - $serverName",
                            streamUrl = m3u8Url,
                            referer = "",
                            headers = mapOf(
                                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                                "Origin" to cdnHost
                            )
                        )
                    } catch (_: Exception) {
                        emptyList()
                    }

                    if (m3u8Links.isNotEmpty()) {
                        m3u8Links.forEach(callback)
                        return@amap true
                    }
                }

                VSMOVExtractor.extractStream(
                    mainUrl = mainUrl,
                    sourceName = name,
                    embedUrl = embedUrl,
                    directM3u8 = m3u8Url,
                    serverName = serverName,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    seenSubs = seenSubs
                )
            }

        return results.any { it }
    }
}

