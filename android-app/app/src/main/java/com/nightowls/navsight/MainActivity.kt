package com.nightowls.navsight

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var detector: Detector
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isBangla = false          // which language the alerts are spoken in

    // Lowest score needed before the app SPEAKS about a class (the screen shows everything >= 0.25).
    // Weak classes from training are strict or silent.
    private val minScore = mapOf(
        "stairs" to 0.35f, "door (open)" to 0.40f, "Door (close)" to 0.40f,
        "cabinet" to 0.45f, "chair" to 0.45f,
        "table" to 0.60f, "bed" to 0.60f,
        "floor_clutter" to 1.01f          // 1.01 = never speak (model too weak for now)
    )
    // Most urgent first
    private val priority = listOf("stairs", "Door (close)", "door (open)", "chair", "cabinet", "table", "bed")

    private val en = mapOf(
        "stairs" to "stairs", "door (open)" to "open door", "Door (close)" to "closed door",
        "chair" to "chair", "cabinet" to "cabinet", "table" to "table", "bed" to "bed"
    )
    private val bn = mapOf(
        "stairs" to "সিঁড়ি", "door (open)" to "খোলা দরজা", "Door (close)" to "বন্ধ দরজা",
        "chair" to "চেয়ার", "cabinet" to "আলমারি", "table" to "টেবিল", "bed" to "বিছানা"
    )
    private val lastSpoken = HashMap<String, Long>()

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER   // so the boxes line up
        overlay = findViewById(R.id.overlay)
        detector = Detector(this)

        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
        }
        findViewById<Button>(R.id.btnBangla).setOnClickListener {
            isBangla = true
            speak("সামনে দরজা আছে", Locale.forLanguageTag("bn-BD"))
        }
        findViewById<Button>(R.id.btnEnglish).setOnClickListener {
            isBangla = false
            speak("Door ahead", Locale.US)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun speak(text: String, locale: Locale) {
        val engine = tts
        if (engine == null || !ttsReady) {
            Toast.makeText(this, "Speech is not ready yet", Toast.LENGTH_SHORT).show()
            return
        }
        val result = engine.setLanguage(locale)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Toast.makeText(this, "Voice not installed for $locale", Toast.LENGTH_LONG).show()
            return
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "navsight")
    }

    private fun maybeSpeak(dets: List<Detection>) {
        val top = dets.minByOrNull {
            priority.indexOf(it.label).let { i -> if (i < 0) 99 else i }
        } ?: return
        val cx = (top.box.left + top.box.right) / 2
        val dir = when { cx < 0.33f -> 0; cx > 0.66f -> 2; else -> 1 }   // 0 left, 1 ahead, 2 right
        val key = "${top.label}-$dir"
        val now = SystemClock.elapsedRealtime()
        if (now - (lastSpoken[key] ?: 0L) < 3000) return                 // same warning at most every 3 s
        lastSpoken[key] = now

        if (isBangla) {
            val where = listOf("বাম দিকে", "সামনে", "ডান দিকে")[dir]
            speak("$where ${bn[top.label]} আছে", Locale.forLanguageTag("bn-BD"))
        } else {
            val where = listOf("on your left", "ahead", "on your right")[dir]
            speak("${en[top.label]} $where", Locale.US)
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)  // drop old frames, don't lag
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            analysis.setAnalyzer(analysisExecutor) { proxy ->
                try {
                    val bmp = proxy.toBitmap()
                    val rot = proxy.imageInfo.rotationDegrees
                    val upright = if (rot == 0) bmp else Bitmap.createBitmap(
                        bmp, 0, 0, bmp.width, bmp.height,
                        Matrix().apply { postRotate(rot.toFloat()) }, true
                    )

                    val t0 = SystemClock.elapsedRealtime()
                    val all = detector.detect(upright)
                    val ms = SystemClock.elapsedRealtime() - t0
                    val loud = all.filter { it.score >= (minScore[it.label] ?: 0.5f) }

                    runOnUiThread {
                        overlay.setDetections(all, upright.width, upright.height, ms)
                        maybeSpeak(loud)
                    }
                } catch (e: Throwable) {
                    Log.e("NavSight", "Frame analysis failed", e)
                } finally {
                    proxy.close()   // never skip this, or the camera stops delivering frames
                }
            }

            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        analysisExecutor.shutdown()
        detector.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}