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
            val hasLT = rawInfo.contains("lồng tiếng")
            val hasTM = rawInfo.contains("thuyết minh")
            val hasSub = rawInfo.contains("vietsub")

            val audioTag = when {
                hasLT && hasTM -> "[LT + TM]"
                hasLT -> "[Lồng Tiếng]"
                hasTM -> "[Thuyết Minh]"
                hasSub -> "[Vietsub]"
                else -> ""
            }

            val displayTitle = if (audioTag.isNotEmpty()) "$title $audioTag" else title

            if (typeStr == "single") {
                results.add(
                    newMovieSearchResponse(displayTitle, "$mainUrl/v1/api/phim/$slug", TvType.Movie) {
                        this.posterUrl = verticalPoster
                    }
                )
            } else {
                results.add(
                    newAnimeSearchResponse(displayTitle, "$mainUrl/v1/api/phim/$slug", TvType.TvSeries) {
                        this.posterUrl = verticalPoster
                    }
                )
            }
        }
        return results
    }
}

