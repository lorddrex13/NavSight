package com.nightowls.navsight

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

enum class ReadFlag { OK, NO_TEXT, UNKNOWN_LANGUAGE, UNREADABLE }

// text + confidence 0..100
data class ExtraRead(val text: String, val confidence: Int, val flag: ReadFlag = ReadFlag.OK)

/*
 * Second opinion for pages Tesseract cannot read (mostly English handwriting).
 * Everything runs on the phone. Nothing is sent anywhere.
 * latinOffline() blocks, so call it from a background thread.
 */
class HandwritingReader(@Suppress("unused") private val context: Context) {
    private val tag = "NavSightHand"
    private val latin by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    // Google ML Kit, on the phone. Reads English printing and much English handwriting.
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

    fun close() {
        try { latin.close() } catch (_: Throwable) {}
    }
}