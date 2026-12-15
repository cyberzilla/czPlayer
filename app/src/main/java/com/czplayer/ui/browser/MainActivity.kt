package com.czplayer.ui.browser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.czplayer.R
import com.czplayer.core.autoskip.AutoSkipProfile
import com.czplayer.core.autoskip.ConvenienceBehavior
import com.czplayer.core.security.BiometricGuard
import com.czplayer.core.security.PinManager
import com.czplayer.data.repository.VideoItem
import com.czplayer.databinding.ActivityMainBinding
import com.czplayer.databinding.BottomSheetBrowserViewBinding
import com.czplayer.ui.player.PlayerActivity
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: BrowserViewModel by viewModels()

    @Inject lateinit var pinManager: PinManager
    @Inject lateinit var biometricGuard: BiometricGuard

    private lateinit var folderAdapter: FolderAdapter
    private lateinit var videoAdapter: VideoAdapter
    private var currentSpanCount = 1

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { viewModel.refresh() }

    private val allFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { viewModel.refresh() }

    private val safTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.saveSafTree(uri)
            Toast.makeText(this, "Folder SAF ditambahkan", Toast.LENGTH_SHORT).show()
        }
    }

    private val openVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            launchPlayer(uri = uri, filePath = null, displayName = null, startPosMs = 0L, playlist = emptyList(), index = 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        setupFilterChips()
        setupLists()
        setupPermissionCard()
        setupFab()
        setupBackNavigation()
        observeState()

        requestRuntimeMediaPermissions()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshIfNeeded()
    }

    private fun setupToolbar() {
        binding.toolbar.inflateMenu(R.menu.menu_browser)
        val searchItem = binding.toolbar.menu.findItem(R.id.action_search)
        val searchView = searchItem?.actionView as? SearchView
        searchView?.queryHint = "Cari video atau folder..."
        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                viewModel.setSearchQuery(query.orEmpty())
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                viewModel.setSearchQuery(newText.orEmpty())
                return true
            }
        })
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_view_sort -> {
                    showViewAndSortSheet()
                    true
                }
                R.id.action_open_file -> {
                    openVideoLauncher.launch(arrayOf("video/*", "application/x-matroska"))
                    true
                }
                R.id.action_link_saf -> {
                    safTreeLauncher.launch(null)
                    true
                }
                R.id.action_security_settings -> {
                    biometricGuard.requireAuthorization(
                        activity = this,
                        title = "Pengaturan Auto-Skip & Keamanan",
                        onAuthorized = { showSecuritySettingsDialog() }
                    )
                    true
                }
                else -> false
            }
        }
        binding.toolbar.setNavigationOnClickListener {
            viewModel.selectFolder(null)
        }
    }

    private fun setupFilterChips() {
        binding.chipFilterAll.setOnClickListener { viewModel.setFilter(BrowserFilter.ALL) }
        binding.chipFilterNew.setOnClickListener { viewModel.setFilter(BrowserFilter.NEW_ONLY) }
        binding.chipFilterPbf.setOnClickListener { viewModel.setFilter(BrowserFilter.HAS_PBF) }
        binding.chipFilterSub.setOnClickListener { viewModel.setFilter(BrowserFilter.HAS_SUB) }
    }

    private fun updateFilterChipsUi(active: BrowserFilter) {
        val map = listOf(
            BrowserFilter.ALL to binding.chipFilterAll,
            BrowserFilter.NEW_ONLY to binding.chipFilterNew,
            BrowserFilter.HAS_PBF to binding.chipFilterPbf,
            BrowserFilter.HAS_SUB to binding.chipFilterSub
        )
        val primary = ContextCompat.getColor(this, R.color.cz_primary)
        val secondary = ContextCompat.getColor(this, R.color.cz_text_secondary)
        map.forEach { (filter, view) ->
            val selected = filter == active
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            view.setTextColor(if (selected) primary else secondary)
            view.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    private fun setupLists() {
        folderAdapter = FolderAdapter { folder ->
            viewModel.selectFolder(folder.folderPath)
        }
        videoAdapter = VideoAdapter(
            scope = lifecycleScope,
            thumbnailLoader = { video -> viewModel.loadSafeThumbnail(video) },
            onClick = { video -> handleVideoClicked(video) }
        )

        binding.rvBrowser.layoutManager = LinearLayoutManager(this)
        binding.rvBrowser.adapter = folderAdapter

        binding.swipeRefresh.setOnRefreshListener {
            viewModel.refresh()
        }
    }

    private fun setupPermissionCard() {
        binding.btnGrantAllFiles.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    "package:$packageName".toUri()
                )
                allFilesLauncher.launch(intent)
            }
        }
    }

    private fun setupFab() {
        binding.fabResumePlay.setOnClickListener {
            val video = viewModel.uiState.value.lastPlayedVideo ?: return@setOnClickListener
            val folderVideos = viewModel.uiState.value.folders
                .firstOrNull { it.folderPath == video.folderPath }
                ?.videos
                ?: listOf(video)
            val idx = folderVideos.indexOfFirst { it.uri == video.uri }.coerceAtLeast(0)
            val resumeMs = if (video.lastPositionMs > 5_000L && video.durationMs > 0L && video.lastPositionMs < video.durationMs - 5_000L) {
                video.lastPositionMs
            } else {
                0L
            }
            launchPlayer(video.uri, video.filePath, video.displayName, resumeMs, folderVideos, idx)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (viewModel.uiState.value.selectedFolderPath != null) {
                    viewModel.selectFolder(null)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun ensureLayoutManagerSpan(span: Int) {
        if (currentSpanCount == span) return
        currentSpanCount = span
        binding.rvBrowser.layoutManager = if (span > 1) {
            GridLayoutManager(this, span)
        } else {
            LinearLayoutManager(this)
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    binding.swipeRefresh.isRefreshing = state.isLoading
                    binding.cardStoragePermission.isVisible =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()

                    updateFilterChipsUi(state.activeFilter)
                    binding.fabResumePlay.isVisible = state.lastPlayedVideo != null

                    val viewSortItem = binding.toolbar.menu.findItem(R.id.action_view_sort)
                    viewSortItem?.setIcon(
                        if (state.layoutMode == BrowserLayoutMode.GRID && state.viewMode == BrowserViewMode.FOLDERS && state.currentFolder == null) {
                            R.drawable.ic_list
                        } else {
                            R.drawable.ic_grid
                        }
                    )

                    val folder = state.currentFolder
                    val showFolderList = state.viewMode == BrowserViewMode.FOLDERS && folder == null

                    if (showFolderList) {
                        binding.toolbar.title = "Folders"
                        binding.toolbar.subtitle = if (state.folders.isNotEmpty()) {
                            "${state.folders.size} folder"
                        } else {
                            null
                        }
                        binding.toolbar.navigationIcon = null

                        val isGrid = state.layoutMode == BrowserLayoutMode.GRID
                        ensureLayoutManagerSpan(if (isGrid) 3 else 1)
                        folderAdapter.isGridMode = isGrid
                        folderAdapter.highlightedFolderPath = state.lastPlayedFolderPath

                        if (binding.rvBrowser.adapter !== folderAdapter) {
                            binding.rvBrowser.adapter = folderAdapter
                        }
                        val foldersToShow = state.filteredFolders
                        folderAdapter.submitList(foldersToShow)
                        binding.tvEmpty.isVisible = !state.isLoading && foldersToShow.isEmpty()
                    } else {
                        if (folder != null) {
                            binding.toolbar.title = folder.folderName
                            binding.toolbar.subtitle = "${folder.videos.size} video"
                            binding.toolbar.setNavigationIcon(R.drawable.ic_back)
                        } else {
                            binding.toolbar.title = "Semua Video"
                            val totalCount = state.folders.sumOf { it.videos.size }
                            binding.toolbar.subtitle = if (totalCount > 0) "$totalCount video" else null
                            binding.toolbar.navigationIcon = null
                        }

                        ensureLayoutManagerSpan(1)
                        videoAdapter.highlightedVideoUri = state.lastPlayedUriString
                        if (binding.rvBrowser.adapter !== videoAdapter) {
                            binding.rvBrowser.adapter = videoAdapter
                        }
                        val videosToShow = state.filteredVideos
                        videoAdapter.submitList(videosToShow)
                        binding.tvEmpty.isVisible = !state.isLoading && videosToShow.isEmpty()
                    }
                }
            }
        }
    }

    private fun showViewAndSortSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = BottomSheetBrowserViewBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)

        fun renderSelection() {
            val s = viewModel.uiState.value
            applyChipStyle(sheet.optViewFolders, s.viewMode == BrowserViewMode.FOLDERS)
            applyChipStyle(sheet.optViewFiles, s.viewMode == BrowserViewMode.ALL_VIDEOS)
            applyChipStyle(sheet.optLayoutList, s.layoutMode == BrowserLayoutMode.LIST)
            applyChipStyle(sheet.optLayoutGrid, s.layoutMode == BrowserLayoutMode.GRID)

            applyChipStyle(sheet.optSortTitle, s.sortBy == BrowserSortBy.TITLE)
            applyChipStyle(sheet.optSortDate, s.sortBy == BrowserSortBy.DATE)
            applyChipStyle(sheet.optSortSize, s.sortBy == BrowserSortBy.SIZE)
            applyChipStyle(sheet.optSortDuration, s.sortBy == BrowserSortBy.DURATION)
            applyChipStyle(sheet.optSortRes, s.sortBy == BrowserSortBy.RESOLUTION)

            applyChipStyle(sheet.optOrderAsc, s.sortAscending)
            applyChipStyle(sheet.optOrderDesc, !s.sortAscending)
        }

        sheet.optViewFolders.setOnClickListener {
            viewModel.setViewMode(BrowserViewMode.FOLDERS)
            renderSelection()
        }
        sheet.optViewFiles.setOnClickListener {
            viewModel.setViewMode(BrowserViewMode.ALL_VIDEOS)
            renderSelection()
        }
        sheet.optLayoutList.setOnClickListener {
            viewModel.setLayoutMode(BrowserLayoutMode.LIST)
            renderSelection()
        }
        sheet.optLayoutGrid.setOnClickListener {
            viewModel.setLayoutMode(BrowserLayoutMode.GRID)
            renderSelection()
        }

        sheet.optSortTitle.setOnClickListener {
            viewModel.setSort(BrowserSortBy.TITLE, viewModel.uiState.value.sortAscending)
            renderSelection()
        }
        sheet.optSortDate.setOnClickListener {
            viewModel.setSort(BrowserSortBy.DATE, viewModel.uiState.value.sortAscending)
            renderSelection()
        }
        sheet.optSortSize.setOnClickListener {
            viewModel.setSort(BrowserSortBy.SIZE, viewModel.uiState.value.sortAscending)
            renderSelection()
        }
        sheet.optSortDuration.setOnClickListener {
            viewModel.setSort(BrowserSortBy.DURATION, viewModel.uiState.value.sortAscending)
            renderSelection()
        }
        sheet.optSortRes.setOnClickListener {
            viewModel.setSort(BrowserSortBy.RESOLUTION, viewModel.uiState.value.sortAscending)
            renderSelection()
        }

        sheet.optOrderAsc.setOnClickListener {
            viewModel.setSort(viewModel.uiState.value.sortBy, true)
            renderSelection()
        }
        sheet.optOrderDesc.setOnClickListener {
            viewModel.setSort(viewModel.uiState.value.sortBy, false)
            renderSelection()
        }

        renderSelection()
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<android.view.View>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            val behavior = BottomSheetBehavior.from(bottomSheet)
            behavior.skipCollapsed = true
            behavior.peekHeight = resources.displayMetrics.heightPixels
            behavior.maxWidth = (560 * resources.displayMetrics.density).toInt()
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        dialog.show()
    }

    private fun applyChipStyle(view: TextView, selected: Boolean) {
        view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.cz_primary else R.color.cz_text_secondary
            )
        )
        view.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun handleVideoClicked(video: VideoItem) {
        val state = viewModel.uiState.value
        val playlist = if (state.currentFolder != null) {
            state.currentFolder!!.videos
        } else {
            state.filteredVideos.ifEmpty { listOf(video) }
        }
        val index = playlist.indexOfFirst { it.uri == video.uri }.coerceAtLeast(0)

        if (video.lastPositionMs > 5_000L && video.durationMs > 0L && video.lastPositionMs < video.durationMs - 5_000L) {
            MaterialAlertDialogBuilder(this)
                .setTitle(video.displayName)
                .setMessage("Lanjutkan pemutaran dari posisi terakhir?")
                .setPositiveButton("Lanjutkan") { _, _ ->
                    launchPlayer(video.uri, video.filePath, video.displayName, video.lastPositionMs, playlist, index)
                }
                .setNegativeButton("Mulai Awal") { _, _ ->
                    launchPlayer(video.uri, video.filePath, video.displayName, 0L, playlist, index)
                }
                .show()
        } else {
            launchPlayer(video.uri, video.filePath, video.displayName, 0L, playlist, index)
        }
    }

    private fun launchPlayer(
        uri: Uri,
        filePath: String?,
        displayName: String?,
        startPosMs: Long,
        playlist: List<VideoItem>,
        index: Int
    ) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            data = uri
            putExtra(PlayerActivity.EXTRA_VIDEO_URI, uri.toString())
            putExtra(PlayerActivity.EXTRA_FILE_PATH, filePath)
            putExtra(PlayerActivity.EXTRA_DISPLAY_NAME, displayName)
            putExtra(PlayerActivity.EXTRA_START_POS_MS, startPosMs)
            putStringArrayListExtra(PlayerActivity.EXTRA_PLAYLIST_URIS, ArrayList(playlist.map { it.uri.toString() }))
            putStringArrayListExtra(PlayerActivity.EXTRA_PLAYLIST_PATHS, ArrayList(playlist.map { it.filePath.orEmpty() }))
            putStringArrayListExtra(PlayerActivity.EXTRA_PLAYLIST_NAMES, ArrayList(playlist.map { it.displayName }))
            putExtra(PlayerActivity.EXTRA_PLAYLIST_INDEX, index)
        }
        startActivity(intent)
    }

    private fun showSecuritySettingsDialog() {
        var settings = pinManager.loadAutoSkipSettings()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val swEnabled = SwitchMaterial(this).apply {
            text = "Aktifkan Auto-Skip dari file .pbf"
            isChecked = settings.enabled
        }
        val swStrict = SwitchMaterial(this).apply {
            text = "Mode Ketat (Sembunyikan marker & tanpa undo)"
            isChecked = settings.profile == AutoSkipProfile.STRICT
        }
        val swRangeMode = SwitchMaterial(this).apply {
            text = "Range Mode (Pasangkan bookmark 0→1, 2→3)"
            isChecked = settings.rangeMode
        }
        val swPromptMode = SwitchMaterial(this).apply {
            text = "Tombol Konfirmasi Skip (Hanya jika Mode Ketat mati)"
            isChecked = settings.convenienceBehavior == ConvenienceBehavior.PROMPT_BUTTON
        }
        val swBlurMute = SwitchMaterial(this).apply {
            text = "Bisukan audio saat zona BLUR aktif"
            isChecked = settings.blurAlsoMutesAudio
        }
        val swBiometric = SwitchMaterial(this).apply {
            text = "Buka kunci pengaturan dengan Sidik Jari / Biometrik"
            isChecked = pinManager.isBiometricEnabled()
            isEnabled = biometricGuard.canAuthenticateBiometric(this@MainActivity)
        }

        container.addView(swEnabled)
        container.addView(swStrict)
        container.addView(swRangeMode)
        container.addView(swPromptMode)
        container.addView(swBlurMute)
        container.addView(swBiometric)

        val scroll = ScrollView(this).apply { addView(container) }

        MaterialAlertDialogBuilder(this)
            .setTitle("Pengaturan Auto-Skip (.pbf) & PIN")
            .setView(scroll)
            .setPositiveButton("Simpan") { _, _ ->
                settings = settings.copy(
                    enabled = swEnabled.isChecked,
                    profile = if (swStrict.isChecked) AutoSkipProfile.STRICT else AutoSkipProfile.CONVENIENCE,
                    rangeMode = swRangeMode.isChecked,
                    convenienceBehavior = if (swPromptMode.isChecked) {
                        ConvenienceBehavior.PROMPT_BUTTON
                    } else {
                        ConvenienceBehavior.INSTANT_SKIP
                    },
                    blurAlsoMutesAudio = swBlurMute.isChecked
                )
                pinManager.saveAutoSkipSettings(settings)
                pinManager.setBiometricEnabled(swBiometric.isChecked)
                Toast.makeText(this, "Pengaturan disimpan", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(if (pinManager.hasPin()) "Ubah/Hapus PIN" else "Buat PIN") { _, _ ->
                if (pinManager.hasPin()) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Kelola PIN")
                        .setItems(arrayOf("Ubah PIN", "Hapus PIN")) { _, which ->
                            if (which == 0) biometricGuard.showSetupPinDialog(this)
                            else {
                                pinManager.clearPin()
                                Toast.makeText(this, "PIN dihapus", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .show()
                } else {
                    biometricGuard.showSetupPinDialog(this)
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun requestRuntimeMediaPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                perms += Manifest.permission.READ_MEDIA_VIDEO
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms += Manifest.permission.POST_NOTIFICATIONS
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            perms += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (perms.isNotEmpty()) {
            permissionLauncher.launch(perms.toTypedArray())
        }
    }
}
