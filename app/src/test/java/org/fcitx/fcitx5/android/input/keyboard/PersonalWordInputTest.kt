// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.ifboard.WordLearner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class PersonalWordInputTest {
    @get:Rule val tmp = TemporaryFolder()
    private val mode = GlideTyping.Mode.English

    @After
    fun reset() {
        GlideTyping.personalAllowed = true
        GlideTyping.resetLearnedForTest()
        WordLearner.loadForTest(tmp.newFolder())
    }

    private fun syncedDir(): File {
        val dir = tmp.newFolder()
        val win = File(dir, "sync/Windows").apply { mkdirs() }
        File(win, "ifb_learn.userdb.txt").writeText("ifboard \tIfboard\tc=3 d=1 t=1\nifboard \tifboard\tc=1 d=1 t=1\n")
        WordLearner.loadForTest(dir)
        return dir
    }

    @Test
    fun touchCorrectionFindsPersonalWordsAndRespectsKnownOrBlockedSpelling() {
        val dir = syncedDir()
        val dict = GlideTyping.Dict(arrayOf("ifboart"), arrayOf("Ifboart"), floatArrayOf(9f), hashMapOf())
        fun pick(typed: String) = EnglishTapCorrector.pick(
            EnglishTapCorrector.Typed(typed, Array(7) { i ->
                FloatArray(26) { k -> if (k == "ifboard"[i] - 'a') 0f else -20f }
            }), dict
        )
        assertEquals("Ifboard", pick("ifboars"))
        assertNull(pick("ifboard"))
        WordLearner.blockWords(dir, listOf("IFBOARD"))
        assertNull(pick("ifboars"))
        WordLearner.unblock(dir, "ifboard")
        assertEquals("Ifboard", pick("ifboars"))
        GlideTyping.personalAllowed = false
        assertNull(pick("ifboars"))
    }

    @Test
    fun glideUsesSyncedCaseAndDiscardsEarlierGlideLessonsOnClear() {
        val assets = File("src/main/assets/usr/share/rime-data")
        assumeTrue(File(assets, "en_dicts/en.dict.yaml").isFile)
        if (!GlideTyping.isReady(mode)) GlideTyping.loadBlocking(mode) { File(assets, it).inputStream() }
        val dir = syncedDir()
        val geometry = KeyboardGeometryForTest.qwerty()
        val path = KeyboardGeometryForTest.synthGlide("ifboard", geometry, Random(3), 0.02f)!!
        fun decode() = GlideTyping.decode(path, path.size / 2, geometry, mode).map { it.output }
        assertEquals("Ifboard", decode().first())
        repeat(3) { GlideTyping.noteTyped(mode, "ifboard", "ifboard") }
        assertEquals("Ifboard", decode().first())
        WordLearner.blockWords(dir, listOf("IFBOARD"))
        assertFalse(decode().any { it.equals("Ifboard", ignoreCase = true) })
        WordLearner.unblock(dir, "ifboard")
        assertEquals("Ifboard", decode().first())
        WordLearner.clearLearned(dir, listOf("ifboard"))
        if ("ifboard" !in GlideTyping.dictFor(mode)!!.codes)
            assertTrue(decode().none { it.equals("ifboard", ignoreCase = true) })
        repeat(2) { WordLearner.learnLocked("IfBoard") }
        assertEquals("IfBoard", decode().first())
    }
}
