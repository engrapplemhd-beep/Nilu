package com.nilu.billpad

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.min

internal class ZoomableBitmapView(context: Context) : View(context) {
    private val imageMatrix = Matrix()
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val imageBounds = RectF()
    private var bitmap: Bitmap? = null
    private var baseScale = 1f
    private var currentScale = 1f
    private var previousX = 0f
    private var previousY = 0f
    private var dragging = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomBy(detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(event: MotionEvent): Boolean {
            val targetScale = if (currentScale > baseScale * 1.1f) baseScale else baseScale * 2f
            zoomTo(targetScale, event.x, event.y)
            return true
        }
    })

    init {
        setBackgroundColor(Color.rgb(31, 42, 52))
        isFocusable = true
    }

    fun setBitmap(value: Bitmap) {
        bitmap = value
        resetZoom()
        requestLayout()
        invalidate()
    }

    fun zoomIn() {
        zoomBy(1.5f, width / 2f, height / 2f)
    }

    fun zoomOut() {
        zoomBy(1f / 1.5f, width / 2f, height / 2f)
    }

    fun resetZoom() {
        val image = bitmap ?: return
        if (width <= 0 || height <= 0) return
        baseScale = min(width.toFloat() / image.width, height.toFloat() / image.height)
        currentScale = baseScale
        imageMatrix.setScale(baseScale, baseScale)
        imageMatrix.postTranslate(
            (width - image.width * baseScale) / 2f,
            (height - image.height * baseScale) / 2f
        )
        invalidate()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        resetZoom()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        bitmap?.let { canvas.drawBitmap(it, imageMatrix, imagePaint) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                previousX = event.x
                previousY = event.y
                dragging = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging && event.pointerCount == 1 && !scaleDetector.isInProgress && currentScale > baseScale) {
                    imageMatrix.postTranslate(event.x - previousX, event.y - previousY)
                    constrainImage()
                    invalidate()
                }
                previousX = event.x
                previousY = event.y
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                performClick()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                previousX = event.x
                previousY = event.y
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun zoomBy(factor: Float, focusX: Float, focusY: Float) {
        val nextScale = (currentScale * factor).coerceIn(baseScale, baseScale * 5f)
        val appliedFactor = nextScale / currentScale
        if (appliedFactor == 1f) return
        imageMatrix.postScale(appliedFactor, appliedFactor, focusX, focusY)
        currentScale = nextScale
        constrainImage()
        invalidate()
    }

    private fun zoomTo(scale: Float, focusX: Float, focusY: Float) {
        if (currentScale == 0f) return
        zoomBy(scale / currentScale, focusX, focusY)
    }

    private fun constrainImage() {
        val image = bitmap ?: return
        imageBounds.set(0f, 0f, image.width.toFloat(), image.height.toFloat())
        imageMatrix.mapRect(imageBounds)
        val dx = when {
            imageBounds.width() <= width -> (width - imageBounds.width()) / 2f - imageBounds.left
            imageBounds.left > 0f -> -imageBounds.left
            imageBounds.right < width -> width - imageBounds.right
            else -> 0f
        }
        val dy = when {
            imageBounds.height() <= height -> (height - imageBounds.height()) / 2f - imageBounds.top
            imageBounds.top > 0f -> -imageBounds.top
            imageBounds.bottom < height -> height - imageBounds.bottom
            else -> 0f
        }
        imageMatrix.postTranslate(dx, dy)
    }
}
