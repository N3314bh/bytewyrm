package app.libraryproxyreader.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setPadding
import app.libraryproxyreader.reader.ReaderBlock

/**
 * Fullscreen native image lightbox for the RecyclerView reader.
 * Supports pinch-to-zoom, double-tap zoom, panning, and tap-to-dismiss without
 * allocating a WebView.
 */
object ImageViewerDialog {

    fun show(context: Context, block: ReaderBlock.ImageBlock) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.argb(242, 12, 12, 14))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dialog.dismiss() }
        }

        val imageView = ZoomableImageView(context) { dialog.dismiss() }.apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            contentDescription = block.alt
        }
        ReaderImageLoader.load(imageView, block.imageUrl, block.chapterUrl, fullSize = true)
        root.addView(imageView)

        val closeBtn = ImageButton(context).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            background = context.getDrawable(android.R.drawable.btn_default_small)?.mutate()?.apply {
                alpha = 0
            }
            contentDescription = "Close expanded image"
            setPadding(dp(context, 12))
            layoutParams = FrameLayout.LayoutParams(
                dp(context, 52),
                dp(context, 52),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(context, 16)
                marginEnd = dp(context, 12)
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(closeBtn)

        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val captionText = stripHtml(block.captionHtml).ifBlank { block.alt.trim() }
        if (captionText.isNotBlank()) {
            bottomBar.addView(TextView(context).apply {
                text = captionText
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 4
                setPadding(0, 0, 0, dp(context, 4))
            })
        }

        bottomBar.addView(TextView(context).apply {
            text = "Pinch or double-tap to zoom • Tap outside to close"
            setTextColor(Color.argb(190, 255, 255, 255))
            textSize = 11.5f
            gravity = Gravity.CENTER
        })
        root.addView(bottomBar)

        dialog.setContentView(root)
        dialog.show()
    }

    private fun stripHtml(html: String): String {
        if (html.isBlank()) return ""
        return android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_COMPACT)
            .toString()
            .trim()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    @SuppressLint("AppCompatCustomView")
    private class ZoomableImageView(
        context: Context,
        private val onTapOutside: () -> Unit
    ) : ImageView(context) {

        private val drawMatrix = Matrix()
        private val matrixValues = FloatArray(9)
        private val minScale = 1f
        private val maxScale = 4f
        private var currentScale = 1f
        private var fitScale = 1f
        private var lastX = 0f
        private var lastY = 0f
        private var isDragging = false
        /** Kept here because setImageBitmap clears the old drawable before setting the new one. */
        private var shownWidth = 0

        private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val targetScale = (currentScale * factor).coerceIn(minScale, maxScale)
                val appliedFactor = targetScale / currentScale
                currentScale = targetScale
                drawMatrix.postScale(appliedFactor, appliedFactor, detector.focusX, detector.focusY)
                clampAndApply()
                return true
            }
        })

        private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val d = drawable
                if (d == null) {
                    onTapOutside()
                    return true
                }
                val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
                drawMatrix.mapRect(rect)
                if (!rect.contains(e.x, e.y)) {
                    onTapOutside()
                    return true
                }
                return false
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target = if (currentScale > 1.2f) minScale else 2.5f
                val appliedFactor = target / currentScale
                currentScale = target
                drawMatrix.postScale(appliedFactor, appliedFactor, e.x, e.y)
                if (target == minScale) {
                    resetToFit()
                } else {
                    clampAndApply()
                }
                return true
            }
        })

        init {
            scaleType = ScaleType.MATRIX
        }

        override fun setImageDrawable(drawable: Drawable?) {
            super.setImageDrawable(drawable)
            // A sharper copy arriving while zoomed must not move what the user is looking at.
            // (currentScale is still 0 if the superclass constructor calls this.)
            val previousWidth = shownWidth
            val width = drawable?.intrinsicWidth ?: 0
            if (width > 0) shownWidth = width
            if (currentScale > 1.01f && previousWidth > 0 && width > 0) {
                val ratio = previousWidth.toFloat() / width
                fitScale *= ratio
                drawMatrix.preScale(ratio, ratio)
                imageMatrix = drawMatrix
                return
            }
            post { resetToFit() }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                resetToFit()
            }
        }

        private fun resetToFit() {
            val d = drawable ?: return
            val dw = d.intrinsicWidth.toFloat()
            val dh = d.intrinsicHeight.toFloat()
            val vw = width.toFloat()
            val vh = height.toFloat()
            if (dw <= 0f || dh <= 0f || vw <= 0f || vh <= 0f) return

            fitScale = minOf(vw / dw, vh / dh)
            currentScale = 1f
            drawMatrix.reset()
            drawMatrix.postScale(fitScale, fitScale)
            val tx = (vw - dw * fitScale) / 2f
            val ty = (vh - dh * fitScale) / 2f
            drawMatrix.postTranslate(tx, ty)
            imageMatrix = drawMatrix
        }

        private fun clampAndApply() {
            val d = drawable ?: return
            val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            drawMatrix.mapRect(rect)

            val vw = width.toFloat()
            val vh = height.toFloat()
            val dx = when {
                rect.width() <= vw -> (vw - rect.width()) / 2f - rect.left
                rect.left > 0f -> -rect.left
                rect.right < vw -> vw - rect.right
                else -> 0f
            }
            val dy = when {
                rect.height() <= vh -> (vh - rect.height()) / 2f - rect.top
                rect.top > 0f -> -rect.top
                rect.bottom < vh -> vh - rect.bottom
                else -> 0f
            }
            drawMatrix.postTranslate(dx, dy)
            drawMatrix.getValues(matrixValues)
            imageMatrix = drawMatrix
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    isDragging = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDragging && !scaleDetector.isInProgress && currentScale > 1.02f) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        drawMatrix.postTranslate(dx, dy)
                        clampAndApply()
                        lastX = event.x
                        lastY = event.y
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                }
            }
            return true
        }
    }
}
