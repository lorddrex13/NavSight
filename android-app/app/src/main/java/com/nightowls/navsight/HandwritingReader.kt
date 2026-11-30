package com.nightowls.navsight

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

enum class ReadFlag { OK, NO_TEXT, UNKNOWN_LANGUAGE, UNREADABLE }

/** text + confidence 0..100 */
data class ExtraRead(val text: String, val confidence: Int, val flag: ReadFlag = ReadFlag.OK)

/**
 * Second and third opinions for pages Tesseract cannot read (mostly handwriting).
 * Every function blocks, so call them from a background thread.
 */
class HandwritingReader(@Suppress("unused") private val context: Context) {
    private val tag = "NavSightHand"
    private val latin by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    val cloudEnabled: Boolean get() = Secrets.GEMINI_API_KEY.isNotBlank()

    /** Google ML Kit, on the phone, no internet. Reads English printing and much English handwriting. */
    fun latinOffline(bitmap: Bitmap): ExtraRead? = try {
        val result = Tasks.await(latin.process(InputImage.fromBitmap(bitmap, 0)), 20, TimeUnit.SECONDS)
        var weighted = 0.0
        var chars = 0
        for (block in result.textBlocks) for (line in block.lines) {
            weighted += line.confidence * line.text.length
            chars += line.text.length
        }
        val text = result.textBlocks.joinToString("\n\n") { b -> b.lines.joinToString("\n") { it.text } }
        val conf = if (chars == 0) 0 else (weighted / chars * 100).toInt()
        Log.d(tag, "MLKit chars=$chars confidence=$conf")
        ExtraRead(text, conf)
    } catch (e: Throwable) {
        Log.e(tag, "ML Kit failed", e)
        null
    }

    /** Gemini over the internet. Reads Bangla and English, printed and handwritten. */
    fun cloud(bitmap: Bitmap): ExtraRead? {
        if (!cloudEnabled) return null
        return try {
            val side = 1600f / maxOf(bitmap.width, bitmap.height)
            val small = if (side < 1f)
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * side).toInt(), (bitmap.height * side).toInt(), true)
            else bitmap
            val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
            if (small !== bitmap) small.recycle()
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

            val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                .put(JSONObject().put("text", PROMPT))
                .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", b64)))
            ))).put("generationConfig", JSONObject().put("temperature", 0))

            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${Secrets.GEMINI_MODEL}:generateContent")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 30000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", Secrets.GEMINI_API_KEY)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val reply = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                Log.e(tag, "Cloud read failed: HTTP $code ${reply.take(300)}")
                return null
            }
            val parts = JSONObject(reply).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val text = StringBuilder()
            for (i in 0 until parts.length()) text.append(parts.getJSONObject(i).optString("text"))
            val answer = text.toString().trim()
            Log.d(tag, "Cloud answered ${answer.length} characters")
            when (answer) {
                "NO_TEXT" -> ExtraRead("", 0, ReadFlag.NO_TEXT)
                "UNKNOWN_LANGUAGE" -> ExtraRead("", 0, ReadFlag.UNKNOWN_LANGUAGE)
                "UNREADABLE", "" -> ExtraRead("", 0, ReadFlag.UNREADABLE)
                else -> ExtraRead(answer, 90)
            }
        } catch (e: Throwable) {          // no internet, timeout, bad key...
            Log.w(tag, "Cloud read not available: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    fun close() {
        try { latin.close() } catch (_: Throwable) {}
    }

    private companion object {
        const val PROMPT =
            "Transcribe all the text in this image exactly as written. It may be handwritten or printed, " +
            "in Bangla (Bengali) and/or English. Keep the line breaks, put each heading on its own line, " +
            "and put an empty line between paragraphs. Do not translate, explain or add anything. " +
            "If there is no text at all, reply exactly: NO_TEXT. " +
            "If the text is in a language other than Bangla or English, reply exactly: UNKNOWN_LANGUAGE. " +
            "If the image is too blurry, faded or messy to read, reply exactly: UNREADABLE."
    }
}
