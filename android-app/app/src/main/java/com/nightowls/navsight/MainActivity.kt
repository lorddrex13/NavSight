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
    private var isBangla = true        // which language the alerts are spoken in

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
    // ---------- Calibrated Step counting ----------
    private val strideM = 0.456f     // your measured stride length
    private val focalN = 0.866f      // your calculated camera factor (rounded nicely)
    private val maxItems = 3
    private var lastAny = 0L

    // Your accurate home measurements (using full height for chairs since bounding boxes cover top-to-bottom)
    private val realHeightM = mapOf(
        "door (open)" to 2.08f,
        "Door (close)" to 2.08f,
        "stairs" to 2.1f,
        "cabinet" to 1.8f,        // (Keep estimate or update if measured)
        "chair" to 0.89f,         // Use full height (0.89f) because YOLO detects the whole object height
        "table" to 0.76f,
        "bed" to 0.45f
    )
    private fun dirOf(d: Detection): Int {
        val cx = (d.box.left + d.box.right) / 2
        return when { cx < 0.33f -> 0; cx > 0.66f -> 2; else -> 1 }   // 0 left, 1 ahead, 2 right
    }
    // Steps to the object. null = cannot estimate, 0 = "very close" (box is cut off by the frame edge).
    private fun stepsTo(d: Detection): Int? {
        val realH = realHeightM[d.label] ?: return null
        val hN = d.box.bottom - d.box.top                       // box height, 0..1 of the frame
        if (hN < 0.03f) return null
        if (d.box.top <= 0.01f || d.box.bottom >= 0.99f) return 0
        val metres = focalN * realH / hN
        Log.d("NavSight", "steps ${d.label} hN=$hN metres=$metres")   // used for calibration
        return maxOf(1, Math.round(metres / strideM))
    }
    private fun bnDigits(n: Int): String =
        n.toString().map { '০' + (it - '0') }.joinToString("")
    private fun describe(d: Detection, bangla: Boolean): String {
        val dir = dirOf(d)
        val steps = stepsTo(d)
        return if (bangla) {
            val where = listOf("বাম দিকে", "সামনে", "ডান দিকে")[dir]
            val dist = when {
                steps == null -> ""
                steps == 0 -> " কাছে"
                else -> " ${bnDigits(steps)} পা দূরে"
            }
            "$where$dist ${bn[d.label]} আছে"
        } else {
            val where = listOf("to your left", "ahead", "to your right")[dir]
            val name = en[d.label]
            when {
                steps == null -> "$name $where"
                steps == 0 -> "$name very close, $where"
                steps == 1 -> "$name 1 step $where"
                else -> "$name $steps steps $where"
            }
        }
    }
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
        }
        findViewById<Button>(R.id.btnEnglish).setOnClickListener {
            isBangla = false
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
        // one entry per (class, direction), most urgent first
        val picked = dets
            .sortedBy { priority.indexOf(it.label).let { i -> if (i < 0) 99 else i } }
            .distinctBy { "${it.label}-${dirOf(it)}" }
            .take(maxItems)
        if (picked.isEmpty()) return

        val now = SystemClock.elapsedRealtime()
        val key = picked.joinToString("|") { "${it.label}-${dirOf(it)}" }
        if (now - lastAny < 2000) return                          // at least 2 s between any two messages
        if (now - (lastSpoken[key] ?: 0L) < 3000) return          // same message at most every 3 s
        lastAny = now
        lastSpoken[key] = now

        val bangla = isBangla            // if you changed to isEnglish, write: val bangla = !isEnglish
        val text = picked.joinToString(", ") { describe(it, bangla) }
        speak(text, if (bangla) Locale.forLanguageTag("bn-BD") else Locale.US)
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