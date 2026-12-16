package com.kkphim

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.kkphim.KKPhimUtils.extractString
import com.kkphim.KKPhimUtils.fixImageUrl
import com.kkphim.KKPhimUtils.parseItemsFromJson
import java.net.URLEncoder
import org.json.JSONObject

class KKPhimProvider : MainAPI() {
    override var mainUrl = "https://phimapi.com"
    override var name = "KKPhim"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "vi"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    private val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

    override val mainPage = mainPageOf(
        "$mainUrl/v1/api/danh-sach/phim-moi-cap-nhat" to "Phim Mới Cập Nhật",
        "$mainUrl/v1/api/danh-sach/phim-bo?category=co-trang&year=$currentYear&country=trung-quoc" to "Cổ Trang Trung Quốc ($currentYear)",
        "$mainUrl/v1/api/danh-sach/hoat-hinh?year=$currentYear" to "Phim Hoạt Hình",
        "$mainUrl/v1/api/danh-sach/phim-bo?country=trung-quoc&sort_lang=thuyet-minh" to "Phim Bộ Trung Quốc",
        "$mainUrl/v1/api/danh-sach/phim-bo?country=hong-kong" to "Phim Bộ Hồng Kông",
        "$mainUrl/v1/api/danh-sach/phim-bo?category=vo-thuat&country=trung-quoc" to "Phim Bộ Võ Thuật"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "${request.data}${separator}page=$page&limit=20"
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        val list = parseItemsFromJson(resText)

        return newHomePageResponse(HomePageList(request.name, list), hasNext = list.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.length < 3) return emptyList()

        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
        val url = "$mainUrl/v1/api/tim-kiem?keyword=$encodedQuery&limit=10"
        val resText = app.get(url, headers = mapOf("Accept" to "application/json")).text
        return parseItemsFromJson(resText)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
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

        val episodesSection = itemBlock.substringAfter("\"episodes\"", "")
        val serverSplit = episodesSection.split("\"server_name\"")

        data class EpData(val server: String, val m3u8: String, val embed: String)

        val vietsubMap = LinkedHashMap<String, MutableList<EpData>>()
        val thuyetMinhMap = LinkedHashMap<String, MutableList<EpData>>()
        val longTiengMap = LinkedHashMap<String, MutableList<EpData>>()

        for (i in 1 until serverSplit.size) {
            val block = "\"server_name\"" + serverSplit[i]
            val rawServerName = extractString(block, "server_name") ?: "Server $i"
            val lowerServer = rawServerName.lowercase()

            val targetMap = when {
                lowerServer.contains("lồng tiếng") || lowerServer.contains("long tieng") -> longTiengMap
                lowerServer.contains("thuyết minh") || lowerServer.contains("thuyet minh") -> thuyetMinhMap
                else -> vietsubMap
            }

            val serverDataPart = block.substringAfter("\"server_data\"", "")
            val epObjRegex = Regex("\\{([^{}]+)\\}")

            for (epMatch in epObjRegex.findAll(serverDataPart)) {
                val epObj = epMatch.groupValues.getOrNull(1) ?: continue
                val epName = extractString(epObj, "name") ?: continue
                val m3u8Url = extractString(epObj, "link_m3u8") ?: ""
                val embedUrl = extractString(epObj, "link_embed") ?: ""

                if (m3u8Url.startsWith("http") || embedUrl.startsWith("http")) {
                    targetMap.getOrPut(epName) { mutableListOf() }
                        .add(EpData(rawServerName, m3u8Url, embedUrl))
                }
            }
        }

        fun buildEpisodes(map: Map<String, List<EpData>>, seasonNum: Int, tag: String): List<Episode> {
            return map.map { (epName, items) ->
                val epNum = epName.filter { it.isDigit() }.toIntOrNull()
                val displayEpTitle = if (epNum != null) "Tập $epNum ($tag)" else "$epName ($tag)"
                val payload = items.joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }

                newEpisode(payload) {
                    this.name = displayEpTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = horizontalBanner
                }
            }
        }

        val allEpisodes = ArrayList<Episode>()
        val seasonNames = ArrayList<SeasonData>()
        var currentSeason = 1

        if (vietsubMap.isNotEmpty()) {
            allEpisodes.addAll(buildEpisodes(vietsubMap, currentSeason, "Vietsub"))
            seasonNames.add(SeasonData(currentSeason, "Vietsub"))
            currentSeason++
        }
        if (thuyetMinhMap.isNotEmpty()) {
            allEpisodes.addAll(buildEpisodes(thuyetMinhMap, currentSeason, "Thuyết Minh"))
            seasonNames.add(SeasonData(currentSeason, "Thuyết Minh"))
            currentSeason++
        }
        if (longTiengMap.isNotEmpty()) {
            allEpisodes.addAll(buildEpisodes(longTiengMap, currentSeason, "Lồng Tiếng"))
            seasonNames.add(SeasonData(currentSeason, "Lồng Tiếng"))
            currentSeason++
        }

        return if (type == "single" && allEpisodes.size <= 3 && vietsubMap.size <= 1 && thuyetMinhMap.size <= 1 && longTiengMap.size <= 1) {
            val combined = (vietsubMap.values.flatten() + thuyetMinhMap.values.flatten() + longTiengMap.values.flatten())
                .joinToString(";;") { "${it.server}|${it.m3u8}|${it.embed}" }
            newMovieLoadResponse(fullTitle, apiUrl, TvType.Movie, combined) {
                this.posterUrl = verticalPoster
                this.backgroundPosterUrl = horizontalBanner
                this.year = year
                this.plot = content
            }
        } else {
            newTvSeriesLoadResponse(fullTitle, apiUrl, TvType.TvSeries, allEpisodes) {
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

        val results = data.split(";;")
            .filter { it.isNotBlank() }
            .amap { entry ->
                val parts = entry.split("|", limit = 3)
                val serverName = parts.getOrNull(0)?.trim().takeUnless { it.isNullOrEmpty() } ?: "KKPhim"
                val m3u8Url = parts.getOrNull(1)?.trim() ?: ""
                val embedUrl = parts.getOrNull(2)?.trim() ?: ""

                if (m3u8Url.startsWith("http")) {
                    if (embedUrl.startsWith("http")) {
                        KKPhimExtractor.extractSubtitlesOnly(
                            mainUrl = mainUrl,
                            embedUrl = embedUrl,
                            subtitleCallback = subtitleCallback,
                            seenSubs = seenSubs
                        )
                    }

                    val m3u8Links = try {
                        M3u8Helper.generateM3u8(
                            source = "$name - $serverName",
                            streamUrl = m3u8Url,
                            referer = "https://phimapi.com",
                            headers = mapOf(
                                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                                "Origin" to "https://phimapi.com"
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

                // Fallback sang KKPhimExtractor nếu chưa lấy được luồng
                KKPhimExtractor.extractStream(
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
