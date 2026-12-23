package com.nightowls.navsight

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.abs

enum class Lang { BANGLA, ENGLISH }

//Offline speech recognition for Bangla and English with sherpa-onnx
class OfflineVoice(private val context: Context) {

    private val tag = "NavSight"
    private val main = Handler(Looper.getMainLooper())
    private val sampleRate = 16000

    private val recognizers = ConcurrentHashMap<Lang, OnlineRecognizer>()
    private val skipped = ConcurrentHashMap.newKeySet<Lang>()     // models we decided we do not need
    @Volatile private var generation = 0      // changes when a listening session must stop
    @Volatile private var worker: Thread? = null
    @Volatile private var released = false

    // ---------- Model files (folders inside app/src/main/assets) ----------
    private fun modelConfig(lang: Lang): OnlineModelConfig = when (lang) {
        Lang.BANGLA -> {
            val dir = "sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09"
            OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$dir/encoder.onnx",
                    decoder = "$dir/decoder.onnx",
                    joiner = "$dir/joiner.onnx",
                ),
                tokens = "$dir/tokens.txt",
                modelType = "zipformer2",
                numThreads = 2,
            )
        }
        Lang.ENGLISH -> {
            val dir = "sherpa-onnx-streaming-zipformer-en-2023-06-26"
            OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$dir/encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                    decoder = "$dir/decoder-epoch-99-avg-1-chunk-16-left-128.onnx",
                    joiner = "$dir/joiner-epoch-99-avg-1-chunk-16-left-128.onnx",
                ),
                tokens = "$dir/tokens.txt",
                modelType = "zipformer2",
                numThreads = 2,
            )
        }
    }

    private fun recognizerConfig(lang: Lang) = OnlineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
        modelConfig = modelConfig(lang),
        // When does the recogniser decide the person has finished?
        endpointConfig = EndpointConfig(
            rule1 = EndpointRule(false, 6.0f, 0.0f),    // nothing said for 6 s: give up (time to answer)
            rule2 = EndpointRule(true, 1.2f, 0.0f),     // said something, then 1.2 s of silence: done
            rule3 = EndpointRule(false, 0.0f, 10.0f),   // never listen longer than 10 s
        ),
        enableEndpoint = true,
        decodingMethod = "greedy_search",
    )

    fun isReady(lang: Lang): Boolean = recognizers.containsKey(lang)

    // ---------- Load the models, one after another, on a background thread ----------
    // onEach is called on the main thread for every model: (language, loaded successfully?)
    private val loading = ConcurrentHashMap.newKeySet<Lang>()      // models being loaded right now

    fun load(langs: List<Lang>, onEach: (Lang, Boolean) -> Unit) = ensure(langs, onEach)

    // Loads the models that are not loaded yet. Safe to call at any time, also after release() or unload().
    fun ensure(langs: List<Lang>, onEach: (Lang, Boolean) -> Unit) {
        released = false
        skipped.removeAll(langs.toSet())
        for (lang in langs) if (recognizers.containsKey(lang)) main.post { onEach(lang, true) }
        val todo = langs.filter { !recognizers.containsKey(it) && loading.add(it) }
        if (todo.isEmpty()) return
        thread(name = "voice-model-load") {
            for (lang in todo) {
                val ok = try {
                    val rec = OnlineRecognizer(assetManager = context.assets, config = recognizerConfig(lang))
                    if (released || lang in skipped) {
                        rec.release()
                        false
                    } else {
                        recognizers[lang] = rec
                        true
                    }
                } catch (e: Throwable) {
                    Log.e(tag, "Could not load the $lang model", e)
                    false
                }
                loading.remove(lang)
                main.post { onEach(lang, ok) }
            }
        }
    }

    // ---------- Listen once ----------
    // Opens the microphone and decodes the audio with every language in `langs` that is loaded.
    // Calls onResult exactly once (main thread) with the non-empty texts, one per language
    // (an empty list means nothing was said). onFail is called if the microphone cannot be opened.
    fun listen(langs: List<Lang>, onResult: (List<String>) -> Unit, onFail: () -> Unit) {
        val active = langs.mapNotNull { l -> recognizers[l]?.let { r -> Pair(l, r) } }
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (active.isEmpty() || !hasMic) {
            main.post { onFail() }
            return
        }

        val myGeneration = ++generation                // makes any older session stop
        worker?.let { try { it.join(400) } catch (e: InterruptedException) {} }   // let it release the mic

        worker = thread(name = "voice-listen") {
            var texts: List<String> = emptyList()
            var ok = true
            var audio: AudioRecord? = null
            val streams = ArrayList<OnlineStream>()
            try {
                for (pair in active) streams.add(pair.second.createStream())

                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                audio = AudioRecord(
                    MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, sampleRate)        // buffer size in bytes (at least 0.5 s)
                )
                if (audio.state != AudioRecord.STATE_INITIALIZED) error("Microphone could not be opened")
                audio.startRecording()

                val chunk = ShortArray(sampleRate / 10)  // 0.1 s per read
                val startedAt = SystemClock.elapsedRealtime()
                while (generation == myGeneration) {
                    val n = audio.read(chunk, 0, chunk.size)
                    if (n <= 0) break
                    val samples = FloatArray(n) { chunk[it] / 32768.0f }
                    var endpoint = false
                    for (i in active.indices) {
                        val rec = active[i].second
                        val stream = streams[i]
                        stream.acceptWaveform(samples, sampleRate)
                        while (rec.isReady(stream)) rec.decode(stream)
                        if (rec.isEndpoint(stream)) endpoint = true      // finished speaking, or nothing said
                    }
                    if (endpoint) break
                    if (SystemClock.elapsedRealtime() - startedAt > 12_000) break   // safety net
                }

                if (generation == myGeneration) {
                    // Flush the last words: add 0.66 s of silence, then finish the streams
                    val tail = FloatArray(sampleRate * 2 / 3)
                    val found = ArrayList<String>()
                    for (i in active.indices) {
                        val rec = active[i].second
                        val stream = streams[i]
                        stream.acceptWaveform(tail, sampleRate)
                        stream.inputFinished()
                        while (rec.isReady(stream)) rec.decode(stream)
                        val text = rec.getResult(stream).text.trim()
                        if (text.isNotEmpty()) found.add(text)
                    }
                    texts = found
                }
            } catch (e: Throwable) {
                Log.e(tag, "Listening failed", e)
                ok = false
            } finally {
                try { audio?.stop() } catch (e: Throwable) {}
                try { audio?.release() } catch (e: Throwable) {}
                for (s in streams) { try { s.release() } catch (e: Throwable) {} }
            }

            if (generation == myGeneration) {
                Log.d(tag, "Heard: $texts ok=$ok")
                main.post { if (ok) onResult(texts) else onFail() }
            }
        }
    }

    // Stops a listening session that is running (the microphone is released within a fraction of a second)
    fun stop() {
        generation++
    }

    // Frees one model and its memory, for example the language the person did not choose.
    // Only call it when no listening session is running.
    fun unload(lang: Lang) {
        skipped.add(lang)
        recognizers.remove(lang)?.release()
    }

    // Frees everything (call when the voice questions are finished, and in onDestroy)
    fun release() {
        released = true
        generation++
        worker?.let { try { it.join(800) } catch (e: InterruptedException) {} }
        for (rec in recognizers.values) { try { rec.release() } catch (e: Throwable) {} }
        recognizers.clear()
    }
}

/*
 * Helpers to match what the person said against the expected answers. Works for Bangla and English.
 */
object BanglaText {

    // NFC makes the same Bangla letter always have the same code (the model writes ড় as one character,
    // while a typed "ড়" can be two), and we drop invisible joiner characters.
    private fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFC)
            .replace("\u200c", "").replace("\u200d", "")
            .lowercase(Locale.ROOT)

    // Builds a set of normalised keywords
    fun prep(vararg keywords: String): Set<String> = keywords.map { norm(it) }.toSet()

    // Splits a sentence into words (\p{M} keeps Bangla vowel signs inside their words)
    fun words(text: String): List<String> =
        norm(text).split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }

    // True if any spoken word is one of the keywords. Longer words may differ by one letter,
    // because a small speech model often gets one letter wrong. Short words must match exactly.
    fun hit(words: List<String>, keywords: Set<String>): Boolean =
        words.any { w ->
            w in keywords || (w.length >= 4 && keywords.any { k ->
                k.length >= 4 && abs(w.length - k.length) <= 1 && editDistance(w, k) <= 1
            })
        }

    private fun editDistance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }
}