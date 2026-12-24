package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The packed index against a plain HashMap built from the same expansion. */
class VoiceDictionaryCompactTest {

    /** The index as it was before packing: one list per key. */
    private class Reference(text: String, pack: VoiceLangPack) {
        val byKey = HashMap<String, MutableList<DictPhrase>>()

        init {
            VoiceDictionaryLoader(text, pack).forEachPhrase { key, nums, values, def ->
                byKey.getOrPut(key) { ArrayList() }.add(DictPhrase(nums, values, def))
            }
        }

        fun match(words: List<String>, inCompound: Boolean): ParseResult? {
            val numbers = words.mapNotNull { VoiceNormalizer.number(it) }
            val key = words.joinToString(" ") { if (VoiceNormalizer.number(it) != null) "#" else it }
            return byKey[key].orEmpty()
                .filter { !inCompound || !it.template.solo }
                .mapNotNull { it.resolve(numbers) }
                .distinct()
                .singleOrNull()
        }

        fun phrasesOf(key: String): List<Pair<String, ParseResult>> = byKey.getValue(key).flatMap { p ->
            p.tuples().mapNotNull { t -> p.resolve(t)?.let { spell(key, t) to it } }
        }

        fun conflicts(): Set<String> = byKey.flatMap { (key, list) ->
            list.flatMapIndexed { i, a ->
                list.drop(i + 1).mapNotNull { b ->
                    val shared = b.tuples().toSet()
                    a.tuples().firstOrNull { it in shared && a.resolve(it) != b.resolve(it) }?.let { t ->
                        "\"${spell(key, t)}\": line ${a.template.line} => ${a.resolve(t)}, " +
                            "line ${b.template.line} => ${b.resolve(t)}"
                    }
                }
            }
        }.toSet()

        private fun spell(key: String, numbers: List<Int>): String {
            val next = numbers.iterator()
            return key.split(' ').joinToString(" ") { if (it == "#") next.next().toString() else it }
        }
    }

    private fun assertSame(dictionary: VoiceDictionary, reference: Reference, words: List<String>) {
        for (inCompound in listOf(false, true)) {
            assertEquals(words.toString(), reference.match(words, inCompound), dictionary.match(words, inCompound))
        }
    }

    private fun compare(text: String, pack: VoiceLangPack) {
        val dictionary = VoiceDictionary.parse(text, pack)
        val reference = Reference(text, pack)

        assertEquals(reference.byKey.size, dictionary.keyCount)
        for ((key, list) in reference.byKey) {
            val parts = key.split(' ')
            for (phrase in list) {
                val samples = listOf(
                    phrase.nums.map { it.range.first },
                    phrase.nums.map { it.range.last },
                    phrase.nums.map { it.range.last + 1 },
                ).distinct()
                for (numbers in samples) {
                    val next = numbers.iterator()
                    assertSame(dictionary, reference, parts.map { if (it == "#") next.next().toString() else it })
                }
            }
            assertSame(dictionary, reference, parts.dropLast(1))
            assertSame(dictionary, reference, parts + parts.last())
            assertSame(dictionary, reference, parts.dropLast(1) + (parts.last() + "ы"))
            // Words are never empty: a one-letter last word is dropped instead of cut to nothing.
            assertSame(dictionary, reference, (parts.dropLast(1) + parts.last().dropLast(1)).filter { it.isNotEmpty() })
        }
        // Key by key in the index's order (UTF-8 bytes, unsigned): a multiset of everything at
        // once would not fit beside the rest of the suite.
        val actual = dictionary.phrases().iterator()
        val sorted = reference.byKey.keys.map { it to it.toByteArray(Charsets.UTF_8).joinToString("") { b -> "%02x".format(b) } }
            .sortedBy { it.second }
        for ((key, _) in sorted) {
            val expected = reference.phrasesOf(key)
            val got = List(expected.size) { actual.next() }
            assertEquals(key, expected.groupingBy { it }.eachCount(), got.groupingBy { it }.eachCount())
        }
        assertTrue(!actual.hasNext())
        assertEquals(reference.conflicts(), dictionary.conflicts().toSet())
    }

    private fun builtIn(pack: VoiceLangPack) = compare(
        VoiceDictionary::class.java.classLoader!!.getResourceAsStream(pack.resource)!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() },
        pack,
    )

    @Test fun `the russian pack matches the reference`() = builtIn(VoiceLangPack.RU)

    @Test fun `the english pack matches the reference`() = builtIn(VoiceLangPack.EN)

    @Test fun `the spanish pack matches the reference`() = builtIn(VoiceLangPack.ES)

    // Latin and Cyrillic keys side by side: UTF-8 bytes above 0x7F must order as unsigned.
    private val mixed = """
        range temp: 16..30
        list win: водителя => 主驾; пассажира => 副驾
        температуру {temp} => 设置温度{temp}
        solo {win} окно => {win}打开100
        открой {win} окно => {win}打开100
        открой окно => 主驾打开100
        открой окно => 车窗全开
        zoom => 车窗全开
        ёлка => 车窗全开
    """.trimIndent()

    @Test fun `number slots, solo phrases, conflicts and misses match the reference`() {
        compare(mixed, VoiceLangPack.RU)
        val d = VoiceDictionary.parse(mixed)
        assertEquals(ParseResult.Command("设置温度22"), d.match(listOf("температуру", "22")))
        assertEquals(ParseResult.Command("主驾打开100"), d.match(listOf("водителя", "окно")))
        assertNull(d.match(listOf("водителя", "окно"), inCompound = true))
        for (miss in listOf("zoom", "ёлка")) assertEquals(ParseResult.Command("车窗全开"), d.match(VoiceDictionary.words(miss)))
        for (miss in listOf("zzz", "яяяя", "ü", "窗")) assertNull(miss, d.match(listOf(miss)))
        assertTrue(d.conflicts().single().contains("открой окно"))
    }
}
