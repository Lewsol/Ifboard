/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NewFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun undoPutsAsideOnlyWhatWasAdded() {
        val rime = tmp.newFolder("rime")
        val home = tmp.newFolder("home")
        val files = NewFiles(rime, home)
        File(rime, "rime_ice.custom.yaml").writeText("旧")
        files.track {
            File(rime, "rime_ice.custom.yaml").writeText("换过")
            File(rime, "default.custom.yaml").writeText("新")
            File(rime, "default.yaml").writeText("不是个人设置")
        }
        files.setAside()
        assertEquals(setOf("rime_ice.custom.yaml"), files.personal())
        assertEquals("新", File(home, "undone/default.custom.yaml").readText())
        assertEquals(true, File(rime, "default.yaml").isFile)
        // 只撤一次：以后自己加的不能被拿掉
        File(rime, "default.custom.yaml").writeText("后来自己加的")
        files.setAside()
        assertEquals("后来自己加的", File(rime, "default.custom.yaml").readText())
    }

    /** 搬来的词要真的撤掉：词库和快照都不能留，不然下次同步又合并回来 */
    @Test
    fun wordsBroughtInAreTakenOutAgain() {
        val rime = tmp.newFolder("rime")
        val home = tmp.newFolder("home")
        val files = NewFiles(rime, home)
        fun put(path: String, text: String) = File(rime, path).apply { parentFile!!.mkdirs(); writeText(text) }
        put("mine.userdb/CURRENT", "原来的词")
        put("sync/me/mine.userdb.txt", "原来的快照")
        files.track {
            put("mine.userdb/000001.ldb", "合并进来的")
            put("rime_ice.userdb/CURRENT", "搬来的词")
            put("sync/other/rime_ice.userdb.txt", "搬来的快照")
            put("sync/me/rime_ice.userdb.txt", "合并后导出的快照")
            put(".temp.userdb/CURRENT", "引擎自己的")
        }
        files.setAside()
        assertEquals(setOf("mine.userdb", "sync/me/mine.userdb.txt"), files.personal())
        assertEquals("原来的词", File(rime, "mine.userdb/CURRENT").readText())
        assertEquals("搬来的词", File(home, "undone/rime_ice.userdb/CURRENT").readText())
        assertEquals("搬来的快照", File(home, "undone/sync/other/rime_ice.userdb.txt").readText())
        assertEquals(true, File(rime, ".temp.userdb").isDirectory)
    }

    @Test
    fun failedChangeIsRemembered() {
        val rime = tmp.newFolder("rime")
        val files = NewFiles(rime, tmp.newFolder("home"))
        runCatching { files.track { File(rime, "a.txt").writeText("x"); error("换到一半失败") } }
        files.setAside()
        assertFalse(File(rime, "a.txt").exists())
    }
}
