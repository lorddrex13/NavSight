package com.nightowls.navsight
// day 2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class Detection(val label: String, val score: Float, val box: RectF) // box = 0..1 of the upright frame

class Detector(context: Context, modelFile: String = "navsight.tflite", labelsFile: String = "labels.txt") {
    private val interpreter: Interpreter
    val labels: List<String> = context.assets.open(labelsFile).bufferedReader()
        .readLines().map { it.trim() }.filter { it.isNotEmpty() }
    private val size: Int
    private val nchw: Boolean
    private val d1: Int
    private val d2: Int
    private val channelsFirst: Boolean
    private val input: ByteBuffer
    private val raw: Array<Array<FloatArray>>
    private val pixels: IntArray
    private val canvasBmp: Bitmap
    private val canvas: Canvas
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    init {
        val fd = context.assets.openFd(modelFile)
        val model = FileInputStream(fd.fileDescriptor).channel
            .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(4))

        val inShape = interpreter.getInputTensor(0).shape()   // [1,3,S,S] or [1,S,S,3]
        nchw = inShape[1] == 3
        size = if (nchw) inShape[2] else inShape[1]
        val out = interpreter.getOutputTensor(0).shape()      // expected [1, 12, 8400]
        d1 = out[1]; d2 = out[2]
        channelsFirst = d1 < d2
        Log.d("NavSight", "input=${inShape.toList()} type=${interpreter.getInputTensor(0).dataType()} " +
                "output=${out.toList()} labels=${labels.size}")

        input = ByteBuffer.allocateDirect(4 * size * size * 3).order(ByteOrder.nativeOrder())
        raw = Array(1) { Array(d1) { FloatArray(d2) } }
        pixels = IntArray(size * size)
        canvasBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        canvas = Canvas(canvasBmp)
    }

    fun detect(frame: Bitmap, minConf: Float = 0.25f, iou: Float = 0.5f): List<Detection> {
        val w = frame.width; val h = frame.height
        val scale = minOf(size.toFloat() / w, size.toFloat() / h)
        val nw = w * scale; val nh = h * scale
        val padX = (size - nw) / 2f; val padY = (size - nh) / 2f

        // letterbox: keep the aspect ratio, pad with gray (like YOLO training)
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(frame, null, RectF(padX, padY, padX + nw, padY + nh), paint)
        canvasBmp.getPixels(pixels, 0, size, 0, 0, size, size)

        input.rewind()
        if (nchw) {   // planar: all red, then all green, then all blue
            for (p in pixels) input.putFloat(((p shr 16) and 0xFF) / 255f)
            for (p in pixels) input.putFloat(((p shr 8) and 0xFF) / 255f)
            for (p in pixels) input.putFloat((p and 0xFF) / 255f)
        } else {      // interleaved: R,G,B per pixel
            for (p in pixels) {
                input.putFloat(((p shr 16) and 0xFF) / 255f)
                input.putFloat(((p shr 8) and 0xFF) / 255f)
                input.putFloat((p and 0xFF) / 255f)
            }
        }
        interpreter.run(input, raw)

        val nBoxes = if (channelsFirst) d2 else d1
        val nVals = if (channelsFirst) d1 else d2
        if (nVals - 4 != labels.size) Log.w("NavSight", "Model has ${nVals - 4} classes, labels.txt has ${labels.size}")
        fun v(i: Int, k: Int) = if (channelsFirst) raw[0][k][i] else raw[0][i][k]

        val cand = ArrayList<FloatArray>()                     // cx, cy, bw, bh, score, class
        for (i in 0 until nBoxes) {
            var best = 0f; var cls = -1
            for (c in 0 until nVals - 4) { val s = v(i, 4 + c); if (s > best) { best = s; cls = c } }
            if (best >= minConf) cand.add(floatArrayOf(v(i, 0), v(i, 1), v(i, 2), v(i, 3), best, cls.toFloat()))
        }
        // some exports give 0..1 coordinates, others give pixels; detect which
        val k = if (cand.any { it[0] > 2f || it[1] > 2f || it[2] > 2f || it[3] > 2f }) 1f else size.toFloat()

        val dets = cand.map { c ->
            val cx = c[0] * k; val cy = c[1] * k; val bw = c[2] * k; val bh = c[3] * k
            fun fx(x: Float) = ((x - padX) / scale / w).coerceIn(0f, 1f)
            fun fy(y: Float) = ((y - padY) / scale / h).coerceIn(0f, 1f)
            Detection(labels.getOrElse(c[5].toInt()) { "?" }, c[4],
                RectF(fx(cx - bw / 2), fy(cy - bh / 2), fx(cx + bw / 2), fy(cy + bh / 2)))
        }
        return nms(dets, iou)
    }

    private fun nms(dets: List<Detection>, thr: Float): List<Detection> {
        val keep = ArrayList<Detection>()
        for (d in dets.sortedByDescending { it.score })
            if (keep.none { it.label == d.label && iou(it.box, d.box) > thr }) keep.add(d)
        return keep
    }

    private fun iou(a: RectF, b: RectF): Float {
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0 || ih <= 0) return 0f
        val inter = iw * ih
        return inter / (a.width() * a.height() + b.width() * b.height() - inter)
    }

    fun close() = interpreter.close()
}