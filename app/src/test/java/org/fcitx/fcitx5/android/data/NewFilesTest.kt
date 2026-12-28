/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 手机和电脑之间搬设置用的那一份。与 Windows 端 MoveSettings.cs 一致。
 *
 * 一个 zip：prefs.json 是模糊音、全拼还是双拼、主色和自动同步的时间；files/ 下面是词库快照、短语和补全词条，
 * 目录和云同步一样。收到以后当成「云端」同步一次，所以词是合并的，不会盖掉这台设备原来有的。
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

    @Test
    fun failedChangeIsRemembered() {
        val rime = tmp.newFolder("rime")
        val files = NewFiles(rime, tmp.newFolder("home"))
        runCatching { files.track { File(rime, "a.txt").writeText("x"); error("换到一半失败") } }
        files.setAside()
        assertFalse(File(rime, "a.txt").exists())
    }
}
