package com.czplayer.core.autoskip

import java.util.UUID

object SkipZoneResolver {

    private val DURATION_BRACKET_REGEX = Regex(
        """(?:\[(\d+(?:\.\d+)?)\s*(ms|s|m)\]|\+(\d+(?:\.\d+)?)\s*(ms|s|m)\b)""",
        RegexOption.IGNORE_CASE
    )
    private val MINUTE_SECOND_REGEX = Regex(
        """\[(\d{1,2}):(\d{2})\]|\+(\d{1,2}):(\d{2})\b"""
    )

    private val END_KEYWORDS = listOf(
        "[/skip]", "[/mute]", "[/blur]", "[/black]",
        "skip end", "mute end", "blur end", "blackout end",
        "sensor end", "end", "stop", "resume"
    )

    private val START_KEYWORDS = listOf(
        "[skip]", "[mute]", "[blur]", "[black]",
        "skip start", "mute start", "blur start", "blackout start",
        "sensor start", "sensor", "skip", "mute", "blur", "blackout",
        "start", "begin", "opening", "intro", "op"
    )

    fun isSkipControlTitle(rawTitle: String): Boolean {
        val lower = rawTitle.trim().lowercase()
        if (lower.isEmpty()) return false
        if (extractExplicitDurationMs(rawTitle) != null) return true
        return END_KEYWORDS.any { lower.contains(it) } ||
            START_KEYWORDS.any { containsKeywordToken(lower, it) }
    }

    fun resolve(
        document: PbfDocument,
        rangeMode: Boolean = false,
        videoDurationMs: Long = Long.MAX_VALUE
    ): List<SkipZone> {
        val rawZones = mutableListOf<SkipZone>()

        // 1. Parse native PotPlayer [PlaySkip] rules: index=enabled*startMs*durationMs
        for (ps in document.playSkips) {
            if (!ps.enabled || ps.durationMs <= 0L) continue
            val startMs = ps.startMs.coerceAtLeast(0L)
            val endMs = startMs + ps.durationMs
            val label = ps.title.ifBlank { "PotPlayer Skip" }
            rawZones += SkipZone(
                id = stableId(startMs, endMs, label),
                startMs = startMs,
                endMs = endMs,
                action = detectAction(ps.title),
                label = label,
                sourceIndices = listOf(ps.index)
            )
        }

        // 2. Parse [Bookmark] markers
        val sorted = document.bookmarks
            .filter { it.timestampMs >= 0L }
            .sortedWith(compareBy<PbfBookmarkEntry> { it.timestampMs }.thenBy { it.index })

        if (sorted.isEmpty()) return normalizeZones(rawZones, videoDurationMs)

        val unpairedForRangeMode = mutableListOf<PbfBookmarkEntry>()

        var pendingStart: PbfBookmarkEntry? = null

        for (entry in sorted) {
            val explicitDurationMs = extractExplicitDurationMs(entry.rawTitle)
            if (explicitDurationMs != null && explicitDurationMs > 0L) {
                rawZones += SkipZone(
                    id = stableId(entry.timestampMs, entry.timestampMs + explicitDurationMs, entry.rawTitle),
                    startMs = entry.timestampMs,
                    endMs = entry.timestampMs + explicitDurationMs,
                    action = detectAction(entry.rawTitle),
                    label = cleanLabel(entry.rawTitle),
                    sourceIndices = listOf(entry.index)
                )
                continue
            }

            val role = classifyMarkerRole(entry.rawTitle)
            when (role) {
                MarkerRole.END -> {
                    val start = pendingStart
                    if (start != null && entry.timestampMs > start.timestampMs) {
                        rawZones += SkipZone(
                            id = stableId(start.timestampMs, entry.timestampMs, start.rawTitle),
                            startMs = start.timestampMs,
                            endMs = entry.timestampMs,
                            action = detectAction(start.rawTitle, entry.rawTitle),
                            label = cleanLabel(start.rawTitle).ifBlank { cleanLabel(entry.rawTitle) },
                            sourceIndices = listOf(start.index, entry.index)
                        )
                        pendingStart = null
                    }
                }
                MarkerRole.START -> {
                    // Deterministic conflict rule: orphan previous Start is replaced by latest Start
                    pendingStart = entry
                }
                MarkerRole.NEUTRAL -> {
                    if (rangeMode) {
                        unpairedForRangeMode += entry
                    }
                }
            }
        }

        if (rangeMode && unpairedForRangeMode.size >= 2) {
            var i = 0
            while (i + 1 < unpairedForRangeMode.size) {
                val s = unpairedForRangeMode[i]
                val e = unpairedForRangeMode[i + 1]
                if (e.timestampMs > s.timestampMs) {
                    rawZones += SkipZone(
                        id = stableId(s.timestampMs, e.timestampMs, s.rawTitle),
                        startMs = s.timestampMs,
                        endMs = e.timestampMs,
                        action = detectAction(s.rawTitle, e.rawTitle),
                        label = cleanLabel(s.rawTitle).ifBlank { "Segment ${i / 2 + 1}" },
                        sourceIndices = listOf(s.index, e.index)
                    )
                }
                i += 2
            }
        }

        return normalizeZones(rawZones, videoDurationMs)
    }

    fun normalizeZones(
        zones: List<SkipZone>,
        videoDurationMs: Long = Long.MAX_VALUE
    ): List<SkipZone> {
        val valid = zones
            .mapNotNull { zone ->
                val clampedStart = zone.startMs.coerceAtLeast(0L)
                val clampedEnd = if (videoDurationMs in 1L until Long.MAX_VALUE) {
                    zone.endMs.coerceAtMost(videoDurationMs)
                } else {
                    zone.endMs
                }
                if (clampedEnd <= clampedStart) null
                else zone.copy(startMs = clampedStart, endMs = clampedEnd)
            }
            .sortedWith(compareBy<SkipZone> { it.startMs }.thenByDescending { SkipAction.priority(it.action) }.thenBy { it.endMs })

        if (valid.isEmpty()) return emptyList()

        val merged = mutableListOf<SkipZone>()
        for (candidate in valid) {
            val prev = merged.lastOrNull()
            if (prev == null) {
                merged += candidate
                continue
            }

            if (candidate.startMs <= prev.endMs) {
                if (prev.action == candidate.action) {
                    // Merge adjacent or overlapping zones with identical action
                    merged[merged.lastIndex] = prev.copy(
                        id = stableId(prev.startMs, maxOf(prev.endMs, candidate.endMs), prev.label),
                        endMs = maxOf(prev.endMs, candidate.endMs),
                        label = prev.label.ifBlank { candidate.label },
                        sourceIndices = (prev.sourceIndices + candidate.sourceIndices).distinct()
                    )
                } else if (SkipAction.priority(prev.action) >= SkipAction.priority(candidate.action)) {
                    // Higher-priority action (e.g. SKIP) covers overlapping portion; keep tail of lower priority if longer
                    if (candidate.endMs > prev.endMs) {
                        merged += candidate.copy(
                            id = stableId(prev.endMs, candidate.endMs, candidate.label),
                            startMs = prev.endMs
                        )
                    }
                } else {
                    // Incoming higher-priority action splits/truncates lower-priority zone
                    if (candidate.startMs > prev.startMs) {
                        merged[merged.lastIndex] = prev.copy(endMs = candidate.startMs)
                    } else {
                        merged.removeAt(merged.lastIndex)
                    }
                    merged += candidate
                    if (prev.endMs > candidate.endMs) {
                        merged += prev.copy(
                            id = stableId(candidate.endMs, prev.endMs, prev.label),
                            startMs = candidate.endMs
                        )
                    }
                }
            } else {
                merged += candidate
            }
        }
        return merged
    }

    internal fun extractExplicitDurationMs(rawTitle: String): Long? {
        MINUTE_SECOND_REGEX.find(rawTitle)?.let { match ->
            val mins = (match.groups[1]?.value ?: match.groups[3]?.value)?.toLongOrNull() ?: 0L
            val secs = (match.groups[2]?.value ?: match.groups[4]?.value)?.toLongOrNull() ?: 0L
            val totalMs = (mins * 60L + secs) * 1000L
            if (totalMs > 0L) return totalMs
        }

        DURATION_BRACKET_REGEX.find(rawTitle)?.let { match ->
            val numStr = match.groups[1]?.value ?: match.groups[3]?.value
            val unit = (match.groups[2]?.value ?: match.groups[4]?.value)?.lowercase()
            val value = numStr?.toDoubleOrNull() ?: return null
            val ms = when (unit) {
                "ms" -> value.toLong()
                "s" -> (value * 1000.0).toLong()
                "m" -> (value * 60_000.0).toLong()
                else -> 0L
            }
            if (ms > 0L) return ms
        }
        return null
    }

    internal fun detectAction(vararg titles: String): SkipAction {
        val combined = titles.joinToString(" ").lowercase()
        return when {
            combined.contains("[mute]") || containsKeywordToken(combined, "mute") -> SkipAction.MUTE
            combined.contains("[blur]") || combined.contains("[black]") ||
                containsKeywordToken(combined, "blur") || containsKeywordToken(combined, "blackout") -> SkipAction.BLUR
            else -> SkipAction.SKIP
        }
    }

    private enum class MarkerRole { START, END, NEUTRAL }

    private fun classifyMarkerRole(rawTitle: String): MarkerRole {
        val lower = rawTitle.trim().lowercase()
        if (lower.isEmpty()) return MarkerRole.NEUTRAL
        if (END_KEYWORDS.any { containsKeywordToken(lower, it) || lower.contains(it) && it.startsWith("[/") }) {
            return MarkerRole.END
        }
        if (START_KEYWORDS.any { containsKeywordToken(lower, it) || lower.contains(it) && it.startsWith("[") }) {
            return MarkerRole.START
        }
        return MarkerRole.NEUTRAL
    }

    private fun containsKeywordToken(text: String, keyword: String): Boolean {
        if (keyword.startsWith("[")) return text.contains(keyword)
        val regex = Regex("""(?:^|[^a-z0-9])${Regex.escape(keyword)}(?:$|[^a-z0-9])""")
        return regex.containsMatchIn(text)
    }

    internal fun cleanLabel(rawTitle: String): String {
        return rawTitle
            .replace(Regex("""\[/?(?:skip|mute|blur|black)\]""", RegexOption.IGNORE_CASE), "")
            .replace(DURATION_BRACKET_REGEX, "")
            .replace(MINUTE_SECOND_REGEX, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    internal fun stableId(startMs: Long, endMs: Long, label: String): String {
        val key = "$startMs:$endMs:${label.trim().lowercase()}"
        return UUID.nameUUIDFromBytes(key.toByteArray()).toString()
    }
}
