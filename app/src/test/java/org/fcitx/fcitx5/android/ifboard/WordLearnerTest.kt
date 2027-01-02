/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 自学习新词管理与共享屏蔽表单元测试
 */
package org.fcitx.fcitx5.android.ifboard

import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.ifboard.voice.VoiceHotwords
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WordLearnerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun resetWords() {
        WordLearner.loadForTest(tmp.newFolder())
    }

    @Test
    fun blocked_words_are_excluded_from_complete_learn_isKnown_and_listing() {
        val rimeDir = tmp.newFolder("rime_learn")
        File(rimeDir, WordLearner.LEARN_FILE).writeText(
            "Ifboard\t5\t1000\n" +
                "Kotlin\t3\t2000\n"
        )
        val syncDev = File(rimeDir, "sync/PC-01").apply { mkdirs() }
        File(syncDev, "ifb_learn.userdb.txt").writeText(
            "# Rime user dictionary\n" +
                "ifboard \tIfboard\tc=7 d=1 t=1\n" +
                "weasel \tWeasel\tc=4 d=1 t=1\n"
        )
        File(rimeDir, WordLearner.MANUAL_FILE).writeText(
            "# manual\n" +
                "CustomMail@example.com\n"
        )

        WordLearner.loadForTest(rimeDir)

        // 未屏蔽时：能列出来、能补全、isKnown 为 true
        val initial = WordLearner.listLearned(rimeDir)
        assertEquals(listOf("Ifboard", "Weasel", "Kotlin"), initial.map { it.word })
        assertEquals(listOf(7, 4, 3), initial.map { it.count })
        assertTrue(WordLearner.isKnown("ifboard"))
        assertTrue(WordLearner.complete("ifb", asyncReload = false).contains("Ifboard"))
        assertTrue(WordLearner.complete("wea", asyncReload = false).contains("Weasel"))

        // 屏蔽 Ifboard（不区分大小写），保留学习记录以便恢复。
        assertEquals(1, WordLearner.blockWords(rimeDir, listOf("IFBOARD")))

        assertFalse(WordLearner.isKnown("Ifboard"))
        assertFalse(WordLearner.isKnown("ifboard"))
        assertFalse(WordLearner.complete("ifb", asyncReload = false).contains("Ifboard"))
        // 不再重新学习
        assertFalse(WordLearner.learnLocked("Ifboard"))
        assertFalse(WordLearner.learnLocked("ifboard"))
        // 屏蔽不删除底层统计。
        val enText = File(rimeDir, WordLearner.LEARN_FILE).readText()
        assertTrue(enText.contains("Ifboard", ignoreCase = true))
        assertTrue(enText.contains("Kotlin"))
        // 屏蔽表文件已写入
        assertTrue(WordLearner.readBlocked(rimeDir).contains("ifboard"))
        // 列表不再显示 Ifboard
        assertEquals(listOf("Weasel", "Kotlin"), WordLearner.listLearned(rimeDir).map { it.word })

        // 全部清除
        val cleared = WordLearner.clearAllLearned(rimeDir)
        assertEquals(2, cleared)
        assertTrue(WordLearner.listLearned(rimeDir).isEmpty())
        assertFalse(WordLearner.isKnown("Weasel"))
        assertFalse(WordLearner.isKnown("Kotlin"))
        assertTrue(WordLearner.complete("wea", asyncReload = false).isEmpty())
        assertTrue(WordLearner.complete("kot", asyncReload = false).isEmpty())
        assertEquals(setOf("ifboard"), WordLearner.readBlocked(rimeDir))
        assertTrue(WordLearner.isKnown("custommail@example.com"))
        assertTrue(WordLearner.unblock(rimeDir, "ifboard"))
        assertEquals("Ifboard", WordLearner.preferred("ifboard"))
        assertEquals(1, WordLearner.clearLearned(rimeDir, listOf("Ifboard")))
        assertTrue(WordLearner.readBlocked(rimeDir).isEmpty())
        assertFalse(File(rimeDir, WordLearner.LEARN_FILE).readText().contains("Ifboard"))
        WordLearner.loadForTest(rimeDir)
        assertFalse(WordLearner.isKnown("Ifboard"))
        repeat(2) { assertTrue(WordLearner.learnLocked("IfBoard")) }
        assertEquals("IfBoard", WordLearner.preferred("ifboard"))
    }

    @Test
    fun clear_revisions_are_merged_and_new_learning_survives_old_snapshots() {
        val dir = tmp.newFolder()
        val old = "ifboard\t98\nabc\t2\ninvalid\t-3\nnon_word!\t1\n"
        val recent = "\uFEFFifboard\t101\nzxc\t9\nabc\t1\n"
        val merged = "abc\t2\nifboard\t101\nzxc\t9\n"
        assertEquals(merged, WordLearner.mergeClears(old, recent))
        assertEquals(merged, WordLearner.mergeClears(recent, old))
        assertEquals(merged, WordLearner.mergeClears(merged, old))
        val sync = File(dir, "sync/Windows").apply { mkdirs() }
        val snapshot = File(sync, "ifb_learn.userdb.txt")
        snapshot.writeText("ifboard \tIFBOARD\tc=800 d=1 t=1\nifboard~98 \tifboard\tc=400 d=1 t=1\n")
        val en = File(dir, WordLearner.LEARN_FILE).apply { writeText("IFBOARD\t999\t0\n") }
        WordLearner.loadForTest(dir)
        assertTrue(WordLearner.isKnown("Ifboard"))
        val clears = File(dir, WordLearner.CLEAR_FILE).apply { writeText(merged) }
        WordLearner.onSynced(clears)
        assertFalse(WordLearner.isKnown("Ifboard"))
        assertEquals("", en.readText())
        snapshot.appendText("ifboard~101 \tIfboard\tc=2 d=1 t=1\n")
        WordLearner.onSynced(snapshot)
        assertEquals(listOf("Ifboard"), WordLearner.complete("ifb", asyncReload = false))
        en.writeText("Ifboard\t5\t123\t101\n")
        WordLearner.loadForTest(dir)
        val item = WordLearner.listLearned(dir).single()
        assertTrue(item.fromSync && item.fromLocal)
        assertEquals(5, item.count)
        assertEquals("Ifboard", item.word)
    }

    @Test
    fun repeated_rime_imports_and_exports_do_not_double_count() = runBlocking {
        val dir = tmp.newFolder()
        WordLearner.loadForTest(dir)
        assertEquals(null, WordLearner.rimeWord("nihao"))
        assertEquals(null, WordLearner.rimeWord("我爱Ifboard"))
        assertEquals(null, WordLearner.rimeWord("Ifboard@example.org"))
        repeat(3) { WordLearner.learnLocked(WordLearner.rimeWord("Ifboard ")!!) }
        WordLearner.flush()
        val local = WordLearner.localSnapshot(dir)!!
        assertTrue(local.endsWith("ifboard \tIfboard\tc=3 d=1 t=1\n"))
        for (source in listOf("Android", "Windows")) {
            val sub = File(dir, "sync/$source").apply { mkdirs() }
            File(sub, "ifb_learn.userdb.txt").writeText(local)
            assertEquals(3, WordLearner.listLearned(dir).single().count)
        }
        WordLearner.blockWords(dir, listOf("Ifboard"))
        assertEquals(null, WordLearner.rimeWord("IFBOARD"))
        assertEquals(null, WordLearner.localSnapshot(dir))
        WordLearner.unblock(dir, "ifboard")
        WordLearner.clearLearned(dir, listOf("ifboard"))
        assertEquals(null, WordLearner.localSnapshot(dir))
        repeat(2) { WordLearner.learnLocked("IfBoard") }
        WordLearner.flush()
        val version = WordLearner.clearVersion("IfBoard")
        assertTrue(WordLearner.localSnapshot(dir)!!.endsWith("ifboard~$version \tIfBoard\tc=2 d=1 t=1\n"))
        WordLearner.loadForTest(dir)
        assertEquals(2, WordLearner.listLearned(dir).single().count)
    }

    @Test
    fun manual_words_and_voice_follow_the_same_block_and_restore_choice() {
        val dir = tmp.newFolder()
        File(dir, WordLearner.MANUAL_FILE).writeText("Ifboard\nifb = IFBOARD\nMyProject\n中国\nx@y.com\n")
        File(dir, WordLearner.LEARN_FILE).writeText("ifboard\t12\t100\nGitHub\t3\t101\n")
        WordLearner.loadForTest(dir)
        fun voice() = VoiceHotwords.personalLines(dir, sequenceOf("中国", "你好"), setOf("▁中", "▁国", "▁你", "▁好"))
        assertEquals("Ifboard", WordLearner.preferred("IFBOARD"))
        assertEquals(listOf("中 国", "你 好", "Ifboard", "MyProject", "GitHub"), voice())
        WordLearner.blockWords(dir, listOf("Ifboard", "中国"))
        assertFalse(WordLearner.isKnown("IFBOARD"))
        assertTrue(WordLearner.complete("ifb", asyncReload = false).isEmpty())
        assertTrue(WordLearner.complete("ifbo", asyncReload = false).isEmpty())
        assertEquals(listOf("你 好", "MyProject", "GitHub"), voice())
        assertTrue(WordLearner.unblock(dir, "IFBOARD"))
        assertEquals(listOf("Ifboard"), WordLearner.complete("ifbo", asyncReload = false))
        WordLearner.clearLearned(dir, listOf("IFBOARD", "github"))
        assertEquals(listOf("你 好", "Ifboard", "MyProject"), voice())
        assertTrue(WordLearner.isKnown("ifboard"))
    }

    @Test
    fun deliberate_capitals_win_over_frequent_lowercase() {
        assertEquals("Ifboard", WordLearner.preferredForm(mapOf("ifboard" to 4, "Ifboard" to 2)))
        assertEquals("IfBoard", WordLearner.preferredForm(linkedMapOf("Ifboard" to 4, "IfBoard" to 4)))
        assertEquals("AirPods", WordLearner.preferredForm(mapOf("AirPods" to 6, "airpods" to 1)))
        assertEquals("hello", WordLearner.preferredForm(mapOf("hello" to 30, "Hello" to 2)))

        val dir = tmp.newFolder("rime_case")
        File(dir, "sync/PC").mkdirs()
        File(dir, "sync/PC/ifb_learn.userdb.txt").writeText("ifboard \tIfboard\tc=2 d=1 t=1\nifboard \tifboard\tc=4 d=1 t=1\n")
        WordLearner.loadForTest(dir)
        assertEquals(listOf("Ifboard"), WordLearner.complete("ifb", asyncReload = false))
        // 本机再随手打几次小写也不会变回去
        repeat(5) { WordLearner.learnLocked("ifboard") }
        assertEquals(listOf("Ifboard"), WordLearner.complete("ifb", asyncReload = false))
        // 句首自动大写不算特意打的
        repeat(3) { WordLearner.learnLocked("Keyboard", sentenceStart = true) }
        assertEquals(listOf("keyboard"), WordLearner.complete("key", asyncReload = false))
    }

    @Test
    fun completion_survives_digits_and_symbols() {
        val dir = tmp.newFolder("rime_digits")
        File(dir, WordLearner.MANUAL_FILE).writeText("someone0326@example.com\n0612345678\n")
        WordLearner.loadForTest(dir)
        val mail = listOf("someone0326@example.com")
        for (typed in listOf("someone0", "someone0326", "someone0326@", "someone0326@exa"))
            assertEquals(typed to mail, WordLearner.completeToken("发到 $typed"))
        assertEquals("0612" to listOf("0612345678"), WordLearner.completeToken("0612"))
        assertEquals(null, WordLearner.completeToken("someone"))
        assertEquals(null, WordLearner.completeToken("someone9"))
        assertEquals(null, WordLearner.completeToken("someone0326@example.com"))
    }

    @Test
    fun chinese_words_listed_and_deleted_by_tombstone() {
        val own = tmp.newFolder("own")
        File(own, "rime_ice.userdb.txt").writeText(
            "# Rime user dictionary\n#@/db_name\trime_ice\n#@/db_type\tuserdb\n#@/tick\t99\n" +
                "ni hao \t你好\tc=8 d=1 t=99\na \t啊\tc=39 d=1 t=99\nw \tWANG\tc=3 d=1 t=1\n" +
                "jiu de \t旧的\tc=-4 d=0 t=1\nli lei \t李雷\tc=12 d=1 t=99\n"
        )
        assertEquals(listOf("李雷", "你好"), ChineseUserDict.list(own).map { it.text })
        val out = File(tmp.root, "del")
        assertEquals(1, ChineseUserDict.writeTombstones(own, out, "你好"))
        val text = File(out, "rime_ice.userdb.txt").readText()
        assertTrue(text.contains("#@/db_name\trime_ice"))
        assertTrue(text.contains("ni hao \t你好\tc=-9 d=0 t=99"))
        assertFalse(text.contains("李雷"))
    }
}
