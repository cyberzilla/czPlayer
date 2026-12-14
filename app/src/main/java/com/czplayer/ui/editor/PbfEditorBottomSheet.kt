package com.czplayer.ui.editor

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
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
import java.util.Locale

interface PbfEditorHost {
    fun getEditorPositionMs(): Long
    fun getEditorDurationMs(): Long
    fun getEditorZones(): List<SkipZone>
    fun getEditorSourceDescription(): String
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
        val bottomSheet = sheetDialog.findViewById<FrameLayout>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return
        val metrics = resources.displayMetrics
        bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
            height = (metrics.heightPixels * 0.92f).toInt()
            width = minOf(metrics.widthPixels, (620 * metrics.density).toInt())
        }
        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.skipCollapsed = true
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

        binding.tvPbfSourceStatus.text = editorHost.getEditorSourceDescription()

        zoneAdapter = ZoneAdapter(
            onNudgeStart = { zone, deltaMs ->
                val idx = workingZones.indexOfFirst { it.id == zone.id }
                if (idx >= 0) {
                    val maxStart = (zone.endMs - 200L).coerceAtLeast(0L)
                    val newStart = (zone.startMs + deltaMs).coerceIn(0L, maxStart)
                    workingZones[idx] = zone.copy(startMs = newStart)
                    refreshList()
                }
            },
            onNudgeEnd = { zone, deltaMs ->
                val idx = workingZones.indexOfFirst { it.id == zone.id }
                if (idx >= 0) {
                    val newEnd = (zone.endMs + deltaMs).coerceAtLeast(zone.startMs + 200L)
                    workingZones[idx] = zone.copy(endMs = newEnd)
                    refreshList()
                }
            },
            onPreview = { zone ->
                val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
                editorHost.onEditorPreviewZone(zone, normalized)
                dismissAllowingStateLoss()
            },
            onDelete = { zone ->
                workingZones.removeAll { it.id == zone.id }
                refreshList()
            }
        )

        binding.rvZones.layoutManager = LinearLayoutManager(requireContext())
        binding.rvZones.adapter = zoneAdapter

        updateActionButton()

        binding.btnActionType.setOnClickListener {
            val actions = SkipAction.entries.toTypedArray()
            val labels = arrayOf(
                "SKIP (Lompati adegan)",
                "MUTE (Bisukan suara & sembunyikan teks)",
                "BLUR (Buramkan layar sementara)"
            )
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Pilih Aksi Zona")
                .setItems(labels) { _, which ->
                    selectedAction = actions[which]
                    updateActionButton()
                }
                .show()
        }

        binding.btnMarkStart.setOnClickListener {
            val pos = editorHost.getEditorPositionMs()
            pendingStartMs = pos
            binding.btnMarkStart.text = "Awal: ${formatTimeMs(pos)}"
            Toast.makeText(requireContext(), "Titik awal: ${formatTimeMs(pos)}", Toast.LENGTH_SHORT).show()
        }

        binding.btnMarkEnd.setOnClickListener {
            val endPos = editorHost.getEditorPositionMs()
            val startPos = pendingStartMs ?: (endPos - 5_000L).coerceAtLeast(0L)
            if (endPos <= startPos) {
                Toast.makeText(requireContext(), "Titik akhir harus setelah titik awal", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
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
            pendingStartMs = null
            binding.btnMarkStart.text = "Tandai Awal"
            binding.etZoneLabel.setText("")
            refreshList()
        }

        binding.btnGlobalShift.setOnClickListener {
            showGlobalShiftDialog()
        }

        binding.btnExportPbf.setOnClickListener {
            val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
            editorHost.onEditorExportPbf(normalized)
        }

        binding.btnSavePbf.setOnClickListener {
            val normalized = SkipZoneResolver.normalizeZones(workingZones, Long.MAX_VALUE)
            editorHost.onEditorSaveZones(normalized)
            dismissAllowingStateLoss()
        }

        refreshList()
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
                refreshList()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun updateActionButton() {
        binding.btnActionType.text = "Aksi: ${selectedAction.name}"
    }

    private fun refreshList() {
        val dur = host?.getEditorDurationMs() ?: 0L
        binding.tvDurationWarning.isVisible = dur > 0L && workingZones.any { it.endMs > dur }
        binding.tvEmptyZones.isVisible = workingZones.isEmpty()
        zoneAdapter.submitList(workingZones.sortedBy { it.startMs })
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class ZoneAdapter(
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
                val label = item.label.ifBlank { "Segmen" }
                b.tvZoneSummary.text = "[${item.action.name}] $label"
                b.tvStartMs.text = "Mulai: ${formatTimeMs(item.startMs)}"
                b.tvEndMs.text = "Akhir: ${formatTimeMs(item.endMs)}"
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
    }
}
