package com.czplayer.ui.gesture

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import kotlin.math.abs

enum class LockMode {
    NONE,
    STANDARD,
    KID_LOCK
}

interface MxGestureListener {
    fun onSingleTap()
    fun onDoubleTapLeft()
    fun onDoubleTapCenter()
    fun onDoubleTapRight()
    fun onBrightnessDelta(deltaFraction: Float)
    fun onVolumeOrBoostDelta(deltaFraction: Float)
    fun onHorizontalSeekStart()
    fun onHorizontalSeekDelta(deltaMs: Long)
    fun onHorizontalSeekEnd(commitDeltaMs: Long)
    fun onZoomPanChanged(scale: Float, panX: Float, panY: Float)
    fun onSubtitleVerticalDrag(deltaPercent: Float)
    fun onSubtitlePinchScale(scaleFactor: Float)
    fun onGestureEnd()
    fun onKidLockUnlocked()
    fun onKidLockProgress(step: Int)
}

class MxGestureOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var listener: MxGestureListener? = null
    var lockMode: LockMode = LockMode.NONE
        set(value) {
            field = value
            kidCornerStep = 0
            kidRipples.clear()
            invalidate()
        }

    var currentZoomScale: Float = 1.0f
    var currentPanX: Float = 0f
    var currentPanY: Float = 0f

    private enum class ActiveDrag {
        NONE, BRIGHTNESS, VOLUME, SEEK, PAN, SUB_POS, SUB_PINCH
    }

    private var activeDrag = ActiveDrag.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var seekOriginX = 0f
    private var totalSeekDeltaMs = 0L
    private var wasMultiTouch = false

    // Kid Lock clockwise 4-corner state: 0=TopLeft, 1=TopRight, 2=BottomRight, 3=BottomLeft
    private var kidCornerStep = 0
    private data class KidRipple(val x: Float, val y: Float, val color: Int, val bornMs: Long)
    private val kidRipples = mutableListOf<KidRipple>()
    private val rippleColors = intArrayOf(
        Color.parseColor("#38BDF8"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#F472B6"),
        Color.parseColor("#34D399"),
        Color.parseColor("#A78BFA")
    )
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (lockMode == LockMode.NONE || lockMode == LockMode.STANDARD) {
                    listener?.onSingleTap()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (lockMode != LockMode.NONE) return true
                val third = width / 3f
                when {
                    e.x < third -> listener?.onDoubleTapLeft()
                    e.x > third * 2f -> listener?.onDoubleTapRight()
                    else -> listener?.onDoubleTapCenter()
                }
                return true
            }
        }
    )

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (lockMode != LockMode.NONE) return false
                wasMultiTouch = true
                // Pinch inside bottom subtitle area adjusts subtitle size
                activeDrag = if (detector.focusY > height * 0.72f && currentZoomScale <= 1.05f) {
                    ActiveDrag.SUB_PINCH
                } else {
                    ActiveDrag.PAN
                }
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (lockMode != LockMode.NONE) return false
                if (activeDrag == ActiveDrag.SUB_PINCH) {
                    listener?.onSubtitlePinchScale(detector.scaleFactor)
                } else {
                    val newScale = (currentZoomScale * detector.scaleFactor).coerceIn(1.0f, 4.0f)
                    currentZoomScale = newScale
                    if (newScale <= 1.01f) {
                        currentPanX = 0f
                        currentPanY = 0f
                    }
                    listener?.onZoomPanChanged(currentZoomScale, currentPanX, currentPanY)
                }
                return true
            }
        }
    )

    init {
        setWillNotDraw(false)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (lockMode == LockMode.KID_LOCK) {
            handleKidLockTouch(event)
            return true
        }
        if (lockMode == LockMode.STANDARD) {
            gestureDetector.onTouchEvent(event)
            return true
        }

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                activeDrag = ActiveDrag.NONE
                totalSeekDeltaMs = 0L
                wasMultiTouch = false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                wasMultiTouch = true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val liftedIndex = event.actionIndex
                val remainingIndex = if (liftedIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastX = event.getX(remainingIndex)
                    lastY = event.getY(remainingIndex)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress || event.pointerCount > 1) {
                    lastX = event.x
                    lastY = event.y
                    return true
                }

                val dx = event.x - lastX
                val dy = event.y - lastY
                val totalDx = event.x - downX
                val totalDy = event.y - downY

                if (activeDrag == ActiveDrag.NONE) {
                    if (abs(totalDx) > touchSlop || abs(totalDy) > touchSlop) {
                        activeDrag = classifyDrag(downX, downY, totalDx, totalDy)
                        if (activeDrag == ActiveDrag.SEEK) {
                            seekOriginX = event.x
                            totalSeekDeltaMs = 0L
                            listener?.onHorizontalSeekStart()
                        }
                    }
                }

                when (activeDrag) {
                    ActiveDrag.BRIGHTNESS -> {
                        val delta = -dy / (height * 0.65f).coerceAtLeast(1f)
                        listener?.onBrightnessDelta(delta)
                    }
                    ActiveDrag.VOLUME -> {
                        val delta = -dy / (height * 0.65f).coerceAtLeast(1f)
                        listener?.onVolumeOrBoostDelta(delta)
                    }
                    ActiveDrag.SEEK -> {
                        // Full screen width = 60 seconds of fine-grained scrubbing without incremental drift
                        val totalSeekPx = event.x - seekOriginX
                        totalSeekDeltaMs = ((totalSeekPx / width.coerceAtLeast(1)) * 60_000f).toLong()
                        listener?.onHorizontalSeekDelta(totalSeekDeltaMs)
                    }
                    ActiveDrag.PAN -> {
                        if (currentZoomScale > 1.01f) {
                            currentPanX = (currentPanX - dx / width.coerceAtLeast(1)).coerceIn(-0.6f, 0.6f)
                            currentPanY = (currentPanY - dy / height.coerceAtLeast(1)).coerceIn(-0.6f, 0.6f)
                            listener?.onZoomPanChanged(currentZoomScale, currentPanX, currentPanY)
                        }
                    }
                    ActiveDrag.SUB_POS -> {
                        val deltaPercent = (dy / height.coerceAtLeast(1)) * 100f
                        listener?.onSubtitleVerticalDrag(deltaPercent)
                    }
                    ActiveDrag.SUB_PINCH, ActiveDrag.NONE -> Unit
                }

                lastX = event.x
                lastY = event.y
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeDrag == ActiveDrag.SEEK) {
                    listener?.onHorizontalSeekEnd(totalSeekDeltaMs)
                }
                if (activeDrag != ActiveDrag.NONE) {
                    listener?.onGestureEnd()
                }
                activeDrag = ActiveDrag.NONE
                totalSeekDeltaMs = 0L
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun classifyDrag(startX: Float, startY: Float, totalDx: Float, totalDy: Float): ActiveDrag {
        if (currentZoomScale > 1.05f && !wasMultiTouch) {
            return ActiveDrag.PAN
        }
        val inBottomSubBand = startY > height * 0.78f && startX in (width * 0.25f)..(width * 0.75f)
        return if (abs(totalDx) > abs(totalDy) * 1.2f) {
            ActiveDrag.SEEK
        } else if (inBottomSubBand) {
            ActiveDrag.SUB_POS
        } else if (startX < width * 0.5f) {
            ActiveDrag.BRIGHTNESS
        } else {
            ActiveDrag.VOLUME
        }
    }

    private fun handleKidLockTouch(event: MotionEvent) {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return

        val color = rippleColors[(kidRipples.size) % rippleColors.size]
        kidRipples += KidRipple(event.x, event.y, color, System.currentTimeMillis())
        postInvalidateOnAnimation()

        // Clockwise corner zones: 0=Top-Left, 1=Top-Right, 2=Bottom-Right, 3=Bottom-Left
        val cornerSizeX = width * 0.22f
        val cornerSizeY = height * 0.25f
        val tappedCorner = when {
            event.x <= cornerSizeX && event.y <= cornerSizeY -> 0
            event.x >= width - cornerSizeX && event.y <= cornerSizeY -> 1
            event.x >= width - cornerSizeX && event.y >= height - cornerSizeY -> 2
            event.x <= cornerSizeX && event.y >= height - cornerSizeY -> 3
            else -> -1
        }

        if (tappedCorner == kidCornerStep) {
            kidCornerStep++
            listener?.onKidLockProgress(kidCornerStep)
            if (kidCornerStep >= 4) {
                kidCornerStep = 0
                listener?.onKidLockUnlocked()
            }
        } else if (tappedCorner == 0) {
            kidCornerStep = 1
            listener?.onKidLockProgress(1)
        } else {
            kidCornerStep = 0
            listener?.onKidLockProgress(0)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (kidRipples.isEmpty()) return

        val now = System.currentTimeMillis()
        val iterator = kidRipples.iterator()
        var needsNextFrame = false
        while (iterator.hasNext()) {
            val r = iterator.next()
            val age = now - r.bornMs
            if (age > 650L) {
                iterator.remove()
                continue
            }
            val progress = age / 650f
            val radius = 24f + progress * 140f
            ripplePaint.color = r.color
            ripplePaint.alpha = ((1f - progress) * 230).toInt().coerceIn(0, 255)
            canvas.drawCircle(r.x, r.y, radius, ripplePaint)
            needsNextFrame = true
        }
        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }
}
