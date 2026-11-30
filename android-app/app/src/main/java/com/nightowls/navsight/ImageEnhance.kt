package com.nightowls.navsight

import android.graphics.Bitmap

/**
 * Makes faded, shadowed or pencil/pen handwriting easier for Tesseract:
 * stretch the contrast, then turn every pixel black or white by comparing it with its neighbourhood.
 */
object ImageEnhance {
    fun forOcr(source: Bitmap, maxSide: Int = 2000): Bitmap {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(source.width, source.height))
        val src = if (scale < 1f)
            Bitmap.createScaledBitmap(source, (source.width * scale).toInt(), (source.height * scale).toInt(), true)
        else source
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        if (src !== source) src.recycle()

        // 1. grey + contrast stretch between the 2nd and 98th percentile
        val gray = IntArray(w * h)
        val hist = IntArray(256)
        for (i in px.indices) {
            val c = px[i]
            val y = (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
            gray[i] = y
            hist[y]++
        }
        fun percentile(p: Double): Int {
            var seen = 0
            for (v in 0..255) { seen += hist[v]; if (seen >= gray.size * p) return v }
            return 255
        }
        val lo = percentile(0.02)
        val hi = maxOf(lo + 1, percentile(0.98))
        for (i in gray.indices) gray[i] = ((gray[i] - lo) * 255 / (hi - lo)).coerceIn(0, 255)

        // 2. local threshold (Bradley): ink is a pixel clearly darker than the average around it
        val iw = w + 1
        val integral = IntArray(iw * (h + 1))
        for (y in 0 until h) {
            var row = 0
            for (x in 0 until w) {
                row += gray[y * w + x]
                integral[(y + 1) * iw + (x + 1)] = integral[y * iw + (x + 1)] + row
            }
        }
        val half = maxOf(8, w / 24)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y0 = maxOf(0, y - half)
            val y1 = minOf(h - 1, y + half)
            for (x in 0 until w) {
                val x0 = maxOf(0, x - half)
                val x1 = minOf(w - 1, x + half)
                val count = (x1 - x0 + 1) * (y1 - y0 + 1)
                val sum = integral[(y1 + 1) * iw + (x1 + 1)] - integral[y0 * iw + (x1 + 1)] -
                    integral[(y1 + 1) * iw + x0] + integral[y0 * iw + x0]
                val ink = gray[y * w + x] * count < sum * 0.9
                out[y * w + x] = if (ink) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return result
    }
}
