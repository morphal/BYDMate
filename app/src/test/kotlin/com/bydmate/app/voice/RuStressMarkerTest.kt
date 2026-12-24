package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RuStressMarkerTest {

    @get:Rule val tmp = TemporaryFolder()

    /** Writes stress.tsv bytewise-sorted by wordform, like the real archive. */
    private fun writeDict(entries: List<Pair<String, Int>>): File {
        val file = tmp.newFile("stress.tsv")
        val sorted = entries.sortedBy { it.first }
        file.writeText(sorted.joinToString("\n") { "${it.first}\t${it.second}" }, Charsets.UTF_8)
        return file
    }

    // --- (a) dictionary word gets '+' before the correct vowel, case and punctuation preserved ---

    @Test
    fun `mark inserts plus before the dictionary stressed vowel preserving case and punctuation`() {
        val dict = writeDict(listOf("малина" to 2, "слово" to 1))
        val marker = RuStressMarker { dict }
        marker.load()
        assertEquals("Мал+ина!", marker.mark("Малина!"))
        assertEquals("сл+ово", marker.mark("слово"))
    }

    // --- (b) yo-words, single-vowel words, out-of-dictionary words, latin/digits unchanged ---

    @Test
    fun `mark leaves yo words, single-vowel words, unknown words and non-cyrillic runs unchanged`() {
        val dict = writeDict(listOf("малина" to 2))
        val marker = RuStressMarker { dict }
        marker.load()
        assertEquals("ёлка", marker.mark("ёлка")) // contains ё -- always skipped
        assertEquals("Ёлка", marker.mark("Ёлка")) // uppercase Ё too
        assertEquals("кот", marker.mark("кот")) // single vowel
        assertEquals("неизвестноеслово", marker.mark("неизвестноеслово")) // not in dictionary
        assertEquals("Tesla 3000", marker.mark("Tesla 3000")) // latin/digits pass through
        assertEquals("мал+ина+", marker.mark("мал+ина+")) // already marked -- idempotent
    }

    // --- (c) mark() before load()/with a missing file returns text unchanged ---

    @Test
    fun `mark returns text unchanged before load`() {
        val dict = writeDict(listOf("малина" to 2))
        val marker = RuStressMarker { dict }
        // load() deliberately not called
        assertEquals("Малина", marker.mark("Малина"))
    }

    @Test
    fun `mark returns text unchanged when the dictionary file is missing`() {
        val marker = RuStressMarker { null }
        marker.load()
        assertEquals("Малина", marker.mark("Малина"))
    }

    @Test
    fun `load can retry after the dictionary appears later`() {
        val file = File(tmp.root, "stress.tsv")
        val marker = RuStressMarker { file.takeIf { it.isFile } }
        marker.load()
        assertEquals("Малина", marker.mark("Малина"))

        file.writeText("малина\t2", Charsets.UTF_8)
        marker.load()

        assertEquals("Мал+ина", marker.mark("Малина"))
    }

    // --- release with the engine ---

    @Test
    fun `release drops the dictionary and a later load brings it back`() {
        val dict = writeDict(listOf("малина" to 2))
        val marker = RuStressMarker { dict }
        marker.load()
        marker.release()
        assertFalse(marker.isLoadedForTest())
        assertEquals("Малина", marker.mark("Малина"))

        marker.load()
        assertEquals("Мал+ина", marker.mark("Малина"))
    }

    @Test
    fun `a release landing while the file is read leaves nothing resident`() {
        val dict = writeDict(listOf("малина" to 2))
        lateinit var marker: RuStressMarker
        // The provider runs inside load(), between its start and the publish.
        marker = RuStressMarker { dict.also { marker.release() } }
        marker.load()
        assertFalse(marker.isLoadedForTest())
    }

    // --- (d) binary search finds the first and last line of the dictionary ---

    @Test
    fun `find locates the first and last dictionary line`() {
        val entries = listOf("яблоко" to 2, "апельсин" to 3, "банан" to 1, "вишня" to 2)
        val sorted = entries.sortedBy { it.first }
        val bytes = sorted.joinToString("\n") { "${it.first}\t${it.second}" }.toByteArray(Charsets.UTF_8)
        val lineStarts = RuStressMarker.lineStarts(bytes)
        assertEquals(entries.size, lineStarts.size)
        assertEquals(sorted.first().second, RuStressMarker.find(bytes, lineStarts, sorted.first().first))
        assertEquals(sorted.last().second, RuStressMarker.find(bytes, lineStarts, sorted.last().first))
        assertEquals(-1, RuStressMarker.find(bytes, lineStarts, "нетслова"))
    }
}
