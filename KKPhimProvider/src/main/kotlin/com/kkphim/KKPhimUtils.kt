package com.kkphim

import com.lagradost.cloudstream3.*

object KKPhimUtils {
    private const val IMG_CDN = "https://phimimg.com"

    fun fixImageUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        if (rawUrl.startsWith("http")) return rawUrl
        val cleanPath = rawUrl.trimStart('/')
        return "$IMG_CDN/$cleanPath"
    }

    

    fun extractString(block: String, key: String): String? {
    val regex = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    return regex.find(block)?.groupValues?.get(1)?.replace("\\/", "/")
}


    private fun parseQuality(qualityStr: String?): SearchQuality? {
        val q = qualityStr?.uppercase() ?: return null
        return when {
            q.contains("4K") || q.contains("2160") -> SearchQuality.FourK
            q.contains("FHD") || q.contains("HD") || q.contains("1080") || q.contains("720") -> SearchQuality.HD
            q.contains("CAM") -> SearchQuality.Cam
            else -> null
        }
    }

    fun MainAPI.parseItemsFromJson(jsonText: String): List<SearchResponse> {
        val results = ArrayList<SearchResponse>()
        val itemRegex = Regex("\\{\"tmdb\":.*?\"year\":\\d+[^}]*\\}")

        for (m in itemRegex.findAll(jsonText)) {
            val block = m.value
            val title = extractString(block, "name") ?: continue
            val slug = extractString(block, "slug") ?: continue

            // Trong KKPhim: thumb_url là poster dọc, poster_url là banner ngang
            

            val rawThumb = fixImageUrl(extractString(block, "thumb_url"))
            val rawPoster = fixImageUrl(extractString(block, "poster_url"))
            val verticalPoster = rawThumb ?: rawPoster

            val langText = extractString(block, "lang") ?: ""
            val epCurrent = extractString(block, "episode_current") ?: ""
            val typeStr = extractString(block, "type")

            val rawInfo = "$langText $epCurrent".lowercase()
            val isDub = rawInfo.contains("lồng tiếng") || rawInfo.contains("thuyết minh")
            val isSub = rawInfo.contains("vietsub")
            val epNum = epCurrent.filter { it.isDigit() }.toIntOrNull()

            // Nhãn nằm ngay trên góc phải poster (thay thế vị trí chữ HD)
            val rawThumb = extractString(block, "thumb_url")?.takeIf { it.startsWith("http") }
            val rawPoster = extractString(block, "poster_url")?.takeIf { it.startsWith("http") }
            val verticalPoster = rawThumb ?: rawPoster

            val qualityText = extractString(block, "quality")
            val langText = extractString(block, "lang") ?: ""
            val epCurrent = extractString(block, "episode_current") ?: ""
            val typeStr = extractString(block, "type")

            val parsedQuality = parseQuality(qualityText)
            val epNum = epCurrent.filter { it.isDigit() }.toIntOrNull()
            val isDub = langText.lowercase().let {
                it.contains("thuyết minh") || it.contains("lồng tiếng")
            }

            if (typeStr == "single") {
                results.add(
                    newMovieSearchResponse(title, "$mainUrl/api/phim/$slug", TvType.Movie) {
                        this.posterUrl = verticalPoster
                        this.quality = parsedQuality
                    }
                )
            } else {
                results.add(
                    newAnimeSearchResponse(title, "$mainUrl/api/phim/$slug", TvType.TvSeries) {
                        this.posterUrl = verticalPoster
                        this.quality = parsedQuality
                        if (epNum != null) {
                            addDubStatus(isDub, epNum)
                        }
                    }
                )
            }
        }
        return results
    }
}
