package com.nightowls.navsight

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.sqrt
import kotlin.math.tan

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var detector: Detector
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isBangla = true           // language of all spoken alerts (set by the user's voice answer)
    private val bnLocale: Locale = Locale.forLanguageTag("bn-BD")

    // ---------- Voice start-up (language, then type of help) ----------
    private enum class Stage { LANGUAGE, HELP, DONE }

    private var stage = Stage.LANGUAGE
    private var tries = 0                     // failed attempts at the current question

    // Main listening engine: offline sherpa-onnx models (Bangla and English)
    private lateinit var voice: OfflineVoice
    private val ready = mutableSetOf<Lang>()     // models that loaded
    private val failed = mutableSetOf<Lang>()    // models that could not load
    private var waitMs = 0                       // how long we have waited for a model to finish loading

    // Fallback: the phone's own recogniser (English only, needs the phone's speech service)
    private var recognizer: SpeechRecognizer? = null
    private val phoneOk by lazy { SpeechRecognizer.isRecognitionAvailable(this) }

    private val pending = ConcurrentHashMap<String, () -> Unit>()   // what to do when a prompt finishes speaking
    private var permsReady = false
    private var onboardingStarted = false
    private var navStarted = false

    // ---------- Reading mode state ----------
    private var readingAssistant: ReadingAssistant? = null   // not null once reading mode has started

    private val keepVoiceLoaded = true       // keep the voice-answer model in memory while reading (needed for "continue or finish?").
                                             // If the phone runs out of memory, set false: it is then reloaded after reading.
    private val bnSpeechRate = 0.85f         // Bangla is read a little slower so every word is clear (1.0 = normal)

    private val showHeard = true              // shows a small "Heard: ..." message while testing. Set to false for the final demo.
    private val listenDelayMs = 800L          // pause after a question ends, before the microphone opens
    private var listenStartedAt = 0L
    private var techRetries = 0               // technical microphone failures at the current question

    // Words that count as answer 1 or 2, in Bangla and English. The Bangla model writes words, never digits.
    // BanglaText.prep() makes the letters comparable.
    private val oneWords = BanglaText.prep("1", "one", "won", "first", "১", "এক", "একটি", "একটা", "প্রথম", "ওয়ান")
    private val twoWords = BanglaText.prep("2", "two", "to", "too", "second", "২", "দুই", "দুটি", "দুটো", "দুইটি", "দুইটা", "দ্বিতীয়", "টু", "দু")
    private val banglaWords = BanglaText.prep("bangla", "bengali", "bangali", "bangala", "বাংলা", "বাঙলা", "বাংলায়", "বাংলাতে", "বাঙালি")
    private val englishWords = BanglaText.prep("english", "inglish", "ইংরেজি", "ইংরেজী", "ইংরাজি", "ইংলিশ", "ইংরেজিতে", "ইংলিশে")
    private val readingWords = BanglaText.prep("reading", "read", "পড়া", "পড়ার", "পড়", "পড়তে", "পড়ে", "পরা", "পরার", "রিডিং", "রিড")
    private val continueWords = BanglaText.prep("continue", "yes", "yeah", "one", "1", "first", "won", "resume", "next", "more", "again",
        "১", "এক", "প্রথম", "ওয়ান", "চালিয়ে", "চালাও", "চালান", "হ্যাঁ", "হাঁ", "হ্যা", "জি", "আবার", "পরের", "পরবর্তী", "কন্টিনিউ", "ইয়েস")
    private val finishWords = BanglaText.prep("finish", "stop", "end", "no", "two", "to", "too", "done", "quit", "second",
        "২", "দুই", "দুটি", "শেষ", "থামো", "থামুন", "থামান", "বন্ধ", "না", "টু", "ফিনিশ", "দ্বিতীয়", "নো", "স্টপ")
    private val navWords = BanglaText.prep("navigation", "navigate", "path", "পথ", "পথে", "নেভিগেশন", "নেভিগেট", "খুঁজতে", "খুঁজে", "খুঁজি", "খোঁজা")

    // ---------- Detection alerts ----------
    // Lowest score needed before the app SPEAKS about a class (the screen shows everything >= 0.25).
    private val minScore = mapOf(
        "stairs" to 0.35f, "door (open)" to 0.40f, "door (close)" to 0.40f,
        "cabinet" to 0.45f, "chair" to 0.45f,
        "table" to 0.60f, "bed" to 0.60f,
        "floor_clutter" to 1.01f          // 1.01 = never speak (model too weak for now)
    )
    // Most urgent first
    private val priority = listOf("stairs", "door (close)", "door (open)", "chair", "cabinet", "table", "bed")

    private val en = mapOf(
        "stairs" to "stairs", "door (open)" to "open door", "door (close)" to "closed door",
        "chair" to "chair", "cabinet" to "cabinet", "table" to "table", "bed" to "bed"
    )
    private val bn = mapOf(
        "stairs" to "সিঁড়ি", "door (open)" to "খোলা দরজা", "door (close)" to "বন্ধ দরজা",
        "chair" to "চেয়ার", "cabinet" to "আলমারি", "table" to "টেবিল", "bed" to "বিছানা"
    )
    private val lastSpoken = HashMap<String, Long>()

    // ---------- Step counting ----------
    private val strideM = 0.45675f     // length of one step in metres; calibrate
    private val focalN = 0.86597118122f      // camera focal length in frame heights; calibrate
    private val camHeightM = 1.2f      // height of the phone camera above the floor (m): MEASURE THIS
    private val maxItems = 3           // how many objects one message announces (1 = only the most urgent)
    private var lastAny = 0L           // time of the last spoken alert

    // Rough real heights in metres. Used only when the bottom of an object is cut off by the frame.
    private val realHeightM = mapOf(
        "door (open)" to 2.08f, "door (close)" to 2.08f, "stairs" to 2.1f,
        "cabinet" to 1.8f, "chair" to 0.89f, "table" to 0.76f, "bed" to 0.45f
    )

    // Phone tilt, from the gravity sensor
    private lateinit var sensorManager: SensorManager
    @Volatile private var pitchRad = 0f      // camera tilt below the horizon (+ = looking down)
    private var pitchReady = false

    // ---------- Permissions ----------
    private val permissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permsReady = true
            tryStartOnboarding()
        }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                val reader = readingAssistant
                if (reader != null) reader.start() else startCamera()
            }
        }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ---------- Life cycle ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER   // so the boxes line up
        overlay = findViewById(R.id.overlay)
        detector = Detector(this)
        detector.labels.filter { it !in en }.forEach {
            Log.w("NavSight", "Label '$it' has no entry in en/bn: it will be shown but never spoken")
        }
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager

        // Load the offline models in the background (a few seconds). English first: it is smaller.
        voice = OfflineVoice(applicationContext)
        voice.load(listOf(Lang.ENGLISH, Lang.BANGLA)) { lang, ok ->
            if (ok) ready.add(lang) else failed.add(lang)
            Log.d("NavSight", "Offline $lang model ready=$ok")
        }

        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    val id = utteranceId ?: return
                    val next = pending.remove(id) ?: return
                    runOnUiThread { next() }
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.w("NavSight", "Voice error code $errorCode (utterance $utteranceId)")
                    @Suppress("DEPRECATION") onError(utteranceId)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val id = utteranceId ?: return
                    val next = pending.remove(id) ?: return
                    runOnUiThread { next() }
                }
            })
            tryStartOnboarding()
        }

        // The buttons stay as a backup: they pick the language by touch and start navigation.
        findViewById<Button>(R.id.btnBangla).setOnClickListener { chooseByButton(true) }
        findViewById<Button>(R.id.btnEnglish).setOnClickListener { chooseByButton(false) }

        // Ask for camera and microphone together, once, at the start
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { !hasPermission(it) }
        if (missing.isEmpty()) {
            permsReady = true
            tryStartOnboarding()
        } else {
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    // ---------- Speech output ----------
    // onDone (optional) runs after the whole sentence has been spoken.
    private fun speak(text: String, locale: Locale, onDone: (() -> Unit)? = null) {
        val engine = tts
        if (engine == null || !ttsReady) {
            Toast.makeText(this, "Speech is not ready yet", Toast.LENGTH_SHORT).show()
            return
        }
        val result = setVoiceLanguage(engine, locale)
        engine.setSpeechRate(if (locale.language == "bn") bnSpeechRate else 1.0f)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Toast.makeText(this, "Voice not installed for $locale", Toast.LENGTH_LONG).show()
            onDone?.invoke()          // keep the flow moving even without a voice
            return
        }
        val id = if (onDone != null) "cb-${System.nanoTime()}" else "navsight"
        if (onDone != null) pending[id] = onDone
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    // Some phones only have the Bangla (India) voice: use it when Bangla (Bangladesh) is missing
    private fun setVoiceLanguage(engine: TextToSpeech, locale: Locale): Int {
        var r = engine.setLanguage(locale)
        if ((r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) && locale.language == "bn")
            r = engine.setLanguage(Locale.forLanguageTag("bn-IN"))
        return r
    }

    private fun voiceAvailable(locale: Locale): Boolean {
        val engine = tts ?: return false
        val options = if (locale.language == "bn") listOf(locale, Locale.forLanguageTag("bn-IN")) else listOf(locale)
        return options.any { engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE }
    }

    // ---------- Title bar for the choices (shows the same words that are spoken) ----------
    private var optionBar: TextView? = null

    private fun showOptions(text: String) {
        try { showOptionsUnsafe(text) } catch (e: Throwable) { Log.e("NavSight", "Could not show the title bar", e) }
    }

    private fun showOptionsUnsafe(text: String) {
        val bar = optionBar ?: TextView(this).apply {
            val d = resources.displayMetrics.density
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((16 * d).toInt(), (56 * d).toInt(), (16 * d).toInt(), (16 * d).toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO   // the voice already says it
            this@MainActivity.findViewById<ViewGroup>(android.R.id.content).addView(
                this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
            )
        }.also { optionBar = it }
        bar.text = text
        bar.visibility = View.VISIBLE
    }

    private fun hideOptions() { optionBar?.visibility = View.GONE }

    // ---------- Voice start-up flow ----------
    private fun tryStartOnboarding() {
        if (onboardingStarted || !ttsReady || !permsReady) return
        onboardingStarted = true
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(this, "Microphone permission is needed. Use the language buttons.", Toast.LENGTH_LONG).show()
            speak("Voice input is not available. Please use the buttons.", Locale.US)
            return
        }
        askLanguage()
    }

    private fun askLanguage(prefix: String = "") {
        stage = Stage.LANGUAGE
        techRetries = 0
        waitMs = 0
        showOptions("Preferred language / পছন্দের ভাষা\n1. Bangla (বাংলা)\n2. English (ইংরেজি)")
        val text = prefix + "Welcome User, what is your preferred language? 1. Bangla or 2. English."
        speak(text, Locale.US) { listenAfterPrompt() }
    }

    private fun askHelp(prefix: String = "") {
        stage = Stage.HELP
        techRetries = 0
        waitMs = 0
        val loc = if (isBangla) bnLocale else Locale.US
        val q = if (isBangla)
            "আপনার কী ধরনের সাহায্য প্রয়োজন? ১. পড়ার জন্য সাহায্য অথবা ২. পথ চলতে সাহায্য?"
        else
            "What help do you need? 1. Reading assistance or 2. Navigation assistance?"
        showOptions(
            if (isBangla) "আপনার কী ধরনের সাহায্য প্রয়োজন?\n১. পড়ার জন্য সাহায্য\n২. পথ চলতে সাহায্য"
            else "What help do you need?\n1. Reading assistance\n2. Navigation assistance"
        )
        speak(prefix + q, loc) { listenAfterPrompt() }
    }

    // Open the microphone a moment AFTER the question has finished, so the phone does not hear the end
    // of its own voice.
    private fun listenAfterPrompt() {
        handler.postDelayed({ listenNow() }, listenDelayMs)
    }

    // Decides which engine listens now:
    //  1. the offline models (the language question uses both Bangla and English at once)
    //  2. on the third try, the phone's own recogniser as a second opinion (English only)
    //  3. if a model is still loading, wait for it (up to 10 s)
    //  4. if the offline models could not load, the phone's own recogniser
    //  5. otherwise ask the person to use the buttons
    private fun listenNow() {
        if (stage == Stage.DONE) return

        val wanted: List<Lang> = when {
            stage == Stage.LANGUAGE -> listOf(Lang.BANGLA, Lang.ENGLISH)
            isBangla -> listOf(Lang.BANGLA)
            else -> listOf(Lang.ENGLISH)
        }
        val usable = wanted.filter { it in ready }
        val stillLoading = wanted.any { it !in ready && it !in failed }
        val phoneCanHelp = phoneOk && (stage == Stage.LANGUAGE || !isBangla)
        val phoneTurn = tries == 2 && phoneCanHelp

        when {
            usable.isNotEmpty() && !phoneTurn -> { waitMs = 0; listenOffline(usable) }
            phoneTurn -> listenPhone()
            usable.isEmpty() && stillLoading && waitMs < 10_000 -> {
                waitMs += 300
                handler.postDelayed({ listenNow() }, 300)
            }
            phoneCanHelp -> listenPhone()
            else -> noVoice()
        }
    }

    private fun listenOffline(langs: List<Lang>) {
        listenStartedAt = SystemClock.elapsedRealtime()
        voice.listen(
            langs,
            onResult = { texts -> handleHeard(texts, strict = true) },
            onFail = {
                Log.w("NavSight", "Microphone could not start")
                if (techRetries < 3) {
                    techRetries++
                    handler.postDelayed({ listenNow() }, 600)
                } else {
                    handleHeard(emptyList(), strict = true)
                }
            }
        )
    }

    private fun noVoice() {
        Log.w("NavSight", "No speech recogniser is available for this question")
        val inBangla = (stage == Stage.HELP && isBangla)
        stage = Stage.DONE
        if (inBangla) speak("দুঃখিত, ভয়েস ইনপুট চালু করা যায়নি। অনুগ্রহ করে বোতাম চাপুন।", bnLocale)
        else speak("Voice input is not available. Please tap a language button.", Locale.US)
    }

    // ----- Fallback: the phone's own recogniser (English) -----
    private fun listenPhone() {
        if (stage == Stage.DONE) return
        // A fresh recogniser every time is the most reliable
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        r.setRecognitionListener(recognitionListener)
        recognizer = r

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            // Wait longer for a slow answer before the service decides the person has finished
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
        }
        listenStartedAt = SystemClock.elapsedRealtime()
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            Log.e("NavSight", "startListening failed", e)
            handleHeard(emptyList(), strict = false)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            val ms = SystemClock.elapsedRealtime() - listenStartedAt
            Log.w("NavSight", "Phone speech error $error after $ms ms")
            if (stage == Stage.DONE) return
            // Technical failure (5 client, 8 busy, 11 disconnected) or it ended before the person could
            // possibly answer: open the microphone again WITHOUT counting it as a failed try. No pop-up.
            val noTimeToAnswer = ms < 1500
            if ((error == 5 || error == 8 || error == 11 || noTimeToAnswer) && techRetries < 3) {
                techRetries++
                handler.postDelayed({ listenPhone() }, 800)
                return
            }
            handleHeard(emptyList(), strict = false)   // real silence or no match: counts as a failed try
        }

        override fun onResults(results: Bundle?) {
            handleHeard(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList(), strict = false)
        }

        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // Returns 1 or 2, or null if unclear. Works for Bangla and English text.
    // strict = true : the texts come from different models hearing the same audio; if they disagree
    //                 (one says 1, the other 2) the answer is unclear.
    // strict = false: the texts are alternatives from the phone's recogniser; the first clear one wins.
    private fun pick(heard: List<String>, a: Set<String>, b: Set<String>, strict: Boolean): Int? {
        val choices = ArrayList<Int>()
        for (h in heard) {
            val words = BanglaText.words(h)
            val hasA = BanglaText.hit(words, a)
            val hasB = BanglaText.hit(words, b)
            if (hasA && !hasB) choices.add(1)
            else if (hasB && !hasA) choices.add(2)
        }
        if (choices.isEmpty()) return null
        return if (strict) (if (choices.toSet().size == 1) choices[0] else null) else choices[0]
    }

    private fun handleHeard(heard: List<String>, strict: Boolean) {
        Log.d("NavSight", "stage=$stage heard=$heard")
        if (stage == Stage.DONE) return
        if (showHeard && heard.isNotEmpty()) {
            Toast.makeText(this, "Heard: ${heard.joinToString(" | ")}", Toast.LENGTH_SHORT).show()
        }
        when (stage) {
            Stage.LANGUAGE -> {
                val choice = pick(heard, oneWords + banglaWords, twoWords + englishWords, strict)
                if (choice == null) {
                    retryOrGiveUp { askLanguage("Sorry, I did not catch that. ") }
                } else {
                    isBangla = (choice == 1)
                    tries = 0
                    // The other language is not needed any more: free its memory
                    val other = if (isBangla) Lang.ENGLISH else Lang.BANGLA
                    voice.unload(other)
                    ready.remove(other)
                    askHelp()
                }
            }
            Stage.HELP -> {
                when (pick(heard, oneWords + readingWords, twoWords + navWords, strict)) {
                    1 -> { tries = 0; startReading() }
                    2 -> { tries = 0; beginNavigation() }
                    else -> retryOrGiveUp {
                        askHelp(if (isBangla) "দুঃখিত, বুঝতে পারিনি। " else "Sorry, I did not catch that. ")
                    }
                }
            }
            Stage.DONE -> {}
        }
    }

    private fun retryOrGiveUp(again: () -> Unit) {
        tries++
        if (tries < 4) {
            again()
            return
        }
        val inBangla = (stage == Stage.HELP && isBangla)
        stage = Stage.DONE
        if (inBangla) speak("দুঃখিত, বুঝতে পারিনি। অনুগ্রহ করে বোতাম চাপুন।", bnLocale)
        else speak("Sorry, I could not understand. Please tap a language button.", Locale.US)
    }

    // ---------- Reading assistance (live camera, see ReadingAssistant.kt) ----------
    private fun startReading() {
        hideOptions()
        stage = Stage.DONE
        handler.removeCallbacksAndMessages(null)
        if (!keepVoiceLoaded) { voice.release(); ready.clear() }   // free the memory for OCR
        readingAssistant = ReadingAssistant(
            activity = this,
            previewView = previewView,
            isBangla = { isBangla },
            say = { text, locale, done -> speak(text, locale, done) },
            hasVoice = { locale -> voiceAvailable(locale) },
            stopSpeech = { pending.clear(); tts?.stop() },
            listenChoice = { bangla, done -> listenForChoice(bangla, done) },
            stopListening = { stopChoiceListening() },
            onFinished = { onReadingFinished() }
        )
        if (hasPermission(Manifest.permission.CAMERA)) readingAssistant?.start()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    // ---------- After reading: "continue or finish?" ----------
    // Listens for the answer with the offline model of the chosen language (phone recogniser as backup).
    private fun listenForChoice(bangla: Boolean, onResult: (ReadChoice) -> Unit) {
        val lang = if (bangla) Lang.BANGLA else Lang.ENGLISH
        fun deliver(heard: List<String>, strict: Boolean) {
            Log.d("NavSight", "choice heard=$heard")
            if (showHeard && heard.isNotEmpty()) {
                runOnUiThread { Toast.makeText(this, "Heard: ${heard.joinToString(" | ")}", Toast.LENGTH_SHORT).show() }
            }
            val choice = when (pick(heard, continueWords, finishWords, strict)) {
                1 -> ReadChoice.CONTINUE
                2 -> ReadChoice.FINISH
                else -> ReadChoice.NONE
            }
            runOnUiThread { onResult(choice) }
        }
        handler.postDelayed({
            when {
                lang in ready -> voice.listen(
                    listOf(lang),
                    onResult = { texts -> deliver(texts, true) },
                    onFail = { deliver(emptyList(), true) }
                )
                phoneOk -> listenPhoneForChoice(bangla) { deliver(it, false) }
                else -> runOnUiThread { onResult(ReadChoice.NONE) }
            }
        }, listenDelayMs)
    }

    private fun listenPhoneForChoice(bangla: Boolean, done: (List<String>) -> Unit) {
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) { done(emptyList()) }
            override fun onResults(results: Bundle?) {
                done(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList())
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (bangla) "bn-BD" else Locale.US.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }
        try { r.startListening(intent) } catch (e: Exception) { done(emptyList()) }
    }

    private fun stopChoiceListening() {
        handler.removeCallbacksAndMessages(null)
        voice.stop()
        recognizer?.cancel()
    }

    // The person chose "finish": go back to "What help do you need?"
    private fun onReadingFinished() {
        readingAssistant?.release()
        readingAssistant = null
        tries = 0
        if (!keepVoiceLoaded) {
            val lang = if (isBangla) Lang.BANGLA else Lang.ENGLISH
            failed.remove(lang)
            voice.load(listOf(lang)) { l, ok -> if (ok) ready.add(l) else failed.add(l) }
        }
        askHelp(if (isBangla) "পড়া শেষ হয়েছে। " else "Reading finished. ")
    }

    private fun beginNavigation() {
        if (navStarted) return
        navStarted = true
        hideOptions()
        stage = Stage.DONE
        val loc = if (isBangla) bnLocale else Locale.US
        val msg = if (isBangla) "পথ খুঁজতে সাহায্য শুরু হচ্ছে" else "Starting navigation assistance"
        speak(msg, loc) {
            voice.release()          // the voice questions are finished: give the memory back to the detector
            if (hasPermission(Manifest.permission.CAMERA)) startCamera()
            else cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    // Backup for touch: in reading mode it changes the message language; before navigation starts it
    // picks the language and starts navigation; afterwards it just switches the alert language.
    private fun chooseByButton(bangla: Boolean) {
        if (readingAssistant != null) {
            isBangla = bangla
            readingAssistant?.languageChanged()
            return
        }
        isBangla = bangla
        if (!navStarted) {
            stage = Stage.DONE
            handler.removeCallbacksAndMessages(null)
            recognizer?.cancel()
            voice.stop()
            beginNavigation()
        } else {
            speak(if (bangla) "সামনে দরজা আছে" else "Door ahead", if (bangla) bnLocale else Locale.US)
        }
    }

    // ---------- Step counting and alerts ----------
    private fun dirOf(d: Detection): Int {
        val cx = (d.box.left + d.box.right) / 2
        return when { cx < 0.33f -> 0; cx > 0.66f -> 2; else -> 1 }   // 0 left, 1 ahead, 2 right
    }

    // Horizontal distance (m) to a floor point seen at image height y (0 = top of frame, 1 = bottom).
    private fun floorDistance(y: Float): Float? {
        val phi = pitchRad + atan((y - 0.5f) / focalN)      // angle of that row below the horizon
        if (phi < 0.05f) return null                         // at or above the horizon: not the floor
        return camHeightM / tan(phi.coerceAtMost(1.5f))
    }

    // Steps to the object, or null if it cannot be estimated.
    //  1. bottom of the object visible  -> where it touches the floor in the picture
    //  2. bottom cut off, top visible   -> top edge + the known height of the object
    //  3. both cut off                  -> nearest floor point the camera can see (about 3 steps)
    private fun stepsTo(d: Detection): Int? {
        val realH = realHeightM[d.label] ?: return null
        val bottomVisible = d.box.bottom < 0.97f
        val topVisible = d.box.top > 0.03f
        var mode = "floor"
        val metres: Float? = when {
            bottomVisible -> floorDistance(d.box.bottom)
            topVisible -> {
                mode = "top"
                val dh = camHeightM - realH
                val t = tan(pitchRad + atan((d.box.top - 0.5f) / focalN))
                val z = if (abs(dh) >= 0.3f && abs(t) > 0.05f) dh / t else -1f
                if (z > 0.3f) z else { mode = "nearest"; floorDistance(1f) }
            }
            else -> { mode = "nearest"; floorDistance(1f) }
        }
        if (metres == null || metres > 25f) return null          // too far to trust
        Log.d("NavSight", "dist ${d.label} mode=$mode pitch=${(pitchRad * 57.3f).toInt()}deg metres=$metres")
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
                else -> " ${bnDigits(steps)} পা দূরে"
            }
            "$where$dist ${bn[d.label]} আছে"
        } else {
            val where = listOf("to your left", "ahead", "to your right")[dir]
            val name = en[d.label]
            when {
                steps == null -> "$name $where"
                steps == 1 -> "$name 1 step $where"
                else -> "$name $steps steps $where"
            }
        }
    }

    private fun maybeSpeak(dets: List<Detection>) {
        // one entry per (class, direction), most urgent first
        val picked = dets
            .filter { it.label in en }       // never speak a class the app has no name for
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

        val bangla = isBangla
        val text = picked.joinToString(", ") { describe(it, bangla) }
        speak(text, if (bangla) bnLocale else Locale.US)
    }

    // ---------- Camera ----------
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

    // ---------- Phone tilt (for the distance maths) ----------
    override fun onResume() {
        super.onResume()
        val s = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (s != null) sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        else Log.w("NavSight", "No gravity sensor: assuming the phone is held level")
    }

    override fun onPause() {
        readingAssistant?.pause()
        sensorManager.unregisterListener(this)
        super.onPause()
    }

    override fun onSensorChanged(e: SensorEvent?) {
        val v = e?.values ?: return
        val g = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (g < 1f) return
        val p = asin((v[2] / g).coerceIn(-1f, 1f))                  // camera tilt below the horizon
        pitchRad = if (pitchReady) 0.9f * pitchRad + 0.1f * p else p   // smooth out hand shake
        pitchReady = true
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        readingAssistant?.release()
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        voice.release()
        pending.clear()
        analysisExecutor.shutdown()
        detector.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}