package com.kkphim

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.kkphim.KKPhimUtils.extractString
import com.kkphim.KKPhimUtils.fixImageUrl
import com.kkphim.KKPhimUtils.parseItemsFromJson
import java.net.URLEncoder
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
class KKPhimProvider : MainAPI() {
    override var mainUrl = "https://phimapi.com"
    override var name = "KKPhim"
    override val hasMainPage = true
    override var lang = "vi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/danh-sach/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/v1/api/danh-sach/phim-bo" to "Phim Bộ Mới",
        "$mainUrl/v1/api/the-loai/co-trang" to "Phim Cổ Trang Mới",
        "$mainUrl/v1/api/danh-sach/hoat-hinh" to "Phim Hoạt Hình",
     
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
        val apiUrl = if (url.contains("/v1/api/")) url else url.replace("$mainUrl/phim/", "$mainUrl/v1/api/phim/")
        val resText = app.get(apiUrl, headers = mapOf("Accept" to "application/json")).text

        val itemBlock = resText.substringAfter("\"item\":", resText)
        val movieSection = itemBlock.substringBefore("\"episodes\"")

        val title = extractString(movieSection, "name") ?: return null
        val originName = extractString(movieSection, "origin_name")
        val fullTitle = if (!originName.isNullOrBlank() && originName != title) "$title - $originName" else title

        val rawThumb = fixImageUrl(extractString(movieSection, "thumb_url"))
        val rawPoster = fixImageUrl(extractString(movieSection, "poster_url"))
        val verticalPoster = rawThumb ?: rawPoster
        val horizontalBanner = rawPoster ?: rawThumb

        val content = extractString(movieSection, "content")?.replace(Regex("<[^>]*>"), "")?.trim()
        val type = extractString(movieSection, "type")
        val year = Regex("\"year\"\\s*:\\s*(\\d{4})").find(movieSection)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val timePerEp = extractString(movieSection, "time") ?: ""

        val tmdbBlock = Regex("\"tmdb\"\\s*:\\s*\\{([^}]+)\\}").find(movieSection)?.groupValues?.getOrNull(1) ?: ""
        val tmdbId = extractString(tmdbBlock, "id")
        val tmdbSeason = Regex("\"season\"\\s*:\\s*(\\d+)").find(tmdbBlock)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

        data class TmdbEpMeta(val stillUrl: String?, val overview: String?, val epTitle: String?)
        val tmdbEpMap = HashMap<Int, TmdbEpMeta>()

        if (!tmdbId.isNullOrBlank() && type != "single") {
            try {
                val tmdbUrl = "https://www.themoviedb.org"
                val tmdbJson = app.get(tmdbUrl, timeout = 3L).text
                val epBlockRegex = Regex("\\{\"air_date\".*?\"episode_number\":(\\d+).*?\\}")
                for (m in epBlockRegex.findAll(tmdbJson)) {
                    val b = m.value
                    val epNo = m.groupValues.getOrNull(1)?.toIntOrNull() ?: continue
                    val still = extractString(b, "still_path")?.let { "https://tmdb.org" }
                    val ov = extractString(b, "overview")?.takeIf { it.isNotBlank() }
                    val epT = extractString(b, "name")?.takeIf { it.isNotBlank() }
                    tmdbEpMap[epNo] = TmdbEpMeta(still, ov, epT)
                }
            } catch (_: Exception) { }
        }

        val episodesSection = itemBlock.substringAfter("\"episodes\"", "")
        val serverSplit = episodesSection.split("\"server_name\"")

        data class EpData(val server: String, val m3u8: String, val embed: String, val filename: String)
        val subEpMap = LinkedHashMap<String, MutableList<EpData>>()
        val dubEpMap = LinkedHashMap<String, MutableList<EpData>>()

        for (i in 1 until serverSplit.size) {
            val block = "\"server_name\"" + serverSplit[i]
            val rawServerName = extractString(block, "server_name") ?: "Server $i"
            val lowerServer = rawServerName.lowercase()

            val isDub = lowerServer.contains("lồng tiếng") || lowerServer.contains("long tieng") ||
                lowerServer.contains("thuyết minh") || lowerServer.contains("thuyet minh") ||
                lowerServer.contains("dub")

            val targetMap = if (isDub) dubEpMap else subEpMap
            val serverDataPart = block.substringAfter("\"server_data\"", "")
            val epObjRegex = Regex("\\{([^{}]+)\\}")

            for (epMatch in epObjRegex.findAll(serverDataPart)) {
                val epObj = epMatch.groupValues.getOrNull(1) ?: continue
                val epName = extractString(epObj, "name") ?: continue
                val m3u8Url = extractString(epObj, "link_m3u8") ?: ""
                val embedUrl = extractString(epObj, "link_embed") ?: ""
                val fileName = extractString(epObj, "filename") ?: ""

                if (m3u8Url.startsWith("http") || embedUrl.startsWith("http")) {
                    targetMap.getOrPut(epName) { mutableListOf() }
                        .add(EpData(rawServerName, m3u8Url, embedUrl, fileName))
                }
            }
        }

        fun buildEpisodes(map: Map<String, List<EpData>>, tag: String): List<Episode> {
            return map.map { (epName, items) ->
                val epNum = epName.filter { it.isDigit() }.toIntOrNull()
                val tmdbMeta = if (epNum != null) tmdbEpMap[epNum] else null

                val displayEpTitle = when {
                    !tmdbMeta?.epTitle.isNullOrBlank() -> "${tmdbMeta?.epTitle} [$tag]"
                    epNum != null -> "Tập $epNum [$tag]"
                    else -> "$epName [$tag]"
                }

                val epDescription = tmdbMeta?.overview
                    ?: buildString {
                        append("Phim $title - $epName ($tag).")
                        if (timePerEp.isNotBlank()) append(" Thời lượng: $timePerEp.")
                        if (!content.isNullOrBlank()) append(" ${content.take(140)}...")
                    }

                val payload = items.joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }

                newEpisode(payload) {
                    this.name = displayEpTitle
                    this.season = tmdbSeason
                    this.episode = epNum
                    this.posterUrl = tmdbMeta?.stillUrl ?: horizontalBanner
                    this.description = epDescription
                }
            }
        }

        val subEpisodes = buildEpisodes(subEpMap, "Vietsub")
        val dubEpisodes = buildEpisodes(dubEpMap, "Thuyết minh / Lồng tiếng")

        return if (type == "single" && subEpisodes.size <= 1 && dubEpisodes.size <= 1) {
            val combined = (subEpMap.values.flatten() + dubEpMap.values.flatten())
                .joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }
            newMovieLoadResponse(fullTitle, apiUrl, TvType.Movie, combined) {
                this.posterUrl = verticalPoster
                this.backgroundPosterUrl = horizontalBanner
                this.year = year
                this.plot = content
            }
        } else {
            newAnimeLoadResponse(fullTitle, apiUrl, TvType.TvSeries) {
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
