package com.czplayer.ui.editor

import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.czplayer.R
import com.czplayer.core.autoskip.PbfWriter
import com.czplayer.core.autoskip.SkipAction
import com.czplayer.core.autoskip.SkipZone
import com.czplayer.core.autoskip.SkipZoneResolver
import com.czplayer.databinding.BottomSheetPbfEditorBinding
import com.czplayer.databinding.ItemSkipZoneBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

interface PbfEditorHost {
    fun getEditorPositionMs(): Long
    fun getEditorDurationMs(): Long
    fun isEditorPlaying(): Boolean
    fun getEditorZones(): List<SkipZone>
    fun getEditorSourceDescription(): String
    fun onEditorTogglePlayPause()
    fun onEditorSeekTo(positionMs: Long)
    fun onEditorScrubPreview(positionMs: Long)
    fun onEditorSaveZones(updatedZones: List<SkipZone>)
    fun onEditorPreviewZone(zone: SkipZone, workingZones: List<SkipZone>)
    fun onEditorExportPbf(updatedZones: List<SkipZone>)
}

class PbfEditorBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetPbfEditorBinding? = null
    private val binding get() = _binding!!

    private val workingZones = mutableListOf<SkipZone>()
    private var pendingStartMs: Long? = null
    private var selectedAction: SkipAction = SkipAction.SKIP
    private var hasUnsavedChanges = false
    private var isScrubbingTimeline = false
    private var lastTimelineScrubWallMs = 0L
    private lateinit var zoneAdapter: ZoneAdapter

    private val host: PbfEditorHost?
        get() = activity as? PbfEditorHost

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetPbfEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        sheetDialog.window?.apply {
            setDimAmount(0.05f)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        applySheetLayout(sheetDialog)
        sheetDialog.setOnShowListener {
            applySheetLayout(sheetDialog)
        }
    }

    private fun applySheetLayout(sheetDialog: BottomSheetDialog) {
        val bottomSheet = sheetDialog.findViewById<FrameLayout>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return
        val metrics = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val lp = bottomSheet.layoutParams
        if (isLandscape) {
            lp.width = (metrics.widthPixels * 0.52f).toInt()
                .coerceAtLeast((360 * metrics.density).toInt())
                .coerceAtMost(metrics.widthPixels)
            lp.height = metrics.heightPixels
            when (lp) {
                is CoordinatorLayout.LayoutParams -> lp.gravity = Gravity.END or Gravity.TOP
                is FrameLayout.LayoutParams -> lp.gravity = Gravity.END or Gravity.TOP
            }
        } else {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = (metrics.heightPixels * 0.58f).toInt()
            when (lp) {
                is CoordinatorLayout.LayoutParams -> lp.gravity = Gravity.BOTTOM
                is FrameLayout.LayoutParams -> lp.gravity = Gravity.BOTTOM
            }
        }
        bottomSheet.layoutParams = lp

        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.maxWidth = ViewGroup.LayoutParams.MATCH_PARENT
        behavior.peekHeight = metrics.heightPixels
        behavior.skipCollapsed = true
        behavior.isDraggable = false
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val editorHost = host ?: run {
            dismissAllowingStateLoss()
            return
        }

        workingZones.clear()
        workingZones.addAll(editorHost.getEditorZones())
        hasUnsavedChanges = false

        setupAdapter(editorHost)
        setupTransportControls(editorHost)
        setupZoneCreationControls(editorHost)
        setupFooterControls(editorHost)
        startLivePlaybackTicker(editorHost)

        updateActionPills()
        refreshList()
    }

    private fun setupAdapter(editorHost: PbfEditorHost) {
        zoneAdapter = ZoneAdapter(
            onCycleAction = { zone ->
                val idx = workingZones.indexOfFirst { it.id == zone.id }
                if (idx >= 0) {
                    val all = SkipAction.entries
                    val nextAction = all[(all.indexOf(zone.action) + 1) % all.size]
                    workingZones[idx] = zone.copy(action = nextAction)
                    markModifiedAndRefresh()
                }
            },
            onEditLabel = { zone ->
                showRenameZoneDialog(zone)
            },
            onJumpStart = { zone ->
                editorHost.onEditorSeekTo(zone.startMs)
            },
            onNudgeStart = { zone, deltaMs ->
                val idx = workingZones.indexOfFirst { it.id == zone.id }
                if (idx >= 0) {
                    val maxStart = (zone.endMs - 200L).coerceAtLeast(0L)
                    val newStart = (zone.startMs + deltaMs).coerceIn(0L, maxStart)
                    workingZones[idx] = zone.copy(startMs = newStart)
                    markModifiedAndRefresh()
                }
            },
            onNudgeEnd = { zone, deltaMs ->
                val idx = workingZones.indexOfFirst { it.id == zone.id }
                if (idx >= 0) {
                    val newEnd = (zone.endMs + deltaMs).coerceAtLeast(zone.startMs + 200L)
                    workingZones[idx] = zone.copy(endMs = newEnd)
                    markModifiedAndRefresh()
                }
            },
            onPreview = { zone ->
                val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
                editorHost.onEditorPreviewZone(zone, normalized)
                dismissAllowingStateLoss()
            },
            onDelete = { zone ->
                workingZones.removeAll { it.id == zone.id }
                markModifiedAndRefresh()
            }
        )
        binding.rvZones.layoutManager = LinearLayoutManager(requireContext())
        binding.rvZones.adapter = zoneAdapter
    }

    private fun setupTransportControls(editorHost: PbfEditorHost) {
        binding.btnCloseEditor.setOnClickListener {
            dismissAllowingStateLoss()
        }

        binding.editorSeekBar.onScrubStart = {
            isScrubbingTimeline = true
        }
        binding.editorSeekBar.onScrubChanged = { targetMs, fromUser ->
            if (fromUser) {
                binding.tvLivePos.text = formatCompactTime(targetMs)
                val now = SystemClock.uptimeMillis()
                if (now - lastTimelineScrubWallMs >= 90L) {
                    lastTimelineScrubWallMs = now
                    editorHost.onEditorScrubPreview(targetMs)
                }
            }
        }
        binding.editorSeekBar.onScrubStop = { targetMs ->
            isScrubbingTimeline = false
            editorHost.onEditorSeekTo(targetMs)
        }

        binding.btnEditorPlayPause.setOnClickListener {
            editorHost.onEditorTogglePlayPause()
        }
        val stepSeek: (Long) -> Unit = { deltaMs ->
            val dur = editorHost.getEditorDurationMs()
            val raw = editorHost.getEditorPositionMs() + deltaMs
            val target = if (dur > 0L) raw.coerceIn(0L, dur) else raw.coerceAtLeast(0L)
            editorHost.onEditorSeekTo(target)
        }
        binding.btnStepBack5.setOnClickListener { stepSeek(-5_000L) }
        binding.btnStepBack1.setOnClickListener { stepSeek(-1_000L) }
        binding.btnStepFwd1.setOnClickListener { stepSeek(1_000L) }
        binding.btnStepFwd5.setOnClickListener { stepSeek(5_000L) }
    }

    private fun setupZoneCreationControls(editorHost: PbfEditorHost) {
        binding.pillActionSkip.setOnClickListener {
            selectedAction = SkipAction.SKIP
            updateActionPills()
        }
        binding.pillActionMute.setOnClickListener {
            selectedAction = SkipAction.MUTE
            updateActionPills()
        }
        binding.pillActionBlur.setOnClickListener {
            selectedAction = SkipAction.BLUR
            updateActionPills()
        }

        val presets = listOf("Intro/OP", "Adegan", "Kata Kasar", "Spoiler", "Recap")
        val density = resources.displayMetrics.density
        presets.forEach { preset ->
            val chip = TextView(requireContext()).apply {
                text = preset
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.cz_text_secondary))
                setBackgroundResource(R.drawable.bg_chip_unselected)
                setPadding((11 * density).toInt(), (5 * density).toInt(), (11 * density).toInt(), (5 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * density).toInt() }
                setOnClickListener {
                    val cur = binding.etZoneLabel.text?.toString()?.trim().orEmpty()
                    binding.etZoneLabel.setText(if (cur == preset) "" else preset)
                }
            }
            binding.quickLabelContainer.addView(chip)
        }

        binding.btnMarkStart.setOnClickListener {
            val pos = editorHost.getEditorPositionMs()
            pendingStartMs = pos
            binding.btnMarkStart.text = "Awal: ${formatTimeMs(pos)}"
            binding.btnClearStart.isVisible = true
            Toast.makeText(requireContext(), "Titik awal: ${formatTimeMs(pos)}", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearStart.setOnClickListener {
            clearPendingStart()
        }

        binding.btnMarkEnd.setOnClickListener {
            val endPos = editorHost.getEditorPositionMs()
            val startPos = pendingStartMs ?: (endPos - 5_000L).coerceAtLeast(0L)
            if (endPos <= startPos) {
                Toast.makeText(requireContext(), "Titik akhir harus setelah titik awal", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            addZoneRange(startPos, endPos)
        }

        binding.btnQuick5s.setOnClickListener { addQuickDuration(editorHost, 5_000L) }
        binding.btnQuick10s.setOnClickListener { addQuickDuration(editorHost, 10_000L) }
        binding.btnQuick15s.setOnClickListener { addQuickDuration(editorHost, 15_000L) }
        binding.btnQuick30s.setOnClickListener { addQuickDuration(editorHost, 30_000L) }
    }

    private fun setupFooterControls(editorHost: PbfEditorHost) {
        binding.btnGlobalShift.setOnClickListener { showGlobalShiftDialog() }

        binding.btnExportPbf.setOnClickListener {
            val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
            editorHost.onEditorExportPbf(normalized)
        }

        binding.btnSavePbf.setOnClickListener {
            val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
            editorHost.onEditorSaveZones(normalized)
            hasUnsavedChanges = false
            dismissAllowingStateLoss()
        }
    }

    private fun startLivePlaybackTicker(editorHost: PbfEditorHost) {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    val pos = editorHost.getEditorPositionMs()
                    val dur = editorHost.getEditorDurationMs()
                    val playing = editorHost.isEditorPlaying()
                    if (!isScrubbingTimeline) {
                        binding.tvLivePos.text = formatCompactTime(pos)
                        binding.tvLiveDur.text = formatCompactTime(dur)
                        binding.editorSeekBar.setProgressMs(pos, dur)
                    }
                    binding.btnEditorPlayPause.setImageResource(
                        if (playing) R.drawable.ic_pause else R.drawable.ic_play
                    )
                    delay(100L)
                }
            }
        }
    }

    private fun addQuickDuration(editorHost: PbfEditorHost, durationMs: Long) {
        val start = pendingStartMs ?: editorHost.getEditorPositionMs()
        val videoDur = editorHost.getEditorDurationMs()
        val end = if (videoDur > 0L) (start + durationMs).coerceAtMost(videoDur) else start + durationMs
        if (end <= start) {
            Toast.makeText(requireContext(), "Posisi sudah di akhir video", Toast.LENGTH_SHORT).show()
            return
        }
        addZoneRange(start, end)
    }

    private fun addZoneRange(startPos: Long, endPos: Long) {
        val customLabel = binding.etZoneLabel.text?.toString()?.trim().orEmpty()
            .ifBlank { "Segmen ${workingZones.size + 1}" }
        val newZone = SkipZone(
            id = "${startPos}_${endPos}_${System.nanoTime()}",
            startMs = startPos,
            endMs = endPos,
            action = selectedAction,
            label = customLabel
        )
        workingZones += newZone
        val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
        workingZones.clear()
        workingZones.addAll(normalized)
        clearPendingStart()
        binding.etZoneLabel.setText("")
        markModifiedAndRefresh()
    }

    private fun clearPendingStart() {
        pendingStartMs = null
        binding.btnMarkStart.text = "Tandai Awal"
        binding.btnClearStart.isVisible = false
    }

    private fun markModifiedAndRefresh() {
        hasUnsavedChanges = true
        refreshList()
    }

    private fun showRenameZoneDialog(zone: SkipZone) {
        val input = EditText(requireContext()).apply {
            setText(zone.label)
            hint = "Nama segmen"
            setSelection(text.length)
        }
        val box = LinearLayout(requireContext()).apply {
            setPadding(48, 24, 48, 8)
            addView(input)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Ubah Catatan Segmen")
            .setView(box)
            .setPositiveButton("Simpan") { _, _ ->
                val idx = workingZones.indexOfFirst { it.id == zone.id }
                if (idx >= 0) {
                    workingZones[idx] = zone.copy(label = input.text?.toString()?.trim().orEmpty())
                    markModifiedAndRefresh()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showGlobalShiftDialog() {
        val input = EditText(requireContext()).apply {
            hint = "Offset detik (mis. -2.5 atau +3.0)"
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        val box = LinearLayout(requireContext()).apply {
            setPadding(48, 24, 48, 8)
            addView(input)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Global Offset Shift")
            .setMessage("Geser semua zona jika video memiliki perbedaan durasi intro/cut.")
            .setView(box)
            .setPositiveButton("Terapkan") { _, _ ->
                val sec = input.text?.toString()?.toDoubleOrNull()
                if (sec == null) {
                    Toast.makeText(requireContext(), "Angka tidak valid", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val shifted = PbfWriter.shiftSkipZones(workingZones, (sec * 1000.0).toLong())
                workingZones.clear()
                workingZones.addAll(shifted)
                markModifiedAndRefresh()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun updateActionPills() {
        val inactiveColor = ContextCompat.getColor(requireContext(), R.color.cz_text_secondary)
        val map = listOf(
            Triple(SkipAction.SKIP, binding.pillActionSkip, R.color.cz_marker_skip),
            Triple(SkipAction.MUTE, binding.pillActionMute, R.color.cz_marker_mute),
            Triple(SkipAction.BLUR, binding.pillActionBlur, R.color.cz_marker_blur)
        )
        map.forEach { (action, view, colorRes) ->
            val selected = selectedAction == action
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            view.setTextColor(if (selected) ContextCompat.getColor(requireContext(), colorRes) else inactiveColor)
        }
    }

    private fun refreshList() {
        val editorHost = host
        val dur = editorHost?.getEditorDurationMs() ?: 0L
        val baseDesc = editorHost?.getEditorSourceDescription().orEmpty()
        binding.tvPbfSourceStatus.text = if (hasUnsavedChanges) "● Belum disimpan • $baseDesc" else baseDesc
        binding.tvDurationWarning.isVisible = dur > 0L && workingZones.any { it.endMs > dur }
        binding.tvEmptyZones.isVisible = workingZones.isEmpty()

        val sorted = workingZones.sortedBy { it.startMs }
        binding.editorSeekBar.setSkipMarkers(sorted, dur, show = true)
        zoneAdapter.submitList(sorted)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class ZoneAdapter(
        private val onCycleAction: (SkipZone) -> Unit,
        private val onEditLabel: (SkipZone) -> Unit,
        private val onJumpStart: (SkipZone) -> Unit,
        private val onNudgeStart: (SkipZone, Long) -> Unit,
        private val onNudgeEnd: (SkipZone, Long) -> Unit,
        private val onPreview: (SkipZone) -> Unit,
        private val onDelete: (SkipZone) -> Unit
    ) : ListAdapter<SkipZone, ZoneAdapter.Holder>(Diff) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemSkipZoneBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(getItem(position))
        }

        inner class Holder(private val b: ItemSkipZoneBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: SkipZone) {
                val ctx = b.root.context
                val actionColor = ContextCompat.getColor(
                    ctx,
                    when (item.action) {
                        SkipAction.SKIP -> R.color.cz_marker_skip
                        SkipAction.MUTE -> R.color.cz_marker_mute
                        SkipAction.BLUR -> R.color.cz_marker_blur
                    }
                )
                b.viewActionStripe.setBackgroundColor(actionColor)
                b.tvActionBadge.text = item.action.name
                b.tvActionBadge.setTextColor(actionColor)
                b.tvActionBadge.setOnClickListener { onCycleAction(item) }

                val label = item.label.ifBlank { "Segmen" }
                val durSec = item.durationMs / 1000.0
                b.tvZoneSummary.text = "$label • ${"%.1f".format(Locale.US, durSec)}d"
                b.tvZoneSummary.setOnClickListener { onEditLabel(item) }

                b.tvStartMs.text = "Mulai: ${formatTimeMs(item.startMs)}"
                b.tvEndMs.text = "Akhir: ${formatTimeMs(item.endMs)}"
                b.btnJumpZone.setOnClickListener { onJumpStart(item) }
                b.btnStartMinus.setOnClickListener { onNudgeStart(item, -500L) }
                b.btnStartFrameMinus.setOnClickListener { onNudgeStart(item, -40L) }
                b.btnStartFramePlus.setOnClickListener { onNudgeStart(item, 40L) }
                b.btnStartPlus.setOnClickListener { onNudgeStart(item, 500L) }
                b.btnEndMinus.setOnClickListener { onNudgeEnd(item, -500L) }
                b.btnEndFrameMinus.setOnClickListener { onNudgeEnd(item, -40L) }
                b.btnEndFramePlus.setOnClickListener { onNudgeEnd(item, 40L) }
                b.btnEndPlus.setOnClickListener { onNudgeEnd(item, 500L) }
                b.btnPreviewZone.setOnClickListener { onPreview(item) }
                b.btnDeleteZone.setOnClickListener { onDelete(item) }
            }
        }

        private object Diff : DiffUtil.ItemCallback<SkipZone>() {
            override fun areItemsTheSame(oldItem: SkipZone, newItem: SkipZone): Boolean = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: SkipZone, newItem: SkipZone): Boolean = oldItem == newItem
        }
    }

    companion object {
        fun formatTimeMs(ms: Long): String {
            val clamped = ms.coerceAtLeast(0L)
            val totalSec = clamped / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            val tenth = (clamped % 1000L) / 100L
            return if (h > 0) {
                String.format(Locale.US, "%d:%02d:%02d.%d", h, m, s, tenth)
            } else {
                String.format(Locale.US, "%02d:%02d.%d", m, s, tenth)
            }
        }

        private fun formatCompactTime(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0) {
                String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }
    }
}
