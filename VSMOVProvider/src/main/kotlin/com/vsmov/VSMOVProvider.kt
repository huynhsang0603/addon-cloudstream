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
    override val hasQuickSearch = true
    override var lang = "vi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/api/danh-sach/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/api/danh-sach/subteam" to "Phim Subteam",
        "$mainUrl/api/the-loai/co-trang?country=trung-quoc&type=series" to "Cổ Trang Trung Quốc",
        "$mainUrl/api/the-loai/tien-hiep?country=trung-quoc&type=series" to "Phim Tiên Hiệp",
        "$mainUrl/api/quoc-gia/trung-quoc?country=trung-quoc&year=$currentYear&type=series" to "Phim Bộ Trung Quốc ($currentYear)",
        "$mainUrl/api/quoc-gia/hong-kong?country=hong-kong&type=series" to "Phim Bộ Hồng Kông",
        "$mainUrl/api/the-loai/kiem-hiep?country=trung-quoc&type=series" to "Phim Kiếm Hiệp"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "${request.data}${separator}page=$page&limit=12"
        val resText = try {
            app.get(url, headers = mapOf("Accept" to "application/json"), timeout = 8L).text
        } catch (_: Exception) {
            ""
        }
        val list = if (resText.isNotEmpty()) parseItemsFromJson(resText) else emptyList()
        return newHomePageResponse(HomePageList(request.name, list), hasNext = list.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.length < 3) return emptyList()

        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
        val url = "$mainUrl/api/tim-kiem?keyword=$encodedQuery&limit=8&page=1"
        val resText = try {
            app.get(url, headers = mapOf("Accept" to "application/json"), timeout = 6L).text
        } catch (_: Exception) {
            return emptyList()
        }
        return parseItemsFromJson(resText)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
        val url = "$mainUrl/api/tim-kiem?keyword=$encodedQuery&limit=15&page=1"
        val resText = try {
            app.get(url, headers = mapOf("Accept" to "application/json"), timeout = 8L).text
        } catch (_: Exception) {
            return emptyList()
        }
        return parseItemsFromJson(resText)
    }

    override suspend fun load(url: String): LoadResponse? {
        val resText = try {
            app.get(url, headers = mapOf("Accept" to "application/json"), timeout = 10L).text
        } catch (_: Exception) {
            return null
        }
        if (resText.isBlank()) return null

        val epSplitIdx = resText.indexOf("\"episodes\"")
        val movieSection = if (epSplitIdx != -1) resText.substring(0, epSplitIdx) else resText
        val title = extractString(movieSection, "name") ?: return null

        val rawThumb = extractString(movieSection, "thumb_url")?.takeIf { it.startsWith("http") }
        val rawPoster = extractString(movieSection, "poster_url")?.takeIf { it.startsWith("http") }

        val verticalPoster = rawThumb ?: rawPoster
        val horizontalBanner = rawThumb ?: rawPoster

        val content = extractString(movieSection, "content")?.replace(Regex("<[^>]*>"), "")
        val type = extractString(movieSection, "type")
        val year = Regex("\"year\"\\s*:\\s*(\\d{4})").find(movieSection)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val episodesSection = if (epSplitIdx != -1) resText.substring(epSplitIdx) else ""

        data class EpData(val server: String, val embed: String, val epThumb: String?)

        val vietsubMap = LinkedHashMap<String, MutableList<EpData>>()
        val thuyetMinhMap = LinkedHashMap<String, MutableList<EpData>>()
        val longTiengMap = LinkedHashMap<String, MutableList<EpData>>()

        val serverChunks = episodesSection.split("\"server_name\"").drop(1)
        val epObjectRegex = Regex("\\{([^{}]+)\\}")

        for (chunk in serverChunks) {
            val rawServerName = decodeJsonString(
                Regex("^\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(chunk)?.groupValues?.getOrNull(1) ?: ""
            ).replace(Regex("\\s+"), " ").trim().ifBlank { "Server" }

            val lowerServer = rawServerName.lowercase()
            val targetMap = when {
                lowerServer.contains("lồng tiếng") || lowerServer.contains("long tieng") -> longTiengMap
                lowerServer.contains("thuyết minh") || lowerServer.contains("thuyet minh") -> thuyetMinhMap
                else -> vietsubMap
            }

            val dataStart = chunk.indexOf("\"server_data\"")
            if (dataStart == -1) continue
            val serverDataPart = chunk.substring(dataStart)

            for (epMatch in epObjectRegex.findAll(serverDataPart)) {
                val epObj = epMatch.groupValues.getOrNull(1) ?: continue
                val epName = decodeJsonString(extractString(epObj, "name") ?: "")
                if (epName.isBlank()) continue

                val embedUrl = decodeJsonString(extractString(epObj, "link_embed") ?: "")
                if (!embedUrl.startsWith("http")) continue

                val epSpecificThumb = decodeJsonString(
                    extractString(epObj, "thumb_url") ?: extractString(epObj, "poster_url") ?: ""
                )

                targetMap.getOrPut(epName) { mutableListOf() }
                    .add(EpData(rawServerName, embedUrl, epSpecificThumb))
            }
        }
        fun buildEpisodesFromMap(
            map: LinkedHashMap<String, MutableList<EpData>>,
            seasonNum: Int
        ): List<Episode> {
            return map.entries.mapIndexed { index, (epName, epDataList) ->
                val epNumber = Regex("\\d+").find(epName)?.value?.toIntOrNull() ?: (index + 1)
                val thumbUrl = epDataList.firstOrNull { !it.epThumb.isNullOrBlank() }?.epThumb
                    ?: horizontalBanner

                val encodedData = epDataList.joinToString(";;") { "${it.server}|${it.embed}" }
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
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        val seenSubs = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val seenLinks = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        var anySuccess = false
        for (entry in data.split(";;")) {
            if (entry.isBlank()) continue
            val parts = entry.split("|", limit = 2)
            val serverName = parts.getOrNull(0)?.trim().takeUnless { it.isNullOrEmpty() } ?: "VSMOV"
            val embedUrl = parts.getOrNull(1)?.trim() ?: ""

            if (embedUrl.isBlank() || !seenLinks.add(embedUrl)) continue

            val ok = VSMOVExtractor.extractStream(
                mainUrl = mainUrl,
                sourceName = name,
                embedUrl = embedUrl,
                serverName = serverName,
                subtitleCallback = subtitleCallback,
                callback = callback,
                seenSubs = seenSubs
            )
            if (ok) anySuccess = true
        }

        return anySuccess
    }
}
