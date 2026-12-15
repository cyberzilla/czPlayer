package com.czplayer.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.czplayer.R
import com.czplayer.core.autoskip.SkipAction
import com.czplayer.core.autoskip.SkipZone
import kotlin.math.roundToLong

class SkipMarkerSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onScrubStart: (() -> Unit)? = null
    var onScrubChanged: ((targetMs: Long, fromUser: Boolean) -> Unit)? = null
    var onScrubStop: ((targetMs: Long) -> Unit)? = null

    private var zones: List<SkipZone> = emptyList()
    private var totalDurationMs: Long = 0L
    private var currentPositionMs: Long = 0L
    private var progressFraction: Float = 0f
    private var showMarkers: Boolean = false
    private var abStartMs: Long? = null
    private var abEndMs: Long? = null
    private var isDragging: Boolean = false

    private val density = resources.displayMetrics.density
    private val defaultHorizontalPadPx = (14f * density).toInt()
    private val trackHeightPx = 3f * density
    private val thumbRadiusIdlePx = 6.5f * density
    private val thumbRadiusActivePx = 9.5f * density
    private val thumbHaloRadiusPx = 17f * density

    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x4DFFFFFF
        style = Paint.Style.FILL
    }
    private val trackProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val thumbHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        style = Paint.Style.FILL
    }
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
    private val abPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cz_primary)
        style = Paint.Style.FILL
    }

    init {
        isClickable = true
        isFocusable = true
        minimumHeight = (44f * density).toInt()
        if (paddingLeft == 0 && paddingRight == 0) {
            setPadding(defaultHorizontalPadPx, paddingTop, defaultHorizontalPadPx, paddingBottom)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = maxOf(suggestedMinimumHeight, (44f * density).toInt())
        val h = resolveSize(desiredH, heightMeasureSpec)
        val w = resolveSize((200f * density).toInt(), widthMeasureSpec)
        setMeasuredDimension(w, h)
    }

    fun setProgressMs(positionMs: Long, durationMs: Long) {
        if (isDragging) return
        totalDurationMs = durationMs.coerceAtLeast(0L)
        currentPositionMs = positionMs.coerceIn(0L, totalDurationMs.coerceAtLeast(positionMs.coerceAtLeast(0L)))
        progressFraction = if (totalDurationMs > 0L) {
            (currentPositionMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        invalidate()
    }

    fun setPreviewPositionMs(positionMs: Long, durationMs: Long) {
        totalDurationMs = durationMs.coerceAtLeast(0L)
        currentPositionMs = if (totalDurationMs > 0L) positionMs.coerceIn(0L, totalDurationMs) else 0L
        progressFraction = if (totalDurationMs > 0L) {
            (currentPositionMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        invalidate()
    }

    fun setSkipMarkers(zones: List<SkipZone>, durationMs: Long, show: Boolean) {
        this.zones = zones
        this.totalDurationMs = durationMs
        this.showMarkers = show
        invalidate()
    }

    fun setAbRepeatMarkers(startMs: Long?, endMs: Long?) {
        abStartMs = startMs
        abEndMs = endMs
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || totalDurationMs <= 0L) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                isPressed = true
                onScrubStart?.invoke()
                updateFromTouchX(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    updateFromTouchX(event.x)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    updateFromTouchX(event.x)
                    isDragging = false
                    isPressed = false
                    invalidate()
                    onScrubStop?.invoke(currentPositionMs)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    isPressed = false
                    invalidate()
                    onScrubStop?.invoke(currentPositionMs)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouchX(touchX: Float) {
        val trackLeft = paddingLeft.toFloat()
        val trackRight = (width - paddingRight).toFloat().coerceAtLeast(trackLeft + 1f)
        val fraction = ((touchX - trackLeft) / (trackRight - trackLeft)).coerceIn(0f, 1f)
        progressFraction = fraction
        currentPositionMs = (totalDurationMs.toDouble() * fraction).roundToLong()
        invalidate()
        onScrubChanged?.invoke(currentPositionMs, true)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val trackLeft = paddingLeft.toFloat()
        val trackRight = (width - paddingRight).toFloat()
        val trackWidth = (trackRight - trackLeft).coerceAtLeast(1f)
        val centerY = height / 2f
        val halfTrack = trackHeightPx / 2f

        // Background track
        canvas.drawRoundRect(
            trackLeft,
            centerY - halfTrack,
            trackRight,
            centerY + halfTrack,
            halfTrack,
            halfTrack,
            trackBgPaint
        )

        // Active fill track
        val thumbX = trackLeft + trackWidth * progressFraction
        if (thumbX > trackLeft) {
            canvas.drawRoundRect(
                trackLeft,
                centerY - halfTrack,
                thumbX,
                centerY + halfTrack,
                halfTrack,
                halfTrack,
                trackProgressPaint
            )
        }

        // Skip / Mute / Blur zone markers (Convenience mode)
        if (showMarkers && zones.isNotEmpty() && totalDurationMs > 0L) {
            val markerHalfH = 2.4f * density
            for (zone in zones) {
                val startRatio = (zone.startMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
                val endRatio = (zone.endMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
                if (endRatio <= startRatio) continue

                val left = trackLeft + trackWidth * startRatio
                val right = (trackLeft + trackWidth * endRatio).coerceAtLeast(left + 3f * density)
                val paint = when (zone.action) {
                    SkipAction.SKIP -> skipPaint
                    SkipAction.MUTE -> mutePaint
                    SkipAction.BLUR -> blurPaint
                }
                canvas.drawRoundRect(
                    left,
                    centerY - markerHalfH,
                    right,
                    centerY + markerHalfH,
                    markerHalfH,
                    markerHalfH,
                    paint
                )
            }
        }

        // A-B Repeat subtle indicators
        if (totalDurationMs > 0L) {
            val tickW = 2.5f * density
            val tickH = 5.5f * density
            abStartMs?.let { a ->
                val ax = trackLeft + trackWidth * (a.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
                canvas.drawRoundRect(ax - tickW / 2f, centerY - tickH, ax + tickW / 2f, centerY + tickH, tickW / 2f, tickW / 2f, abPaint)
            }
            abEndMs?.let { b ->
                val bx = trackLeft + trackWidth * (b.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
                canvas.drawRoundRect(bx - tickW / 2f, centerY - tickH, bx + tickW / 2f, centerY + tickH, tickW / 2f, tickW / 2f, abPaint)
            }
        }

        // Thumb + active halo
        if (isDragging) {
            canvas.drawCircle(thumbX, centerY, thumbHaloRadiusPx, thumbHaloPaint)
        }
        val radius = if (isDragging) thumbRadiusActivePx else thumbRadiusIdlePx
        canvas.drawCircle(thumbX, centerY, radius, thumbPaint)
    }
}
