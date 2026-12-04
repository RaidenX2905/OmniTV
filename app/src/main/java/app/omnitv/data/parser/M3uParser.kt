/*
 * OmniTV Streaming Playlist Parser
 */
package app.omnitv.data.parser

import app.omnitv.data.model.Channel
import java.io.BufferedReader
import java.io.InputStream
import java.util.regex.Pattern

/**
 * Fast streaming M3U/M3U8 playlist parser for low-resource TV devices.
 * Groups quality variants of the same channel and selects highest quality stream.
 */
object M3uParser {

    private val ATTRIBUTE_REGEX = Regex("""([\w-]+)="([^"]*)"""")

    const val MAX_RAW_CHANNELS = 25000
    const val MAX_FINALIZED_CHANNELS = 12000
    private const val MAX_LINE_LENGTH = 8192
    private val ALLOWED_SCHEMES = setOf("http://", "https://", "rtsp://", "rtmp://", "udp://", "rtp://", "mms://")

    data class Result(
        val channels: List<Channel>,
        val declaredEpgUrl: String?,
        val skippedEntries: Int,
    )

    fun parse(input: InputStream, sourceId: Long): Result =
        input.bufferedReader().use { parse(it, sourceId) }

    // Memory cache with URL/key isolation to avoid cross-playlist leakage
    private val memoryCache = java.util.concurrent.ConcurrentHashMap<String, Result>()

    fun parseCached(key: String, text: String, sourceId: Long): Result {
        val contentKey = "$key:${text.length}:${text.hashCode()}"
        memoryCache[contentKey]?.let { return it }
        val r = parse(text, sourceId)
        if (memoryCache.size >= 3) {
            memoryCache.clear()
        }
        memoryCache[contentKey] = r
        return r
    }

    fun clearCache() {
        memoryCache.clear()
    }

    fun parse(text: String, sourceId: Long): Result =
        parse(text.reader().buffered(), sourceId)

    data class QualityInfo(val rank: Int, val label: String, val cleanName: String, val groupKey: String)

    private val QUALITY_REGEX = Regex("""(?i)\b(4k|uhd|fhd|hd|sd|1080p|720p|576p|480p|hevc|h265|raw|fps)\b""")
    private val BRACKETS_REGEX = Regex("""[\[\(\]\)]""")
    private val SPACES_REGEX = Regex("""\s+""")
    private val ALPHANUM_REGEX = Regex("""[^a-z0-9]""")

    fun parseQualityAndClean(rawName: String): QualityInfo {
        var name = rawName.trim()
        var rank = 100 // default SD / base
        var label = ""

        when {
            name.contains("4K", ignoreCase = true) || name.contains("UHD", ignoreCase = true) -> {
                rank = 500
                label = "4K"
            }
            name.contains("FHD", ignoreCase = true) || name.contains("1080P", ignoreCase = true) -> {
                rank = 400
                label = "FHD"
            }
            name.contains("HD", ignoreCase = true) || name.contains("720P", ignoreCase = true) -> {
                rank = 300
                label = "HD"
            }
            name.contains("SD", ignoreCase = true) || name.contains("576P", ignoreCase = true) || name.contains("480P", ignoreCase = true) -> {
                rank = 200
                label = "SD"
            }
        }

        // Clean out prefix tags like "US | " or "UK: "
        if (name.contains("|")) {
            name = name.substringAfterLast("|").trim()
        } else if (name.contains(" - ")) {
            name = name.substringAfterLast(" - ").trim()
        } else if (name.contains(":")) {
            name = name.substringAfterLast(":").trim()
        }

        // Strip quality indicators from channel name for display and grouping
        val cleanName = name
            .replace(QUALITY_REGEX, "")
            .replace(BRACKETS_REGEX, "")
            .trim()
            .replace(SPACES_REGEX, " ")

        val groupKey = cleanName.lowercase().replace(ALPHANUM_REGEX, "")

        return QualityInfo(
            rank = rank,
            label = label,
            cleanName = if (cleanName.isNotBlank()) cleanName else rawName,
            groupKey = if (groupKey.isNotBlank()) groupKey else rawName.lowercase(),
        )
    }

    fun parse(reader: BufferedReader, sourceId: Long): Result {
        val rawChannels = ArrayList<Channel>()
        var declaredEpgUrl: String? = null
        var skipped = 0

        var pendingName: String? = null
        var pendingAttributes: Map<String, String> = emptyMap()
        var pendingNumber: Int? = null
        var index = 0

        reader.forEachLine { rawLine ->
            if (rawLine.length > MAX_LINE_LENGTH) {
                skipped++
                return@forEachLine
            }
            val line = rawLine.trim()
            when {
                line.isEmpty() -> Unit

                line.startsWith("#EXTM3U", ignoreCase = true) -> {
                    val attributes = parseAttributes(line)
                    declaredEpgUrl = attributes["url-tvg"]
                        ?: attributes["x-tvg-url"]
                        ?: declaredEpgUrl
                }

                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingAttributes = parseAttributes(line)
                    pendingName = displayNameOf(line, pendingAttributes)
                    pendingNumber = pendingAttributes["tvg-chno"]?.toIntOrNull()
                }

                line.startsWith("#") -> Unit

                else -> {
                    val rawName = pendingName
                    val lowerUrl = line.lowercase()
                    val isValidScheme = ALLOWED_SCHEMES.any { lowerUrl.startsWith(it) }
                    if (rawName.isNullOrBlank() || !isValidScheme) {
                        skipped++
                    } else if (rawChannels.size < MAX_RAW_CHANNELS) {
                        val attributes = pendingAttributes
                        val q = parseQualityAndClean(rawName)
                        val category = attributes["group-title"]?.takeIf { it.isNotBlank() } ?: "Live TV"
                        val streamId = attributes["tvg-id"]?.takeIf { it.isNotBlank() } ?: q.groupKey
                        val searchKey = "${q.cleanName} $category".lowercase()

                        rawChannels += Channel(
                            sourceId = sourceId,
                            streamId = streamId,
                            name = rawName,
                            displayName = q.cleanName,
                            groupKey = "${category.lowercase()}:${q.groupKey}",
                            qualityRank = q.rank,
                            qualityLabel = q.label,
                            categoryId = category,
                            logoUrl = (attributes["tvg-logo"] ?: attributes["logo"])?.takeIf { it.isNotBlank() },
                            epgChannelId = attributes["tvg-id"]?.takeIf { it.isNotBlank() },
                            number = pendingNumber,
                            streamUrl = line,
                            sortIndex = index++,
                            searchKey = searchKey,
                        )
                    } else {
                        skipped++
                    }
                    pendingName = null
                    pendingAttributes = emptyMap()
                    pendingNumber = null
                }
            }
        }

        // Group channels by groupKey (or streamId) and retain quality variants as fallback streams
        val groupedVariants = LinkedHashMap<String, ArrayList<Channel>>()
        for (ch in rawChannels) {
            val key = if (ch.groupKey.isNotBlank()) ch.groupKey else ch.streamId
            groupedVariants.getOrPut(key) { ArrayList() }.add(ch)
        }

        val finalizedChannels = ArrayList<Channel>(groupedVariants.size.coerceAtMost(MAX_FINALIZED_CHANNELS))
        for (variants in groupedVariants.values) {
            if (finalizedChannels.size >= MAX_FINALIZED_CHANNELS) break // Exact 12,000 channel cap for low-end device stability
            // Sort descending: highest quality rank first
            val sorted = variants.sortedByDescending { it.qualityRank }
            val primary = sorted.first()
            val distinctStreams = sorted.map { it.streamUrl }.distinct()
            val alternatives = distinctStreams.filter { it != primary.streamUrl }
            finalizedChannels.add(primary.copy(alternativeStreamUrls = alternatives))
        }

        return Result(finalizedChannels, declaredEpgUrl, skipped)
    }

    private fun displayNameOf(line: String, attributes: Map<String, String>): String? {
        val afterComma = line.substringAfterLast(',', missingDelimiterValue = "").trim()
        return afterComma.takeIf { it.isNotBlank() }
            ?: attributes["tvg-name"]?.takeIf { it.isNotBlank() }
    }

    private fun parseAttributes(line: String): Map<String, String> =
        ATTRIBUTE_REGEX.findAll(line).associate { match ->
            match.groupValues[1].lowercase() to match.groupValues[2]
        }
}
