package za.home.localcam

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button

/**
 * Digital zoom for the full-screen picture: pinch with two fingers, drag with one finger
 * to look around, double-tap to zoom in / back out, or use the − and + buttons.
 * The same zoom is applied to every video view (HD, quick preview, backup player).
 */
class ZoomHelper(
    context: Context,
    private val touchArea: View,
    private val targets: List<View>,
    private val levelButton: Button?,
    private val onTap: () -> Unit,
) {
    private var scale = 1f
    private var dx = 0f
    private var dy = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            setScale(scale * d.scaleFactor)
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { setScale(if (scale > 1.05f) 1f else 2f); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scale <= 1f) return false
            dx -= distanceX; dy -= distanceY
            apply()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        touchArea.setOnTouchListener { _, e ->
            scaleDetector.onTouchEvent(e)
            gestureDetector.onTouchEvent(e)
            true
        }
        apply()
    }

    fun zoomIn() = setScale(scale + 0.5f)
    fun zoomOut() = setScale(scale - 0.5f)

    private fun setScale(s: Float) {
        scale = s.coerceIn(1f, MAX)
        if (scale == 1f) { dx = 0f; dy = 0f }
        apply()
    }

    private fun apply() {
        // keep the picture covering the screen: limit how far it can be moved
        val w = touchArea.width.toFloat()
        val h = touchArea.height.toFloat()
        val maxX = (w * (scale - 1f)) / 2f
        val maxY = (h * (scale - 1f)) / 2f
        dx = dx.coerceIn(-maxX, maxX)
        dy = dy.coerceIn(-maxY, maxY)
        targets.forEach {
            it.scaleX = scale; it.scaleY = scale
            it.translationX = dx; it.translationY = dy
        }
        levelButton?.text = if (scale == 1f) "1×" else String.format("%.1f×", scale)
    }

    companion object { private const val MAX = 4f }
}
