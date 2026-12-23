package com.nightowls.navsight

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

// What one OCR run gives back
data class OcrResult(
    val text: String,        // the recognised text
    val confidence: Int,     // how sure Tesseract is, 0 to 100
    val ms: Long             // how long it took
)

/*
 * Offline text recognition with Tesseract (through the Tesseract4Android library).
 *
 *   val ocr = OcrEngine(applicationContext)
 *   ocr.start("ben")                                   // "ben" = Bangla, "eng" = English, "ben+eng" = both
 *   val result = ocr.recognize(OcrEngine.limitSize(photo))
 *   ocr.release()                                      // when you are finished
 *
 * The language files must be in app/src/main/assets/tesseract/<quality>/ , for example
 * assets/tesseract/fast/ben.traineddata
 *
 * Always call start() and recognize() from a background thread, never from the main thread.
 */
class OcrEngine(private val context: Context) {

    private val tag = "NavSight"
    @Volatile private var tess: TessBaseAPI? = null
    private var currentLangs = ""
    private var currentQuality = ""

    // Tesseract can only read its language files from normal storage, not from inside the APK.
    // So on first use we copy them to the app's private folder (about a second, only once).
    private fun prepareFiles(quality: String, langs: List<String>): File {
        val root = File(context.filesDir, "tesseract/$quality")
        val tessdata = File(root, "tessdata")                 // Tesseract insists on this folder name
        tessdata.mkdirs()
        for (lang in langs) {
            val target = File(tessdata, "$lang.traineddata")
            if (target.exists() && target.length() > 0) continue
            // Copy to a temporary name first, so a half-copied file is never used
            val temp = File(tessdata, "$lang.traineddata.tmp")
            context.assets.open("tesseract/$quality/$lang.traineddata").use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!temp.renameTo(target)) error("Could not save $lang.traineddata")
        }
        return root
    }

    // Starts Tesseract for the given language(s). Returns false if it could not start.
    @Synchronized
    fun start(langs: String, quality: String = "fast"): Boolean {
        if (tess != null && langs == currentLangs && quality == currentQuality) return true
        release()
        return try {
            val root = prepareFiles(quality, langs.split("+"))
            val api = TessBaseAPI()
            if (api.init(root.absolutePath, langs)) {
                tess = api
                currentLangs = langs
                currentQuality = quality
                Log.d(tag, "Tesseract ready: $langs ($quality)")
                true
            } else {
                api.recycle()
                Log.e(tag, "Tesseract init failed for $langs ($quality). Is the .traineddata file in assets/tesseract/$quality/ ?")
                false
            }
        } catch (e: Throwable) {
            Log.e(tag, "Tesseract could not start", e)
            false
        }
    }

    // Reads the text in a photo. pageMode: PSM_AUTO (3) lets Tesseract find the layout,
    // PSM_SINGLE_BLOCK (6) assumes one block of text. Try both and keep the better one.
    @Synchronized
    fun recognize(bitmap: Bitmap, pageMode: Int = TessBaseAPI.PageSegMode.PSM_AUTO): OcrResult? {
        val api = tess ?: return null
        val t0 = SystemClock.elapsedRealtime()
        api.setPageSegMode(pageMode)
        api.setImage(bitmap)
        val text = api.getUTF8Text() ?: ""
        val confidence = api.meanConfidence()
        api.clear()                                           // frees the image memory
        return OcrResult(text.trim(), confidence, SystemClock.elapsedRealtime() - t0)
    }

    // Stops a recognition that is running (call it from another thread)
    fun cancel() {
        tess?.stop()
    }

    // Frees the memory. Call it when the reading mode is closed.
    @Synchronized
    fun release() {
        tess?.recycle()
        tess = null
        currentLangs = ""
        currentQuality = ""
    }

    companion object {
        // Shrinks a very large photo (keeps the proportions). A 12 MP photo is slow and does not give
        // better text. Try different maxSide values (for example 2000, 3000 and no limit) in your tests.
        fun limitSize(bitmap: Bitmap, maxSide: Int = 3000): Bitmap {
            val longest = maxOf(bitmap.width, bitmap.height)
            if (longest <= maxSide) return bitmap
            val scale = maxSide.toFloat() / longest
            return Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true
            )
        }
    }
}