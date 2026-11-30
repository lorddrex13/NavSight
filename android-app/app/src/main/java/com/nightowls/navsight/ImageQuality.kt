package com.nightowls.navsight

import android.graphics.Bitmap

enum class ImageProblem { NONE, TOO_DARK, GLARE, NO_TEXT, FADED, BLURRY }

data class ImageStats(
    val brightness: Double,   // average, 0..255
    val contrast: Double,     // dark-to-light spread (95th minus 5th percentile)
    val sharpness: Double,    // variance of the Laplacian
    val edge: Double,         // strongest edges
    val glare: Double         // share of pixels that are almost pure white, 0..1
) {
    companion object { val EMPTY = ImageStats(128.0, 100.0, 100.0, 200.0, 0.0) }
}

/** Looks at the full photo to explain WHY a page could not be read (dark, blurry, faded...). */
object ImageQuality {
    // Starting values. Tune them with the "Quality" lines in Logcat.
    private const val MIN_BRIGHTNESS = 60.0
    private const val MAX_GLARE = 0.5
    private const val BLANK_CONTRAST = 18.0
    private const val MIN_CONTRAST = 45.0
    private const val MIN_SHARPNESS = 60.0
    private const val MIN_EDGE = 120.0

    fun analyse(source: Bitmap): ImageStats {
        val w = 320
        val h = maxOf(1, source.height * w / maxOf(1, source.width))
        val small = Bitmap.createScaledBitmap(source, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== source) small.recycle()
        val gray = IntArray(w * h)
        val hist = IntArray(256)
        var sum = 0L
        var white = 0
        for (i in px.indices) {
            val c = px[i]
            val y = (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
            gray[i] = y
            hist[y]++
            sum += y
            if (y >= 250) white++
        }
        val n = gray.size
        fun percentile(p: Double): Int {
            var seen = 0
            for (v in 0..255) { seen += hist[v]; if (seen >= n * p) return v }
            return 255
        }
        return ImageStats(
            brightness = sum.toDouble() / n,
            contrast = (percentile(0.95) - percentile(0.05)).toDouble(),
            sharpness = FrameGate.laplacianVariance(gray, w, h),
            edge = FrameGate.edgeStrength(gray, w, h),
            glare = white.toDouble() / n
        )
    }

    fun problem(s: ImageStats): ImageProblem = when {
        s.brightness < MIN_BRIGHTNESS -> ImageProblem.TOO_DARK
        s.glare > MAX_GLARE -> ImageProblem.GLARE
        s.contrast < BLANK_CONTRAST -> ImageProblem.NO_TEXT
        s.contrast < MIN_CONTRAST -> ImageProblem.FADED
        s.sharpness < MIN_SHARPNESS && s.edge < MIN_EDGE -> ImageProblem.BLURRY
        else -> ImageProblem.NONE
    }
}
