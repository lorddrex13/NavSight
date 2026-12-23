package com.nightowls.navsight

enum class PageKind { BANGLA, LATIN, UNKNOWN, UNCLEAR, NO_TEXT }
enum class LatinKind { ENGLISH, UNKNOWN, UNCLEAR }

/** Plain text decisions (no Android code here, so they are easy to test). */
object TextRules {
    const val MIN_CONFIDENCE = 55     // starting value: tune with real pages
    private const val MIN_LETTERS = 15

    // First decision: which writing system did OCR find?
    fun pageKind(text: String, confidence: Int, minConfidence: Int = MIN_CONFIDENCE): PageKind {
        var bangla = 0
        var latin = 0
        var other = 0
        var assamese = 0
        for (c in text) {
            when {
                c in 'ঀ'..'৿' -> {
                    // count letters and vowel signs, not Bangla digits or symbols
                    if (c.isLetter() || c in 'ঁ'..'ঃ' || c in '়'..'ৗ') bangla++
                    if (c == 'ৰ' || c == 'ৱ') assamese++   // letters used by Assamese, not Bangla
                }
                c.isLetter() && (c.code < 0x250) -> latin++
                c.isLetter() -> other++
            }
        }
        val total = bangla + latin + other
        // A short but very clear text (a sign, a word) is fine; short and shaky text is just noise
        val minLetters = if (confidence >= 70) 3 else MIN_LETTERS
        if (total < minLetters) return PageKind.NO_TEXT
        if (confidence < minConfidence) return PageKind.UNCLEAR
        // Tesseract's Bangla model often writes র as ৰ and ব as ৱ (SpeechPrep turns them back), so a few of
        // them are normal on a Bangla page. Only a page that is mostly these letters is called "unknown".
        if (assamese >= 12 && assamese * 100 >= bangla * 20) return PageKind.UNKNOWN
        if (other > total * 0.3) return PageKind.UNKNOWN
        return if (bangla >= latin) PageKind.BANGLA else PageKind.LATIN
    }

    // Second decision for Latin letters. `guesses` = (language code, confidence 0..1) from ML Kit.
    fun latinKind(guesses: List<Pair<String, Float>>, letters: Int = 100): LatinKind {
        val english = guesses.firstOrNull { it.first == "en" }?.second ?: 0f
        val best = guesses.filter { it.first != "und" }.maxByOrNull { it.second }
        return when {
            english >= 0.5f -> LatinKind.ENGLISH
            best != null && best.first != "en" && best.second >= 0.7f -> LatinKind.UNKNOWN
            letters < 30 && english >= 0.15f -> LatinKind.ENGLISH   // very short text: language check is unsure
            else -> LatinKind.UNCLEAR
        }
    }

    // True when two OCR results are almost certainly the same page (OCR varies a little each time)
    fun samePage(a: String, b: String): Boolean {
        fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.length > 1 }.toSet()
        val x = words(a)
        val y = words(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return (x intersect y).size.toDouble() / (x union y).size >= 0.7
    }

    // Cuts text into short pieces, at sentence ends where possible
    fun splitForSpeech(text: String, maxLen: Int = 300): List<String> {
        val flat = text.replace("\r", "").replace(Regex("(?<!\n)\n(?!\n)"), " ")
        val sentences = flat.split(Regex("(?<=[।.?!])\\s+|\n{2,}"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = ArrayList<String>()
        var current = ""
        for (sentence in sentences) {
            var s = sentence
            if (current.isNotEmpty() && current.length + s.length + 1 > maxLen) {
                chunks.add(current)
                current = ""
            }
            while (s.length > maxLen) {          // very long sentence: cut at a space
                val cut = s.lastIndexOf(' ', maxLen).let { if (it <= 0) maxLen else it }
                chunks.add(s.substring(0, cut).trim())
                s = s.substring(cut).trim()
            }
            current = if (current.isEmpty()) s else "$current $s"
        }
        if (current.isNotEmpty()) chunks.add(current)
        return chunks
    }
}