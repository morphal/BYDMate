package com.bydmate.app.voice

import android.util.Log
import java.io.File

/** Dictionary-based Russian stress marking for the offline VITS_MULTI voices: '+' before the
 *  stressed vowel (the model reads '+' as a stress marker, tokens.txt id 40).
 *
 *  Backed by stress.tsv shipped inside the voice archive -- format "wordform<TAB>N", lowercase,
 *  N = 1-based index of the stressed vowel, bytewise-sorted, UTF-8, ~529k lines / ~10 MB. Loaded
 *  as one ByteArray (whole file) + IntArray of line-start offsets and looked up via binary
 *  search over the raw UTF-8 bytes -- no HashMap, no per-entry String allocation; the file is
 *  too large for that to be free.
 *
 *  The dictionary lives as long as the engine that reads it: [load] runs on the tts worker when
 *  such an engine is created, so even the first reply is marked, and [release] drops it with the
 *  engine. [mark] only reads the (volatile) loaded snapshot: it returns the text unchanged without
 *  one, also when the file is missing or unreadable (fail-soft, like the rest of the TTS tract). */
class RuStressMarker(private val dictFile: () -> File?) {

    enum class Style { PLUS }

    @Volatile private var dictionary: Dictionary? = null
    private var releases = 0 // guarded by this

    /** Loads the dictionary on the calling thread; no-op when loaded. A later call retries a
     *  missing or failed one. A [release] that lands while the file is being read wins. */
    fun load() {
        val releasesBefore = synchronized(this) {
            if (dictionary != null) return
            releases
        }
        try {
            val file = dictFile() ?: return
            val bytes = file.readBytes()
            val loaded = Dictionary(bytes, lineStarts(bytes))
            synchronized(this) { if (releases == releasesBefore) dictionary = loaded }
        } catch (t: Throwable) {
            Log.w(TAG, "failed to load stress dictionary", t)
        }
    }

    @Synchronized
    fun release() {
        releases++
        dictionary = null
    }

    /** Whether a dictionary is resident, so [mark] really marks. */
    internal fun isLoaded(): Boolean = dictionary != null

    fun mark(text: String, style: Style = Style.PLUS): String {
        val dict = dictionary ?: return text
        val out = StringBuilder(text.length + 8)
        var i = 0
        while (i < text.length) {
            if (isWordChar(text[i])) {
                var j = i + 1
                while (j < text.length && isWordChar(text[j])) j++
                out.append(markWord(dict, text.substring(i, j), style))
                i = j
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun markWord(dict: Dictionary, word: String, style: Style): String {
        if (word.any { it == '+' || it == 'ё' || it == 'Ё' }) return word
        val vowelPositions = word.indices.filter { isVowel(word[it]) }
        if (vowelPositions.size <= 1) return word
        val n = find(dict.bytes, dict.lineStarts, word.lowercase())
        if (n < 1 || n > vowelPositions.size) return word
        val at = vowelPositions[n - 1]
        return when (style) {
            Style.PLUS -> word.substring(0, at) + "+" + word.substring(at)
        }
    }

    private class Dictionary(val bytes: ByteArray, val lineStarts: IntArray)

    companion object {
        private const val TAG = "RuStressMarker"
        private const val TAB: Byte = '\t'.code.toByte()
        private const val NEWLINE: Byte = '\n'.code.toByte()
        private const val VOWELS = "аеиоуыэюя"

        private fun isWordChar(c: Char) = c == '+' || c == 'ё' || c == 'Ё' || c in 'а'..'я' || c in 'А'..'Я'

        private fun isVowel(c: Char) = c.lowercaseChar() in VOWELS

        /** Line-start byte offsets: 0, plus the byte right after every '\n' that is not the
         *  file's trailing newline (no phantom empty final line). */
        internal fun lineStarts(bytes: ByteArray): IntArray {
            if (bytes.isEmpty()) return IntArray(0)
            // Counted first: a growing list of ~529k boxed offsets would cost more than the file,
            // and this now runs ahead of the first reply.
            var count = 1
            for (i in 0 until bytes.size - 1) if (bytes[i] == NEWLINE) count++
            val starts = IntArray(count)
            var next = 1
            for (i in 0 until bytes.size - 1) if (bytes[i] == NEWLINE) starts[next++] = i + 1
            return starts
        }

        /** Binary search over [lineStarts] for the line whose key (bytes up to the first tab)
         *  equals [key]; returns its N value, or -1 if not found. */
        internal fun find(bytes: ByteArray, lineStarts: IntArray, key: String): Int {
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            var lo = 0
            var hi = lineStarts.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = compareKey(bytes, lineStarts[mid], keyBytes)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return parseValue(bytes, lineStarts[mid])
                }
            }
            return -1
        }

        /** Compares the dictionary line starting at [lineStart] (its key, up to the first tab)
         *  against [key] byte by byte -- no substring/String allocation per comparison. */
        private fun compareKey(bytes: ByteArray, lineStart: Int, key: ByteArray): Int {
            var i = lineStart
            var j = 0
            while (i < bytes.size && bytes[i] != TAB && j < key.size) {
                val diff = (bytes[i].toInt() and 0xFF) - (key[j].toInt() and 0xFF)
                if (diff != 0) return diff
                i++; j++
            }
            val lineKeyEnded = i >= bytes.size || bytes[i] == TAB
            val keyEnded = j >= key.size
            return when {
                lineKeyEnded && keyEnded -> 0
                lineKeyEnded -> -1
                else -> 1
            }
        }

        /** Parses the ASCII digits after the tab on the line starting at [lineStart]. */
        private fun parseValue(bytes: ByteArray, lineStart: Int): Int {
            var i = lineStart
            while (i < bytes.size && bytes[i] != TAB) i++
            i++
            var n = 0
            while (i < bytes.size && bytes[i] != NEWLINE) {
                val d = bytes[i] - '0'.code.toByte()
                if (d in 0..9) n = n * 10 + d
                i++
            }
            return n
        }
    }
}
