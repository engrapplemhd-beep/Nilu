package com.nilu.billpad

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

internal class ImageCropDialog(
    private val activity: Activity,
    private val bitmap: Bitmap,
    private val onCrop: (Bitmap) -> Unit,
    private val onCancel: () -> Unit = {}
) {
    fun show() {
        val dialog = Dialog(activity)
        var cropAccepted = false
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(Color.WHITE)
        }
        content.addView(TextView(activity).apply {
            text = "Crop the item list"
            textSize = 18f
            setTextColor(Color.rgb(32, 63, 86))
            setPadding(0, 0, 0, dp(5))
        })
        content.addView(TextView(activity).apply {
            text = "Pinch to zoom. Move the selection or drag its handles to include the rows you want."
            textSize = 13f
            setTextColor(Color.rgb(113, 129, 141))
            setPadding(0, 0, 0, dp(12))
        })
        val cropView = CropSelectionView(activity, bitmap)
        val zoomControls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        fun zoomButton(text: String, action: () -> Unit) = TextView(activity).apply {
            this.text = text
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(54, 75, 91))
            setPadding(dp(13), dp(8), dp(13), dp(8))
            setOnClickListener { action() }
        }
        zoomControls.addView(zoomButton("−") { cropView.zoom(1f / 1.5f) })
        zoomControls.addView(zoomButton("＋") { cropView.zoom(1.5f) })
        zoomControls.addView(zoomButton("Reset") { cropView.resetView() })
        content.addView(zoomControls)
        content.addView(cropView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            min(dp(470), (activity.resources.displayMetrics.heightPixels * .5f).toInt())
        ))
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val cancel = TextView(activity).apply {
            text = "Cancel"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(54, 75, 91))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener { dialog.dismiss() }
        }
        val useCrop = TextView(activity).apply {
            text = "Use crop"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(11, 155, 148))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener {
                val cropped = cropView.croppedBitmap()
                cropAccepted = true
                dialog.dismiss()
                onCrop(cropped)
            }
        }
        actions.addView(cancel)
        actions.addView(useCrop)
        content.addView(actions)
        dialog.setContentView(content)
        dialog.setOnDismissListener {
            if (!bitmap.isRecycled) bitmap.recycle()
            if (!cropAccepted) onCancel()
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            min(activity.resources.displayMetrics.widthPixels - dp(28), dp(520)),
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
}

private class CropSelectionView(
    context: Activity,
    private val bitmap: Bitmap
) : View(context) {
    private val imageBounds = RectF()
    private val fittedImageBounds = RectF()
    private val selection = RectF()
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2).toFloat()
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(11, 155, 148) }
    private val handleInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val handleRadius = dp(7).toFloat()
    private val handleTouchRadius = dp(24).toFloat()
    private val minimumSize = dp(48).toFloat()
    private var dragMode = 0
    private var previousX = 0f
    private var previousY = 0f
    private var zoomScale = 1f
    private var previousFocusX = 0f
    private var previousFocusY = 0f
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            previousFocusX = detector.focusX
            previousFocusY = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val dx = detector.focusX - previousFocusX
            val dy = detector.focusY - previousFocusY
            zoom(detector.scaleFactor, detector.focusX, detector.focusY)
            if (kotlin.math.abs(dx) > 0.5f || kotlin.math.abs(dy) > 0.5f) panImage(dx, dy)
            previousFocusX = detector.focusX
            previousFocusY = detector.focusY
            return true
        }
    })

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        val scale = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val drawnWidth = bitmap.width * scale
        val drawnHeight = bitmap.height * scale
        fittedImageBounds.set(
            (width - drawnWidth) / 2f,
            (height - drawnHeight) / 2f,
            (width + drawnWidth) / 2f,
            (height + drawnHeight) / 2f
        )
        resetView()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(31, 42, 52))
        canvas.drawBitmap(bitmap, null, imageBounds, imagePaint)
        canvas.drawRect(imageBounds.left, imageBounds.top, imageBounds.right, selection.top, shadePaint)
        canvas.drawRect(imageBounds.left, selection.bottom, imageBounds.right, imageBounds.bottom, shadePaint)
        canvas.drawRect(imageBounds.left, selection.top, selection.left, selection.bottom, shadePaint)
        canvas.drawRect(selection.right, selection.top, imageBounds.right, selection.bottom, shadePaint)
        canvas.drawRect(selection, borderPaint)
        val cx = selection.centerX()
        val cy = selection.centerY()
        listOf(
            selection.left to selection.top,
            cx to selection.top,
            selection.right to selection.top,
            selection.right to cy,
            selection.right to selection.bottom,
            cx to selection.bottom,
            selection.left to selection.bottom,
            selection.left to cy
        ).forEach { (x, y) ->
            canvas.drawCircle(x, y, handleRadius, handlePaint)
            canvas.drawCircle(x, y, handleRadius * .45f, handleInnerPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount > 1) {
            dragMode = 0
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                previousX = event.x
                previousY = event.y
                dragMode = if (zoomScale > 1.01f && !selection.contains(event.x, event.y)) {
                    PAN_IMAGE
                } else {
                    findHandle(event.x, event.y) ?: 0
                }
                return dragMode != 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == 0) return false
                val dx = event.x - previousX
                val dy = event.y - previousY
                when {
                    dragMode == MOVE -> moveSelection(dx, dy)
                    dragMode == PAN_IMAGE -> panImage(dx, dy)
                    else -> resizeSelection(dx, dy)
                }
                previousX = event.x
                previousY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = 0
                return true
            }
        }
        return true
    }

    fun zoom(factor: Float, focusX: Float = width / 2f, focusY: Float = height / 2f) {
        if (fittedImageBounds.width() <= 0f || fittedImageBounds.height() <= 0f) return
        val newScale = (zoomScale * factor).coerceIn(1f, 5f)
        val appliedFactor = newScale / zoomScale
        if (appliedFactor == 1f) return
        fun scaleRect(rect: RectF) {
            rect.set(
                focusX + (rect.left - focusX) * appliedFactor,
                focusY + (rect.top - focusY) * appliedFactor,
                focusX + (rect.right - focusX) * appliedFactor,
                focusY + (rect.bottom - focusY) * appliedFactor
            )
        }
        scaleRect(imageBounds)
        scaleRect(selection)
        zoomScale = newScale
        panImage(0f, 0f)
        invalidate()
    }

    fun resetView() {
        if (fittedImageBounds.width() <= 0f || fittedImageBounds.height() <= 0f) return
        imageBounds.set(fittedImageBounds)
        val horizontalInset = imageBounds.width() * .01f
        val verticalInset = imageBounds.height() * .01f
        selection.set(
            imageBounds.left + horizontalInset,
            imageBounds.top + verticalInset,
            imageBounds.right - horizontalInset,
            imageBounds.bottom - verticalInset
        )
        zoomScale = 1f
        invalidate()
    }

    fun croppedBitmap(): Bitmap {
        val scaleX = bitmap.width / imageBounds.width()
        val scaleY = bitmap.height / imageBounds.height()
        val left = ((selection.left - imageBounds.left) * scaleX).toInt().coerceIn(0, bitmap.width - 1)
        val top = ((selection.top - imageBounds.top) * scaleY).toInt().coerceIn(0, bitmap.height - 1)
        val right = ((selection.right - imageBounds.left) * scaleX).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = ((selection.bottom - imageBounds.top) * scaleY).toInt().coerceIn(top + 1, bitmap.height)
        val cropped = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        return if (cropped === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else cropped
    }

    private fun findHandle(x: Float, y: Float): Int? {
        val horizontal = when {
            kotlin.math.abs(x - selection.left) <= handleTouchRadius -> LEFT
            kotlin.math.abs(x - selection.right) <= handleTouchRadius -> RIGHT
            else -> 0
        }
        val vertical = when {
            kotlin.math.abs(y - selection.top) <= handleTouchRadius -> TOP
            kotlin.math.abs(y - selection.bottom) <= handleTouchRadius -> BOTTOM
            else -> 0
        }
        val nearCorner = horizontal != 0 && vertical != 0 &&
            kotlin.math.hypot(
                (x - if (horizontal == LEFT) selection.left else selection.right).toDouble(),
                (y - if (vertical == TOP) selection.top else selection.bottom).toDouble()
            ) <= (handleTouchRadius * 1.5f).toDouble()
        if (nearCorner) return horizontal or vertical
        if (horizontal != 0 && y in selection.top..selection.bottom) return horizontal
        if (vertical != 0 && x in selection.left..selection.right) return vertical
        if (selection.contains(x, y)) return MOVE
        return null
    }

    private fun moveSelection(dx: Float, dy: Float) {
        val boundedX = dx.coerceIn(imageBounds.left - selection.left, imageBounds.right - selection.right)
        val boundedY = dy.coerceIn(imageBounds.top - selection.top, imageBounds.bottom - selection.bottom)
        selection.offset(boundedX, boundedY)
    }

    private fun panImage(dx: Float, dy: Float) {
        val boundedX = when {
            imageBounds.width() <= width -> (width - imageBounds.width()) / 2f - imageBounds.left
            imageBounds.left + dx > 0f -> -imageBounds.left
            imageBounds.right + dx < width -> width - imageBounds.right
            else -> dx
        }
        val boundedY = when {
            imageBounds.height() <= height -> (height - imageBounds.height()) / 2f - imageBounds.top
            imageBounds.top + dy > 0f -> -imageBounds.top
            imageBounds.bottom + dy < height -> height - imageBounds.bottom
            else -> dy
        }
        imageBounds.offset(boundedX, boundedY)
        selection.offset(boundedX, boundedY)
        invalidate()
    }

    private fun resizeSelection(dx: Float, dy: Float) {
        if (dragMode and LEFT != 0) selection.left = (selection.left + dx).coerceIn(imageBounds.left, selection.right - minimumSize)
        if (dragMode and RIGHT != 0) selection.right = (selection.right + dx).coerceIn(selection.left + minimumSize, imageBounds.right)
        if (dragMode and TOP != 0) selection.top = (selection.top + dy).coerceIn(imageBounds.top, selection.bottom - minimumSize)
        if (dragMode and BOTTOM != 0) selection.bottom = (selection.bottom + dy).coerceIn(selection.top + minimumSize, imageBounds.bottom)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val MOVE = 16
        private const val LEFT = 1
        private const val TOP = 2
        private const val RIGHT = 4
        private const val BOTTOM = 8
        private const val PAN_IMAGE = 32
    }
}
