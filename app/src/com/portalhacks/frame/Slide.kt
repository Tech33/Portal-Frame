package com.portalhacks.frame

/**
 * One slideshow item: an image id (asset path or URL), an optional caption
 * override (e.g. an "On this day" badge — normal captions are derived at display
 * time from [timeMs]), the capture instant in epoch millis (timezone-adjusted to
 * the photo's local wall clock, or [NO_DATE] when unknown), and whether the photo
 * is portrait (taller than wide) for side-by-side pairing.
 */
class Slide @JvmOverloads constructor(
    @JvmField val id: String,
    @JvmField val caption: String?, // caption override, or null to derive from timeMs
    @JvmField val timeMs: Long = NO_DATE, // capture instant (tz-adjusted) or NO_DATE
    @JvmField val portrait: Boolean = false,
    @JvmField val location: String? = null,
    @JvmField val addedMs: Long = NO_DATE, // upload/album-added instant or NO_DATE
) {
    companion object {
        /** Sentinel for "no capture date available" (e.g. bundled sample slides). */
        const val NO_DATE: Long = Long.MIN_VALUE

        private val CORRUPT_CAPTION_CHARS = charArrayOf('[', ']', '{', '}', '<', '>')
        private val CAMERA_FILE_REGEX = Regex(
            """^(?:IMG|DSC|PXL|MVIMG|VID|Screenshot)[_-].*|.*\.(?:jpe?g|png|heic|webp|gif|mp4|mov)$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Returns a trimmed, human-readable caption or `null` if [raw] is blank, purely numeric,
         * an internal ID/URL, or a scraped JS/JSON fragment (e.g. `,0,1794174977781,[`).
         */
        @JvmStatic
        fun sanitizeCaption(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.length < 3 || trimmed.length > 100) return null
            if (trimmed.startsWith(",") || trimmed.endsWith(",")) return null
            if (trimmed.any { it in CORRUPT_CAPTION_CHARS }) return null
            if (trimmed.contains("/") || trimmed.contains("\\")) return null
            if (trimmed.startsWith("AF1Qip") ||
                trimmed.startsWith("CAE") ||
                trimmed.startsWith("CAMS") ||
                trimmed.startsWith("CIHM")
            ) {
                return null
            }
            if (trimmed.all { it.isDigit() }) return null
            if (CAMERA_FILE_REGEX.matches(trimmed)) return null
            return trimmed
        }
    }
}
