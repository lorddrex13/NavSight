package com.nightowls.navsight

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import java.util.Locale
import java.util.concurrent.Executors

enum class ReadChoice { CONTINUE, FINISH, NONE }

/*
 * Live reading: watch the camera -> wait for a clear, steady view -> take a full photo ->
 * OCR -> check the language -> read aloud in that language -> wait for a new page.
 * Everything except OCR and frame checks runs on the main thread.
 */
class ReadingAssistant(
    private val activity: AppCompatActivity,
    private val previewView: PreviewView,
    private val isBangla: () -> Boolean,                       // the voice language chosen at the start
    private val say: (String, Locale, (() -> Unit)?) -> Unit,  // MainActivity.speak
    private val hasVoice: (Locale) -> Boolean,
    private val stopSpeech: () -> Unit,
    private val listenChoice: (Boolean, (ReadChoice) -> Unit) -> Unit,   // asks "continue or finish?" by voice
    private val stopListening: () -> Unit,
    private val onFinished: () -> Unit,                                    // the person chose to finish
    private val takeHint: () -> Boolean = { false }                        // true = also say how to stop
) {
    private enum class State { IDLE, SCANNING, BUSY, SPEAKING, ASKING, WAIT_NEW_PAGE }

    private val tag = "NavSightRead"
    private val bnLocale: Locale = Locale.forLanguageTag("bn-BD")

    @Volatile private var state = State.IDLE
    private var session = 0              // old background results are ignored when this changes
    private val frameExecutor = Executors.newSingleThreadExecutor()
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    private val ocr = OcrEngine(activity.applicationContext)
    private val extra = HandwritingReader(activity.applicationContext)
    private val pageReader = PageReader(ocr, extra)
    private val handler = Handler(Looper.getMainLooper())
    private var provider: ProcessCameraProvider? = null
    private val gate = FrameGate()
    private var imageCapture: ImageCapture? = null

    // The screen is locked to portrait, so the camera is never told when the phone is turned sideways.
    // This listener reads the real tilt of the phone and passes it to the photo capture, so a page
    // held in landscape (or upside down) is still saved upright for the OCR.
    private val orientationListener = object : OrientationEventListener(activity) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val rotation = when {
                orientation >= 315 || orientation < 45 -> Surface.ROTATION_0
                orientation < 135 -> Surface.ROTATION_270
                orientation < 225 -> Surface.ROTATION_180
                else -> Surface.ROTATION_90
            }
            imageCapture?.targetRotation = rotation
        }
    }

    private var goodFrames = 0
    private var badFrames = 0
    private var changedFrames = 0
    private var lastGuidance = 0L
    private var unclearTries = 0
    private var lastText = ""
    private var lastPieces: List<SpeechPiece> = emptyList()
    private var askTries = 0
    private var skippedPieces = 0       // pieces the voice could not speak
    @Volatile private var latestGray: IntArray? = null
    private var readGray: IntArray? = null       // how the last handled page looked

    private val languageId = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.01f).build()
    )
    private fun voiceLocale() = if (isBangla()) bnLocale else Locale.US

    private fun message(bn: String, en: String, then: (() -> Unit)? = null) =
        say(if (isBangla()) bn else en, voiceLocale(), then)

    // ---------- Start / stop ----------
    fun start() {
        if (state != State.IDLE) return
        state = State.BUSY                       // until the OCR engine and camera are ready
        val mySession = ++session
        previewView.contentDescription = "Reading view"

        ocrExecutor.execute {
            val ready = ocr.start("ben+eng", "mixed") || ocr.start("ben+eng", "fast")   // both, so the page language need not be known
            activity.runOnUiThread {
                if (mySession != session) return@runOnUiThread
                if (!ready) {
                    message("পড়ার ব্যবস্থা চালু করা যায়নি", "The reader could not start")
                } else {
                    bindCamera(mySession)
                }
            }
        }
    }

    private fun bindCamera(mySession: Int) {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (mySession != session) return@addListener
            try {
                val provider = future.get()
                this.provider = provider
                val preview = Preview.Builder().build()
                preview.surfaceProvider = previewView.surfaceProvider
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(frameExecutor) { analyse(it) }
                provider.unbindAll()
                provider.bindToLifecycle(
                    activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis
                )
                imageCapture = capture
                if (orientationListener.canDetectOrientation()) orientationListener.enable()
                val hint = takeHint()
                val stopBn = if (hint) "। থামাতে ভলিউম আপ দুইবার দ্রুত চাপুন। আবার পড়তে ভলিউম ডাউন দুইবার দ্রুত চাপুন" else ""
                val stopEn = if (hint) ". To stop, press the volume up button twice. To read again, press the volume down button twice" else ""
                message("কাগজটি ক্যামেরার সামনে স্থির করে ধরুন$stopBn", "Hold the page still in front of the camera$stopEn") {
                    if (mySession == session) scan()
                }
            } catch (e: Exception) {
                Log.e(tag, "Camera could not start", e)
                message("ক্যামেরা চালু করা যায়নি", "The camera could not start")
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun scan() {
        goodFrames = 0
        badFrames = 0
        gate.reset()
        state = State.SCANNING
    }

    // ---------- Live frame checks ----------
    private fun analyse(proxy: ImageProxy) {
        try {
            val gray: IntArray
            val w: Int
            val h: Int
            // Take every n-th pixel of the brightness (Y) plane, about 320 pixels wide
            val plane = proxy.planes[0]
            val step = maxOf(1, proxy.width / 320)
            w = proxy.width / step
            h = proxy.height / step
            val buffer = plane.buffer
            gray = IntArray(w * h) { i ->
                val x = (i % w) * step
                val y = (i / w) * step
                buffer.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF
            }
            latestGray = gray
            if (state == State.SCANNING || state == State.WAIT_NEW_PAGE) {
                val problem = gate.check(gray, w, h)
                val stats = gate.lastStats
                activity.runOnUiThread { onFrame(problem, gray, stats) }
            }
            Thread.sleep(100)          // about 10 checks a second is enough
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Throwable) {
            Log.e(tag, "Frame check failed", e)
        } finally {
            proxy.close()
        }
    }

    private fun onFrame(problem: FrameProblem, gray: IntArray, stats: FrameStats) {
        if (state == State.WAIT_NEW_PAGE) {
            val old = readGray
            val changed = old == null || old.size != gray.size || FrameGate.difference(old, gray) > 18.0
            changedFrames = if (changed) changedFrames + 1 else 0
            if (changedFrames >= 5) scan()
            return
        }
        if (state != State.SCANNING) return
        if (SystemClock.elapsedRealtime() % 1000 < 100) Log.d(tag, "Frame $problem $stats")

        if (problem == FrameProblem.NONE) {
            badFrames = 0
            if (++goodFrames >= 6) takePhoto()
            return
        }
        goodFrames = 0
        val now = SystemClock.elapsedRealtime()
        if (++badFrames >= 15 && now - lastGuidance > 5000) {
            lastGuidance = now
            when (problem) {
                FrameProblem.TOO_DARK -> message("ছবি অন্ধকার। আরও আলোতে যান", "The image is too dark. Move to better light")
                FrameProblem.MOVING -> message("স্থির করে ধরুন", "Hold still")
                else -> message("ছবি ঝাপসা। দূরত্ব একটু বদলান", "The image is blurry. Change the distance a little")
            }
        }
    }

    // ---------- Photo and OCR ----------
    private fun takePhoto() {
        val capture = imageCapture ?: return
        state = State.BUSY
        val mySession = session
        message("স্ক্যান শেষ, পড়ছি", "Scan done, reading")
        capture.takePicture(ocrExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                var read = PageRead.failed()
                try {
                    val bitmap = image.toBitmap()
                    val degrees = image.imageInfo.rotationDegrees
                    val upright = if (degrees == 0) bitmap else Bitmap.createBitmap(
                        bitmap, 0, 0, bitmap.width, bitmap.height,
                        Matrix().apply { postRotate(degrees.toFloat()) }, true
                    )
                    if (mySession == session) {
                        read = pageReader.read(upright) {
                            activity.runOnUiThread {
                                if (mySession == session) message("আরও চেষ্টা করছি, স্থির থাকুন", "Trying harder, please keep still")
                            }
                        }
                        Log.d(tag, "Read by ${read.source}, confidence ${read.confidence}, flag ${read.flag}")
                    }
                } catch (e: Throwable) {
                    Log.e(tag, "OCR failed", e)
                } finally {
                    image.close()
                }
                activity.runOnUiThread { if (mySession == session) judge(read) }
            }

            override fun onError(exception: ImageCaptureException) {
                Log.e(tag, "Photo failed", exception)
                activity.runOnUiThread { if (mySession == session) scan() }
            }
        })
    }

    // ---------- Language check ----------
    private fun judge(read: PageRead) {
        if (read.flag == ReadFlag.UNKNOWN_LANGUAGE) { rejectUnknown(); return }
        val kind = TextRules.pageKind(read.text, read.confidence, read.minConfidence)
        Log.d(tag, "Page kind $kind (confidence ${read.confidence}, needs ${read.minConfidence}, by ${read.source})")
        when (kind) {
            PageKind.BANGLA -> accept(read.text, textIsBangla = true)
            PageKind.LATIN -> {
                val mySession = session
                // Ask ML Kit about the English letters only: Bangla words in a mixed page hide the English from it
                val latinText = read.text.filter { it !in 'ঀ'..'৿' }
                val letters = latinText.count { it.isLetter() }
                languageId.identifyPossibleLanguages(latinText)
                    .addOnSuccessListener { found ->
                        if (mySession != session) return@addOnSuccessListener
                        val guesses = found.map { it.languageTag to it.confidence }
                        Log.d(tag, "Language guesses $guesses")
                        when (TextRules.latinKind(guesses, letters)) {
                            LatinKind.ENGLISH -> accept(read.text, textIsBangla = false)
                            LatinKind.UNKNOWN -> rejectUnknown()
                            LatinKind.UNCLEAR -> failed(read, kind)
                        }
                    }
                    .addOnFailureListener {
                        Log.e(tag, "Language check failed", it)
                        if (mySession == session) failed(read, kind)
                    }
            }
            PageKind.UNKNOWN -> {
                // Strange letters are often just a bad photo: say so first, "unknown language" only for a good photo
                if (ImageQuality.problem(read.stats) == ImageProblem.NONE) rejectUnknown() else failed(read, kind)
            }
            PageKind.UNCLEAR, PageKind.NO_TEXT -> failed(read, kind)
        }
    }

    private enum class Why { DARK, GLARE, BLANK, FADED, BLURRY, UNKNOWN_LANGUAGE, HANDWRITING }

    private fun whyFailed(read: PageRead, kind: PageKind): Why {
        if (read.flag == ReadFlag.NO_TEXT) return Why.BLANK
        return when (ImageQuality.problem(read.stats)) {
            ImageProblem.TOO_DARK -> Why.DARK
            ImageProblem.GLARE -> Why.GLARE
            ImageProblem.NO_TEXT -> Why.BLANK
            ImageProblem.FADED -> Why.FADED
            ImageProblem.BLURRY -> Why.BLURRY
            ImageProblem.NONE -> if (kind == PageKind.UNKNOWN) Why.UNKNOWN_LANGUAGE else Why.HANDWRITING
        }
    }

    // Each reason has its own clear sentence (Bangla, English)
    private fun reasonText(why: Why): Pair<String, String> = when (why) {
        Why.DARK -> "ছবি অন্ধকার। আরও আলোতে ধরুন" to "The image is too dark. Move to better light"
        Why.GLARE -> "আলোর প্রতিফলন বেশি। কাগজটি একটু কাত করুন" to "There is too much glare. Tilt the page a little"
        Why.BLANK -> "কোনো লেখা পাওয়া যায়নি" to "No text was found on this page"
        Why.FADED -> "লেখা ফিকে হয়ে গেছে, পড়া যাচ্ছে না। আরও আলো দিন বা কাছে আনুন" to
                "The text is too faded to read. Add more light or move closer"
        Why.BLURRY -> "ছবি ঝাপসা। ফোন স্থির রাখুন এবং দূরত্ব একটু বদলান" to
                "The image is blurry. Hold the phone steady and change the distance a little"
        Why.UNKNOWN_LANGUAGE -> "ভাষা চেনা যাচ্ছে না। আমি শুধু বাংলা ও ইংরেজি পড়তে পারি" to
                "Unknown language. I can only read Bangla and English"
        Why.HANDWRITING -> "হাতের লেখা পরিষ্কার নয়। বড় ও স্পষ্ট করে লিখুন, অথবা আরও কাছ থেকে ধরুন" to
                "The handwriting is not clear enough to read. Try bigger, neater writing, or move a little closer"
    }

    private fun rejectUnknown() {
        unclearTries = 0
        val (bn, en) = reasonText(Why.UNKNOWN_LANGUAGE)
        val mySession = session
        message(bn, en) { if (mySession == session) waitForNewPage() }
    }

    // Tell the person exactly what is wrong. Fixable problems get 2 automatic retries;
    // on the third failure the person decides: try again, or go back to the assistance menu.
    private fun failed(read: PageRead, kind: PageKind) {
        val why = whyFailed(read, kind)
        Log.d(tag, "Could not read: $why")
        val mySession = session
        val (bn, en) = reasonText(why)
        if (why == Why.UNKNOWN_LANGUAGE) {
            unclearTries = 0
            message(bn, en) { if (mySession == session) waitForNewPage() }
        } else if (++unclearTries < 3) {
            message("$bn। আবার চেষ্টা করছি", "$en. I will try again") { if (mySession == session) scan() }
        } else {
            unclearTries = 0
            askRetry("$bn। ", "$en. ", mySession)
        }
    }


    // ---------- Reading aloud ----------
    private fun accept(text: String, textIsBangla: Boolean) {
        unclearTries = 0
        if (TextRules.samePage(text, lastText)) { waitForNewPage(); return }
        val pieces = SpeechPrep.prepare(text, textIsBangla)
        if (pieces.isEmpty()) {
            val (bn, en) = reasonText(Why.BLANK)
            val mySession = session
            message(bn, en) { if (mySession == session) waitForNewPage() }
            return
        }
        lastText = text
        readGray = latestGray
        state = State.SPEAKING
        val locale = if (textIsBangla) bnLocale else Locale.US
        if (!hasVoice(locale)) {
            lastText = ""
            message("এই ভাষার কণ্ঠ ফোনে নেই", "The voice for this language is not installed") { waitForNewPage() }
            return
        }
        Log.d(tag, "OCR TEXT: " + text.replace("\n", " / ").take(1500))
        Log.d(tag, "SPOKEN TEXT: " + pieces.joinToString(" | ") { it.text }.take(1500))
        lastPieces = pieces
        skippedPieces = 0
        speakPieces(pieces, 0, session)
    }

    // Speaks one piece in its own language, waits the pause that follows it, then the next piece
    private fun speakPieces(pieces: List<SpeechPiece>, i: Int, mySession: Int, attempt: Int = 0) {
        if (mySession != session) return
        if (i >= pieces.size) { askContinue(mySession); return }
        val piece = pieces[i]
        val locale = if (piece.bangla) bnLocale else Locale.US
        if (!hasVoice(locale)) {                       // skip a language we cannot speak
            skippedPieces++
            speakPieces(pieces, i + 1, mySession)
            return
        }
        val started = SystemClock.elapsedRealtime()
        say(piece.text, locale) {
            if (mySession == session) {
                // If the voice "finished" almost at once, it failed to speak: try the piece once more, then skip it
                val failedSpeech = SystemClock.elapsedRealtime() - started < piece.text.length * 12L
                if (failedSpeech && attempt == 0) {
                    Log.w(tag, "Voice did not speak piece $i, trying again: ${piece.text.take(40)}")
                    handler.postDelayed({ speakPieces(pieces, i, mySession, 1) }, 400)
                } else {
                    if (failedSpeech) {
                        skippedPieces++
                        Log.w(tag, "Voice could not speak piece $i, skipping it: ${piece.text.take(40)}")
                    }
                    if (piece.pauseMs > 0) handler.postDelayed({ speakPieces(pieces, i + 1, mySession) }, piece.pauseMs.toLong())
                    else speakPieces(pieces, i + 1, mySession)
                }
            }
        }
    }

    // ---------- "Continue or finish?" ----------
    private fun askContinue(mySession: Int) {
        if (mySession != session) return
        state = State.ASKING
        askTries = 0
        if (skippedPieces > 0) ask("কিছু অংশ পড়া যায়নি। ", "Some parts could not be spoken. ", mySession)
        else ask("", "", mySession)
    }

    private fun ask(prefixBn: String, prefixEn: String, mySession: Int) {
        message(
            prefixBn + "পড়া শেষ। পড়া চালিয়ে যান। সহায়তায় ফিরে যান।",
            prefixEn + "Finished reading. Now, Continue reading or Get back to assistance."
        ) {
            if (mySession == session && state == State.ASKING) {
                listenChoice(isBangla()) { choice -> onChoice(choice, mySession) }
            }
        }
    }
    private var askingRetry = false          // true while the question is "try again or go back"

    private fun askRetry(prefixBn: String, prefixEn: String, mySession: Int) {
        state = State.ASKING
        askingRetry = true
        askTries = 0
        retryPrompt(prefixBn, prefixEn, mySession)
    }

    private fun retryPrompt(prefixBn: String, prefixEn: String, mySession: Int) {
        message(
            prefixBn + "পড়া যায়নি। ১. আবার চেষ্টা করুন। ২. সহায়তায় ফিরে যান।",
            prefixEn + "Couldn't read. Try again. Go back to assistance."
        ) {
            if (mySession == session && state == State.ASKING) {
                listenChoice(isBangla()) { choice -> onChoice(choice, mySession) }
            }
        }
    }
    private fun onChoice(choice: ReadChoice, mySession: Int) {
        if (mySession != session || state != State.ASKING) return
        when (choice) {
            ReadChoice.CONTINUE -> {
                state = State.BUSY
                message("ঠিক আছে। পরের পাতা ক্যামেরার সামনে ধরুন", "Okay. Show the next page to the camera") {
                    if (mySession == session) waitForNewPage(keepReference = true)
                }
            }
            ReadChoice.FINISH -> finish()
            ReadChoice.NONE -> {
                if (++askTries < 2) {
                    ask("দুঃখিত, বুঝতে পারিনি। ", "Sorry, I didn't catch that. ", mySession)
                } else {
                    state = State.BUSY
                    message("কোনো উত্তর পাইনি। পরের পাতা দেখালে আমি পড়ব", "No answer. Show me the next page and I will read it") {
                        if (mySession == session) waitForNewPage(keepReference = true)
                    }
                }
            }
        }
    }

    // The person chose to finish: stop the camera and hand control back to the main menu
    private fun finish() {
        session++
        stopSpeech()
        stopListening()
        orientationListener.disable()
        provider?.unbindAll()
        state = State.IDLE
        onFinished()
    }
    // Volume up pressed twice: stop reading at once and go back to the assistance menu
    fun stopAndExit() = finish()

    // Volume down pressed twice: drop whatever is happening, forget the last page, and scan and read again
    fun readAgain() {
        if (state == State.IDLE || (state == State.BUSY && imageCapture == null)) return   // still starting up
        session++
        val mySession = session
        stopSpeech()
        stopListening()
        handler.removeCallbacksAndMessages(null)
        lastText = ""                  // so the same page is read again instead of skipped
        lastPieces = emptyList()
        unclearTries = 0
        skippedPieces = 0
        state = State.BUSY             // frames are ignored while the message is spoken
        message("আবার চেষ্টা করছি, কাগজটি স্থির করে ধরুন", "Trying again. Hold the page still") {
            if (mySession == session) scan()
        }
    }
    // keepReference = true: compare with the page that was just read, so turning the page is noticed even
    // while the instructions were still being spoken.
    private fun waitForNewPage(keepReference: Boolean = false) {
        if (!keepReference && (readGray == null || state != State.SPEAKING)) readGray = latestGray
        if (readGray == null) readGray = latestGray
        changedFrames = 0
        gate.reset()
        state = State.WAIT_NEW_PAGE
    }

    // Call after the person changes the voice language with a button
    fun languageChanged() {
        if (state == State.IDLE || state == State.BUSY && imageCapture == null) return
        session++
        stopSpeech()
        stopListening()
        handler.removeCallbacksAndMessages(null)
        lastText = ""
        lastPieces = emptyList()
        unclearTries = 0
        scan()
    }

    // Call from onPause: stop talking and listening, and do not carry on in the background
    fun pause() {
        if (state == State.SPEAKING || state == State.ASKING) {
            session++; stopSpeech(); stopListening()
            handler.removeCallbacksAndMessages(null)
            waitForNewPage()
        }
    }

    // Call from onDestroy (or after finishing)
    fun release() {
        session++
        state = State.IDLE
        handler.removeCallbacksAndMessages(null)
        orientationListener.disable()
        provider?.unbindAll()
        ocr.cancel()
        ocrExecutor.execute { ocr.release() }
        ocrExecutor.shutdown()
        frameExecutor.shutdown()
        extra.close()
        languageId.close()
    }
}