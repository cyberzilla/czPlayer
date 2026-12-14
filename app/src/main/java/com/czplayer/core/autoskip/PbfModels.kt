package com.czplayer.core.autoskip

enum class PbfEncoding {
    UTF_16LE,
    UTF_16BE,
    UTF_8
}

enum class SkipAction(val tag: String) {
    SKIP("skip"),
    MUTE("mute"),
    BLUR("blur");

    companion object {
        fun priority(action: SkipAction): Int = when (action) {
            SKIP -> 3
            BLUR -> 2
            MUTE -> 1
        }
    }
}

data class PbfBookmarkEntry(
    val index: Int,
    val timestampMs: Long,
    val rawTitle: String,
    val hexData: String = "",
    val isSkipControl: Boolean = false
)

data class PbfPlaySkipEntry(
    val index: Int,
    val enabled: Boolean,
    val startMs: Long,
    val durationMs: Long,
    val title: String = ""
)

data class PbfSection(
    val name: String,
    val rawLines: List<String>
)

data class PbfDocument(
    val encoding: PbfEncoding = PbfEncoding.UTF_16LE,
    val hasBom: Boolean = true,
    val bookmarks: List<PbfBookmarkEntry> = emptyList(),
    val playSkips: List<PbfPlaySkipEntry> = emptyList(),
    val otherSections: List<PbfSection> = emptyList(),
    val sectionOrder: List<String> = listOf("PlaySkip", "Bookmark")
)

data class SkipZone(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val action: SkipAction = SkipAction.SKIP,
    val label: String = "",
    val sourceIndices: List<Int> = emptyList()
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)

    fun contains(positionMs: Long): Boolean = positionMs in startMs until endMs
}

enum class AutoSkipProfile {
    STRICT,
    CONVENIENCE
}

enum class ConvenienceBehavior {
    INSTANT_SKIP,
    PROMPT_BUTTON
}

data class AutoSkipSettings(
    val enabled: Boolean = true,
    val profile: AutoSkipProfile = AutoSkipProfile.STRICT,
    val convenienceBehavior: ConvenienceBehavior = ConvenienceBehavior.INSTANT_SKIP,
    val rangeMode: Boolean = false,
    val blurAlsoMutesAudio: Boolean = true,
    val lookaheadMs: Long = 120L
)
