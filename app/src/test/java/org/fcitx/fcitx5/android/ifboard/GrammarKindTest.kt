/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ifboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrammarKindTest {
    @Test
    fun sizeTellsTheTwoModelsApart() {
        assertEquals(GrammarModel.Kind.QWEN, GrammarModel.Kind.ofSize(GrammarModel.QWEN_MODEL.size))
        assertEquals(GrammarModel.Kind.WANXIANG, GrammarModel.Kind.ofSize(383_997_996))
    }

    @Test
    fun knownQwenVersionIsPinnedAndChecked() {
        val r = GrammarModel.QWEN_MODEL
        assertTrue(Regex("https://raw\\.githubusercontent\\.com/LufsX/rime/[0-9a-f]{40}/qwen-zh-hans\\.gram").matches(r.url))
        assertTrue(Regex("[0-9a-f]{64}").matches(r.digest!!))
    }

    /** GitHub 报的是 git 给文件算的摘要，和 `git hash-object` 一样才能拿来比 */
    @Test
    fun digestFollowsTheKindGitHubReports() {
        val f = java.io.File.createTempFile("gram", null)
        try {
            f.writeText("hello\n")
            assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", GrammarModel.digestOf(f, "0".repeat(40)))
            assertEquals("5891b5b522d5df086d0ff0b110fbd9d21bb4fc7163af34d08286a2e846f6be03", GrammarModel.digestOf(f, null))
        } finally {
            f.delete()
        }
    }

    /** 两个模型共用方案里写的那个文件名：换模型不动会同步出去的配置 */
    @Test
    fun bothUseTheNameInTheSchemas() = assertEquals("wanxiang-lts-zh-hans.gram", GrammarModel.FILE)
}
