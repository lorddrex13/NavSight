package com.nightowls.navsight

import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log

data class PageRead(
    val text: String,
    val confidence: Int,
    val minConfidence: Int,
    val flag: ReadFlag,
    val stats: ImageStats,
    val source: String
) {
    companion object {
        fun failed() = PageRead("", 0, TextRules.MIN_CONFIDENCE, ReadFlag.UNREADABLE, ImageStats.EMPTY, "none")
    }
}

/*
 * Reads one photo, trying harder each time it fails:
 *  1. Tesseract on the photo                      (printed Bangla and English)
 *  1b. Tesseract with the page turned 90, 270 and 180 degrees (sideways or upside-down pages)
 *  2. Tesseract on a cleaned-up copy              (faded, shadowed, pen handwriting)
 *  3. Google ML Kit on the phone                  (English handwriting, offline)
 *  4. Gemini over the internet, if a key is set   (Bangla and English handwriting)
 * Runs on a background thread.
 */
class PageReader(private val ocr: OcrEngine, private val extra: HandwritingReader) {
    private val tag = "NavSightRead"

    private fun usable(r: PageRead): Boolean {
        val kind = TextRules.pageKind(r.text, r.confidence, r.minConfidence)
        return kind == PageKind.BANGLA || kind == PageKind.LATIN
    }

    private fun turned(src: Bitmap, degrees: Int): Bitmap =
        Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

    fun read(photo: Bitmap, onTryingHarder: () -> Unit): PageRead {
        val page = OcrEngine.limitSize(photo, 2500)
        val stats = ImageQuality.analyse(page)
        val problem = ImageQuality.problem(stats)
        Log.d(tag, "Quality $problem $stats")

        var best = PageRead("", 0, TextRules.MIN_CONFIDENCE, ReadFlag.OK, stats, "tesseract")
        ocr.recognize(page)?.let {
            best = best.copy(text = it.text, confidence = it.confidence)
            Log.d(tag, "Tesseract ${it.ms} ms, confidence ${it.confidence}")
        }
        if (usable(best)) return best
        // Too dark, glare or an empty page: more attempts would only waste the person's time
        if (problem == ImageProblem.TOO_DARK || problem == ImageProblem.GLARE || problem == ImageProblem.NO_TEXT) return best
        if (!TRY_HARDER) return best

        onTryingHarder()

        // 1b. The page may be sideways or upside down (phone or paper turned). Sideways text gives
        //     strange letters, which used to end as "Unknown language". Try the other directions.
        if (TRY_ROTATIONS) {
            val probe = OcrEngine.limitSize(page, ROTATE_MAX_SIDE)
            for (degrees in intArrayOf(90, 270, 180)) {
                val turnedPage = turned(probe, degrees)
                val r = ocr.recognize(turnedPage)
                turnedPage.recycle()
                if (r == null) continue
                Log.d(tag, "Tesseract turned $degrees degrees: ${r.ms} ms, confidence ${r.confidence}")
                val candidate = best.copy(text = r.text, confidence = r.confidence, minConfidence = ROTATED_MIN_CONFIDENCE, source = "tesseract-turned-$degrees")
                if (usable(candidate)) return candidate
            }
        }

        // 2. cleaned-up copy
        val clean = ImageEnhance.forOcr(page)
        ocr.recognize(clean)?.let {
            Log.d(tag, "Tesseract (cleaned) ${it.ms} ms, confidence ${it.confidence}")
            val candidate = best.copy(text = it.text, confidence = it.confidence, minConfidence = CLEAN_MIN_CONFIDENCE, source = "tesseract-clean")
            if (usable(candidate)) { best = candidate; return@let }
            if (!usable(best) && candidate.confidence > best.confidence) best = candidate
        }
        clean.recycle()
        if (usable(best) && best.source == "tesseract-clean") return best

        // 3. ML Kit, offline
        extra.latinOffline(page)?.let {
            val candidate = best.copy(text = it.text, confidence = it.confidence, minConfidence = HAND_MIN_CONFIDENCE, source = "mlkit")
            if (usable(candidate)) return candidate
        }

        /* 4. Gemini, online (only when a key was entered in Secrets.kt)
        extra.cloud(page)?.let {
            if (it.flag != ReadFlag.OK) return best.copy(flag = it.flag)
            val candidate = best.copy(text = it.text, confidence = it.confidence, minConfidence = 0, source = "cloud")
            if (usable(candidate)) return candidate
        }*/
        return best
    }

    private companion object {
        // Set to false to go back to the first behaviour (one normal Tesseract pass, nothing else)
        const val TRY_HARDER = true
        // Set to false to skip the sideways / upside-down attempts (each one costs a few seconds)
        const val TRY_ROTATIONS = true
        const val ROTATE_MAX_SIDE = 2000
        const val ROTATED_MIN_CONFIDENCE = 65
        // The extra passes must be MORE sure than a normal pass, so that doubtful text is not read aloud
        const val CLEAN_MIN_CONFIDENCE = 65
        const val HAND_MIN_CONFIDENCE = 60
    }
}