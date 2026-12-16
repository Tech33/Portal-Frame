package com.portalhacks.frame

import java.util.Locale

/**
 * Parses announcement messages and `#showcase:...` / date / location tags consistently across
 * [CloudRelayPoller] (background) and [SlideshowComposeActivity] (foreground).
 */
internal object ShowcaseCommandParser {

    data class Result(
        val displayMessage: String,
        val mode: String?,
        val location: String?,
    )

    private val HASH_PREFIXED_REGEX = Regex(
        """#(?:showcase:(?:date:)?|date:|showcase:|location:)([A-Za-z0-9_.-]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val HASH_PRESET_REGEX = Regex(
        """#(fresh_mix|all|recent_trip|recently_added|last_7_days|last_30_days|7days|30days)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(rawText: String): Result {
        val trimmed = rawText.trim()
        var displayMsg = trimmed
        var targetMode: String? = null
        var targetLoc: String? = null

        val hashMatch = HASH_PREFIXED_REGEX.find(trimmed) ?: HASH_PRESET_REGEX.find(trimmed)
        if (hashMatch != null) {
            val fullTag = hashMatch.groupValues[0]
            val tag = (
                if (hashMatch.groupValues[1].isNotEmpty()) hashMatch.groupValues[1]
                else fullTag.removePrefix("#")
            ).trim()
            displayMsg = trimmed.replace(fullTag, "").trim()
            val lowerTag = tag.lowercase(Locale.US).replace("-", "_")
            when {
                lowerTag == "all" -> {
                    targetMode = "all"
                    targetLoc = ""
                }
                lowerTag in listOf("recently_added", "added") -> {
                    targetMode = "recently_added"
                    targetLoc = ""
                }
                lowerTag in listOf("fresh_mix", "fresh", "mix") -> {
                    targetMode = "fresh_mix"
                }
                lowerTag in listOf("recent", "recent_trip", "trip") -> {
                    targetMode = "recent_trip"
                    targetLoc = ""
                }
                lowerTag in listOf("last_7_days", "7_days", "7days") -> {
                    targetMode = "last_7_days"
                    targetLoc = ""
                }
                lowerTag in listOf("last_30_days", "30_days", "30days") -> {
                    targetMode = "last_30_days"
                    targetLoc = ""
                }
                DateRangeParser.parse(tag) != null -> {
                    targetMode = "date_range"
                    targetLoc = tag
                }
                else -> {
                    targetMode = "location"
                    targetLoc = tag.replace("_", " ")
                }
            }
        }

        if (targetMode == null) {
            val dateRange = DateRangeParser.parse(displayMsg)
            if (dateRange != null) {
                targetMode = "date_range"
                targetLoc = dateRange.label
            }
        }

        if (targetMode == null) {
            val locationClue = LocationExtractor.extractLocation(displayMsg)
            if (locationClue != null) {
                targetMode = "location"
                targetLoc = locationClue.primary
            }
        }

        return Result(displayMsg, targetMode, targetLoc)
    }

    fun isDescendingShowcaseMode(mode: String?): Boolean =
        mode in listOf(
            "last_7_days",
            "last_30_days",
            "fresh_mix",
            "recent_trip",
            "recently_added",
            "date_descending",
            "date_range",
        )
}
