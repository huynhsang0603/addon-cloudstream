    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        val seenSubs = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val seenLinks = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        val results = data.split(";;")
            .filter { it.isNotBlank() }
            .amap { entry ->
                val parts = entry.split("|", limit = 3)
                val serverName = parts.getOrNull(0)?.trim().takeUnless { it.isNullOrEmpty() } ?: "VSMOV"
                val masterUrl = parts.getOrNull(1)?.trim() ?: ""
                val embedUrl = parts.getOrNull(2)?.trim() ?: ""

                val uniqueKey = masterUrl.ifBlank { embedUrl }
                if (uniqueKey.isBlank() || !seenLinks.add(uniqueKey)) return@amap false

                VSMOVExtractor.extractStream(
                    mainUrl = mainUrl,
                    sourceName = name,
                    masterUrl = masterUrl,
                    embedUrl = embedUrl,
                    serverName = serverName,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    seenSubs = seenSubs
                )
            }

        return results.any { it }
    }
