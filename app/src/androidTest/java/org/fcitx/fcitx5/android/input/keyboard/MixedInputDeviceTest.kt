// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.keyboard

import android.util.Log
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
import org.fcitx.fcitx5.android.input.MixedSpacing
import org.fcitx.fcitx5.android.input.dialog.InputMethodSwitchWindow
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 用独立调试包逐键输入，验证真实 Rime 候选、点选、空格提交和提交后的混排格式。 */
class MixedInputDeviceTest {
    @Test fun mixedInput(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        assumeTrue(app.packageName.endsWith(".debug"))
        assumeTrue(File(app.applicationInfo.nativeLibraryDir, "librime.so").isFile)
        val rows = inst.context.assets.open("mixed_input.tsv").bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith('#') }.map { it.split('\t') }.toList()
        }
        val connection = FcitxDaemon.connect("MixedInput")
        try {
            withTimeout(240_000) {
                connection.runOnReady {
                    activate(app.applicationInfo.uid, app.packageName)
                    activateIme("rime")
                    focus()
                    suspend fun options() = InputMethodSwitchWindow.extractRimeSchemas(statusArea()).orEmpty()
                    var original = ""
                    try {
                        while (options().isEmpty() || TextKeyboard.isRimeStatusText(currentIme().subMode.name)) delay(300)
                        original = currentIme().subMode.name
                        suspend fun type(code: String): List<String> {
                            reset()
                            for (ch in code) sendKey(ch)
                            val page = getCandidates(0, 5).map { it.text }
                            Log.i("IfbMixed", "$code $page")
                            return page
                        }
                        suspend fun commit(index: Int = 0, digit: Boolean = false): String {
                            val result = async(start = CoroutineStart.UNDISPATCHED) {
                                eventFlow.filterIsInstance<FcitxEvent.CommitStringEvent>().first().data.text
                            }
                            when {
                                digit -> sendKey('1' + index)
                                index == 0 -> sendKey(' ')
                                else -> assertTrue(select(index))
                            }
                            return withTimeout(5000) { result.await() }
                        }
                        val layouts = mapOf(
                            "rime_ice" to "雾凇拼音", "double_pinyin_flypy" to "小鹤双拼",
                            "double_pinyin" to "自然码双拼",
                            "double_pinyin_mspy" to "微软双拼",
                            "double_pinyin_sogou" to "搜狗双拼",
                            "double_pinyin_abc" to "智能 ABC 双拼",
                            "double_pinyin_ziguang" to "紫光双拼",
                            "double_pinyin_jiajia" to "拼音加加双拼",
                        )
                        for ((id, name) in layouts) {
                            val option = options().first { name in it.name }
                            if (currentIme().subMode.name != option.name) {
                                activateAction(option.actionId)
                                delay(200)
                            }
                            assertEquals(option.name, currentIme().subMode.name)
                            while (type("ni").isEmpty()) delay(300)
                            Log.i("IfbMixed", "layout=$id")
                            val samples = rows.filter { it[0] == id }
                            assertTrue(samples.isNotEmpty())
                            for ((_, code, compact, spaced, rank) in samples) {
                                val choices = type(code)
                                assertEquals(code, 1, choices.count { it == compact })
                                assertTrue(code, code in choices)
                                if (rank == "first") assertEquals(code, compact, choices.first())
                                else assertEquals(code, "我爱你", choices.first())
                                val text = commit(choices.indexOf(compact))
                                assertEquals(code, compact, text)
                                assertEquals(code, spaced, MixedSpacing().format(text).text)
                            }
                            if (id != "rime_ice" && id != "double_pinyin_flypy") continue
                            val raw = type("woaini").indexOf("woaini")
                            assertTrue(raw > 0)
                            assertEquals("woaini", commit(raw))
                            assertEquals("我爱你", type("woaini").first())
                            assertEquals("我爱你", commit())
                            if (id != "rime_ice") continue
                            assertEquals("我AI你", type("wo'ai'ni").first())
                            assertEquals("我爱你", commit(1, digit = true))
                            val partial = type("woaini").indexOf("我爱")
                            assertTrue(partial >= 0 && select(partial))
                            assertEquals("你", getCandidates(0, 1).first().text)
                            assertEquals("我爱你", commit())
                            type("woyongiphone")
                            assertTrue(appendMixedNumber("1"))
                            assertTrue(appendMixedNumber("7"))
                            for (ch in "pro") sendKey(ch)
                            assertEquals("我用iPhone 17 Pro", commit())
                            type("nihao")
                            assertFalse(appendMixedNumber("1"))
                            assertEquals("你好", commit())
                            type("woyonggithubx")
                            sendKey(0xff08)
                            assertEquals("我用GitHub", commit())
                            for (literal in listOf("www.example.com", "chatgpt@example.com", "https://openai.com", "v1.2.3", "3.14")) {
                                reset()
                                // 网址和邮箱按回车提交，小数也可能逐个字符转发给应用。
                                val result = async(start = CoroutineStart.UNDISPATCHED) {
                                    val text = StringBuilder()
                                    eventFlow.first { event ->
                                        when (event) {
                                            is FcitxEvent.CommitStringEvent -> text.append(event.data.text)
                                            is FcitxEvent.KeyEvent -> if (!event.data.up && event.data.unicode > 0)
                                                text.appendCodePoint(event.data.unicode)
                                            else -> Unit
                                        }
                                        text.length >= literal.length
                                    }
                                    text.toString()
                                }
                                for (ch in literal) sendKey(ch)
                                if (inputPanelCached.preedit.isNotEmpty() || clientPreeditCached.isNotEmpty()) sendKey(0xff0d)
                                assertEquals(literal, withTimeout(5000) { result.await() })
                                assertEquals(literal, MixedSpacing().format(literal).text)
                                Log.i("IfbMixed", "literal=$literal")
                            }
                        }
                    } finally {
                        reset()
                        options().firstOrNull { it.name == original }?.let { activateAction(it.actionId) }
                        focus(false)
                        deactivate(app.applicationInfo.uid)
                    }
                }
            }
        } finally {
            FcitxDaemon.disconnect("MixedInput")
        }
    }
}
