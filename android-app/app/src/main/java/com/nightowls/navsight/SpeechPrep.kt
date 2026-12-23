package com.nightowls.navsight

import java.text.Normalizer

// One piece to speak: its text, which voice to use, and how long to stay silent after it
data class SpeechPiece(val text: String, val bangla: Boolean, val pauseMs: Int)

/*
 * Turns raw OCR text into clean pieces for the voice. No Android code here, so it is easy to test.
 *  - removes bullets and symbols (the voice used to say strange sounds for them)
 *  - finds titles and gives them a pause after
 *  - fixes common Bangla OCR junk, and speaks each language run with its own voice
 */
object SpeechPrep {
    // Pauses (milliseconds). Change these to make the reading faster or slower.
    const val PAUSE_TITLE = 900
    const val PAUSE_BEFORE_TITLE = 600
    const val PAUSE_PARAGRAPH = 600
    const val PAUSE_BULLET = 450
    const val PAUSE_CHUNK = 0

    // true  = every word is read, in the order of the page: English words inside a Bangla page (and the
    //         reverse) are spoken by their own voice, with a small break at each voice change.
    // false = one voice for the whole page. Words of the other language are LEFT OUT (do not use for mixed pages).
    const val SWITCH_VOICES = true

    private const val MAX_PIECE = 300       // the phone voice can fail on very long pieces

    private enum class Kind { TITLE, BULLET, BODY }
    private class Block(val kind: Kind, var text: String)

    // Bullet marks that OCR sees as real symbols
    private const val BULLET_CHARS = "•●○◦■□▪▫‣⁃◆◇➢➤➔➜►▶▸❖✓✔✗✘★☆·∙●■-–—*+>»"
    // Things OCR often reads a round bullet as (only counted when alone at the start of a line)
    private val ocrBulletWords = setOf("e", "o", "O", "©", "®", "°", "«", "@", "¢", "ο", "০", "୦")

    // ---------------------------------------------------------------- public

    fun prepare(rawText: String, pageIsBangla: Boolean): List<SpeechPiece> {
        val text = normalise(rawText)
        val blocks = toBlocks(text)
        val pieces = ArrayList<SpeechPiece>()
        for (block in blocks) {
            val cleaned = cleanLine(block.text, pageIsBangla)
            if (cleaned.none { it.isLetterOrDigit() }) continue
            val runs = splitByLanguage(cleaned, pageIsBangla)
            if (runs.isEmpty()) continue
            val pause = when (block.kind) {
                Kind.TITLE -> PAUSE_TITLE
                Kind.BULLET -> PAUSE_BULLET
                Kind.BODY -> PAUSE_PARAGRAPH
            }
            if (block.kind == Kind.TITLE && pieces.isNotEmpty()) {
                val last = pieces.removeAt(pieces.size - 1)
                pieces.add(last.copy(pauseMs = maxOf(last.pauseMs, PAUSE_BEFORE_TITLE)))
            }
            runs.forEachIndexed { index, run ->
                val parts = TextRules.splitForSpeech(run.second, MAX_PIECE)
                parts.forEachIndexed { pi, part ->
                    val lastPart = index == runs.size - 1 && pi == parts.size - 1
                    // between two runs of one sentence: no extra silence
                    val gap = if (lastPart) pause else if (pi == parts.size - 1) 0 else PAUSE_CHUNK
                    pieces.add(SpeechPiece(part, run.first, gap))
                }
            }
        }
        return pieces
    }

    // ---------------------------------------------------------------- step 1: normalise

    fun normalise(raw: String): String {
        var s = Normalizer.normalize(raw, Normalizer.Form.NFC)
        // invisible characters are read as strange sounds by some voices
        s = s.replace(Regex("[\\u200B-\\u200D\\u2060\\uFEFF\\u00AD]"), "")
        s = s.replace('\u00A0', ' ').replace("\r", "")
        s = s.replace('ৰ', 'র').replace('ৱ', 'ব')      // Assamese look-alikes that OCR sometimes gives
        s = s.replace('’', '\'').replace('‘', '\'').replace('“', '"').replace('”', '"')
        return s
    }

    // ---------------------------------------------------------------- step 2: lines -> blocks

    private fun toBlocks(text: String): List<Block> {
        val lines = text.split("\n").map {
            // OCR often writes the Bangla full stop as | or I at the end of a line
            it.trim().replace(Regex("(?<=[ঀ-৿])\\s*[|¦I]$"), "।")
        }
        val blocks = ArrayList<Block>()
        var lastWasBullet = false
        var body: StringBuilder? = null

        fun flushBody() {
            val b = body ?: return
            blocks.add(Block(Kind.BODY, b.toString().trim()))
            body = null
        }

        for ((i, line) in lines.withIndex()) {
            if (line.isEmpty()) {
                // A blank line only ends a paragraph if the sentence is finished. OCR sometimes puts a blank
                // line between every printed line: carrying on avoids a pause in the middle of a sentence.
                val open = body
                if (open != null && endsSentence(open.toString())) flushBody()
                lastWasBullet = false
                continue
            }
            val bullet = bulletText(line)
            if (bullet != null) {
                flushBody()
                blocks.add(Block(Kind.BULLET, bullet))
                lastWasBullet = true
                continue
            }
            val prevBlank = i == 0 || lines[i - 1].isEmpty()
            val nextBlank = i == lines.size - 1 || lines[i + 1].isEmpty()
            val nextLine = lines.getOrNull(i + 1).orEmpty()
            val firstLine = lines.take(i).all { it.isEmpty() }
            if (body == null && !lastWasBullet && isTitle(line, prevBlank, nextBlank, firstLine, nextLine)) {
                blocks.add(Block(Kind.TITLE, line))
                continue
            }
            if (lastWasBullet && body == null) {
                // a wrapped bullet: this line continues the bullet above
                val last = blocks.last()
                last.text = joinLines(last.text, line)
                continue
            }
            val b = body
            if (b == null) body = StringBuilder(line) else body = StringBuilder(joinLines(b.toString(), line))
        }
        flushBody()
        return blocks
    }

    private fun endsSentence(text: String): Boolean {
        val t = text.trimEnd().trimEnd('"', '\'', ')', '”', '’')
        return t.isNotEmpty() && t.last() in ".?!।:"
    }

    private fun joinLines(a: String, b: String): String {
        // "exam-" + "ple" -> "example"
        if (a.length > 2 && a.endsWith("-") && a[a.length - 2].isLetter() && b.isNotEmpty() && b[0].isLowerCase())
            return a.dropLast(1) + b
        return "$a $b"
    }

    // Returns the text after the bullet mark, or null if the line is not a bullet
    private fun bulletText(line: String): String? {
        val first = line[0]
        if (first in BULLET_CHARS && line.length > 1 && (line[1] == ' ' || first !in "-–—*+>»")) {
            val rest = line.drop(1).trim()
            // a dash glued to a word (-5, -text) is not a bullet, but "•text" is
            if (first in "-–—*+>»" && line[1] != ' ') return null
            return if (rest.isEmpty()) null else rest
        }
        val sp = line.indexOf(' ')
        if (sp > 0) {
            val word = line.substring(0, sp)
            if (word in ocrBulletWords) {
                val rest = line.substring(sp + 1).trim()
                if (rest.length >= 2 && rest.any { it.isLetter() }) return rest
            }
            // 1.  1)  (1)  a)  ক)  ১।  -> keep the number or letter, drop the mark
            val m = Regex("^\\(?([0-9০-৯]{1,3}|[A-Za-z]|[ক-হ])[.)।]\\s+(.+)$").find(line)
            if (m != null) return "${m.groupValues[1]}, ${m.groupValues[2]}"
        }
        return null
    }

    private fun isTitle(line: String, prevBlank: Boolean, nextBlank: Boolean, firstLine: Boolean, nextLine: String): Boolean {
        val words = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 9 || line.length > 70) return false
        // a full stop in the middle means this is a sentence, not a title
        if (Regex("[.?!।]\\s+\\S").containsMatchIn(line)) return false
        val last = line.last()
        val endsSentence = last in ".,;।"
        val letters = line.filter { it.isLetter() }
        if (letters.length < 2) return false
        val latin = letters.filter { it.code < 0x250 }
        val allCaps = latin.length >= 3 && latin.length == letters.length && latin.all { it.isUpperCase() }
        if (allCaps && !endsSentence) return true
        if (endsSentence) return false
        if (last == ':' ) return true
        if (prevBlank && nextBlank) return true
        if (firstLine && words.size <= 8 && (nextBlank || nextLine.length > line.length)) return true
        val titleCase = latin.length == letters.length && words.all { w -> !w[0].isLetter() || w[0].isUpperCase() || w.length <= 3 }
        return titleCase && prevBlank && words.size <= 6
    }

    // ---------------------------------------------------------------- step 3: clean one line

    private fun isMark(c: Char) = Character.getType(c).let {
        it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt()
    }

    private fun isVowelSign(c: Char) = c in 'া'..'ৌ'

    fun cleanLine(line: String, pageIsBangla: Boolean): String {
        var s = line
        // OCR often writes the Bangla full stop as | or I at the end of a line
        s = s.replace(Regex("(?<=[ঀ-৿])\\s*[|¦I]\\s*$"), "।")
        s = s.replace(Regex("৳\\s*([0-9০-৯][0-9০-৯,.]*)"), "$1 টাকা")
        s = s.replace(Regex("(?<=\\p{L})/(?=\\p{L})"), " ")
        s = s.replace(Regex("\\s[-–—]\\s"), ", ")
        s = s.replace("&", if (pageIsBangla) " এবং " else " and ")
        s = s.replace("%", if (pageIsBangla) " শতাংশ " else " percent ")
        s = s.replace("=", if (pageIsBangla) " সমান " else " equals ")
        // keep only what a voice can say: letters, marks, digits and a few punctuation marks
        val keep = StringBuilder()
        for (c in s) {
            when {
                c.isLetterOrDigit() -> keep.append(c)
                isMark(c) -> keep.append(c)
                c in ".,;:!?'-।" -> keep.append(c)
                c == '(' || c == ')' -> keep.append(", ")
                c == '"' -> {}
                c.isWhitespace() -> keep.append(' ')
                else -> keep.append(' ')      // bullets, arrows, boxes, | _ ~ ^ and so on
            }
        }
        s = keep.toString()
        s = s.replace(Regex("\\s+([,.;:!?।])"), "$1")
        s = s.replace(Regex("([,.;:!?।])\\1+"), "$1")
        s = s.replace(Regex(",\\s*,"), ",")
        s = s.replace(Regex("^[\\s,.;:\\-]+"), "")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    // ---------------------------------------------------------------- step 4: language runs

    /** Splits the line into runs, each with its own language. Pair = (isBangla, text). */
    fun splitByLanguage(line: String, pageIsBangla: Boolean): List<Pair<Boolean, String>> {
        val runs = ArrayList<Pair<Boolean, String>>()
        val shout = isShoutingLine(line)
        var currentLang = pageIsBangla
        val current = StringBuilder()

        fun flush() {
            val t = current.toString().trim()
            if (t.any { it.isLetterOrDigit() }) runs.add(currentLang to t)
            current.setLength(0)
        }

        for (token in line.split(' ').filter { it.isNotEmpty() }) {
            val bn = token.count { it in 'ঀ'..'৿' && it.isLetter() }
            val lat = token.count { it.isLetter() && it.code < 0x250 }
            val tokenLang: Boolean?
            var clean = token
            when {
                bn == 0 && lat == 0 -> tokenLang = null                 // numbers and punctuation follow the run
                bn >= lat -> { tokenLang = true; clean = fixBanglaToken(token) }
                else -> { tokenLang = false; clean = fixLatinToken(token, shout) }
            }
            // One voice for the whole page: leave out words of the other language
            if (!SWITCH_VOICES && tokenLang != null && tokenLang != pageIsBangla) continue
            // Drop OCR noise: stray single letters or consonant clumps in the "other" language
            if (tokenLang == false && pageIsBangla && !looksLikeEnglishWord(clean)) continue
            if (tokenLang == true && !pageIsBangla && bn < 2) continue
            if (clean.isEmpty() || (tokenLang != null && clean.none { it.isLetter() })) continue
            if (tokenLang != null && tokenLang != currentLang) {
                flush()
                currentLang = tokenLang
            }
            // A number written in Bangla digits (১৯৮২, ২০০) belongs to the Bangla voice, even after an English word
            if (tokenLang == null && token.any { it in '০'..'৯' } && !currentLang) {
                flush()
                currentLang = true
            }
            val withDigits = convertDigits(clean, currentLang)
            if (current.isNotEmpty()) current.append(' ')
            current.append(withDigits)
        }
        flush()
        return runs
    }

    // Capital letters in these are read as words, not spelled (TO -> to). AI, USA, SMS stay as they are.
    private val commonShortWords = setOf("to", "of", "in", "on", "at", "it", "is", "an", "as", "be", "by", "or", "if", "so",
        "the", "and", "for", "are", "not", "you", "all", "can", "how", "why", "our", "who", "was", "has", "but")

    // Units are spoken as words (KHz -> kilohertz), because a voice may skip or spell the short form
    private val unitWords = mapOf("khz" to "kilohertz", "mhz" to "megahertz", "ghz" to "gigahertz", "hz" to "hertz",
        "kb" to "kilobytes", "mb" to "megabytes", "gb" to "gigabytes", "tb" to "terabytes",
        "kbps" to "kilobits per second", "mbps" to "megabits per second", "gbps" to "gigabits per second")

    // A whole line in capital letters is a heading: some voices spell it letter by letter
    private fun isShoutingLine(line: String): Boolean {
        val latin = line.filter { it.isLetter() && it.code < 0x250 }
        val bn = line.count { it in 'ঀ'..'৿' && it.isLetter() }
        return bn == 0 && latin.length >= 8 && latin.all { it.isUpperCase() }
    }

    private fun looksLikeEnglishWord(w: String): Boolean {
        val letters = w.filter { it.isLetter() }
        if (letters.length < 2) return false
        if (letters.length <= 6 && letters.all { it.isUpperCase() }) return true      // BD, SMS, NASA
        if (letters.lowercase() in unitWords) return true                              // KHz, MHz
        if (letters.length <= 6 && letters.count { it.isUpperCase() } >= 2) return true // GHz, GBps and other short forms
        if (letters.length < 3) return letters.lowercase() in setOf("is", "to", "in", "of", "on", "at", "it", "we", "he", "me", "my", "no", "ok", "or", "an", "as", "be", "by", "do", "go", "if", "so", "up", "us")
        return letters.any { it.lowercaseChar() in "aeiouy" }
    }

    private fun fixLatinToken(token: String, shout: Boolean): String {
        var t = token.filter { !(it in 'ঀ'..'৿') }          // stray Bangla marks inside an English word
        val core = t.trimEnd('.', ',', ';', ':', '!', '?', '\'', '-', '।')
        unitWords[core.lowercase()]?.let { return it + t.substring(core.length) }
        val letters = t.filter { it.isLetter() }
        // THIS -> This, but only in a heading written in capitals. In a normal sentence an all-capital word
        // (FDMA, UMTS, GPRS) is an abbreviation and must stay as it is, so that the voice spells it.
        if (shout && letters.length >= 4 && letters.all { it.isUpperCase() })
            t = t.lowercase().replaceFirstChar { it.uppercase() }
        else if (letters.length in 2..3 && letters.all { it.isUpperCase() } && letters.lowercase() in commonShortWords)
            t = t.lowercase()
        return t
    }

    private fun fixBanglaToken(token: String): String {
        val out = StringBuilder()
        var prev = ' '
        for (c in token) {
            if (c in 'ঀ'..'৿' && isMark(c)) {
                // a sign needs a letter (or another sign) before it
                val afterLetter = prev in 'ঀ'..'৿' && prev.isLetter()
                val afterMark = prev in 'ঀ'..'৿' && isMark(prev)
                if (!afterLetter && !afterMark) continue
                if (afterMark && (c == prev || (isVowelSign(c) && isVowelSign(prev)) || c == '্')) continue
                out.append(c); prev = c
            } else if (c in 'ঀ'..'৿' || c.isDigit() || c in ".,;:!?'-।") {
                out.append(c); prev = c
            }
            // anything else (a Latin letter glued into a Bangla word) is OCR noise and is dropped
        }
        return out.toString().trimEnd('্')      // a word cannot end in a hasanta
    }

    private fun convertDigits(s: String, bangla: Boolean): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(
                when {
                    bangla && c in '0'..'9' -> '০' + (c - '0')
                    !bangla && c in '০'..'৯' -> '0' + (c - '০')
                    else -> c
                }
            )
        }
        return sb.toString()
    }
}