package com.czplayer.ui.player

import android.content.Context
import android.content.res.ColorStateList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.czplayer.R
import com.czplayer.core.engine.DecoderMode
import com.czplayer.core.engine.EnginePlaybackState
import com.czplayer.core.engine.MediaTrack
import com.czplayer.core.engine.TrackType
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

object PlayerSideDrawerHelper {

    fun renderSubtitleDrawer(
        context: Context,
        container: LinearLayout,
        state: EnginePlaybackState,
        selectedCharset: String,
        onSelectTrack: (Int?) -> Unit,
        onOpenExternalSub: () -> Unit,
        onOpenStyleDialog: () -> Unit,
        onAdjustDelayMs: (Long) -> Unit,
        onOpenCharset: () -> Unit,
        onToggleVisible: (Boolean) -> Unit
    ) {
        container.removeAllViews()
        val tracks = state.tracks.filter { it.type == TrackType.SUBTITLE }
        val noneSelected = tracks.none { it.isSelected }

        addCheckRow(context, container, "Nonaktif / Mati", noneSelected) {
            onSelectTrack(null)
        }
        tracks.forEach { t ->
            val label = buildTrackLabel(t)
            addCheckRow(context, container, label, t.isSelected) {
                onSelectTrack(t.id)
            }
        }

        addDivider(context, container)

        addActionRow(context, container, "Muat File Subtitle", "Pilih .srt / .ass / .vtt") {
            onOpenExternalSub()
        }
        val style = state.subtitleStyle
        addActionRow(
            context,
            container,
            "Ukuran, Posisi & Gaya",
            "Font ${style.fontSize} • Skala ${(style.fontSizeScale * 100).toInt()}%"
        ) {
            onOpenStyleDialog()
        }

        // Inline Subtitle Sync stepper so user can adjust live without closing drawer
        val syncLabel = TextView(context).apply {
            text = "Sinkronisasi (${state.subtitleDelayMs} ms)"
            setTextColor(ContextCompat.getColor(context, R.color.cz_text_primary))
            textSize = 13f
            setPadding(0, dp(context, 10), 0, dp(context, 4))
        }
        container.addView(syncLabel)

        val stepperRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnMinus = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "-0.1s"
            textSize = 12f
            minHeight = dp(context, 36)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 6)
            }
            setOnClickListener { onAdjustDelayMs(-100L) }
        }
        val btnReset = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "0s"
            textSize = 12f
            minHeight = dp(context, 36)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                marginEnd = dp(context, 6)
            }
            setOnClickListener { onAdjustDelayMs(-state.subtitleDelayMs) }
        }
        val btnPlus = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "+0.1s"
            textSize = 12f
            minHeight = dp(context, 36)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onAdjustDelayMs(100L) }
        }
        stepperRow.addView(btnMinus)
        stepperRow.addView(btnReset)
        stepperRow.addView(btnPlus)
        container.addView(stepperRow)

        addActionRow(context, container, "Encoding Karakter", selectedCharset) {
            onOpenCharset()
        }
        addSwitchRow(context, container, "Tampilkan Subtitle", state.subtitleVisible) { checked ->
            onToggleVisible(checked)
        }
    }

    fun renderAudioDrawer(
        context: Context,
        container: LinearLayout,
        state: EnginePlaybackState,
        onSelectTrack: (Int?) -> Unit,
        onOpenEqualizer: () -> Unit,
        onResetBoost: () -> Unit
    ) {
        container.removeAllViews()
        val tracks = state.tracks.filter { it.type == TrackType.AUDIO }
        val noneSelected = tracks.none { it.isSelected }

        addCheckRow(context, container, "Nonaktif / Mati", noneSelected) {
            onSelectTrack(null)
        }
        tracks.forEach { t ->
            addCheckRow(context, container, buildTrackLabel(t), t.isSelected) {
                onSelectTrack(t.id)
            }
        }

        addDivider(context, container)

        addActionRow(
            context,
            container,
            "Equalizer 10-Band",
            if (state.equalizerEnabled) "Aktif" else "Mati"
        ) {
            onOpenEqualizer()
        }
        if (state.boostVolumePercent > 100) {
            addActionRow(
                context,
                container,
                "Audio Boost: ${state.boostVolumePercent}%",
                "Ketuk untuk reset ke 100%"
            ) {
                onResetBoost()
            }
        }
    }

    fun renderDecoderDrawer(
        context: Context,
        container: LinearLayout,
        state: EnginePlaybackState,
        onSelectDecoder: (DecoderMode) -> Unit
    ) {
        container.removeAllViews()
        DecoderMode.entries.forEach { mode ->
            val sub = when (mode) {
                DecoderMode.AUTO -> "Otomatis HW → HW+ / SW"
                DecoderMode.HW -> "Hardware zero-copy (hemat baterai)"
                DecoderMode.HW_PLUS -> "Hardware + filter & kontainer penuh"
                DecoderMode.SW -> "Software CPU (Hi10P / codec lama)"
            }
            addCheckRow(context, container, "${mode.displayName}\n$sub", state.decoderMode == mode) {
                onSelectDecoder(mode)
            }
        }
        if (state.activeHwdec.isNotBlank()) {
            addDivider(context, container)
            val info = TextView(context).apply {
                text = "Aktif saat ini: ${state.activeHwdec}"
                setTextColor(ContextCompat.getColor(context, R.color.cz_text_secondary))
                textSize = 12f
                setPadding(0, dp(context, 6), 0, dp(context, 6))
            }
            container.addView(info)
        }
    }

    fun renderSpeedDrawer(
        context: Context,
        container: LinearLayout,
        currentSpeed: Float,
        onSelectSpeed: (Float) -> Unit
    ) {
        container.removeAllViews()
        val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 4.0f)
        speeds.forEach { sp ->
            val selected = kotlin.math.abs(currentSpeed - sp) < 0.01f
            val label = if (sp == 1.0f) "1.0x (Normal)" else "${sp}x"
            addCheckRow(context, container, label, selected) {
                onSelectSpeed(sp)
            }
        }
    }

    data class MoreGridItem(
        val iconRes: Int,
        val label: String,
        val highlighted: Boolean = false,
        val onClick: () -> Unit
    )

    fun renderMoreDrawer(
        context: Context,
        container: LinearLayout,
        gridItems: List<MoreGridItem>,
        backgroundPlayEnabled: Boolean,
        shortcutsExpanded: Boolean,
        notchFillEnabled: Boolean,
        onToggleBackgroundPlay: (Boolean) -> Unit,
        onToggleShortcuts: (Boolean) -> Unit,
        onToggleNotchFill: (Boolean) -> Unit
    ) {
        container.removeAllViews()

        val grid = GridLayout(context).apply {
            columnCount = 3
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val primaryColor = ContextCompat.getColor(context, R.color.cz_primary)
        val normalColor = ContextCompat.getColor(context, R.color.cz_text_primary)

        gridItems.forEach { item ->
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 10))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
                background = resolveSelectableBg(context)
                setOnClickListener { item.onClick() }
            }

            val iconView = ImageView(context).apply {
                val size = dp(context, 46)
                layoutParams = LinearLayout.LayoutParams(size, size)
                background = ContextCompat.getDrawable(
                    context,
                    if (item.highlighted) R.drawable.bg_circle_shortcut_active else R.drawable.bg_circle_shortcut
                )
                setPadding(dp(context, 11), dp(context, 11), dp(context, 11), dp(context, 11))
                setImageResource(item.iconRes)
                imageTintList = ColorStateList.valueOf(if (item.highlighted) primaryColor else normalColor)
            }

            val labelView = TextView(context).apply {
                text = item.label
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.cz_text_secondary))
                setPadding(0, dp(context, 6), 0, 0)
            }

            cell.addView(iconView)
            cell.addView(labelView)
            grid.addView(cell)
        }
        container.addView(grid)

        addDivider(context, container)

        addSwitchRow(context, container, "Background Play", backgroundPlayEnabled, onToggleBackgroundPlay)
        addSwitchRow(context, container, "Tampilkan Shortcut Bar", shortcutsExpanded, onToggleShortcuts)
        addSwitchRow(context, container, "Isi Area Notch / Cutout", notchFillEnabled, onToggleNotchFill)
    }

    private fun buildTrackLabel(t: MediaTrack): String = buildString {
        append(t.title.ifBlank { "Trek #${t.id}" })
        t.language?.let { append(" [$it]") }
        t.codec?.let { append(" ($it)") }
        if (t.isForced) append(" *Forced")
    }

    private fun addCheckRow(
        context: Context,
        container: LinearLayout,
        label: String,
        checked: Boolean,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44)
            setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 6))
            background = resolveSelectableBg(context)
            setOnClickListener { onClick() }
        }
        val cb = CheckBox(context).apply {
            isChecked = checked
            isClickable = false
            isFocusable = false
            buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.cz_primary))
        }
        val tv = TextView(context).apply {
            text = label
            textSize = 13.5f
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (checked) R.color.cz_primary else R.color.cz_text_primary
                )
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(context, 6)
            }
        }
        row.addView(cb)
        row.addView(tv)
        container.addView(row)
    }

    private fun addActionRow(
        context: Context,
        container: LinearLayout,
        title: String,
        subtitle: String? = null,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(context, 44)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 6), dp(context, 8), dp(context, 6), dp(context, 8))
            background = resolveSelectableBg(context)
            setOnClickListener { onClick() }
        }
        val tvTitle = TextView(context).apply {
            text = title
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(context, R.color.cz_text_primary))
        }
        row.addView(tvTitle)
        if (!subtitle.isNullOrBlank()) {
            val tvSub = TextView(context).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(context, R.color.cz_text_secondary))
                setPadding(0, dp(context, 2), 0, 0)
            }
            row.addView(tvSub)
        }
        container.addView(row)
    }

    private fun addSwitchRow(
        context: Context,
        container: LinearLayout,
        title: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ) {
        val sw = SwitchMaterial(context).apply {
            text = title
            isChecked = checked
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.cz_text_primary))
            setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        container.addView(sw)
    }

    private fun addDivider(context: Context, container: LinearLayout) {
        val divider = View(context).apply {
            setBackgroundColor(0x1FFFFFFF)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                topMargin = dp(context, 8)
                bottomMargin = dp(context, 8)
            }
        }
        container.addView(divider)
    }

    private fun resolveSelectableBg(context: Context) = run {
        val out = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
        ContextCompat.getDrawable(context, out.resourceId)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
