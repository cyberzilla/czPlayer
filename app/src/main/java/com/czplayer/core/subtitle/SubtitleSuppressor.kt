package com.czplayer.core.subtitle

import com.czplayer.core.autoskip.AutoSkipController

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SubtitleSuppressor {

    private val SRT_TIME_REGEX = Regex(
        """(\d{2}):(\d{2}):(\d{2})[,.](\d{3})\s*-->\s*(\d{2}):(\d{2}):(\d{2})[,.](\d{3})"""
    )
    private val ASS_DIALOGUE_REGEX = Regex(
        """^Dialogue:\s*\d+,(\d+):(\d{2}):(\d{2})\.(\d{2}),(\d+):(\d{2}):(\d{2})\.(\d{2}),([^,]*,){6}(.*)$"""
    )

    fun parseCues(content: String, extension: String): List<SubtitleCue> {
        val ext = extension.lowercase()
        return if (ext == "ass" || ext == "ssa") {
            parseAss(content)
        } else {
            parseSrtOrVtt(content)
        }
    }

    fun shouldHideSubtitleAt(
        positionMs: Long,
        subtitleDelayMs: Long,
        cues: List<SubtitleCue>,
        autoSkipController: AutoSkipController,
        isZoneMutedOrBlurred: Boolean
    ): Boolean {
        if (isZoneMutedOrBlurred) return true
        if (cues.isEmpty()) {
            return autoSkipController.shouldSuppressSubtitle(positionMs, positionMs + 50L, 0L)
        }
        val activeAtPos = cues.filter { cue ->
            val effectiveStart = cue.startMs + subtitleDelayMs
            val effectiveEnd = cue.endMs + subtitleDelayMs
            positionMs in effectiveStart..effectiveEnd
        }
        if (activeAtPos.isEmpty()) return false
        return activeAtPos.any { cue ->
            autoSkipController.shouldSuppressSubtitle(cue.startMs, cue.endMs, subtitleDelayMs)
        }
    }

    private fun parseSrtOrVtt(content: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val blocks = content.split(Regex("""\r?\n\r?\n+"""))
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLineIdx = lines.indexOfFirst { SRT_TIME_REGEX.containsMatchIn(it) }
            if (timeLineIdx < 0) continue
            val m = SRT_TIME_REGEX.find(lines[timeLineIdx]) ?: continue
            val startMs = toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val text = lines.drop(timeLineIdx + 1).joinToString("\n")
            if (endMs > startMs) cues += SubtitleCue(startMs, endMs, text)
        }
        return cues
    }

    private fun parseAss(content: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            val m = ASS_DIALOGUE_REGEX.matchEntire(line) ?: continue
            val startMs = toMs(
                m.groupValues[1], m.groupValues[2], m.groupValues[3],
                (m.groupValues[4].toIntOrNull()?.times(10) ?: 0).toString()
            )
            val endMs = toMs(
                m.groupValues[5], m.groupValues[6], m.groupValues[7],
                (m.groupValues[8].toIntOrNull()?.times(10) ?: 0).toString()
            )
            val text = m.groupValues[10]
            if (endMs > startMs) cues += SubtitleCue(startMs, endMs, text)
        }
        return cues
    }

    private fun toMs(h: String, m: String, s: String, ms: String): Long {
        val hh = h.toLongOrNull() ?: 0L
        val mm = m.toLongOrNull() ?: 0L
        val ss = s.toLongOrNull() ?: 0L
        val millis = ms.toLongOrNull() ?: 0L
        return ((hh * 3600L + mm * 60L + ss) * 1000L) + millis
    }
}
