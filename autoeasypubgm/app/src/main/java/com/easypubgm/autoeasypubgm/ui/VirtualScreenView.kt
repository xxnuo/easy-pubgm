package com.easypubgm.autoeasypubgm.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.easypubgm.autoeasypubgm.service.PreviewHub

class VirtualScreenView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var touchEnabled: Boolean = true
    var virtualWidth: Int = 1920
    var virtualHeight: Int = 864
    var onTouchMapped: ((maskedAction: Int, actionIndex: Int, ids: IntArray, xs: FloatArray, ys: FloatArray) -> Unit)? = null

    private val dstRect = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var listener: (() -> Unit)? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val l = { postInvalidate() }
        listener = l
        PreviewHub.addListener(l)
        postInvalidate()
    }

    override fun onDetachedFromWindow() {
        listener?.let { PreviewHub.removeListener(it) }
        listener = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateDstRect(w, h)
    }

    private fun updateDstRect(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0 || virtualWidth <= 0 || virtualHeight <= 0) {
            dstRect.setEmpty()
            return
        }
        val vw = virtualWidth.toFloat()
        val vh = virtualHeight.toFloat()
        val scale = minOf(viewW / vw, viewH / vh)
        val drawW = vw * scale
        val drawH = vh * scale
        val left = (viewW - drawW) * 0.5f
        val top = (viewH - drawH) * 0.5f
        dstRect.set(left, top, left + drawW, top + drawH)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        synchronized(PreviewHub.drawLock) {
            val bmp = PreviewHub.activeBitmap
            if (bmp != null && !bmp.isRecycled) {
                updateDstRect(width, height)
                canvas.drawBitmap(bmp, null, dstRect, paint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!touchEnabled) return false
        val cb = onTouchMapped ?: return false
        if (dstRect.isEmpty) {
            updateDstRect(width, height)
        }
        if (dstRect.width() <= 1f || dstRect.height() <= 1f) return false

        val count = event.pointerCount.coerceAtMost(10)
        val ids = IntArray(count)
        val xs = FloatArray(count)
        val ys = FloatArray(count)

        val masked = event.actionMasked
        val actionIndex = event.actionIndex
        if (masked == MotionEvent.ACTION_DOWN) {
            val fx = event.getX(0)
            val fy = event.getY(0)
            if (!dstRect.contains(fx, fy)) {
                return false
            }
            parent?.requestDisallowInterceptTouchEvent(true)
        }

        for (i in 0 until count) {
            ids[i] = event.getPointerId(i)
            val nx = ((event.getX(i) - dstRect.left) / dstRect.width()).coerceIn(0f, 1f)
            val ny = ((event.getY(i) - dstRect.top) / dstRect.height()).coerceIn(0f, 1f)
            xs[i] = (nx * (virtualWidth - 1)).coerceIn(0f, (virtualWidth - 1).toFloat())
            ys[i] = (ny * (virtualHeight - 1)).coerceIn(0f, (virtualHeight - 1).toFloat())
        }

        cb(masked, actionIndex, ids, xs, ys)
        if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}
