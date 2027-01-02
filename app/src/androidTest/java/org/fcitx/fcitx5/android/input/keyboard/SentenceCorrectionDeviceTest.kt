// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.keyboard

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.input.dialog.InputMethodSwitchWindow
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 独立调试包。真实 Rime 首选与同一次组字额外加入触点纠错后的首选对照，不提交或写入用户词库。 */
class SentenceCorrectionDeviceTest {
    @Test fun pinyin() = exercise(GlideTyping.Mode.Pinyin, "雾凇拼音")
    @Test fun flypy() = exercise(GlideTyping.Mode.Flypy, "小鹤双拼")

    private fun exercise(mode: GlideTyping.Mode, schema: String): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        assumeTrue(app.packageName.endsWith(".debug"))
        assumeTrue(File(app.applicationInfo.nativeLibraryDir, "librime.so").isFile)
        val rows = inst.context.assets.open("long_sentence.tsv").bufferedReader().useLines { lines ->
            lines.filter { it.startsWith("$mode\t") }.map { it.split('\t') }.toList()
        }
        val connection = FcitxDaemon.connect("SentenceTest")
        try {
            withTimeout(240_000) {
                connection.runOnReady {
                    activate(app.applicationInfo.uid, app.packageName)
                    activateIme("rime")
                    focus()
                    TypoCorrector.prepare(app, mode)
                    try {
                        while (!GlideTyping.isReady(mode)) delay(200)
                        // 部署期间会先出现菜单，真正能切换方案、出词要等词典就绪。
                        var options = InputMethodSwitchWindow.extractRimeSchemas(statusArea())
                        while (options.isNullOrEmpty() || TextKeyboard.isRimeStatusText(currentIme().subMode.name)) {
                            delay(500)
                            options = InputMethodSwitchWindow.extractRimeSchemas(statusArea())
                        }
                        val original = currentIme().subMode.name
                        val option = options.firstOrNull { schema in it.name } ?: error("找不到 $schema $options")
                        activateAction(option.actionId)
                        do {
                            delay(200)
                            reset()
                            sendKey('n')
                            sendKey('i')
                        } while (getCandidates(0, 1).isEmpty())
                        reset()
                        assertEquals(option.name, currentIme().subMode.name)
                        Log.i("IfbSentence", "mode=$mode ${currentIme().subMode}")
                        val before = mutableListOf<Long>()
                        val after = mutableListOf<Long>()
                        var hits = 0
                        var oldHits = 0
                        var clean = 0
                        var broken = 0
                        var oldBroken = 0
                        var example = ""
                        try {
                            // 第一轮热身，其后取末键至首批候选返回、再到完成纠错的时间。
                            repeat(4) { round ->
                                for ((_, kind, code, want) in rows) {
                                    reset()
                                    TypoCorrector.clear()
                                    for (c in code) TypoCorrector.recordTap(c, Float.NaN, Float.NaN, null)
                                    for (c in code.dropLast(1)) sendKey(c)
                                    val start = System.nanoTime()
                                    sendKey(code.last())
                                    val candidates = getCandidates(0, 16)
                                    val preedit = inputPanelCached.preedit.toString().ifEmpty { clientPreeditCached.toString() }
                                    val engine = candidates.firstOrNull()?.text.orEmpty()
                                    val raw = System.nanoTime()
                                    val suggestion = TypoCorrector.suggest(candidates, preedit = preedit).firstOrNull()
                                    val done = System.nanoTime()
                                    assertTrue("未收到组字 $code", preedit.isNotEmpty())
                                    val result = suggestion?.takeIf { it.promotePrimary }?.word ?: engine
                                    // 原整词路径在这两个长度之外直接返回空列表，范围内保持原算法。
                                    val short = code.length <= if (mode == GlideTyping.Mode.Pinyin) 14 else 8
                                    val old = if (short) result else engine
                                    if (round > 0) {
                                        before += (if (short) done else raw) - start
                                        after += done - start
                                    }
                                    if (round != 1) continue
                                    Log.i("IfbSentence", "$code [$preedit] Rime=$engine old=$old new=$result extra=${suggestion?.word} want=$want us=${(done - raw)/1000}")
                                    if (code == "jintianwanshangyiqichifna") example = result
                                    if (kind == "clean") {
                                        clean++
                                        if (old != want) oldBroken++
                                        if (result != want) broken++
                                    } else {
                                        if (old == want) oldHits++
                                        if (result == want) hits++
                                    }
                                }
                            }
                            fun stats(times: List<Long>) = times.sorted().let { "${it[it.size/2]/1000}/${it[it.size*95/100]/1000}us" }
                            Log.i("IfbSentence", "$mode errors=${rows.size-clean} first=$oldHits->$hits clean=$clean wrong=$oldBroken->$broken p50/p95=${stats(before)}->${stats(after)}")
                            assertTrue("原首选 $oldHits，新首选 $hits", hits > oldHits)
                            assertTrue(broken <= oldBroken)
                            if (mode == GlideTyping.Mode.Pinyin) assertEquals("今天晚上一起吃饭", example)
                        } finally {
                            reset()
                            options.firstOrNull { it.name == original }?.let { activateAction(it.actionId) }
                        }
                    } finally {
                        TypoCorrector.clear()
                        reset()
                        focus(false)
                        deactivate(app.applicationInfo.uid)
                    }
                }
            }
        } finally {
            FcitxDaemon.disconnect("SentenceTest")
        }
    }
}
