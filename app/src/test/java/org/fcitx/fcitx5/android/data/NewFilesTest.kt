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
        files.change {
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
        files.change {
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
        runCatching { files.change { File(rime, "a.txt").writeText("x"); error("换到一半失败") } }
        files.setAside()
        assertFalse(File(rime, "a.txt").exists())
    }

    /** 选错了文件：什么都没换，上一次的清单还要能用 */
    @Test
    fun wrongFileKeepsTheLastList() {
        val rime = tmp.newFolder("rime")
        val files = NewFiles(rime, tmp.newFolder("home"))
        files.change { File(rime, "a.txt").writeText("上次恢复带来的") }
        files.finish()
        files.setAside()
        assertFalse(File(rime, "a.txt").exists())
    }

    /** 换到一半被关掉，没来得及记：重新打开以后换回去，多出来的也要拿掉 */
    @Test
    fun killedHalfwayStillKnowsWhatWasAdded() {
        val rime = tmp.newFolder("rime")
        val home = tmp.newFolder("home")
        File(rime, "mine.txt").writeText("原来的")
        NewFiles(rime, home).start()
        File(rime, "a.txt").writeText("换进来的")
        NewFiles(rime, home).setAside()
        assertEquals(setOf("mine.txt"), NewFiles(rime, home).personal())
    }

    /** 上次没换完又恢复一份：撤回用的还是最早那份，两次带来的都要拿掉 */
    @Test
    fun secondTryCountsFromTheFirst() {
        val rime = tmp.newFolder("rime")
        val home = tmp.newFolder("home")
        val files = NewFiles(rime, home)
        File(rime, "mine.txt").writeText("原来的")
        files.change { File(rime, "a.txt").writeText("第一次") }
        files.resume()
        File(rime, "b.txt").writeText("第二次")
        files.finish()
        files.setAside()
        assertEquals(setOf("mine.txt"), files.personal())
    }

    private inline fun NewFiles.change(block: () -> Unit) {
        start()
        try {
            block()
        } finally {
            finish()
        }
    }
}
