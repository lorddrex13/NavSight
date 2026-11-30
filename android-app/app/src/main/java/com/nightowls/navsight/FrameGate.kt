package com.nightowls.navsight

import kotlin.math.abs

enum class FrameProblem { NONE, TOO_DARK, MOVING, BLURRY }

data class FrameStats(val brightness: Double, val motion: Double, val sharpness: Double, val edge: Double = 0.0)

/** Judges small grey versions of the camera frames. Pixels are 0..255, row by row. */
class FrameGate(
    // Starting values only. Tune them on your phone with the "Frame" lines in Logcat.
    private val minBrightness: Double = 60.0,
    private val maxMotion: Double = 8.0,
    private val minSharpness: Double = 60.0,
    // Handwriting and short notes have few edges, so the variance above is low even when they are sharp.
    // Their strongest edges are still strong, so this second test rescues them.
    private val minEdge: Double = 120.0
) {
    private var previous: IntArray? = null
    var lastStats = FrameStats(0.0, 0.0, 0.0)
        private set

    fun reset() { previous = null }

    fun check(gray: IntArray, width: Int, height: Int): FrameProblem {
        val brightness = gray.average()
        val before = previous
        // The first frame has nothing to compare with, so treat it as moving
        val motion = if (before == null || before.size != gray.size) 255.0 else difference(before, gray)
        previous = gray
        val sharpness = laplacianVariance(gray, width, height)
        val edge = edgeStrength(gray, width, height)
        lastStats = FrameStats(brightness, motion, sharpness, edge)
        return when {
            brightness < minBrightness -> FrameProblem.TOO_DARK
            motion > maxMotion -> FrameProblem.MOVING
            sharpness < minSharpness && edge < minEdge -> FrameProblem.BLURRY
            else -> FrameProblem.NONE
        }
    }

    companion object {
        // Average change per pixel between two frames of the same size
        fun difference(a: IntArray, b: IntArray): Double {
            var sum = 0L
            for (i in a.indices) sum += abs(a[i] - b[i])
            return sum.toDouble() / a.size
        }

        // The strongest 1% of edges (99th percentile of the Laplacian size). Sparse handwriting still has some.
        fun edgeStrength(g: IntArray, w: Int, h: Int): Double {
            val hist = IntArray(1024)
            var n = 0
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val v = abs(g[i - 1] + g[i + 1] + g[i - w] + g[i + w] - 4 * g[i])
                hist[minOf(v, 1023)]++
                n++
            }
            if (n == 0) return 0.0
            val target = n * 0.01
            var seen = 0
            for (b in 1023 downTo 0) {
                seen += hist[b]
                if (seen >= target) return b.toDouble()
            }
            return 0.0
        }

        // Variance of the Laplacian: low means few sharp edges (blurry, or a blank surface)
        fun laplacianVariance(g: IntArray, w: Int, h: Int): Double {
            var sum = 0.0
            var squares = 0.0
            var n = 0
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val v = (g[i - 1] + g[i + 1] + g[i - w] + g[i + w] - 4 * g[i]).toDouble()
                sum += v
                squares += v * v
                n++
            }
            if (n == 0) return 0.0
            val mean = sum / n
            return squares / n - mean * mean
        }
    }
}
