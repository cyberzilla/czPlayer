package com.czplayer.core.engine

import com.czplayer.core.autoskip.ZoneOverlayState

enum class DecoderMode(val displayName: String, val hwdecValue: String) {
    AUTO("Auto (HW)", "mediacodec,mediacodec-copy"),
    HW("HW", "mediacodec"),
    HW_PLUS("HW+", "mediacodec-copy"),
    SW("SW", "no")
}

enum class AspectRatioMode(val displayName: String) {
    FIT("Fit to Screen"),
    STRETCH("Stretch"),
    CROP("Crop"),
    ORIGINAL("100% Original")
}

enum class TrackType {
    VIDEO,
    AUDIO,
    SUBTITLE
}

data class MediaTrack(
    val id: Int,
    val type: TrackType,
    val title: String,
    val language: String?,
    val codec: String?,
    val isSelected: Boolean,
    val isDefault: Boolean = false,
    val isForced: Boolean = false
)

data class EqualizerPreset(
    val name: String,
    val bandsDb: List<Float>
) {
    companion object {
        val BAND_FREQUENCIES_HZ = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

        val PRESETS = listOf(
            EqualizerPreset("Normal", List(10) { 0f }),
            EqualizerPreset("Bass Boost", listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 1f, 2f)),
            EqualizerPreset("Vocal / Dialog", listOf(-2f, -1f, 0f, 2f, 4f, 4f, 3f, 1f, 0f, -1f)),
            EqualizerPreset("Cinema", listOf(4f, 3f, 1f, 0f, -1f, 0f, 2f, 3f, 4f, 3f)),
            EqualizerPreset("Treble Boost", listOf(0f, 0f, 0f, 0f, 0f, 1f, 3f, 5f, 6f, 6f))
        )
    }
}

data class SubtitleStyleConfig(
    val fontFamily: String = "Droid Sans",
    val fontSize: Int = 34,
    val fontSizeScale: Float = 1.0f,
    val bold: Boolean = false,
    val bottomPosPercent: Int = 92,
    val textColorHex: String = "#FFFFFFFF",
    val borderColorHex: String = "#FF000000",
    val borderSize: Float = 2.2f,
    val shadowOffset: Float = 1.0f,
    val blurRadius: Float = 0.35f,
    val letterSpacing: Float = 0.3f,
    val backgroundBoxColorHex: String = "#00000000",
    val assOverrideMode: String = "force",
    val customFontDir: String? = null
)

data class EnginePlaybackState(
    val isInitialized: Boolean = false,
    val isLoaded: Boolean = false,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = true,
    val isBuffering: Boolean = false,
    val isEnded: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoAspect: Double = 16.0 / 9.0,
    val decoderMode: DecoderMode = DecoderMode.AUTO,
    val activeHwdec: String = "",
    val boostVolumePercent: Int = 100,
    val equalizerEnabled: Boolean = false,
    val equalizerBandsDb: List<Float> = List(10) { 0f },
    val tracks: List<MediaTrack> = emptyList(),
    val subtitleVisible: Boolean = true,
    val subtitleDelayMs: Long = 0L,
    val subtitleStyle: SubtitleStyleConfig = SubtitleStyleConfig(),
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FIT,
    val zoomScale: Float = 1.0f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val abRepeatStartMs: Long? = null,
    val abRepeatEndMs: Long? = null,
    val zoneOverlay: ZoneOverlayState = ZoneOverlayState(),
    val errorMessage: String? = null
)
