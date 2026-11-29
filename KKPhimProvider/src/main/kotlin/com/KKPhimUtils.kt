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

    fun decodeJsonString(raw: String): String {
        val unescaped = raw
            .replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\r\\n", " ")
            .replace("\\n", " ")
            .replace("\\r", " ")
            .trim()
        val regex = Regex("\\\\u([0-9a-fA-F]{4})")
        return regex.replace(unescaped) { match ->
            match.groupValues[1].toInt(16).toChar().toString()
        }
    }

    fun extractString(block: String, key: String): String? {
        val regex = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val match = regex.find(block)?.groupValues?.get(1) ?: return null
        return decodeJsonString(match)
    }

    private fun parseQuality(qualityStr: String?): SearchQuality? {
        val q = qualityStr?.uppercase() ?: return null
        return when {
            q.contains("4K") || q.contains("2160") -> SearchQuality.FourK
            q.contains("HD") || q.contains("1080") || q.contains("720") -> SearchQuality.HD
            q.contains("CAM") -> SearchQuality.Cam
            else -> null
        }
    }

    fun MainAPI.parseItemsFromJson(jsonText: String): List<SearchResponse> {
        val results = ArrayList<SearchResponse>()
        // Khớp cả định dạng JSON của /danh-sach/ và /v1/api/danh-sach/
        val itemRegex = Regex("\\{\"tmdb\":.*?\"year\":\\d+[^}]*\\}")

        for (m in itemRegex.findAll(jsonText)) {
            val block = m.value
            val title = extractString(block, "name") ?: continue
            val slug = extractString(block, "slug") ?: continue

            val rawPoster = fixImageUrl(extractString(block, "poster_url"))
            val rawThumb = fixImageUrl(extractString(block, "thumb_url"))
            val verticalPoster = rawPoster ?: rawThumb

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
                    newMovieSearchResponse(title, "$mainUrl/phim/$slug", TvType.Movie) {
                        this.posterUrl = verticalPoster
                        this.quality = parsedQuality
                    }
                )
            } else {
                results.add(
                    newAnimeSearchResponse(title, "$mainUrl/phim/$slug", TvType.TvSeries) {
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
