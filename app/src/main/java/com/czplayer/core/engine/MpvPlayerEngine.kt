package com.czplayer.core.engine

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.czplayer.core.autoskip.AutoSkipController
import com.czplayer.core.autoskip.SkipCommand
import com.czplayer.core.autoskip.SkipZone
import com.czplayer.core.subtitle.SubtitleCue
import com.czplayer.core.subtitle.SubtitleFontProvider
import com.czplayer.core.subtitle.SubtitleSuppressor
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.ln

sealed interface EngineEvent {
    data object PlaybackCompletedBySkip : EngineEvent
    data object EndOfFileReached : EngineEvent
    data class ShowUndoSkipBanner(val zone: SkipZone, val durationMs: Long = 3000L) : EngineEvent
    data class DecoderFallbackOccurred(val from: DecoderMode, val to: DecoderMode) : EngineEvent
    data class Error(val message: String) : EngineEvent
}

@Singleton
class MpvPlayerEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val autoSkipController: AutoSkipController
) : MPVLib.EventObserver {

    private data class PendingMediaLoad(
        val uri: Uri,
        val filePath: String?,
        val decoderMode: DecoderMode,
        val startPositionMs: Long,
        val externalSubtitlePaths: List<String>,
        val generation: Long,
        val isDecoderReload: Boolean
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mpvExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "czplayer-mpv-thread")
    }

    private var mpv: MPVLib? = null
    @Volatile private var attachedSurface: Surface? = null
    @Volatile private var surfaceWidth: Int = 0
    @Volatile private var surfaceHeight: Int = 0
    private var activePfd: ParcelFileDescriptor? = null

    @Volatile private var currentUri: Uri? = null
    @Volatile private var currentFilePath: String? = null
    @Volatile private var currentDisplayTitle: String? = null
    @Volatile var backgroundPlayEnabled: Boolean = false
    @Volatile private var pendingResumeMs: Long = 0L
    @Volatile private var pendingResumeIsDecoderReload: Boolean = false
    private var pendingLoad: PendingMediaLoad? = null
    private val pendingSubtitlesLock = Any()
    private val pendingExternalSubtitles = mutableListOf<String>()
    private val attachedExternalSubtitlePaths = mutableListOf<String>()
    @Volatile private var isFileLoadedOnMpvThread: Boolean = false
    private val loadGeneration = AtomicLong(0L)
    @Volatile private var startedGeneration: Long = -1L
    @Volatile private var userManuallyMuted: Boolean = false
    @Volatile private var externalCues: List<SubtitleCue> = emptyList()
    private val tickerInFlight = AtomicBoolean(false)
    private val previewQueued = AtomicBoolean(false)
    @Volatile private var isUserScrubbing: Boolean = false
    @Volatile private var pendingPreviewSeekMs: Long = -1L
    @Volatile private var seekGuardTargetMs: Long = -1L
    @Volatile private var seekGuardUntilWallMs: Long = 0L
    private val evalLock = Any()
    private var tickerJob: Job? = null
    private var curtainTimeoutJob: Job? = null
    @Volatile private var lastErrorLog: String? = null
    private var lastSentMute: Boolean? = null
    private var lastSentSubVisibility: Boolean? = null

    private lateinit var fontPaths: SubtitleFontProvider.FontPaths

    private val _state = MutableStateFlow(EnginePlaybackState())
    val state: StateFlow<EnginePlaybackState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<EngineEvent> = _events.asSharedFlow()

    private val logObserver = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
                lastErrorLog = "[$prefix] $text"
            }
        }
    }

    fun ensureInitialized() {
        mpvExecutor.execute {
            if (mpv != null) return@execute
            fontPaths = SubtitleFontProvider.ensureFontsReady(context)
            val instance = MPVLib.create(context) ?: run {
                _events.tryEmit(EngineEvent.Error("Gagal inisialisasi libmpv"))
                return@execute
            }
            configureDefaultOptions(instance)
            instance.addObserver(this)
            instance.addLogObserver(logObserver)
            instance.init()
            observeCoreProperties(instance)
            applySubtitleStyleInternal(instance, _state.value.subtitleStyle)
            mpv = instance
            attachedSurface?.let { surface ->
                if (surfaceWidth > 0 && surfaceHeight > 0) {
                    instance.setPropertyString("android-surface-size", "${surfaceWidth}x${surfaceHeight}")
                }
                instance.attachSurface(surface)
                instance.setPropertyString("vo", "gpu")
            }
            _state.update { it.copy(isInitialized = true) }
            pendingLoad?.let { load ->
                if (attachedSurface != null) {
                    pendingLoad = null
                    executeLoadOnMpvThread(load)
                }
            }
        }
    }

    private fun configureDefaultOptions(instance: MPVLib) {
        instance.setOptionString("config", "yes")
        instance.setOptionString("config-dir", fontPaths.configDir.absolutePath)
        instance.setOptionString("vo", "null")
        instance.setOptionString("gpu-context", "android")
        instance.setOptionString("opengl-es", "yes")
        instance.setOptionString("hwdec", _state.value.decoderMode.hwdecValue)
        instance.setOptionString("hwdec-codecs", "all")
        instance.setOptionString("keepaspect", "yes")
        instance.setOptionString("keepaspect-window", "no")
        instance.setOptionString("video-rotate", "auto")
        instance.setOptionString("ao", "audiotrack,opensles")
        instance.setOptionString("hr-seek", "yes")
        instance.setOptionString("hr-seek-framedrop", "yes")
        instance.setOptionString("audio-pitch-correction", "yes")
        instance.setOptionString("volume-max", "200")
        instance.setOptionString("keep-open", "yes")
        instance.setOptionString("embeddedfonts", "yes")
        instance.setOptionString("sub-ass", "yes")
        instance.setOptionString("sub-fonts-dir", fontPaths.fontsDir.absolutePath)
        instance.setOptionString("sub-codepage", "auto")
        instance.setOptionString("sub-auto", "no")
        instance.setOptionString("demuxer-max-bytes", "32MiB")
        instance.setOptionString("demuxer-max-back-bytes", "16MiB")
    }

    private fun observeCoreProperties(instance: MPVLib) {
        instance.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        instance.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        instance.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        instance.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        instance.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        instance.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        instance.observeProperty("video-params/w", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        instance.observeProperty("video-params/h", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        instance.observeProperty("video-params/aspect", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        instance.observeProperty("hwdec-current", MPVLib.MpvFormat.MPV_FORMAT_STRING)
    }

    fun attachSurface(surface: Surface, width: Int = 0, height: Int = 0) {
        attachedSurface = surface
        if (width > 0 && height > 0) {
            surfaceWidth = width
            surfaceHeight = height
        }
        mpvExecutor.execute {
            val instance = mpv ?: return@execute
            if (surfaceWidth > 0 && surfaceHeight > 0) {
                instance.setPropertyString("android-surface-size", "${surfaceWidth}x${surfaceHeight}")
            }
            instance.attachSurface(surface)
            instance.setPropertyString("vo", "gpu")
            instance.setPropertyString("vid", "auto")
            pendingLoad?.let { load ->
                pendingLoad = null
                executeLoadOnMpvThread(load)
            }
        }
    }

    fun onSurfaceResized(surface: Surface?, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val prevW = surfaceWidth
        val prevH = surfaceHeight
        val orientationSwapped = prevW > 0 && prevH > 0 && ((prevW > prevH) != (width > height))
        surfaceWidth = width
        surfaceHeight = height
        mpvExecutor.execute {
            val instance = mpv ?: return@execute
            if (orientationSwapped && surface != null) {
                // Force EGLSurface recreation on orientation flip to avoid stale driver geometry
                instance.setPropertyString("vo", "null")
                instance.detachSurface()
                instance.setPropertyString("android-surface-size", "${width}x${height}")
                instance.attachSurface(surface)
                instance.setPropertyString("vo", "gpu")
                instance.setPropertyString("vid", "auto")
            } else {
                instance.setPropertyString("android-surface-size", "${width}x${height}")
            }
        }
    }

    fun detachSurface() {
        attachedSurface = null
        mpvExecutor.execute {
            val instance = mpv ?: return@execute
            instance.setPropertyString("vo", "null")
            instance.detachSurface()
        }
    }

    fun loadMedia(
        uri: Uri,
        filePath: String?,
        decoderMode: DecoderMode = DecoderMode.AUTO,
        startPositionMs: Long = 0L,
        externalSubtitlePaths: List<String> = emptyList(),
        preserveSessionState: Boolean = false
    ) {
        ensureInitialized()
        val generation = loadGeneration.incrementAndGet()
        val subsForLoad = synchronized(pendingSubtitlesLock) {
            if (!preserveSessionState) {
                attachedExternalSubtitlePaths.clear()
            }
            externalSubtitlePaths.forEach { path ->
                if (path !in attachedExternalSubtitlePaths) {
                    attachedExternalSubtitlePaths += path
                }
            }
            attachedExternalSubtitlePaths.toList()
        }
        val request = PendingMediaLoad(
            uri = uri,
            filePath = filePath,
            decoderMode = decoderMode,
            startPositionMs = startPositionMs,
            externalSubtitlePaths = subsForLoad,
            generation = generation,
            isDecoderReload = preserveSessionState
        )
        currentUri = uri
        currentFilePath = filePath
        pendingResumeMs = startPositionMs
        pendingResumeIsDecoderReload = preserveSessionState
        pendingPreviewSeekMs = -1L
        seekGuardTargetMs = -1L
        seekGuardUntilWallMs = 0L
        lastErrorLog = null

        if (!preserveSessionState) {
            externalCues = emptyList()
            autoSkipController.clearSessionBypasses()
            _state.update { current ->
                EnginePlaybackState(
                    isInitialized = current.isInitialized,
                    decoderMode = decoderMode,
                    boostVolumePercent = current.boostVolumePercent,
                    equalizerEnabled = current.equalizerEnabled,
                    equalizerBandsDb = current.equalizerBandsDb,
                    subtitleStyle = current.subtitleStyle
                )
            }
        } else {
            _state.update {
                it.copy(
                    isLoaded = false,
                    isEnded = false,
                    decoderMode = decoderMode,
                    errorMessage = null
                )
            }
        }

        mpvExecutor.execute {
            if (mpv == null || attachedSurface == null) {
                pendingLoad = request
            } else {
                pendingLoad = null
                executeLoadOnMpvThread(request)
            }
        }
        startTicker()
    }

    private fun executeLoadOnMpvThread(request: PendingMediaLoad) {
        val instance = mpv ?: return
        if (request.generation != loadGeneration.get()) return
        closeActivePfd()

        isFileLoadedOnMpvThread = false
        lastSentMute = null
        lastSentSubVisibility = null
        synchronized(pendingSubtitlesLock) {
            pendingExternalSubtitles.clear()
            pendingExternalSubtitles.addAll(request.externalSubtitlePaths)
        }
        instance.setPropertyString("hwdec", request.decoderMode.hwdecValue)
        if (!request.isDecoderReload) {
            instance.setPropertyDouble("speed", 1.0)
            instance.setPropertyDouble("sub-delay", 0.0)
            instance.setPropertyBoolean("sub-visibility", true)
            instance.setPropertyDouble("video-zoom", 0.0)
            instance.setPropertyDouble("video-pan-x", 0.0)
            instance.setPropertyDouble("video-pan-y", 0.0)
            instance.setPropertyBoolean("mute", userManuallyMuted)
            lastSentMute = userManuallyMuted
            lastSentSubVisibility = true
        }

        val targetSource = resolvePlayablePath(request.uri, request.filePath)
        if (targetSource == null) {
            _state.update { it.copy(errorMessage = "Tidak dapat membuka sumber video") }
            _events.tryEmit(EngineEvent.Error("Tidak dapat membuka sumber video"))
            return
        }

        instance.command(arrayOf("loadfile", targetSource, "replace"))
    }

    private fun resolvePlayablePath(uri: Uri, filePath: String?): String? {
        if (!filePath.isNullOrBlank() && File(filePath).canRead()) {
            return filePath
        }
        if (uri.scheme == "file") {
            return uri.path
        }
        if (uri.scheme == "http" || uri.scheme == "https") {
            return uri.toString()
        }
        return runCatching {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            activePfd = pfd
            "fd://${pfd.fd}"
        }.getOrNull()
    }

    fun play() {
        mpvExecutor.execute {
            mpv?.setPropertyBoolean("pause", false)
        }
    }

    fun pause() {
        mpvExecutor.execute {
            mpv?.setPropertyBoolean("pause", true)
        }
    }

    fun togglePlayPause() {
        val paused = _state.value.isPaused
        if (paused) play() else pause()
    }

    fun seekTo(rawTargetMs: Long, isUserGesture: Boolean = true, exact: Boolean = false) {
        val current = _state.value
        val targetMs = if (isUserGesture) {
            autoSkipController.onUserSeekRequested(
                fromPositionMs = current.positionMs,
                rawTargetMs = rawTargetMs,
                durationMs = current.durationMs
            )
        } else {
            if (current.durationMs > 0L) {
                rawTargetMs.coerceIn(0L, current.durationMs)
            } else {
                rawTargetMs.coerceAtLeast(0L)
            }
        }

        if (isUserGesture && current.zoneOverlay.isCurtainActive && !autoSkipController.isPositionInSkipZone(targetMs)) {
            autoSkipController.onSeekCompleted()
            _state.update {
                it.copy(zoneOverlay = it.zoneOverlay.copy(isCurtainActive = false))
            }
            applyMuteState(_state.value.zoneOverlay.isZoneMuted)
        }

        val targetSec = targetMs / 1000.0
        val mode = if (exact) "absolute+exact" else "absolute"
        pendingPreviewSeekMs = -1L
        seekGuardTargetMs = targetMs
        seekGuardUntilWallMs = System.currentTimeMillis() + 700L
        mpvExecutor.execute {
            mpv?.command(arrayOf("seek", "%.3f".format(Locale.US, targetSec), mode))
        }
        _state.update { it.copy(positionMs = targetMs, isEnded = false) }
    }

    fun setUserScrubbing(scrubbing: Boolean) {
        isUserScrubbing = scrubbing
        if (!scrubbing) {
            pendingPreviewSeekMs = -1L
        }
    }

    /**
     * Coalesced keyframe preview seek used while user drags the slider or swipes horizontally.
     * Skips frames inside Strict Mode skip zones to avoid leaking censored content.
     */
    fun scrubPreview(rawTargetMs: Long) {
        val dur = _state.value.durationMs
        val targetMs = if (dur > 0L) rawTargetMs.coerceIn(0L, dur) else rawTargetMs.coerceAtLeast(0L)
        if (autoSkipController.shouldDisableScrubbingPreviewAt(targetMs)) {
            return
        }
        seekGuardTargetMs = targetMs
        seekGuardUntilWallMs = System.currentTimeMillis() + 500L
        pendingPreviewSeekMs = targetMs
        _state.update { it.copy(positionMs = targetMs) }

        if (previewQueued.compareAndSet(false, true)) {
            mpvExecutor.execute {
                previewQueued.set(false)
                val ms = pendingPreviewSeekMs
                if (ms >= 0L) {
                    mpv?.command(arrayOf("seek", "%.3f".format(Locale.US, ms / 1000.0), "absolute+keyframes"))
                }
            }
        }
    }

    fun seekRelative(deltaMs: Long) {
        seekTo(_state.value.positionMs + deltaMs, isUserGesture = true, exact = false)
    }

    fun setDecoderMode(mode: DecoderMode) {
        val currentPos = _state.value.positionMs
        _state.update { it.copy(decoderMode = mode) }
        val uri = currentUri
        if (uri != null) {
            loadMedia(
                uri = uri,
                filePath = currentFilePath,
                decoderMode = mode,
                startPositionMs = currentPos,
                preserveSessionState = true
            )
        } else {
            mpvExecutor.execute { mpv?.setPropertyString("hwdec", mode.hwdecValue) }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 4.0f)
        _state.update { it.copy(playbackSpeed = clamped) }
        mpvExecutor.execute {
            mpv?.setPropertyDouble("speed", clamped.toDouble())
        }
    }

    fun setBoostVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(100, 200)
        _state.update { it.copy(boostVolumePercent = clamped) }
        mpvExecutor.execute {
            mpv?.setPropertyDouble("volume", clamped.toDouble())
            applyAudioFiltersInternal()
        }
    }

    fun setEqualizer(enabled: Boolean, bandsDb: List<Float>) {
        val normalized = if (bandsDb.size == 10) bandsDb.toList() else List(10) { 0f }
        _state.update { it.copy(equalizerEnabled = enabled, equalizerBandsDb = normalized) }
        mpvExecutor.execute {
            applyAudioFiltersInternal()
        }
    }

    fun setAspectRatioMode(mode: AspectRatioMode) {
        _state.update { it.copy(aspectRatioMode = mode) }
        mpvExecutor.execute {
            val instance = mpv ?: return@execute
            when (mode) {
                AspectRatioMode.FIT -> {
                    instance.setPropertyString("keepaspect", "yes")
                    instance.setPropertyDouble("panscan", 0.0)
                    instance.setPropertyString("video-unscaled", "no")
                }
                AspectRatioMode.STRETCH -> {
                    instance.setPropertyString("keepaspect", "no")
                    instance.setPropertyDouble("panscan", 0.0)
                    instance.setPropertyString("video-unscaled", "no")
                }
                AspectRatioMode.CROP -> {
                    instance.setPropertyString("keepaspect", "yes")
                    instance.setPropertyDouble("panscan", 1.0)
                    instance.setPropertyString("video-unscaled", "no")
                }
                AspectRatioMode.ORIGINAL -> {
                    instance.setPropertyString("keepaspect", "yes")
                    instance.setPropertyDouble("panscan", 0.0)
                    instance.setPropertyString("video-unscaled", "yes")
                }
            }
        }
    }

    fun setZoomAndPan(scale: Float, panX: Float, panY: Float) {
        val clampedScale = scale.coerceIn(1.0f, 4.0f)
        val clampedPanX = panX.coerceIn(-1.0f, 1.0f)
        val clampedPanY = panY.coerceIn(-1.0f, 1.0f)
        _state.update { it.copy(zoomScale = clampedScale, panX = clampedPanX, panY = clampedPanY) }
        val mpvZoom = ln(clampedScale.toDouble()) / ln(2.0)
        mpvExecutor.execute {
            val instance = mpv ?: return@execute
            instance.setPropertyDouble("video-zoom", mpvZoom)
            instance.setPropertyDouble("video-pan-x", clampedPanX.toDouble())
            instance.setPropertyDouble("video-pan-y", clampedPanY.toDouble())
        }
    }

    fun selectTrack(type: TrackType, trackId: Int?) {
        val prop = when (type) {
            TrackType.VIDEO -> "vid"
            TrackType.AUDIO -> "aid"
            TrackType.SUBTITLE -> "sid"
        }
        val value = trackId?.toString() ?: "no"
        mpvExecutor.execute {
            mpv?.setPropertyString(prop, value)
            refreshTrackList()
        }
    }

    fun addExternalSubtitle(path: String, select: Boolean = false) {
        synchronized(pendingSubtitlesLock) {
            if (path !in attachedExternalSubtitlePaths) {
                attachedExternalSubtitlePaths += path
            }
        }
        mpvExecutor.execute {
            val instance = mpv
            var queued = false
            synchronized(pendingSubtitlesLock) {
                if (instance == null || !isFileLoadedOnMpvThread) {
                    if (path !in pendingExternalSubtitles) {
                        pendingExternalSubtitles += path
                    }
                    queued = true
                }
            }
            if (!queued && instance != null) {
                instance.command(arrayOf("sub-add", path, if (select) "select" else "auto"))
                refreshTrackList()
            }
        }
    }

    fun clearExternalSubtitlesAndReload(paths: List<String>) {
        synchronized(pendingSubtitlesLock) {
            attachedExternalSubtitlePaths.clear()
            attachedExternalSubtitlePaths.addAll(paths)
        }
    }

    fun setExternalSubtitleCues(cues: List<SubtitleCue>) {
        externalCues = cues
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        _state.update { it.copy(subtitleDelayMs = delayMs) }
        mpvExecutor.execute {
            mpv?.setPropertyDouble("sub-delay", delayMs / 1000.0)
        }
    }

    fun setSubtitleStyle(style: SubtitleStyleConfig) {
        _state.update { it.copy(subtitleStyle = style) }
        mpvExecutor.execute {
            val instance = mpv ?: return@execute
            applySubtitleStyleInternal(instance, style)
        }
    }

    private fun applySubtitleStyleInternal(instance: MPVLib, style: SubtitleStyleConfig) {
        val fontsDir = style.customFontDir?.takeIf { File(it).isDirectory }
            ?: fontPaths.fontsDir.absolutePath
        instance.setPropertyString("sub-fonts-dir", fontsDir)
        instance.setPropertyString("sub-font", style.fontFamily)
        instance.setPropertyInt("sub-font-size", style.fontSize.coerceIn(16, 64))
        instance.setPropertyDouble("sub-scale", style.fontSizeScale.coerceIn(0.4f, 3.0f).toDouble())
        instance.setPropertyBoolean("sub-bold", style.bold)
        instance.setPropertyInt("sub-pos", style.bottomPosPercent.coerceIn(0, 150))
        instance.setPropertyString("sub-color", style.textColorHex)
        instance.setPropertyString("sub-border-color", style.borderColorHex)
        instance.setPropertyDouble("sub-border-size", style.borderSize.coerceIn(0f, 6f).toDouble())
        instance.setPropertyDouble("sub-shadow-offset", style.shadowOffset.coerceIn(0f, 6f).toDouble())
        instance.setPropertyString("sub-shadow-color", "#99000000")
        instance.setPropertyDouble("sub-blur", style.blurRadius.coerceIn(0f, 2f).toDouble())
        instance.setPropertyDouble("sub-spacing", style.letterSpacing.coerceIn(-2f, 5f).toDouble())
        instance.setPropertyString("sub-back-color", style.backgroundBoxColorHex)
        instance.setPropertyString("sub-ass-override", style.assOverrideMode)
    }

    fun setSubtitleVisible(visible: Boolean) {
        _state.update { it.copy(subtitleVisible = visible) }
        mpvExecutor.execute {
            mpv?.setPropertyBoolean("sub-visibility", visible)
            lastSentSubVisibility = visible
        }
        if (visible) {
            refreshAutoSkipCheckNow()
        }
    }

    fun setAbRepeatPoints(startMs: Long?, endMs: Long?) {
        val safeA = startMs?.let { autoSkipController.sanitizeAbRepeatPoint(it, isPointB = false) }
        val safeB = endMs?.let { autoSkipController.sanitizeAbRepeatPoint(it, isPointB = true) }
        _state.update { it.copy(abRepeatStartMs = safeA, abRepeatEndMs = safeB) }
    }

    fun setUserMuted(muted: Boolean) {
        userManuallyMuted = muted
        applyMuteState(_state.value.zoneOverlay.isZoneMuted)
    }

    fun confirmPromptSkip(zone: SkipZone) {
        val cmd = autoSkipController.confirmPromptSkip(zone, _state.value.durationMs)
        executeSkipCommand(cmd)
    }

    fun undoLastSkip() {
        val target = autoSkipController.undoLastSkip() ?: return
        seekTo(target, isUserGesture = false, exact = true)
    }

    fun setDisplayTitle(title: String) {
        currentDisplayTitle = title
    }

    fun getActiveMediaInfo(): Triple<Uri?, String?, String?> =
        Triple(currentUri, currentFilePath, currentDisplayTitle)

    fun refreshAutoSkipCheckNow() {
        val s = _state.value
        if (!s.isLoaded) return
        evaluateAutoSkipAndAbRepeat(s.positionMs, s.durationMs, s.playbackSpeed)
    }

    fun stopAndRelease() {
        tickerJob?.cancel()
        tickerJob = null
        synchronized(evalLock) {
            curtainTimeoutJob?.cancel()
            curtainTimeoutJob = null
        }
        tickerInFlight.set(false)
        pendingLoad = null
        currentUri = null
        currentFilePath = null
        pendingResumeMs = 0L
        externalCues = emptyList()
        synchronized(pendingSubtitlesLock) {
            pendingExternalSubtitles.clear()
            attachedExternalSubtitlePaths.clear()
        }
        autoSkipController.clearSessionBypasses()
        mpvExecutor.execute {
            closeActivePfd()
            isFileLoadedOnMpvThread = false
            lastSentMute = null
            lastSentSubVisibility = null
            mpv?.removeObserver(this)
            mpv?.removeLogObserver(logObserver)
            mpv?.destroy()
            mpv = null
        }
        _state.update { EnginePlaybackState() }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerInFlight.set(false)
        tickerJob = scope.launch {
            while (isActive) {
                val s = _state.value
                if (s.isLoaded && s.isPlaying && tickerInFlight.compareAndSet(false, true)) {
                    mpvExecutor.execute {
                        try {
                            val livePosMs = (mpv?.getPropertyDouble("time-pos")?.times(1000.0))?.toLong()
                                ?: _state.value.positionMs
                            if (isStalePreSeekPosition(livePosMs)) return@execute
                            scope.launch {
                                val latest = _state.value
                                if (latest.isLoaded && latest.isPlaying) {
                                    evaluateAutoSkipAndAbRepeat(livePosMs, latest.durationMs, latest.playbackSpeed)
                                }
                            }
                        } finally {
                            tickerInFlight.set(false)
                        }
                    }
                }
                delay(40L)
            }
        }
    }

    private fun evaluateAutoSkipAndAbRepeat(posMs: Long, durationMs: Long, speed: Float) {
        if (isUserScrubbing) return
        synchronized(evalLock) {
            val s = _state.value
            val abA = s.abRepeatStartMs
            val abB = s.abRepeatEndMs
            if (abA != null && abB != null && abB > abA && posMs >= abB) {
                seekTo(abA, isUserGesture = false, exact = true)
                return
            }

            val (cmd, overlay) = autoSkipController.onPlaybackPosition(
                positionMs = posMs,
                durationMs = durationMs,
                playbackSpeed = speed.toDouble()
            )
            _state.update { it.copy(zoneOverlay = overlay) }
            applyMuteState(overlay.isZoneMuted)
            applySubtitleSuppression(posMs, overlay.isZoneMuted || overlay.isZoneBlurred || overlay.isCurtainActive)
            executeSkipCommand(cmd)
        }
    }

    private fun executeSkipCommand(cmd: SkipCommand) {
        when (cmd) {
            SkipCommand.None, is SkipCommand.ShowPrompt -> Unit
            is SkipCommand.SeekTo -> {
                _state.update { it.copy(zoneOverlay = it.zoneOverlay.copy(isCurtainActive = true)) }
                applyMuteState(true)
                synchronized(evalLock) {
                    curtainTimeoutJob?.cancel()
                    curtainTimeoutJob = scope.launch {
                        delay(700L)
                        if (_state.value.zoneOverlay.isCurtainActive) {
                            autoSkipController.onSeekCompleted()
                            _state.update { it.copy(zoneOverlay = it.zoneOverlay.copy(isCurtainActive = false)) }
                            applyMuteState(_state.value.zoneOverlay.isZoneMuted)
                        }
                    }
                }
                mpvExecutor.execute {
                    mpv?.command(
                        arrayOf(
                            "seek",
                            "%.3f".format(Locale.US, cmd.targetMs / 1000.0),
                            "absolute+exact"
                        )
                    )
                }
                if (cmd.showUndoBanner) {
                    _events.tryEmit(EngineEvent.ShowUndoSkipBanner(cmd.zone))
                }
            }
            is SkipCommand.CompletePlayback -> {
                _state.update {
                    it.copy(
                        isEnded = true,
                        isPlaying = false,
                        zoneOverlay = it.zoneOverlay.copy(isCurtainActive = true)
                    )
                }
                applyMuteState(true)
                pause()
                _events.tryEmit(EngineEvent.PlaybackCompletedBySkip)
            }
        }
    }

    private fun applyMuteState(zoneMuted: Boolean) {
        val effectiveMute = userManuallyMuted || zoneMuted
        mpvExecutor.execute {
            if (lastSentMute != effectiveMute) {
                mpv?.setPropertyBoolean("mute", effectiveMute)
                lastSentMute = effectiveMute
            }
        }
    }

    private fun applySubtitleSuppression(posMs: Long, zoneActive: Boolean) {
        val s = _state.value
        if (!s.subtitleVisible) return
        val shouldHide = SubtitleSuppressor.shouldHideSubtitleAt(
            positionMs = posMs,
            subtitleDelayMs = s.subtitleDelayMs,
            cues = externalCues,
            autoSkipController = autoSkipController,
            isZoneMutedOrBlurred = zoneActive
        )
        val targetVisible = !shouldHide
        mpvExecutor.execute {
            if (lastSentSubVisibility != targetVisible) {
                mpv?.setPropertyBoolean("sub-visibility", targetVisible)
                lastSentSubVisibility = targetVisible
            }
        }
    }

    private fun applyAudioFiltersInternal() {
        val s = _state.value
        val filters = mutableListOf<String>()
        if (s.equalizerEnabled) {
            EqualizerPreset.BAND_FREQUENCIES_HZ.forEachIndexed { idx, freq ->
                val gain = s.equalizerBandsDb.getOrElse(idx) { 0f }.coerceIn(-12f, 12f)
                if (kotlin.math.abs(gain) > 0.1f) {
                    filters += "lavfi=[equalizer=f=$freq:width_type=o:width=1.0:g=${"%.1f".format(Locale.US, gain)}]"
                }
            }
        }
        val needsLimiter = s.boostVolumePercent > 100 || (s.equalizerEnabled && s.equalizerBandsDb.any { it > 1f })
        if (needsLimiter) {
            filters += "lavfi=[alimiter=limit=0.95:attack=5:release=50]"
        }
        mpv?.setPropertyString("af", filters.joinToString(","))
    }

    private fun refreshTrackList() {
        val instance = mpv ?: return
        val count = instance.getPropertyInt("track-list/count") ?: 0
        val list = mutableListOf<MediaTrack>()
        for (i in 0 until count) {
            val typeStr = instance.getPropertyString("track-list/$i/type") ?: continue
            val type = when (typeStr) {
                "video" -> TrackType.VIDEO
                "audio" -> TrackType.AUDIO
                "sub" -> TrackType.SUBTITLE
                else -> continue
            }
            val id = instance.getPropertyInt("track-list/$i/id") ?: continue
            val title = instance.getPropertyString("track-list/$i/title").orEmpty()
            val lang = instance.getPropertyString("track-list/$i/lang")
            val codec = instance.getPropertyString("track-list/$i/codec")
            val selected = instance.getPropertyBoolean("track-list/$i/selected") ?: false
            val isDefault = instance.getPropertyBoolean("track-list/$i/default") ?: false
            val isForced = instance.getPropertyBoolean("track-list/$i/forced") ?: false
            list += MediaTrack(id, type, title, lang, codec, selected, isDefault, isForced)
        }
        _state.update { it.copy(tracks = list) }
    }

    private fun closeActivePfd() {
        runCatching { activePfd?.close() }
        activePfd = null
    }

    // --- MPVLib.EventObserver ---

    override fun event(eventId: Int) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                startedGeneration = loadGeneration.get()
                synchronized(pendingSubtitlesLock) {
                    isFileLoadedOnMpvThread = false
                }
            }
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                val instance = mpv ?: return
                val subsToAttach = synchronized(pendingSubtitlesLock) {
                    isFileLoadedOnMpvThread = true
                    val copy = pendingExternalSubtitles.toList()
                    pendingExternalSubtitles.clear()
                    copy
                }
                val durMs = ((instance.getPropertyDouble("duration") ?: 0.0) * 1000.0).toLong()
                val hwActive = instance.getPropertyString("hwdec-current").orEmpty()
                subsToAttach.forEachIndexed { idx, subPath ->
                    if (File(subPath).canRead()) {
                        instance.command(arrayOf("sub-add", subPath, if (idx == 0) "select" else "auto"))
                    }
                }
                refreshTrackList()
                _state.update {
                    it.copy(
                        isLoaded = true,
                        durationMs = durMs,
                        isEnded = false,
                        activeHwdec = hwActive
                    )
                }

                val resumeMs = pendingResumeMs
                val isDecoderReload = pendingResumeIsDecoderReload
                pendingResumeMs = 0L
                pendingResumeIsDecoderReload = false

                if (resumeMs > 0L) {
                    seekTo(resumeMs, isUserGesture = !isDecoderReload, exact = isDecoderReload)
                } else {
                    val initialSkip = autoSkipController.onInitialLoad(durMs)
                    if (initialSkip !is SkipCommand.None) {
                        executeSkipCommand(initialSkip)
                        if (initialSkip is SkipCommand.CompletePlayback) {
                            return
                        }
                    }
                }
                play()
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                synchronized(evalLock) {
                    curtainTimeoutJob?.cancel()
                    curtainTimeoutJob = null
                }
                val restartPosMs = ((mpv?.getPropertyDouble("time-pos") ?: -1.0) * 1000.0).toLong()
                if (seekGuardTargetMs < 0L || (restartPosMs >= 0L && abs(restartPosMs - seekGuardTargetMs) <= 1_500L)) {
                    seekGuardUntilWallMs = 0L
                    seekGuardTargetMs = -1L
                }
                autoSkipController.onSeekCompleted()
                _state.update {
                    it.copy(
                        isBuffering = false,
                        zoneOverlay = it.zoneOverlay.copy(isCurtainActive = false)
                    )
                }
                applyMuteState(_state.value.zoneOverlay.isZoneMuted)
            }
            MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                val instance = mpv ?: return
                if (surfaceWidth > 0 && surfaceHeight > 0) {
                    instance.setPropertyString("android-surface-size", "${surfaceWidth}x${surfaceHeight}")
                }
                val w = instance.getPropertyInt("video-params/w") ?: 0
                val h = instance.getPropertyInt("video-params/h") ?: 0
                val aspect = instance.getPropertyDouble("video-params/aspect") ?: 0.0
                _state.update {
                    it.copy(
                        videoWidth = if (w > 0) w else it.videoWidth,
                        videoHeight = if (h > 0) h else it.videoHeight,
                        videoAspect = if (aspect > 0.0) aspect else it.videoAspect
                    )
                }
            }
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                if (startedGeneration != loadGeneration.get()) {
                    return
                }
                val s = _state.value
                val eof = mpv?.getPropertyBoolean("eof-reached") ?: false
                if (!s.isLoaded && !eof) {
                    handleDecoderFailureOrFallback()
                } else if (eof) {
                    _state.update { it.copy(isEnded = true, isPlaying = false) }
                    _events.tryEmit(EngineEvent.EndOfFileReached)
                }
            }
        }
    }

    override fun eventProperty(property: String) = Unit

    private fun handleDecoderFailureOrFallback() {
        val currentMode = _state.value.decoderMode
        val nextFallback = when (currentMode) {
            DecoderMode.AUTO -> DecoderMode.SW
            DecoderMode.HW -> DecoderMode.HW_PLUS
            DecoderMode.HW_PLUS -> DecoderMode.SW
            DecoderMode.SW -> null
        }
        val uri = currentUri
        if (nextFallback != null && uri != null) {
            _events.tryEmit(EngineEvent.DecoderFallbackOccurred(currentMode, nextFallback))
            scope.launch {
                loadMedia(
                    uri = uri,
                    filePath = currentFilePath,
                    decoderMode = nextFallback,
                    startPositionMs = _state.value.positionMs,
                    preserveSessionState = true
                )
            }
            return
        }
        val msg = lastErrorLog ?: "Gagal memutar video pada semua mode dekoder"
        _state.update { it.copy(errorMessage = msg, isPlaying = false) }
        _events.tryEmit(EngineEvent.Error(msg))
    }

    private fun isStalePreSeekPosition(posMs: Long): Boolean {
        val guardUntil = seekGuardUntilWallMs
        val target = seekGuardTargetMs
        if (target < 0L || System.currentTimeMillis() >= guardUntil) {
            return false
        }
        if (abs(posMs - target) <= 1_200L) {
            seekGuardUntilWallMs = 0L
            seekGuardTargetMs = -1L
            return false
        }
        return true
    }

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos" -> {
                val posMs = (value * 1000.0).toLong().coerceAtLeast(0L)
                if (isStalePreSeekPosition(posMs)) return
                _state.update { it.copy(positionMs = posMs) }
                val s = _state.value
                if (s.isLoaded) {
                    evaluateAutoSkipAndAbRepeat(posMs, s.durationMs, s.playbackSpeed)
                }
            }
            "duration" -> {
                val durMs = (value * 1000.0).toLong().coerceAtLeast(0L)
                _state.update { it.copy(durationMs = durMs) }
            }
            "video-params/aspect" -> {
                if (value > 0.0) _state.update { it.copy(videoAspect = value) }
            }
        }
    }

    override fun eventProperty(property: String, value: Long) {
        when (property) {
            "video-params/w" -> _state.update { it.copy(videoWidth = value.toInt()) }
            "video-params/h" -> _state.update { it.copy(videoHeight = value.toInt()) }
            "track-list/count" -> mpvExecutor.execute { refreshTrackList() }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "pause" -> _state.update { it.copy(isPaused = value, isPlaying = !value) }
            "paused-for-cache" -> _state.update { it.copy(isBuffering = value) }
            "eof-reached" -> if (value) {
                _state.update { it.copy(isEnded = true, isPlaying = false) }
                _events.tryEmit(EngineEvent.EndOfFileReached)
            }
        }
    }

    override fun eventProperty(property: String, value: String) {
        if (property == "hwdec-current") {
            _state.update { it.copy(activeHwdec = value) }
        }
    }
}
