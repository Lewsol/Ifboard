// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import androidx.core.content.edit
import androidx.preference.PreferenceManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.pinyin.PinyinDictManager
import org.fcitx.fcitx5.android.data.pinyin.dict.LibIMEDictionary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class CodeCandidatesTest {
    /** 只在带雾凇数据、尚未导入用户词库的独立调试包中运行。 */
    @Test
    fun fullCodeAndPlacement() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val table = File(RimeSchemas.userDir(ctx), "ifb_codes.txt")
        // 分包可能包含共享字表，但没有当前 ABI 的 Rime 插件。
        assumeTrue(File(ctx.applicationInfo.nativeLibraryDir, "librime.so").isFile)
        assumeTrue(ctx.assets.list("usr/share/rime-data").orEmpty().contains("rime_ice.schema.yaml"))
        assumeTrue(!table.exists() && PinyinDictManager.listDictionaries().none { it is LibIMEDictionary })

        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val saved = prefs.getString(UserDicts.PREF_PLACE, null)
        val connection = FcitxDaemon.connect("CodeCandidatesTest")
        try {
            withTimeout(180_000) {
                connection.runOnReady {
                    activate(ctx.applicationInfo.uid, ctx.packageName)
                    activateIme("rime")
                    focus()
                    assertEquals("rime", currentIme().uniqueName)
                    // 首次启动会编译雾凇词典，等引擎能返回候选后再导入。
                    do {
                        delay(250)
                        reset()
                        sendKey('n')
                        sendKey('i')
                    } while (getCandidates(0, 5).isEmpty())
                    reset()

                    suspend fun rebuild(enabled: Boolean) {
                        UserDicts.sync(ctx, quiet = true)
                        // 部署成功后才会更新签名。码表和缓存会先写好，此时引擎还在维护。
                        while (prefs.getString("ifb_user_dicts_signature", "").isNullOrEmpty() == enabled) delay(50)
                        assertEquals(enabled, table.exists())
                        assertEquals(enabled, UserDicts.isUserCode("aaod"))
                    }

                    rebuild(false)
                    val source = "你好 ni hao\naaod=1,腌\naaod=2,测试短语\n"
                    val dict = PinyinDictManager.importFromInputStream(source.byteInputStream(), "ifb-test.txt").getOrThrow()

                    try {
                        rebuild(true)
                        val pack = File(RimeSchemas.userDir(ctx), "ifb_user.dict.yaml").readLines()
                        assertEquals("name: ifb_user", pack[2])
                        assertTrue(pack[3].matches(Regex("version: \"[0-9]+\"")))
                        assertEquals(listOf("sort: by_weight", "...", "你好\tni hao\t1000"), pack.drop(4))
                        for (place in listOf("auto", "second", "first")) {
                            prefs.edit { putString(UserDicts.PREF_PLACE, place) }
                            UserDicts.placeChanged(ctx)
                            while (table.readLines().first() != "#\t$place") delay(50)
                            reset()
                            for (c in "aao") sendKey(c)
                            assertFalse(getCandidates(0, 5).any { it.text == "测试短语" })

                            sendKey('d')
                            val candidates = getCandidates(0, 5).map { it.text }
                            val start = if (place == "second") 1 else 0
                            assertEquals(listOf("腌", "测试短语"), candidates.drop(start).take(2))

                            val commit = async(start = CoroutineStart.UNDISPATCHED) {
                                eventFlow.filterIsInstance<FcitxEvent.CommitStringEvent>().first().data.text
                            }
                            select(start + 1)
                            assertEquals("测试短语", commit.await())
                        }

                        dict.disable()
                        rebuild(false)
                        dict.enable()
                        rebuild(true)
                    } finally {
                        UserDicts.codesOf(dict).delete()
                        dict.file.delete()
                        prefs.edit { putString(UserDicts.PREF_PLACE, saved) }

                        focus(false)
                        deactivate(ctx.applicationInfo.uid)
                        rebuild(false)
                    }
                }
            }
        } finally {
            FcitxDaemon.disconnect("CodeCandidatesTest")
        }
    }
}
