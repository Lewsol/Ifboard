// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.ifboard.WordLearner
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SentenceCorrectorTest {
    private val example = "jintianwanshangyiqichifna"
    private val expected = "今天晚上一起吃饭"

    @Before fun load() {
        val dir = File("src/main/assets/usr/share/rime-data")
        assumeTrue(File(dir, "cn_dicts/base.dict.yaml").exists())
        for (m in listOf(GlideTyping.Mode.Pinyin, GlideTyping.Mode.Flypy)) {
            if (!GlideTyping.isReady(m)) GlideTyping.loadBlocking(m) { File(dir, it).inputStream() }
        }
        TypoCorrector.resetOffsets()
        TypoCorrector.setModeForTest(GlideTyping.Mode.Pinyin)
    }

    @After fun reset() {
        TypoCorrector.clear()
        TypoCorrector.setModeForTest(GlideTyping.Mode.Flypy)
    }

    private fun suggest(code: String, top: String = "", preedit: String? = null): List<TypoCorrector.Suggestion> {
        TypoCorrector.clear()
        code.forEach { TypoCorrector.recordTap(it, Float.NaN, Float.NaN, null) }
        val engine = if (top.isEmpty()) emptyArray() else arrayOf(CandidateWord("", top, ""))
        return TypoCorrector.suggest(engine, preedit = preedit)
    }

    @Test fun segmentAndKeepOriginalInput() {
        val best = suggest(example, expected + "那", "jin tian wan shang yi qi chi f na").first()
        assertTrue(best.promotePrimary)
        assertEquals(expected, best.word)
        assertEquals("jintianwanshangyiqichifan", best.code)
        assertEquals("chifan", best.wordCode)
        assertEquals(example, TypoCorrector.typedNow())
        assertTrue(suggest(example, expected).isEmpty())
        assertTrue(suggest(example, expected, "今天 wan shang yi qi chi f na").isEmpty())
        assertTrue(suggest(example, expected, "jin tian wan shang yi qi chi f").isEmpty())
        assertEquals("景恬晚上一起吃饭", suggest(example, "景恬晚上一起吃饭那", "jin tian wan shang yi qi chi f na").first().word)
        assertTrue(suggest("jintianwanshangyiqichif").isEmpty())
        assertEquals(expected, suggest("jintianwanshangyiqichfian").first().word)
    }

    @Test fun flypyMixedRawTailAndPartialKeys() {
        TypoCorrector.setModeForTest(GlideTyping.Mode.Flypy)
        val bad = "jbtmwjuhyiqiiijf"
        val mixed = "jin tian wan shang yi qi chijf"
        val fixed = suggest(bad, "今天晚上一起吃", mixed).single()
        assertEquals(expected, fixed.word)
        assertTrue(fixed.promotePrimary)
        assertTrue(suggest(bad, "今天晚上一起吃", "jin tian wan shang yi qi chifk").isEmpty())
        assertFalse(suggest("jbtmwjuhyiqiiif").any { it.promotePrimary })
    }

    @Test fun rankingUsesTouchAndPersonalPrior() {
        val mode = GlideTyping.Mode.Pinyin
        val dict = GlideTyping.dictFor(mode)!!
        val code = "jintianwanshangyiqichifsn"
        fun score(drop: Float) = SentenceCorrector.suggest(code, mode, dict, "", null, true) { i, key ->
            if (i == code.lastIndex - 1 && key == 'a') drop else 100f
        }.single()
        val original = score(2f)
        assertEquals(expected, original.word)
        assertTrue(score(0.2f).score > original.score)
        val saved = dict.user
        try {
            dict.user = FloatArray(dict.codes.size).apply { this[dict.codeToIdx!!.getValue("chifan")] = 2f }
            assertTrue(score(2f).score > original.score)
        } finally {
            dict.user = saved
        }
    }

    @Test fun exerciseBothDictionaries() {
        val rows = javaClass.getResourceAsStream("/long_sentence.tsv")!!.bufferedReader().readLines()
        val found = mutableMapOf<String, MutableSet<String>>()
        for (line in rows.filterNot { it.startsWith('#') || it.isBlank() }) {
            val (name, kind, input, target) = line.split('\t')
            val mode = GlideTyping.Mode.valueOf(name)
            TypoCorrector.setModeForTest(mode)
            val result = suggest(input, if (kind == "clean") target else "")
            println("$name $kind $input $target -> $result")
            if (kind == "clean") assertFalse(line, result.any { it.promotePrimary })
            else if (result.firstOrNull()?.word == target && input.length > (if (name == "Pinyin") 14 else 8)) {
                found.getOrPut(name) { mutableSetOf() }.add(kind)
            }
        }
        for (name in listOf("Pinyin", "Flypy")) {
            assertEquals(name, setOf("swap", "missing", "extra", "neighbor"), found[name])
        }
    }

    @Test fun neverCommitTruncatedTail() {
        val long = "a".repeat(65 - example.length) + example
        assertTrue(suggest(long).isEmpty())
        assertTrue(TypoCorrector.typedNow().isEmpty())
        TypoCorrector.popLast()
        assertEquals(long.dropLast(1), TypoCorrector.typedNow())
    }

    @Test fun blockingAppliesToTheRepairAndTheWholeSentence() {
        val dir = Files.createTempDirectory("sentence-block").toFile()
        WordLearner.loadForTest(dir)
        try {
            for (blocked in listOf(expected, "吃饭")) {
                WordLearner.writeBlocked(dir, setOf(blocked))
                assertFalse(suggest(example).any { it.word == expected })
            }
        } finally {
            dir.deleteRecursively()
            WordLearner.loadForTest(dir)
        }
    }
}
