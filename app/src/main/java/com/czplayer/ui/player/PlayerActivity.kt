package com.czplayer.ui.player

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.czplayer.R
import com.czplayer.core.autoskip.AutoSkipController
import com.czplayer.core.autoskip.AutoSkipProfile
import com.czplayer.core.autoskip.PbfDocument
import com.czplayer.core.autoskip.PbfWriter
import com.czplayer.core.autoskip.SkipZone
import com.czplayer.core.autoskip.SkipZoneResolver
import com.czplayer.core.engine.AspectRatioMode
import com.czplayer.core.engine.DecoderMode
import com.czplayer.core.engine.EngineEvent
import com.czplayer.core.engine.EqualizerPreset
import com.czplayer.core.engine.MpvPlayerEngine
import com.czplayer.core.engine.TrackType
import com.czplayer.core.security.BiometricGuard
import com.czplayer.core.security.PinManager
import com.czplayer.core.security.SafeThumbnailHelper
import com.czplayer.core.subtitle.SubtitleCharsetDetector
import com.czplayer.core.subtitle.SubtitleSuppressor
import com.czplayer.data.local.VideoHistoryEntity
import com.czplayer.data.repository.ExternalSubtitleFile
import com.czplayer.data.repository.PbfStorageRepository
import com.czplayer.data.repository.PbfStorageSource
import com.czplayer.data.repository.VideoLibraryRepository
import com.czplayer.databinding.ActivityPlayerBinding
import com.czplayer.databinding.DialogEqualizerBinding
import com.czplayer.databinding.DialogSubtitleStyleBinding
import com.czplayer.service.PlayerService
import com.czplayer.ui.editor.PbfEditorBottomSheet
import com.czplayer.ui.editor.PbfEditorHost
import com.czplayer.ui.gesture.LockMode
import com.czplayer.ui.gesture.MxGestureListener
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt

@AndroidEntryPoint
class PlayerActivity : AppCompatActivity(), TextureView.SurfaceTextureListener, PbfEditorHost {

    private lateinit var binding: ActivityPlayerBinding

    @Inject lateinit var engine: MpvPlayerEngine
    @Inject lateinit var autoSkipController: AutoSkipController
    @Inject lateinit var pbfStorageRepository: PbfStorageRepository
    @Inject lateinit var videoLibraryRepository: VideoLibraryRepository
    @Inject lateinit var pinManager: PinManager
    @Inject lateinit var biometricGuard: BiometricGuard
    @Inject lateinit var safeThumbnailHelper: SafeThumbnailHelper

    private lateinit var audioManager: AudioManager
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private var currentUri: Uri? = null
    private var currentFilePath: String? = null
    private var currentDisplayName: String = "Video"
    private var currentFileSizeBytes: Long = 0L
    private var playlistUris: List<String> = emptyList()
    private var playlistPaths: List<String> = emptyList()
    private var playlistNames: List<String> = emptyList()
    private var playlistIndex: Int = 0

    private var currentPbfDocument: PbfDocument? = null
    private var currentPbfSource: PbfStorageSource? = null
    private var currentSkipZones: List<SkipZone> = emptyList()
    private var selectedSubtitleCharset: String = "AUTO"
    private var activeExternalSubPath: String? = null
    private var siblingSubFiles: List<ExternalSubtitleFile> = emptyList()
    private var manualSubUri: Uri? = null

    private enum class DrawerMode {
        NONE, SUBTITLE, AUDIO, DECODER, MORE, SPEED
    }

    private var activeDrawerMode = DrawerMode.NONE
    private var shortcutsExpanded = true
    private var lastPreviewScrubWallMs = 0L
    private var lastDrawerStateKey: Any? = null

    private var isHudVisible = true
    private var isSeekingUser = false
    private var seekStartPositionMs = 0L
    private var loadMediaJob: Job? = null
    private var hudAutoHideJob: Job? = null
    private var centerHudHideJob: Job? = null
    private var volumeAccumulator = -1f
    private var localBrightness = -1f
    private var pendingSubPosPercent: Float? = null
    private var pendingSubStyleSave = false
    private var hasIncrementedPlayCountForVideo = false
    private var lastMarkerZones: List<SkipZone>? = null
    private var lastMarkerDurationMs: Long = -1L
    private var lastMarkerShow: Boolean? = null
    private var rotationCycleCount = 0 // 0=Auto, 1=Opposite, 2=Original
    private var startedRotateFromLandscape = false
    private var hasAppliedInitialVideoOrientation = false
    private var orientationListener: OrientationEventListener? = null
    private var suggestRotateJob: Job? = null
    private var suggestedTargetLandscape: Boolean? = null
    private var lastAppliedBlurState: Boolean = false
    private var videoSurface: Surface? = null
    private var backgroundPlayEnabled = false
    private var notchFillEnabled = true

    private val historyWriteMutex = Mutex()
    private val historyWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val attachPbfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && currentUri != null) {
            lifecycleScope.launch {
                val loaded = pbfStorageRepository.loadFromManualUri(
                    pbfUri = uri,
                    videoUri = currentUri!!,
                    displayName = currentDisplayName,
                    sizeBytes = currentFileSizeBytes
                )
                if (loaded != null) {
                    applyLoadedPbf(loaded.document, loaded.source)
                    Toast.makeText(this@PlayerActivity, "File .pbf dimuat", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val exportPbfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            val doc = currentPbfDocument ?: PbfDocument()
            lifecycleScope.launch {
                val ok = pbfStorageRepository.exportToUri(uri, doc, currentSkipZones)
                Toast.makeText(
                    this@PlayerActivity,
                    if (ok) "Berhasil export .pbf" else "Gagal export .pbf",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val attachSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch { loadExternalSubtitleUri(uri) }
        }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PIP_ACTION_PLAY_PAUSE -> engine.togglePlayPause()
                PIP_ACTION_REWIND -> engine.seekRelative(-10_000L)
                PIP_ACTION_FORWARD -> engine.seekRelative(10_000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        configureSystemBarsAndCutout()
        binding.videoTexture.surfaceTextureListener = this
        setupOrientationDetector()

        engine.setSubtitleStyle(pinManager.loadSubtitleStyle())

        registerPipReceiver()
        bindPlayerService()
        setupControls()
        setupDrawerAndBackHandler()
        applyWindowInsetsPadding()
        setupGestures()
        observeEngine()

        parseIntentAndLoad(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseIntentAndLoad(intent)
    }

    override fun onStart() {
        super.onStart()
        orientationListener?.takeIf { it.canDetectOrientation() }?.enable()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentHistory()
        if (!isInPictureInPictureMode && !backgroundPlayEnabled) {
            engine.pause()
        }
    }

    override fun onStop() {
        super.onStop()
        orientationListener?.disable()
        if (!isInPictureInPictureMode && !backgroundPlayEnabled && !isChangingConfigurations) {
            engine.pause()
        }
    }

    override fun onDestroy() {
        loadMediaJob?.cancel()
        orientationListener?.disable()
        suggestRotateJob?.cancel()
        runCatching { unregisterReceiver(pipReceiver) }
        controllerFuture?.let { MediaController.releaseFuture(it) }
        saveCurrentHistory()
        if (!isChangingConfigurations && !backgroundPlayEnabled) {
            stopService(Intent(this, PlayerService::class.java))
        }
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (engine.state.value.isPlaying && !isInPictureInPictureMode) {
            enterPipModeSafely()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            closeSideDrawer()
            setHudVisible(false)
            binding.gestureOverlay.isVisible = false
            binding.btnUnlockCorner.isVisible = false
            binding.tvKidLockHint.isVisible = false
        } else {
            binding.gestureOverlay.isVisible = true
            applyLockMode(binding.gestureOverlay.lockMode)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configureSystemBarsAndCutout()
        binding.btnSuggestRotate.isVisible = false
        binding.videoTexture.post {
            val w = binding.videoTexture.width
            val h = binding.videoTexture.height
            if (w > 0 && h > 0) {
                binding.videoTexture.surfaceTexture?.setDefaultBufferSize(w, h)
                engine.onSurfaceResized(videoSurface, w, h)
            }
        }
    }

    // --- TextureView.SurfaceTextureListener ---

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        surfaceTexture.setDefaultBufferSize(width, height)
        videoSurface?.release()
        val surface = Surface(surfaceTexture)
        videoSurface = surface
        engine.attachSurface(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        surfaceTexture.setDefaultBufferSize(width, height)
        engine.onSurfaceResized(videoSurface, width, height)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        engine.detachSurface()
        videoSurface?.release()
        videoSurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit

    // --- PbfEditorHost ---

    override fun getEditorPositionMs(): Long = engine.state.value.positionMs

    override fun getEditorDurationMs(): Long = engine.state.value.durationMs

    override fun isEditorPlaying(): Boolean = engine.state.value.isPlaying

    override fun getEditorZones(): List<SkipZone> = currentSkipZones

    override fun getEditorSourceDescription(): String = when (val s = currentPbfSource) {
        is PbfStorageSource.DirectFile -> "File langsung: ${File(s.path).name}"
        is PbfStorageSource.SafDocument -> "SAF Document: ${s.uri.lastPathSegment ?: "terhubung"}"
        is PbfStorageSource.InternalSidecar -> "Internal Sidecar Cache (read-only fallback)"
        null -> "Belum ada file .pbf (akan dibuat saat disimpan)"
    }

    override fun onEditorTogglePlayPause() {
        engine.togglePlayPause()
    }

    override fun onEditorSeekTo(positionMs: Long) {
        engine.seekTo(positionMs, isUserGesture = false, exact = true)
    }

    override fun onEditorScrubPreview(positionMs: Long) {
        engine.scrubPreview(positionMs)
    }

    override fun onEditorSaveZones(updatedZones: List<SkipZone>) {
        val uri = currentUri ?: return
        currentSkipZones = updatedZones
        currentPbfDocument = PbfWriter.buildUpdatedDocument(currentPbfDocument, updatedZones)
        autoSkipController.configure(updatedZones, pinManager.loadAutoSkipSettings())
        updateAutoSkipPillUi()
        engine.refreshAutoSkipCheckNow()
        lifecycleScope.launch {
            val savedSource = pbfStorageRepository.saveForVideo(
                videoUri = uri,
                filePath = currentFilePath,
                displayName = currentDisplayName,
                sizeBytes = currentFileSizeBytes,
                existingDocument = currentPbfDocument,
                skipZones = updatedZones
            )
            currentPbfSource = savedSource
            safeThumbnailHelper.invalidateForUri(uri)
            Toast.makeText(this@PlayerActivity, "Perubahan .pbf disimpan", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onEditorPreviewZone(zone: SkipZone, workingZones: List<SkipZone>) {
        currentSkipZones = workingZones
        autoSkipController.configure(workingZones, pinManager.loadAutoSkipSettings())
        updateAutoSkipPillUi()
        val previewStart = (zone.startMs - 2_000L).coerceAtLeast(0L)
        engine.seekTo(previewStart, isUserGesture = false, exact = true)
        engine.play()
    }

    override fun onEditorExportPbf(updatedZones: List<SkipZone>) {
        currentSkipZones = updatedZones
        val base = currentDisplayName.substringBeforeLast('.', currentDisplayName)
        exportPbfLauncher.launch("$base.pbf")
    }

    // --- Initialization & Media Loading ---

    private fun parseIntentAndLoad(intent: Intent) {
        val rawUriStr = intent.getStringExtra(EXTRA_VIDEO_URI) ?: intent.dataString
        if (rawUriStr == null) {
            val (activeUri, activePath, activeTitle) = engine.getActiveMediaInfo()
            if (activeUri != null) {
                reattachActiveSession(activeUri, activePath, activeTitle)
            }
            return
        }
        val uri = Uri.parse(rawUriStr)
        val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
        val nameExtra = intent.getStringExtra(EXTRA_DISPLAY_NAME)
        val startPosMs = intent.getLongExtra(EXTRA_START_POS_MS, 0L)

        playlistUris = intent.getStringArrayListExtra(EXTRA_PLAYLIST_URIS).orEmpty()
        playlistPaths = intent.getStringArrayListExtra(EXTRA_PLAYLIST_PATHS).orEmpty()
        playlistNames = intent.getStringArrayListExtra(EXTRA_PLAYLIST_NAMES).orEmpty()
        playlistIndex = intent.getIntExtra(EXTRA_PLAYLIST_INDEX, 0)

        loadVideoItem(uri, filePath, nameExtra, startPosMs)
    }

    private fun reattachActiveSession(uri: Uri, filePath: String?, title: String?) {
        currentUri = uri
        currentFilePath = filePath
        backgroundPlayEnabled = engine.backgroundPlayEnabled
        updateBgPlayShortcutUi()
        currentDisplayName = title?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "Video"
        binding.tvVideoTitle.text = currentDisplayName
        currentSkipZones = autoSkipController.getAllZones()
        updateAutoSkipPillUi()

        lifecycleScope.launch {
            val loadedPbf = withContext(Dispatchers.IO) {
                val (_, size) = pbfStorageRepository.queryDisplayNameAndSize(uri)
                currentFileSizeBytes = size
                pbfStorageRepository.loadForVideo(uri, filePath, currentDisplayName, size)
            }
            if (loadedPbf != null) {
                currentPbfDocument = loadedPbf.document
                currentPbfSource = loadedPbf.source
            }
        }
    }

    private fun loadVideoItem(uri: Uri, filePath: String?, displayNameExtra: String?, startPosMs: Long) {
        loadMediaJob?.cancel()
        currentUri = uri
        currentFilePath = filePath
        activeExternalSubPath = null
        siblingSubFiles = emptyList()
        manualSubUri = null
        hasIncrementedPlayCountForVideo = false
        hasAppliedInitialVideoOrientation = false
        lastMarkerZones = null
        lastMarkerDurationMs = -1L
        lastMarkerShow = null

        val initialName = displayNameExtra?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment
            ?: "Video"
        currentDisplayName = initialName
        binding.tvVideoTitle.text = initialName

        loadMediaJob = lifecycleScope.launch {
            val (queriedName, queriedSize) = withContext(Dispatchers.IO) {
                pbfStorageRepository.queryDisplayNameAndSize(uri)
            }
            val resolvedName = displayNameExtra?.takeIf { it.isNotBlank() } ?: queriedName
            currentDisplayName = resolvedName
            currentFileSizeBytes = queriedSize
            binding.tvVideoTitle.text = resolvedName
            engine.setDisplayTitle(resolvedName)

            startService(
                Intent(this@PlayerActivity, PlayerService::class.java).apply {
                    action = PlayerService.ACTION_SET_METADATA
                    putExtra(PlayerService.EXTRA_TITLE, resolvedName)
                    putExtra(PlayerService.EXTRA_BACKGROUND_PLAY, backgroundPlayEnabled)
                }
            )

            val (history, folderConfig, loadedPbf) = withContext(Dispatchers.IO) {
                val h = videoLibraryRepository.getHistory(uri.toString())
                val fc = filePath?.let { p ->
                    val slash = p.lastIndexOf('/')
                    if (slash > 0) p.substring(0, slash) else null
                }?.let { videoLibraryRepository.getFolderConfig(it) }
                val pbf = pbfStorageRepository.loadForVideo(
                    videoUri = uri,
                    filePath = filePath,
                    displayName = resolvedName,
                    sizeBytes = queriedSize
                )
                Triple(h, fc, pbf)
            }

            val decoderMode = runCatching {
                DecoderMode.valueOf(history?.decoderMode ?: folderConfig?.defaultDecoderMode ?: DecoderMode.AUTO.name)
            }.getOrDefault(DecoderMode.AUTO)

            selectedSubtitleCharset = history?.subtitleCharset ?: "AUTO"

            val settings = pinManager.loadAutoSkipSettings()
            if (loadedPbf != null) {
                currentPbfDocument = loadedPbf.document
                currentPbfSource = loadedPbf.source
                currentSkipZones = SkipZoneResolver.resolve(loadedPbf.document, rangeMode = settings.rangeMode)
            } else {
                currentPbfDocument = null
                currentPbfSource = null
                currentSkipZones = emptyList()
            }
            autoSkipController.configure(currentSkipZones, settings)
            updateAutoSkipPillUi()

            // Start video immediately without blocking on external subtitle parsing
            engine.loadMedia(
                uri = uri,
                filePath = filePath,
                decoderMode = decoderMode,
                startPositionMs = startPosMs,
                externalSubtitlePaths = emptyList()
            )

            history?.let { h ->
                engine.setPlaybackSpeed(h.playbackSpeed)
                engine.setSubtitleDelayMs(h.subtitleDelayMs)
                runCatching { AspectRatioMode.valueOf(h.aspectRatioMode) }.getOrNull()?.let { aspect ->
                    engine.setAspectRatioMode(aspect)
                }
            }

            // Load and attach external subtitles asynchronously on IO
            launch(Dispatchers.IO) {
                val siblingSubs = videoLibraryRepository.findSiblingSubtitles(filePath, resolvedName)
                siblingSubFiles = siblingSubs
                siblingSubs.forEachIndexed { idx, sub ->
                    normalizeExternalSubtitleToCache(File(sub.pathOrUri), sub.extension, selectCues = (idx == 0))
                        ?.let { subPath ->
                            engine.addExternalSubtitle(subPath, select = (idx == 0))
                        }
                }
            }
        }
    }

    private fun applyLoadedPbf(document: PbfDocument, source: PbfStorageSource) {
        currentPbfDocument = document
        currentPbfSource = source
        val settings = pinManager.loadAutoSkipSettings()
        currentSkipZones = SkipZoneResolver.resolve(
            document = document,
            rangeMode = settings.rangeMode,
            videoDurationMs = engine.state.value.durationMs
        )
        autoSkipController.configure(currentSkipZones, settings)
        updateAutoSkipPillUi()
        engine.refreshAutoSkipCheckNow()
    }

    private fun normalizeExternalSubtitleToCache(
        file: File,
        ext: String,
        selectCues: Boolean = (activeExternalSubPath == null)
    ): String? {
        if (!file.canRead()) return null
        return runCatching {
            val text = SubtitleCharsetDetector.readSubtitleText(file, selectedSubtitleCharset)
            if (selectCues) {
                engine.setExternalSubtitleCues(SubtitleSuppressor.parseCues(text, ext))
            }
            val safeCharset = selectedSubtitleCharset.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val cached = File(cacheDir, "sub_utf8_${file.absolutePath.hashCode()}_${safeCharset}_${file.name}")
            FileOutputStream(cached).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            activeExternalSubPath = cached.absolutePath
            cached.absolutePath
        }.getOrNull()
    }

    private suspend fun loadExternalSubtitleUri(uri: Uri) {
        val (name, _) = withContext(Dispatchers.IO) {
            pbfStorageRepository.queryDisplayNameAndSize(uri)
        }
        val ext = name.substringAfterLast('.', "srt")
        val text = withContext(Dispatchers.IO) {
            contentResolver.openInputStream(uri)?.use {
                SubtitleCharsetDetector.readSubtitleText(it, selectedSubtitleCharset)
            }
        } ?: return
        manualSubUri = uri
        engine.setExternalSubtitleCues(SubtitleSuppressor.parseCues(text, ext))
        val cached = File(cacheDir, "sub_manual_${System.currentTimeMillis()}.$ext")
        withContext(Dispatchers.IO) {
            FileOutputStream(cached).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }
        activeExternalSubPath = cached.absolutePath
        engine.addExternalSubtitle(cached.absolutePath, select = true)
        Toast.makeText(this, "Subtitle dimuat: $name", Toast.LENGTH_SHORT).show()
    }

    private fun reloadExternalSubtitlesForCharset() {
        val manual = manualSubUri
        if (manual != null) {
            lifecycleScope.launch { loadExternalSubtitleUri(manual) }
            return
        }
        val siblings = siblingSubFiles
        if (siblings.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            activeExternalSubPath = null
            val updatedPaths = siblings.mapIndexedNotNull { idx, sub ->
                normalizeExternalSubtitleToCache(File(sub.pathOrUri), sub.extension, selectCues = (idx == 0))
            }
            if (updatedPaths.isNotEmpty()) {
                engine.clearExternalSubtitlesAndReload(updatedPaths)
                updatedPaths.forEachIndexed { idx, path ->
                    engine.addExternalSubtitle(path, select = (idx == 0))
                }
            }
        }
    }

    // --- UI Setup & Controls ---

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnDecoder.setOnClickListener { openSideDrawer(DrawerMode.DECODER) }
        binding.btnAudioTrack.setOnClickListener { openSideDrawer(DrawerMode.AUDIO) }
        binding.btnSubtitle.setOnClickListener { openSideDrawer(DrawerMode.SUBTITLE) }
        binding.btnEqualizer.setOnClickListener { showEqualizerDialog() }

        binding.btnQuickSpeed.setOnClickListener { openSideDrawer(DrawerMode.SPEED) }
        binding.btnQuickBgPlay.setOnClickListener { toggleBackgroundPlay() }
        binding.btnToggleShortcuts.setOnClickListener {
            shortcutsExpanded = !shortcutsExpanded
            updateShortcutsVisibility()
            scheduleHudAutoHide()
        }

        binding.btnAutoSkipPill.setOnClickListener {
            guardIfStrictProtected("Pengaturan Auto-Skip (.pbf)") {
                showQuickAutoSkipDialog()
            }
        }

        binding.btnSuggestRotate.setOnClickListener {
            val targetLandscape = suggestedTargetLandscape ?: return@setOnClickListener
            binding.btnSuggestRotate.isVisible = false
            startedRotateFromLandscape =
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            rotationCycleCount = 1
            requestedOrientation = if (targetLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        }

        binding.btnPbfEditor.setOnClickListener {
            guardIfStrictProtected("Buka Editor .pbf") {
                PbfEditorBottomSheet().show(supportFragmentManager, "pbf_editor")
            }
        }

        binding.btnMore.setOnClickListener { openSideDrawer(DrawerMode.MORE) }

        binding.btnPlayPause.setOnClickListener {
            engine.togglePlayPause()
            scheduleHudAutoHide()
        }

        binding.btnPrev.setOnClickListener { playPlaylistOffset(-1) }
        binding.btnNext.setOnClickListener { playPlaylistOffset(1) }

        binding.btnAspect.setOnClickListener {
            val all = AspectRatioMode.entries
            val next = all[(all.indexOf(engine.state.value.aspectRatioMode) + 1) % all.size]
            engine.setAspectRatioMode(next)
            showCenterHud("Aspek Rasio", next.displayName)
        }

        binding.btnRotate.setOnClickListener {
            when (rotationCycleCount) {
                0 -> {
                    startedRotateFromLandscape =
                        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    rotationCycleCount = 1
                    if (startedRotateFromLandscape) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        showCenterHud("Rotasi", "Portrait")
                    } else {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        showCenterHud("Rotasi", "Landscape")
                    }
                }
                1 -> {
                    rotationCycleCount = 2
                    if (startedRotateFromLandscape) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        showCenterHud("Rotasi", "Landscape")
                    } else {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        showCenterHud("Rotasi", "Portrait")
                    }
                }
                else -> {
                    rotationCycleCount = 0
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    showCenterHud("Rotasi", "Otomatis (Sensor)")
                }
            }
            hideCenterHudSoon()
        }

        binding.btnPip.setOnClickListener { enterPipModeSafely() }

        binding.btnLock.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Kunci Layar")
                .setItems(arrayOf("Standard Lock", "Kid Lock (4-Sudut)")) { _, which ->
                    applyLockMode(if (which == 0) LockMode.STANDARD else LockMode.KID_LOCK)
                }
                .show()
        }

        binding.btnUnlockCorner.setOnClickListener {
            applyLockMode(LockMode.NONE)
        }

        binding.btnSkipPrompt.setOnClickListener {
            engine.state.value.zoneOverlay.activePromptZone?.let { zone ->
                engine.confirmPromptSkip(zone)
            }
        }

        binding.btnUndoSkip.setOnClickListener {
            engine.undoLastSkip()
        }

        binding.seekBar.onScrubStart = {
            isSeekingUser = true
            engine.setUserScrubbing(true)
            hudAutoHideJob?.cancel()
        }
        binding.seekBar.onScrubChanged = { target, fromUser ->
            if (fromUser) {
                binding.tvCurrentTime.text = formatTime(target)
                if (autoSkipController.shouldDisableScrubbingPreviewAt(target)) {
                    showCenterHud("Seek", "${formatTime(target)} (Sensor)")
                } else {
                    showCenterHud("Seek", formatTime(target))
                    maybeScrubPreview(target)
                }
            }
        }
        binding.seekBar.onScrubStop = { target ->
            isSeekingUser = false
            engine.setUserScrubbing(false)
            engine.seekTo(target, isUserGesture = true, exact = true)
            hideCenterHudSoon()
            scheduleHudAutoHide()
        }
    }

    private fun setupGestures() {
        binding.gestureOverlay.listener = object : MxGestureListener {
            override fun onSingleTap() {
                if (binding.gestureOverlay.lockMode == LockMode.STANDARD) {
                    binding.btnUnlockCorner.isVisible = !binding.btnUnlockCorner.isVisible
                } else {
                    setHudVisible(!isHudVisible)
                }
            }

            override fun onDoubleTapLeft() {
                engine.seekRelative(-10_000L)
                showCenterHud("Mundur", "-10d")
                hideCenterHudSoon()
            }

            override fun onDoubleTapCenter() {
                engine.togglePlayPause()
                showCenterHud("Pemutaran", if (engine.state.value.isPaused) "Putar" else "Jeda")
                hideCenterHudSoon()
            }

            override fun onDoubleTapRight() {
                engine.seekRelative(10_000L)
                showCenterHud("Maju", "+10d")
                hideCenterHudSoon()
            }

            override fun onBrightnessDelta(deltaFraction: Float) {
                if (localBrightness < 0f) {
                    val attrsBrightness = window.attributes.screenBrightness
                    localBrightness = if (attrsBrightness >= 0f) {
                        attrsBrightness
                    } else {
                        val sys = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                        (sys / 255f).coerceIn(0.05f, 1f)
                    }
                }
                localBrightness = (localBrightness + deltaFraction).coerceIn(0.01f, 1f)
                window.attributes = window.attributes.apply { screenBrightness = localBrightness }
                showCenterHud("Kecerahan", "${(localBrightness * 100).toInt()}%")
            }

            override fun onVolumeOrBoostDelta(deltaFraction: Float) {
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                if (volumeAccumulator < 0f) {
                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val curBoost = engine.state.value.boostVolumePercent
                    volumeAccumulator = if (curBoost > 100 && curVol >= maxVol) {
                        1f + (curBoost - 100) / 100f
                    } else {
                        if (curBoost > 100 && curVol < maxVol) {
                            engine.setBoostVolumePercent(100)
                        }
                        curVol.toFloat() / maxVol.toFloat()
                    }
                }
                volumeAccumulator = (volumeAccumulator + deltaFraction * 1.5f).coerceIn(0f, 2f)
                if (volumeAccumulator <= 1f) {
                    val targetStep = (volumeAccumulator * maxVol).toInt().coerceIn(0, maxVol)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
                    if (engine.state.value.boostVolumePercent != 100) {
                        engine.setBoostVolumePercent(100)
                    }
                    showCenterHud("Volume", "${(volumeAccumulator * 100).toInt()}%")
                } else {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)
                    val boostPercent = (100 + ((volumeAccumulator - 1f) * 100)).toInt().coerceIn(100, 200)
                    engine.setBoostVolumePercent(boostPercent)
                    showCenterHud("Audio Boost", "$boostPercent%")
                }
            }

            override fun onHorizontalSeekStart() {
                seekStartPositionMs = engine.state.value.positionMs
                isSeekingUser = true
                engine.setUserScrubbing(true)
            }

            override fun onHorizontalSeekDelta(deltaMs: Long) {
                val dur = engine.state.value.durationMs
                val target = (seekStartPositionMs + deltaMs).coerceIn(0L, dur.coerceAtLeast(0L))
                val sign = if (deltaMs >= 0) "+" else "-"
                val deltaText = "$sign${formatTime(kotlin.math.abs(deltaMs))}"
                binding.tvCurrentTime.text = formatTime(target)
                binding.seekBar.setPreviewPositionMs(target, dur)
                if (autoSkipController.shouldDisableScrubbingPreviewAt(target)) {
                    showCenterHud("${formatTime(target)} (Sensor)", deltaText)
                } else {
                    showCenterHud(formatTime(target), deltaText)
                    maybeScrubPreview(target)
                }
            }

            override fun onHorizontalSeekEnd(commitDeltaMs: Long) {
                isSeekingUser = false
                engine.setUserScrubbing(false)
                val dur = engine.state.value.durationMs
                val target = (seekStartPositionMs + commitDeltaMs).coerceIn(0L, dur.coerceAtLeast(0L))
                engine.seekTo(target, isUserGesture = true, exact = true)
            }

            override fun onZoomPanChanged(scale: Float, panX: Float, panY: Float) {
                engine.setZoomAndPan(scale, panX, panY)
                showCenterHud("Zoom", "${(scale * 100).toInt()}%")
            }

            override fun onSubtitleVerticalDrag(deltaPercent: Float) {
                val style = engine.state.value.subtitleStyle
                val base = pendingSubPosPercent ?: style.bottomPosPercent.toFloat()
                val nextFloat = (base + deltaPercent).coerceIn(5f, 145f)
                pendingSubPosPercent = nextFloat
                val newPos = nextFloat.roundToInt().coerceIn(5, 145)
                if (newPos != style.bottomPosPercent) {
                    engine.setSubtitleStyle(style.copy(bottomPosPercent = newPos))
                }
                pendingSubStyleSave = true
                showCenterHud("Posisi Subtitle", "$newPos%")
            }

            override fun onSubtitlePinchScale(scaleFactor: Float) {
                val style = engine.state.value.subtitleStyle
                val newScale = (style.fontSizeScale * scaleFactor).coerceIn(0.4f, 3.0f)
                engine.setSubtitleStyle(style.copy(fontSizeScale = newScale))
                pendingSubStyleSave = true
                showCenterHud("Ukuran Subtitle", "${(newScale * 100).toInt()}%")
            }

            override fun onGestureEnd() {
                volumeAccumulator = -1f
                pendingSubPosPercent = null
                if (pendingSubStyleSave) {
                    pendingSubStyleSave = false
                    pinManager.saveSubtitleStyle(engine.state.value.subtitleStyle)
                }
                hideCenterHudSoon()
            }

            override fun onKidLockProgress(step: Int) {
                if (step > 0) {
                    binding.tvKidLockHint.text = "Kid Lock ($step/4 sudut searah jarum jam)"
                } else {
                    binding.tvKidLockHint.text = getString(R.string.kid_lock_hint)
                }
            }

            override fun onKidLockUnlocked() {
                val settings = pinManager.loadAutoSkipSettings()
                if (settings.profile == AutoSkipProfile.STRICT && pinManager.hasPin()) {
                    biometricGuard.requireAuthorization(
                        activity = this@PlayerActivity,
                        title = "Buka Kid Lock",
                        onAuthorized = { applyLockMode(LockMode.NONE) }
                    )
                } else {
                    applyLockMode(LockMode.NONE)
                }
            }
        }
    }

    private fun observeEngine() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    engine.state.collect { state ->
                        val decoderLabel = when {
                            state.decoderMode == DecoderMode.SW || state.activeHwdec == "no" -> "SW"
                            state.activeHwdec == "mediacodec-copy" -> "HW+"
                            state.activeHwdec.startsWith("mediacodec") -> "HW"
                            else -> state.decoderMode.displayName
                        }
                        binding.btnDecoder.text = decoderLabel
                        binding.btnQuickSpeed.text = formatSpeedLabel(state.playbackSpeed)
                        binding.btnPlayPause.setImageResource(
                            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                        )
                        binding.tvTotalTime.text = formatTime(state.durationMs)
                        if (!isSeekingUser) {
                            binding.tvCurrentTime.text = formatTime(state.positionMs)
                            binding.seekBar.setProgressMs(state.positionMs, state.durationMs)
                        }
                        binding.seekBar.setAbRepeatMarkers(state.abRepeatStartMs, state.abRepeatEndMs)

                        val activeZones = autoSkipController.getActiveZones()
                        val showMarkers = autoSkipController.shouldShowSeekbarMarkers()
                        if (activeZones != lastMarkerZones || state.durationMs != lastMarkerDurationMs || showMarkers != lastMarkerShow) {
                            lastMarkerZones = activeZones
                            lastMarkerDurationMs = state.durationMs
                            lastMarkerShow = showMarkers
                            binding.seekBar.setSkipMarkers(
                                zones = activeZones,
                                durationMs = state.durationMs,
                                show = showMarkers
                            )
                            updateAutoSkipPillUi()
                        }

                        refreshOpenDrawerIfNeeded(state)

                        binding.blackoutCurtain.isVisible = state.zoneOverlay.isCurtainActive

                        val showBlur = state.zoneOverlay.isZoneBlurred && !state.zoneOverlay.isCurtainActive
                        applyLiveVideoBlur(showBlur)
                        binding.blurVeilOverlay.isVisible = showBlur

                        maybeApplyInitialVideoOrientation(state.videoWidth, state.videoHeight)

                        binding.btnSkipPrompt.isVisible = state.zoneOverlay.activePromptZone != null
                        binding.btnUndoSkip.isVisible = state.zoneOverlay.pendingUndo != null

                        binding.gestureOverlay.currentZoomScale = state.zoomScale
                        binding.gestureOverlay.currentPanX = state.panX
                        binding.gestureOverlay.currentPanY = state.panY
                    }
                }

                launch {
                    engine.events.collect { ev ->
                        when (ev) {
                            EngineEvent.PlaybackCompletedBySkip, EngineEvent.EndOfFileReached -> {
                                if (playlistIndex + 1 < playlistUris.size) {
                                    playPlaylistOffset(1)
                                } else {
                                    Toast.makeText(this@PlayerActivity, "Pemutaran selesai", Toast.LENGTH_SHORT).show()
                                }
                            }
                            is EngineEvent.DecoderFallbackOccurred -> {
                                Toast.makeText(
                                    this@PlayerActivity,
                                    "Fallback dekoder: ${ev.from.displayName} → ${ev.to.displayName}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            is EngineEvent.Error -> {
                                Toast.makeText(this@PlayerActivity, ev.message, Toast.LENGTH_LONG).show()
                            }
                            is EngineEvent.ShowUndoSkipBanner -> Unit
                        }
                    }
                }
            }
        }
    }

    // --- Side Drawers & Dialogs ---

    private fun setupDrawerAndBackHandler() {
        binding.sideDrawerScrim.setOnClickListener { closeSideDrawer() }
        binding.btnCloseDrawer.setOnClickListener { closeSideDrawer() }
        updateShortcutsVisibility()
        updateBgPlayShortcutUi()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeDrawerMode != DrawerMode.NONE) {
                    closeSideDrawer()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun applyWindowInsetsPadding() {
        val density = resources.displayMetrics.density
        val baseHPad = (12 * density).toInt()
        val baseTopPad = (10 * density).toInt()
        val baseBottomPad = (10 * density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.playerRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.navigationBars()
            )
            binding.topHud.updatePadding(
                left = baseHPad + bars.left,
                right = baseHPad + bars.right,
                top = baseTopPad + bars.top
            )
            binding.bottomHud.updatePadding(
                left = baseHPad + bars.left,
                right = baseHPad + bars.right,
                bottom = baseBottomPad + bars.bottom
            )
            binding.sideDrawerPanel.updatePadding(
                top = (14 * density).toInt() + bars.top,
                bottom = (14 * density).toInt() + bars.bottom,
                right = (16 * density).toInt() + bars.right
            )
            insets
        }
    }

    private fun maybeScrubPreview(targetMs: Long) {
        val now = SystemClock.uptimeMillis()
        if (now - lastPreviewScrubWallMs >= 90L) {
            lastPreviewScrubWallMs = now
            engine.scrubPreview(targetMs)
        }
    }

    private fun openSideDrawer(mode: DrawerMode) {
        val wasClosed = activeDrawerMode == DrawerMode.NONE
        activeDrawerMode = mode
        lastDrawerStateKey = null
        hudAutoHideJob?.cancel()
        renderSideDrawer(mode)

        if (wasClosed) {
            binding.sideDrawerScrim.alpha = 0f
            binding.sideDrawerScrim.isVisible = true
            binding.sideDrawerPanel.translationX = 320f * resources.displayMetrics.density
            binding.sideDrawerScrim.animate().alpha(1f).setDuration(170L).start()
            binding.sideDrawerPanel.animate().translationX(0f).setDuration(200L).start()
        }
    }

    private fun closeSideDrawer() {
        if (activeDrawerMode == DrawerMode.NONE) return
        activeDrawerMode = DrawerMode.NONE
        lastDrawerStateKey = null
        binding.sideDrawerScrim.animate().alpha(0f).setDuration(150L).start()
        binding.sideDrawerPanel.animate()
            .translationX(320f * resources.displayMetrics.density)
            .setDuration(170L)
            .withEndAction {
                if (activeDrawerMode == DrawerMode.NONE) {
                    binding.sideDrawerScrim.isVisible = false
                }
            }
            .start()
        if (isHudVisible) scheduleHudAutoHide()
    }

    private fun refreshOpenDrawerIfNeeded(state: com.czplayer.core.engine.EnginePlaybackState) {
        if (activeDrawerMode == DrawerMode.NONE) return
        val key = listOf(
            activeDrawerMode,
            state.tracks,
            state.subtitleDelayMs,
            state.subtitleVisible,
            state.subtitleStyle,
            state.decoderMode,
            state.activeHwdec,
            state.playbackSpeed,
            state.boostVolumePercent,
            state.equalizerEnabled,
            state.aspectRatioMode,
            selectedSubtitleCharset,
            backgroundPlayEnabled,
            shortcutsExpanded,
            notchFillEnabled
        )
        if (key != lastDrawerStateKey) {
            lastDrawerStateKey = key
            renderSideDrawer(activeDrawerMode)
        }
    }

    private fun renderSideDrawer(mode: DrawerMode) {
        val state = engine.state.value
        val container = binding.drawerContentContainer
        binding.tvDrawerSubtitle.isVisible = false

        when (mode) {
            DrawerMode.NONE -> Unit
            DrawerMode.SUBTITLE -> {
                binding.tvDrawerTitle.text = "Subtitle"
                PlayerSideDrawerHelper.renderSubtitleDrawer(
                    context = this,
                    container = container,
                    state = state,
                    selectedCharset = selectedSubtitleCharset,
                    onSelectTrack = { id ->
                        engine.selectTrack(TrackType.SUBTITLE, id)
                        closeSideDrawer()
                    },
                    onOpenExternalSub = {
                        closeSideDrawer()
                        attachSubtitleLauncher.launch(arrayOf("*/*"))
                    },
                    onOpenStyleDialog = {
                        closeSideDrawer()
                        showSubtitleStyleDialog()
                    },
                    onAdjustDelayMs = { delta ->
                        val next = state.subtitleDelayMs + delta
                        engine.setSubtitleDelayMs(next)
                    },
                    onOpenCharset = {
                        closeSideDrawer()
                        showCharsetDialog()
                    },
                    onToggleVisible = { visible ->
                        engine.setSubtitleVisible(visible)
                    }
                )
            }
            DrawerMode.AUDIO -> {
                binding.tvDrawerTitle.text = "Trek Audio"
                PlayerSideDrawerHelper.renderAudioDrawer(
                    context = this,
                    container = container,
                    state = state,
                    onSelectTrack = { id ->
                        engine.selectTrack(TrackType.AUDIO, id)
                        closeSideDrawer()
                    },
                    onOpenEqualizer = {
                        closeSideDrawer()
                        showEqualizerDialog()
                    },
                    onResetBoost = {
                        engine.setBoostVolumePercent(100)
                        Toast.makeText(this, "Audio Boost direset ke 100%", Toast.LENGTH_SHORT).show()
                    }
                )
            }
            DrawerMode.DECODER -> {
                binding.tvDrawerTitle.text = "Mode Dekoder"
                binding.tvDrawerSubtitle.isVisible = true
                binding.tvDrawerSubtitle.text = "Pilih engine hardware/software"
                PlayerSideDrawerHelper.renderDecoderDrawer(
                    context = this,
                    container = container,
                    state = state,
                    onSelectDecoder = { chosen ->
                        engine.setDecoderMode(chosen)
                        closeSideDrawer()
                    }
                )
            }
            DrawerMode.SPEED -> {
                binding.tvDrawerTitle.text = "Kecepatan Pemutaran"
                PlayerSideDrawerHelper.renderSpeedDrawer(
                    context = this,
                    container = container,
                    currentSpeed = state.playbackSpeed,
                    onSelectSpeed = { sp ->
                        engine.setPlaybackSpeed(sp)
                        closeSideDrawer()
                    }
                )
            }
            DrawerMode.MORE -> {
                binding.tvDrawerTitle.text = "Menu Pemutar"
                val items = listOf(
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_aspect, "Aspek\n(${state.aspectRatioMode.displayName})") {
                        val all = AspectRatioMode.entries
                        val next = all[(all.indexOf(engine.state.value.aspectRatioMode) + 1) % all.size]
                        engine.setAspectRatioMode(next)
                        showCenterHud("Aspek Rasio", next.displayName)
                        hideCenterHudSoon()
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_skip_next, "Kecepatan\n(${formatSpeedLabel(state.playbackSpeed)})") {
                        openSideDrawer(DrawerMode.SPEED)
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_bookmark, "Editor .PBF", highlighted = currentSkipZones.isNotEmpty()) {
                        closeSideDrawer()
                        guardIfStrictProtected("Buka Editor .pbf") {
                            PbfEditorBottomSheet().show(supportFragmentManager, "pbf_editor")
                        }
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_shield, "Auto-Skip\n(${autoSkipController.getActiveZones().size})") {
                        closeSideDrawer()
                        guardIfStrictProtected("Pengaturan Auto-Skip (.pbf)") {
                            showQuickAutoSkipDialog()
                        }
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_equalizer, "Equalizer", highlighted = state.equalizerEnabled) {
                        closeSideDrawer()
                        showEqualizerDialog()
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_repeat, "A-B Repeat", highlighted = state.abRepeatStartMs != null) {
                        closeSideDrawer()
                        showAbRepeatDialog()
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_timer, "Sleep Timer") {
                        closeSideDrawer()
                        showSleepTimerDialog()
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_edit, "Muat .PBF") {
                        closeSideDrawer()
                        attachPbfLauncher.launch(arrayOf("*/*"))
                    },
                    PlayerSideDrawerHelper.MoreGridItem(R.drawable.ic_rotate, "Putar Layar") {
                        closeSideDrawer()
                        binding.btnRotate.performClick()
                    }
                )
                PlayerSideDrawerHelper.renderMoreDrawer(
                    context = this,
                    container = container,
                    gridItems = items,
                    backgroundPlayEnabled = backgroundPlayEnabled,
                    shortcutsExpanded = shortcutsExpanded,
                    notchFillEnabled = notchFillEnabled,
                    onToggleBackgroundPlay = { enabled ->
                        if (backgroundPlayEnabled != enabled) toggleBackgroundPlay()
                    },
                    onToggleShortcuts = { expanded ->
                        shortcutsExpanded = expanded
                        updateShortcutsVisibility()
                    },
                    onToggleNotchFill = { enabled ->
                        notchFillEnabled = enabled
                        applyCutoutMode()
                    }
                )
            }
        }
    }

    private fun toggleBackgroundPlay() {
        backgroundPlayEnabled = !backgroundPlayEnabled
        updateBgPlayShortcutUi()
        startService(
            Intent(this, PlayerService::class.java).apply {
                action = PlayerService.ACTION_SET_METADATA
                putExtra(PlayerService.EXTRA_TITLE, currentDisplayName)
                putExtra(PlayerService.EXTRA_BACKGROUND_PLAY, backgroundPlayEnabled)
            }
        )
        Toast.makeText(
            this,
            "Background Play: ${if (backgroundPlayEnabled) "Aktif" else "Mati"}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateBgPlayShortcutUi() {
        binding.btnQuickBgPlay.setBackgroundResource(
            if (backgroundPlayEnabled) R.drawable.bg_circle_shortcut_active else R.drawable.bg_circle_shortcut
        )
        binding.btnQuickBgPlay.setColorFilter(
            ContextCompat.getColor(
                this,
                if (backgroundPlayEnabled) R.color.cz_primary else R.color.cz_text_primary
            )
        )
    }

    private fun updateShortcutsVisibility() {
        binding.quickShortcutsGroup.isVisible = shortcutsExpanded
        binding.btnToggleShortcuts.setImageResource(
            if (shortcutsExpanded) R.drawable.ic_chevron_left else R.drawable.ic_chevron_right
        )
    }

    private fun formatSpeedLabel(speed: Float): String {
        val rounded = (speed * 100).roundToInt()
        return when {
            rounded % 100 == 0 -> "${rounded / 100}X"
            rounded % 10 == 0 -> "${rounded / 100}.${(rounded % 100) / 10}X"
            else -> "${speed}X"
        }
    }

    private fun showCharsetDialog() {
        val list = SubtitleCharsetDetector.SUPPORTED_CHARSETS
        MaterialAlertDialogBuilder(this)
            .setTitle("Pilih Encoding Subtitle")
            .setItems(list.map { it.second }.toTypedArray()) { _, which ->
                selectedSubtitleCharset = list[which].first
                reloadExternalSubtitlesForCharset()
                Toast.makeText(this, "Encoding: ${list[which].second}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showSubtitleStyleDialog() {
        val sb = DialogSubtitleStyleBinding.inflate(layoutInflater)
        var working = engine.state.value.subtitleStyle

        fun applyAndSave(updated: com.czplayer.core.engine.SubtitleStyleConfig) {
            working = updated
            engine.setSubtitleStyle(updated)
            pinManager.saveSubtitleStyle(updated)
        }

        // Font Size: 16..64
        sb.sbFontSize.max = 48
        sb.sbFontSize.progress = (working.fontSize - 16).coerceIn(0, 48)
        sb.tvFontSizeLabel.text = "Ukuran Font: ${working.fontSize}"
        sb.sbFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val size = progress + 16
                sb.tvFontSizeLabel.text = "Ukuran Font: $size"
                if (fromUser) applyAndSave(working.copy(fontSize = size))
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // Scale: 40%..200%
        sb.sbSubScale.max = 160
        val initScalePct = (working.fontSizeScale * 100).toInt().coerceIn(40, 200)
        sb.sbSubScale.progress = initScalePct - 40
        sb.tvSubScaleLabel.text = "Skala Tambahan: $initScalePct%"
        sb.sbSubScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = progress + 40
                sb.tvSubScaleLabel.text = "Skala Tambahan: $pct%"
                if (fromUser) applyAndSave(working.copy(fontSizeScale = pct / 100f))
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // Position: 15%..100%
        sb.sbSubPos.max = 85
        sb.sbSubPos.progress = (working.bottomPosPercent - 15).coerceIn(0, 85)
        sb.tvSubPosLabel.text = "Posisi Vertikal: ${working.bottomPosPercent}%"
        sb.sbSubPos.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pos = progress + 15
                sb.tvSubPosLabel.text = "Posisi Vertikal: $pos%"
                if (fromUser) applyAndSave(working.copy(bottomPosPercent = pos))
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // Outline: 0.0..5.0
        sb.sbOutline.max = 50
        sb.sbOutline.progress = (working.borderSize * 10f).toInt().coerceIn(0, 50)
        sb.tvOutlineLabel.text = "Ketebalan Outline: ${"%.1f".format(working.borderSize)}"
        sb.sbOutline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val outline = progress / 10f
                sb.tvOutlineLabel.text = "Ketebalan Outline: ${"%.1f".format(outline)}"
                if (fromUser) applyAndSave(working.copy(borderSize = outline))
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val fontFamilies = listOf("Droid Sans", "Inter", "Inter Semi Bold")
        sb.spinnerSubFont.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fontFamilies)
        sb.spinnerSubFont.setSelection(fontFamilies.indexOf(working.fontFamily).coerceAtLeast(0))
        sb.spinnerSubFont.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var init = true
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (init) {
                    init = false
                    return
                }
                applyAndSave(working.copy(fontFamily = fontFamilies[position]))
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val colorLabels = listOf("Putih Bersih", "Kuning Klasik", "Putih + Latar Gelap")
        sb.spinnerSubColor.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, colorLabels)
        val initColorIdx = when {
            working.backgroundBoxColorHex != "#00000000" -> 2
            working.textColorHex.equals("#FFFACC15", ignoreCase = true) -> 1
            else -> 0
        }
        sb.spinnerSubColor.setSelection(initColorIdx)
        sb.spinnerSubColor.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var init = true
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (init) {
                    init = false
                    return
                }
                val updated = when (position) {
                    1 -> working.copy(textColorHex = "#FFFACC15", backgroundBoxColorHex = "#00000000")
                    2 -> working.copy(textColorHex = "#FFFFFFFF", backgroundBoxColorHex = "#80000000")
                    else -> working.copy(textColorHex = "#FFFFFFFF", backgroundBoxColorHex = "#00000000")
                }
                applyAndSave(updated)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        sb.switchSubBold.isChecked = working.bold
        sb.switchSubBold.setOnCheckedChangeListener { _, checked ->
            applyAndSave(working.copy(bold = checked))
        }

        sb.switchForceCleanFont.isChecked = working.assOverrideMode == "force"
        sb.switchForceCleanFont.setOnCheckedChangeListener { _, checked ->
            applyAndSave(working.copy(assOverrideMode = if (checked) "force" else "scale"))
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Ukuran, Posisi & Gaya Subtitle")
            .setView(sb.root)
            .setPositiveButton("Selesai", null)
            .setNeutralButton("Reset Default") { _, _ ->
                applyAndSave(com.czplayer.core.engine.SubtitleStyleConfig())
                Toast.makeText(this, "Gaya subtitle dikembalikan ke default", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showEqualizerDialog() {
        val eqBinding = DialogEqualizerBinding.inflate(layoutInflater)
        val s = engine.state.value
        val workingBands = s.equalizerBandsDb.toMutableList()

        eqBinding.switchEqEnable.isChecked = s.equalizerEnabled
        val presetNames = EqualizerPreset.PRESETS.map { it.name }
        eqBinding.spinnerEqPreset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presetNames
        )

        val bandSeekBars = mutableListOf<SeekBar>()
        EqualizerPreset.BAND_FREQUENCIES_HZ.forEachIndexed { idx, freq ->
            val label = TextView(this).apply {
                val freqStr = if (freq >= 1000) "${freq / 1000}kHz" else "${freq}Hz"
                text = "$freqStr: ${"%.1f".format(workingBands[idx])} dB"
                setTextColor(ContextCompat.getColor(this@PlayerActivity, R.color.cz_text_secondary))
                textSize = 12f
            }
            val sb = SeekBar(this).apply {
                max = 24 // -12dB .. +12dB
                progress = (workingBands[idx] + 12f).toInt().coerceIn(0, 24)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                        val db = (p - 12).toFloat()
                        workingBands[idx] = db
                        val freqStr = if (freq >= 1000) "${freq / 1000}kHz" else "${freq}Hz"
                        label.text = "$freqStr: ${"%.1f".format(db)} dB"
                        if (fromUser) {
                            engine.setEqualizer(eqBinding.switchEqEnable.isChecked, workingBands.toList())
                        }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            bandSeekBars += sb
            eqBinding.bandsContainer.addView(label)
            eqBinding.bandsContainer.addView(sb)
        }

        eqBinding.switchEqEnable.setOnCheckedChangeListener { _, checked ->
            engine.setEqualizer(checked, workingBands.toList())
        }

        eqBinding.spinnerEqPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var firstCall = true
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (firstCall) {
                    firstCall = false
                    return
                }
                val preset = EqualizerPreset.PRESETS[position]
                preset.bandsDb.forEachIndexed { idx, db ->
                    workingBands[idx] = db
                    bandSeekBars[idx].progress = (db + 12f).toInt().coerceIn(0, 24)
                }
                engine.setEqualizer(eqBinding.switchEqEnable.isChecked, workingBands.toList())
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Equalizer 10-Band")
            .setView(eqBinding.root)
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun showQuickAutoSkipDialog() {
        var settings = pinManager.loadAutoSkipSettings()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val swEnabled = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Aktifkan Auto-Skip dari file .pbf"
            isChecked = settings.enabled
        }
        val swStrict = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Mode Ketat (Strict: tanpa marker & tanpa undo)"
            isChecked = settings.profile == AutoSkipProfile.STRICT
        }
        val swRange = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Range Mode (pasangkan bookmark 0→1, 2→3)"
            isChecked = settings.rangeMode
        }
        val swBlurMute = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Bisukan audio saat segmen BLUR aktif"
            isChecked = settings.blurAlsoMutesAudio
        }
        container.addView(swEnabled)
        container.addView(swStrict)
        container.addView(swRange)
        container.addView(swBlurMute)

        val scroll = ScrollView(this).apply { addView(container) }

        MaterialAlertDialogBuilder(this)
            .setTitle("Pengaturan Auto-Skip (.pbf)")
            .setView(scroll)
            .setPositiveButton("Terapkan") { _, _ ->
                settings = settings.copy(
                    enabled = swEnabled.isChecked,
                    profile = if (swStrict.isChecked) AutoSkipProfile.STRICT else AutoSkipProfile.CONVENIENCE,
                    rangeMode = swRange.isChecked,
                    blurAlsoMutesAudio = swBlurMute.isChecked
                )
                pinManager.saveAutoSkipSettings(settings)
                currentPbfDocument?.let { doc ->
                    currentSkipZones = SkipZoneResolver.resolve(doc, rangeMode = settings.rangeMode, videoDurationMs = engine.state.value.durationMs)
                }
                autoSkipController.configure(currentSkipZones, settings)
                updateAutoSkipPillUi()
                engine.refreshAutoSkipCheckNow()
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun updateAutoSkipPillUi() {
        val settings = autoSkipController.getSettings()
        val count = autoSkipController.getActiveZones().size
        when {
            !settings.enabled -> {
                binding.btnAutoSkipPill.text = "PBF: Off"
                binding.btnAutoSkipPill.setTextColor(ContextCompat.getColor(this, R.color.cz_text_secondary))
            }
            count > 0 -> {
                binding.btnAutoSkipPill.text = "PBF: $count"
                binding.btnAutoSkipPill.setTextColor(ContextCompat.getColor(this, R.color.cz_accent))
            }
            else -> {
                binding.btnAutoSkipPill.text = "PBF: 0"
                binding.btnAutoSkipPill.setTextColor(ContextCompat.getColor(this, R.color.cz_text_secondary))
            }
        }
    }

    private fun applyLiveVideoBlur(blurred: Boolean) {
        if (lastAppliedBlurState == blurred) return
        lastAppliedBlurState = blurred
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            binding.videoTexture.setRenderEffect(
                if (blurred) RenderEffect.createBlurEffect(55f, 55f, Shader.TileMode.CLAMP) else null
            )
            binding.blurVeilOverlay.setBackgroundColor(0x4D050810)
        } else {
            binding.blurVeilOverlay.setBackgroundColor(0xE6050810.toInt())
        }
    }

    private fun isSystemAutoRotateEnabled(): Boolean =
        Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1

    private fun maybeApplyInitialVideoOrientation(videoWidth: Int, videoHeight: Int) {
        if (hasAppliedInitialVideoOrientation || videoWidth <= 0 || videoHeight <= 0) return
        hasAppliedInitialVideoOrientation = true
        if (rotationCycleCount != 0) return

        if (isSystemAutoRotateEnabled()) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        } else {
            requestedOrientation = if (videoWidth > videoHeight) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        }
    }

    private fun setupOrientationDetector() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN || isInPictureInPictureMode) return
                if (binding.gestureOverlay.lockMode != LockMode.NONE) return

                if (isSystemAutoRotateEnabled() && rotationCycleCount == 0) {
                    if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
                    }
                    return
                }

                // When system auto-rotate is off, offer a friendly 1-tap rotate pill when device is tilted
                val isCurrentlyLandscape =
                    resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                val tiltedLandscape = orientation in 65..115 || orientation in 245..295
                val tiltedPortrait = orientation <= 25 || orientation >= 335

                val wantsLandscape = when {
                    tiltedLandscape && !isCurrentlyLandscape -> true
                    tiltedPortrait && isCurrentlyLandscape -> false
                    else -> null
                }

                if (wantsLandscape != null && suggestedTargetLandscape != wantsLandscape) {
                    suggestedTargetLandscape = wantsLandscape
                    binding.btnSuggestRotate.text =
                        if (wantsLandscape) "Putar Landscape" else "Putar Portrait"
                    binding.btnSuggestRotate.isVisible = true
                    suggestRotateJob?.cancel()
                    suggestRotateJob = lifecycleScope.launch {
                        delay(4500L)
                        binding.btnSuggestRotate.isVisible = false
                        suggestedTargetLandscape = null
                    }
                }
            }
        }
    }

    private fun showAbRepeatDialog() {
        val s = engine.state.value
        val pos = s.positionMs
        val options = arrayOf(
            "Set Titik A (${formatTime(pos)})",
            "Set Titik B (${formatTime(pos)})",
            "Reset A-B Repeat"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("A-B Repeat")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> engine.setAbRepeatPoints(pos, s.abRepeatEndMs)
                    1 -> engine.setAbRepeatPoints(s.abRepeatStartMs, pos)
                    2 -> engine.setAbRepeatPoints(null, null)
                }
            }
            .show()
    }

    private fun showSleepTimerDialog() {
        val options = arrayOf("Matikan Timer", "15 Menit", "30 Menit", "45 Menit", "60 Menit")
        val mins = intArrayOf(0, 15, 30, 45, 60)
        MaterialAlertDialogBuilder(this)
            .setTitle("Sleep Timer")
            .setItems(options) { _, which ->
                startService(
                    Intent(this, PlayerService::class.java).apply {
                        action = PlayerService.ACTION_SET_SLEEP_TIMER
                        putExtra(PlayerService.EXTRA_SLEEP_MINUTES, mins[which])
                    }
                )
                Toast.makeText(this, "Sleep Timer: ${options[which]}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // --- Helpers ---

    private fun guardIfStrictProtected(title: String, onGranted: () -> Unit) {
        val settings = pinManager.loadAutoSkipSettings()
        if (settings.profile == AutoSkipProfile.STRICT && pinManager.hasPin()) {
            biometricGuard.requireAuthorization(this, title = title, onAuthorized = onGranted)
        } else {
            onGranted()
        }
    }

    private fun applyLockMode(mode: LockMode) {
        if (mode != LockMode.NONE) closeSideDrawer()
        binding.gestureOverlay.lockMode = mode
        when (mode) {
            LockMode.NONE -> {
                binding.btnUnlockCorner.isVisible = false
                binding.tvKidLockHint.isVisible = false
                setHudVisible(true)
            }
            LockMode.STANDARD -> {
                setHudVisible(false)
                binding.btnUnlockCorner.isVisible = true
                binding.tvKidLockHint.isVisible = false
            }
            LockMode.KID_LOCK -> {
                setHudVisible(false)
                binding.btnUnlockCorner.isVisible = false
                binding.tvKidLockHint.isVisible = true
            }
        }
    }

    private fun setHudVisible(visible: Boolean) {
        isHudVisible = visible
        binding.topHud.isVisible = visible
        binding.bottomHud.isVisible = visible
        if (visible) scheduleHudAutoHide() else hudAutoHideJob?.cancel()
    }

    private fun scheduleHudAutoHide() {
        hudAutoHideJob?.cancel()
        hudAutoHideJob = lifecycleScope.launch {
            delay(4_000L)
            if (engine.state.value.isPlaying && !isSeekingUser && binding.gestureOverlay.lockMode == LockMode.NONE) {
                setHudVisible(false)
            }
        }
    }

    private fun showCenterHud(title: String, value: String) {
        binding.centerHudCard.isVisible = true
        binding.tvCenterHudTitle.text = title
        binding.tvCenterHudValue.text = value
    }

    private fun hideCenterHudSoon() {
        centerHudHideJob?.cancel()
        centerHudHideJob = lifecycleScope.launch {
            delay(800L)
            binding.centerHudCard.isVisible = false
        }
    }

    private fun playPlaylistOffset(delta: Int) {
        val nextIdx = playlistIndex + delta
        if (nextIdx !in playlistUris.indices) {
            Toast.makeText(this, "Tidak ada video ${if (delta > 0) "berikutnya" else "sebelumnya"}", Toast.LENGTH_SHORT).show()
            return
        }
        saveCurrentHistory()
        playlistIndex = nextIdx
        val nextUri = Uri.parse(playlistUris[nextIdx])
        val nextPath = playlistPaths.getOrNull(nextIdx)?.takeIf { it.isNotBlank() }
        val nextName = playlistNames.getOrNull(nextIdx)
        loadVideoItem(nextUri, nextPath, nextName, startPosMs = 0L)
    }

    private fun saveCurrentHistory() {
        val uri = currentUri ?: return
        val s = engine.state.value
        val displayName = currentDisplayName
        val folderPath = currentFilePath?.let { File(it).parent } ?: ""
        val charset = selectedSubtitleCharset
        val shouldIncrementCount = !hasIncrementedPlayCountForVideo
        hasIncrementedPlayCountForVideo = true

        historyWriteScope.launch {
            historyWriteMutex.withLock {
                val existing = videoLibraryRepository.getHistory(uri.toString())
                val nextCount = if (shouldIncrementCount) {
                    (existing?.playCount ?: 0) + 1
                } else {
                    existing?.playCount ?: 1
                }
                videoLibraryRepository.savePlaybackState(
                    VideoHistoryEntity(
                        uriString = uri.toString(),
                        displayName = displayName,
                        folderPath = folderPath,
                        durationMs = s.durationMs,
                        lastPositionMs = s.positionMs,
                        decoderMode = s.decoderMode.name,
                        playbackSpeed = s.playbackSpeed,
                        subtitleDelayMs = s.subtitleDelayMs,
                        subtitleCharset = charset,
                        aspectRatioMode = s.aspectRatioMode.name,
                        lastPlayedAtMs = System.currentTimeMillis(),
                        playCount = nextCount
                    )
                )
            }
        }
    }

    private fun bindPlayerService() {
        val token = SessionToken(this, ComponentName(this, PlayerService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
    }

    private fun enterPipModeSafely() {
        val s = engine.state.value
        val aspect = if (s.videoWidth > 0 && s.videoHeight > 0) {
            val rawRatio = s.videoWidth.toDouble() / s.videoHeight.toDouble()
            val clampedRatio = rawRatio.coerceIn(0.42, 2.38)
            Rational((clampedRatio * 1000.0).roundToInt(), 1000)
        } else {
            Rational(16, 9)
        }
        val actions = listOf(
            pipAction(R.drawable.ic_skip_prev, "Mundur 10d", PIP_ACTION_REWIND),
            pipAction(if (s.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, "Putar/Jeda", PIP_ACTION_PLAY_PAUSE),
            pipAction(R.drawable.ic_skip_next, "Maju 10d", PIP_ACTION_FORWARD)
        )
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(aspect)
            .setActions(actions)
            .build()
        runCatching { enterPictureInPictureMode(params) }
    }

    private fun pipAction(iconRes: Int, title: String, action: String): RemoteAction {
        val pending = PendingIntent.getBroadcast(
            this,
            action.hashCode(),
            Intent(action).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return RemoteAction(Icon.createWithResource(this, iconRes), title, title, pending)
    }

    private fun registerPipReceiver() {
        val filter = IntentFilter().apply {
            addAction(PIP_ACTION_PLAY_PAUSE)
            addAction(PIP_ACTION_REWIND)
            addAction(PIP_ACTION_FORWARD)
        }
        ContextCompat.registerReceiver(this, pipReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun configureSystemBarsAndCutout() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        applyCutoutMode()
    }

    private fun applyCutoutMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (notchFillEnabled) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
                }
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    companion object {
        const val EXTRA_VIDEO_URI = "extra_video_uri"
        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_DISPLAY_NAME = "extra_display_name"
        const val EXTRA_START_POS_MS = "extra_start_pos_ms"
        const val EXTRA_PLAYLIST_URIS = "extra_playlist_uris"
        const val EXTRA_PLAYLIST_PATHS = "extra_playlist_paths"
        const val EXTRA_PLAYLIST_NAMES = "extra_playlist_names"
        const val EXTRA_PLAYLIST_INDEX = "extra_playlist_index"

        private const val PIP_ACTION_PLAY_PAUSE = "com.czplayer.pip.PLAY_PAUSE"
        private const val PIP_ACTION_REWIND = "com.czplayer.pip.REWIND"
        private const val PIP_ACTION_FORWARD = "com.czplayer.pip.FORWARD"
    }
}
