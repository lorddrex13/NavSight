package com.nightowls.navsight
// day2
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

class OverlayView(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {
    private var dets: List<Detection> = emptyList()
    private var fw = 1; private var fh = 1; private var ms = 0L
    private val boxPaint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.GREEN }
    private val textPaint = Paint().apply { textSize = 42f; color = Color.YELLOW }

    fun setDetections(d: List<Detection>, frameW: Int, frameH: Int, inferMs: Long) {
        dets = d; fw = frameW; fh = frameH; ms = inferMs; invalidate()
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width.toFloat() / fw, height.toFloat() / fh)   // matches a FIT_CENTER preview
        val dw = fw * s; val dh = fh * s
        val ox = (width - dw) / 2f; val oy = (height - dh) / 2f
        for (d in dets) {
            val r = RectF(ox + d.box.left * dw, oy + d.box.top * dh, ox + d.box.right * dw, oy + d.box.bottom * dh)
            c.drawRect(r, boxPaint)
            c.drawText("${d.label} ${(d.score * 100).toInt()}%", r.left, r.top - 8f, textPaint)
        }
        c.drawText("$ms ms", 20f, 60f, textPaint)
    }
}