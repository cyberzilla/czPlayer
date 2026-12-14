package com.czplayer.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.core.content.ContextCompat
import com.czplayer.R
import com.czplayer.core.autoskip.SkipAction
import com.czplayer.core.autoskip.SkipZone

class SkipMarkerSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : AppCompatSeekBar(context, attrs, defStyleAttr) {

    init {
        max = SEEK_BAR_MAX
    }

    private var zones: List<SkipZone> = emptyList()
    private var totalDurationMs: Long = 0L
    private var showMarkers: Boolean = false

    private val skipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cz_marker_skip)
        style = Paint.Style.FILL
    }
    private val mutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cz_marker_mute)
        style = Paint.Style.FILL
    }
    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cz_marker_blur)
        style = Paint.Style.FILL
    }

    fun setSkipMarkers(zones: List<SkipZone>, durationMs: Long, show: Boolean) {
        this.zones = zones
        this.totalDurationMs = durationMs
        this.showMarkers = show
        invalidate()
    }

    @Synchronized
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!showMarkers || zones.isEmpty() || totalDurationMs <= 0L) return

        val trackLeft = paddingLeft.toFloat()
        val trackRight = (width - paddingRight).toFloat()
        val trackWidth = (trackRight - trackLeft).coerceAtLeast(1f)
        val centerY = height / 2f
        val barHalfHeight = resources.displayMetrics.density * 2.5f

        for (zone in zones) {
            val startRatio = (zone.startMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
            val endRatio = (zone.endMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
            if (endRatio <= startRatio) continue

            val left = trackLeft + trackWidth * startRatio
            val right = (trackLeft + trackWidth * endRatio).coerceAtLeast(left + 3f)
            val paint = when (zone.action) {
                SkipAction.SKIP -> skipPaint
                SkipAction.MUTE -> mutePaint
                SkipAction.BLUR -> blurPaint
            }
            canvas.drawRoundRect(
                left,
                centerY - barHalfHeight,
                right,
                centerY + barHalfHeight,
                barHalfHeight,
                barHalfHeight,
                paint
            )
        }
    }

    companion object {
        const val SEEK_BAR_MAX = 10_000
    }
}
