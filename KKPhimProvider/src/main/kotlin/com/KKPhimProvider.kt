package com.kkphim

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.kkphim.KKPhimUtils.decodeJsonString
import com.kkphim.KKPhimUtils.extractString
import com.kkphim.KKPhimUtils.fixImageUrl
import com.kkphim.KKPhimUtils.parseItemsFromJson
import java.net.URLEncoder

class KKPhimProvider : MainAPI() {
    override var mainUrl = "https://phimapi.com"
    override var name = "KKPhim"
    override val hasMainPage = true
    override var lang = "vi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/danh-sach/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/v1/api/danh-sach/phim-bo" to "Phim Bộ Mới",
        "$mainUrl/v1/api/danh-sach/phim-le" to "Phim Lẻ Mới",
        "$mainUrl/v1/api/danh-sach/hoat-hinh" to "Phim Hoạt Hình",
        "$mainUrl/v1/api/danh-sach/tv-shows" to "TV Shows",
        "$mainUrl/v1/api/danh-sach/phim-vietsub" to "Phim Vietsub",
        "$mainUrl/v1/api/danh-sach/phim-thuyet-minh" to "Phim Thuyết Minh",
        "$mainUrl/v1/api/danh-sach/phim-long-tieng" to "Phim Lồng Tiếng"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "${request.data}${separator}page=$page&limit=20"
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        val list = parseItemsFromJson(resText)

        return newHomePageResponse(HomePageList(request.name, list), hasNext = list.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/v1/api/tim-kiem?keyword=$encodedQuery&limit=20"
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        return parseItemsFromJson(resText)
    }

    override suspend fun load(url: String): LoadResponse? {
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        val movieSection = resText.substringBefore("\"episodes\"")
        val title = extractString(movieSection, "name") ?: return null

        // KKPhim: poster_url thường là ảnh dọc, thumb_url là ảnh ngang (hoặc ngược lại)
        val rawPoster = fixImageUrl(extractString(movieSection, "poster_url"))
        val rawThumb = fixImageUrl(extractString(movieSection, "thumb_url"))

        val verticalPoster = rawPoster ?: rawThumb
        val horizontalBanner = rawThumb ?: rawPoster

        val content = extractString(movieSection, "content")?.replace(Regex("<[^>]*>"), "")
        val type = extractString(movieSection, "type")
        val year = Regex("\"year\"\\s*:\\s*(\\d{4})").find(movieSection)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val episodesSection = resText.substringAfter("\"episodes\"", "")
        val serverRegex = Regex("\"server_name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"\\s*,\\s*\"server_data\"\\s*:\\s*\\[(.*?)\\]")
        val epObjectRegex = Regex("\\{([^{}]+)\\}")

        data class EpData(val server: String, val m3u8: String, val embed: String, val epThumb: String?)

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
                val epSpecificThumb = fixImageUrl(extractString(epObj, "thumb_url"))
                    ?: fixImageUrl(extractString(epObj, "poster_url"))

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
            val serverName = parts.getOrNull(0) ?: "KKPhim"
            val m3u8Url = parts.getOrNull(1) ?: ""
            val embedUrl = parts.getOrNull(2) ?: ""

            val ok = KKPhimExtractor.extractStream(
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
