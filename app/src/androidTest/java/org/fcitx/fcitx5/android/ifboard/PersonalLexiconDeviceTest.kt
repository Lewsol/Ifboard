// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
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
import org.fcitx.fcitx5.android.ifboard.predict.NextWordMemory
import org.fcitx.fcitx5.android.ifboard.predict.NextWordTable
import org.fcitx.fcitx5.android.ifboard.predict.NextWords
import org.fcitx.fcitx5.android.ifboard.predict.PredictAmount
import org.fcitx.fcitx5.android.ifboard.voice.PreciseVoiceModel
import org.fcitx.fcitx5.android.ifboard.voice.VoiceHotwords
import org.fcitx.fcitx5.android.ifboard.voice.VoiceRefiner
import org.fcitx.fcitx5.android.input.candidates.CandidateCommand
import org.fcitx.fcitx5.android.input.keyboard.EnglishTapCorrector
import org.fcitx.fcitx5.android.input.keyboard.GlideTyping
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 仅使用隔离的测试包和测试词库。把 Windows PersonalLexiconEngineTests 导出的三个文件放到
 * 调试包 cache/win-latest，传入 -e personalWords true。可加 -e precise true 验证已安装的精准模型。
 */
class PersonalLexiconDeviceTest {
    private val english = GlideTyping.Mode.English
    private val code = "ifboard"
    private val word = "Ifboard"
    private val table = NextWordTable("今天\ta中国 晚上\n".toByteArray())
    private val pairs = NextWordMemory().apply {
        note("今天", code, 2)
        note("明天", code, 2)
    }

    private fun next(head: String) =
        NextWords.rank(table, pairs, listOf(head), PredictAmount.Many).map { it.word }

    /** 沿 QWERTY 键中心插值，使用正式滑行解码器和打包的英文词表。 */
    private fun glide(): List<String> {
        val x = FloatArray(26)
        val y = FloatArray(26)
        listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").forEachIndexed { row, letters ->
            letters.forEachIndexed { i, c ->
                x[c - 'a'] = (i + floatArrayOf(.5f, 1f, 2f)[row]) * 100f
                y[c - 'a'] = (row + .5f) * 135f
            }
        }
        val path = ArrayList<Float>()
        code.zipWithNext { a, b ->
            for (j in 0..12) {
                for (axis in listOf(x, y)) path += axis[a - 'a'] + (axis[b - 'a'] - axis[a - 'a']) * j / 12f
            }
        }
        val g = GlideTyping.Geometry(x, y, BooleanArray(26) { true }, 100f, 135f)
        return GlideTyping.decode(path.toFloatArray(), path.size / 2, g, english).map { it.output }
    }

    private fun checkConsumers(app: Context, available: Boolean, blocked: Boolean) {
        val scores = Array(code.length) { i -> FloatArray(26) { k -> if (k == code[i] - 'a') 0f else -20f } }
        val dict = checkNotNull(GlideTyping.dictFor(english))
        val corrected = EnglishTapCorrector.pick(EnglishTapCorrector.Typed("ifboars", scores), dict)
        val swiped = glide()
        val completions = WordLearner.complete("ifbo", asyncReload = false)
        val expected = word.takeIf { available }
        Log.i(TAG, "available=$available blocked=$blocked completion=$completions correction=$corrected glide=$swiped next=" + next("今天"))
        assertEquals(blocked, WordLearner.isBlocked("IFBOARD"))
        assertEquals(expected, WordLearner.preferred(code))
        assertEquals(available, WordLearner.isKnown(code))
        assertEquals(expected, completions.firstOrNull { it.equals(word, true) })
        assertEquals(expected, corrected)
        if (available) {
            assertEquals(word, swiped.firstOrNull())
            assertNull(EnglishTapCorrector.pick(EnglishTapCorrector.Typed(code, scores), dict))
        } else assertFalse(swiped.any { it.equals(word, true) })
        assertEquals(available, word in next("今天"))
        assertEquals(!blocked, "中国" in next("今天"))
        val hot = VoiceHotwords.personalLines(WordLearner.rimeDir(app), sequenceOf("中国"), setOf("▁中", "▁国"))
        assertEquals(available, word in hot)
        assertEquals(!blocked, "中 国" in hot)
        if (InstrumentationRegistry.getArguments().getString("precise") == "true") {
            assertNotNull(PreciseVoiceModel.files(app)?.bpe)
            VoiceRefiner.load(app)
            assertTrue(VoiceRefiner.preciseLoaded)
            val file = File(app.cacheDir, "voice/hotwords.txt")
            assertEquals(available, file.isFile && word in file.readLines())
            // 可选的本地合成语音为 16 kHz、16 位、单声道小端 PCM。没有样本时仅验证静音解码。
            val speech = File(app.cacheDir, "win-latest/test-speech.pcm")
            val samples = if (speech.isFile) {
                val pcm = ByteBuffer.wrap(speech.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(pcm.remaining() / 2) { pcm.short / 32768f }
            } else FloatArray(16000)
            val heard = VoiceRefiner.precise(app, samples)
            assertNotNull(heard)
            if (speech.isFile) assertEquals(available, heard!!.contains(word))
            Log.i(TAG, "precise loaded, hotword=$available, samples=" + samples.size + ", result=$heard")
        }
    }

    /** 检查调试版的实际管理页、选择对话框与恢复入口，不依赖屏幕坐标。 */
    @androidx.annotation.RequiresApi(29)
    private suspend fun checkWordManagement(inst: Instrumentation, app: Context) {
        check(!IfboardSync.configured())
        val intent = Intent(app, LearnedWordsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // 部分系统会阻止后台直接启动非导出页面。先通过正常的桌面入口把测试包带到前台。
        val launcher = checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName)?.component)
        inst.uiAutomation.executeShellCommand("am start -W -n " + launcher.flattenToString()).use { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        }
        val monitor = inst.addMonitor(LearnedWordsActivity::class.java.name, null, false)
        app.startActivity(intent)
        val page = checkNotNull(inst.waitForMonitorWithTimeout(monitor, 8000)) { "Management screen did not start" }
        inst.waitForIdleSync()
        fun find(view: View, label: String): TextView? {
            if (view.visibility != View.VISIBLE) return null
            if (view is TextView && view.text.toString() == label) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), label)?.let { return it }
            return null
        }
        suspend fun see(label: String, click: Boolean = false) {
            withTimeout(8000) {
                var found = false
                while (!found) {
                    inst.runOnMainSync {
                        val view = WindowInspector.getGlobalWindowViews().asReversed().firstNotNullOfOrNull { find(it, label) }
                        if (view != null) {
                            found = true
                            if (click) {
                                val list = generateSequence(view.parent) { it.parent }.filterIsInstance<android.widget.ListView>().firstOrNull()
                                if (list != null) {
                                    val pos = list.getPositionForView(view)
                                    list.performItemClick(view, pos, list.getItemIdAtPosition(pos))
                                } else view.performClick()
                            }
                        }
                    }
                    if (!found) delay(50)
                }
                Log.i(TAG, "management label=$label click=$click")
            }
        }
        try {
            see("英文", true)
            see(word)
            see("管理", true)
            see("清除学习记录")
            see("不再推荐这个词", true)
            withTimeout(5000) { while (!WordLearner.isBlocked(word)) delay(40) }
            see("已屏蔽", true)
            see(code)
            see("恢复", true)
            withTimeout(5000) { while (WordLearner.isBlocked(word)) delay(40) }
            see("英文", true)
            see(word)
        } finally {
            inst.runOnMainSync { page.finishAndRemoveTask() }
        }
    }

    @Test fun syncWindowsWords(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(app.packageName.endsWith(".debug") && InstrumentationRegistry.getArguments().getString("personalWords") == "true")
        val dir = WordLearner.rimeDir(app)
        val fixtures = File(app.cacheDir, "win-latest")
        val snap = "ifb_learn.userdb.txt"
        val store = MoveSettings.MemStore()
        val block = WordLearner.BLOCK_FILE
        val state = File(app.cacheDir, "personal-test-state.json")
        val files = listOf(block, WordLearner.CLEAR_FILE, WordLearner.LEARN_FILE).map { File(dir, it) }
        check(files.none { it.exists() }) { "Please use a clean debug dictionary" }
        val pc = File(fixtures, snap).readBytes()
        val device = pc.decodeToString().lineSequence().first { it.startsWith("#@/user_id\t") }.substringAfter('\t')
        check(device.matches(Regex("[a-zA-Z0-9_-]+")))
        store.put("Ifboard/$device/$snap", pc)
        suspend fun syncPreference(name: String, blocked: Boolean) {
            store.put("Ifboard/_settings/shared/$block", File(fixtures, name).readBytes())
            val result = SettingsSync.syncAll(dir, state, store, "Ifboard", "Android", only = IfboardSync.LIGHT_FILES)
            assertTrue(block in result.changedFiles)
            withTimeout(5000) { while (WordLearner.isBlocked(word) != blocked) delay(20) }
        }

        val connection = FcitxDaemon.connect(TAG)
        try {
            withTimeout(240_000) {
                GlideTyping.prepare(app, english)
                WordLearner.prepare(app)
                connection.runOnReady {
                    activate(app.applicationInfo.uid, app.packageName)
                    activateIme("rime")
                    focus()
                    do {
                        delay(300)
                        reset()
                        for (c in "zhongguo") sendKey(c)
                    } while (getCandidates(0, 5).isEmpty())
                    assertEquals("中国", getCandidates(0, 1).single().text)
                    reset()
                }
                assertNull(WordLearner.preferred(code))
                val transfer = IfboardSync.exchange(app, store, "Ifboard")
                assertTrue(transfer.downloaded > 0)
                withTimeout(10000) {
                    while (!GlideTyping.isReady(english) || WordLearner.preferred(code) != word) delay(40)
                }
                val entry = WordLearner.listLearned(dir).single { it.word == word }
                assertEquals(4, entry.count)
                assertTrue(entry.fromSync)
                checkConsumers(app, available = true, blocked = false)
                if (android.os.Build.VERSION.SDK_INT >= 29 && InstrumentationRegistry.getArguments().getString("personalUi") == "true")
                    checkWordManagement(InstrumentationRegistry.getInstrumentation(), app)
                connection.runOnReady {
                    activate(app.applicationInfo.uid, app.packageName)
                    activateIme("rime")
                    focus()
                    suspend fun type(input: String): List<String> {
                        reset()
                        for (c in input) sendKey(c)
                        return getCandidates(0, 6).map { it.text }.also { Log.i(TAG, "$input $it") }
                    }
                    assertEquals(word, type("ifbo").first())
                    val result = async(start = CoroutineStart.UNDISPATCHED) {
                        eventFlow.filterIsInstance<FcitxEvent.CommitStringEvent>().first().data.text
                    }
                    sendKey(' ')
                    assertEquals(word, withTimeout(5000) { result.await() })
                    assertEquals("中国", type("zhongguo").first())
                    CandidateCommand.clearFrequency(this, 0)
                    assertFalse("中国" in WordLearner.readBlocked(dir))
                    assertTrue("中国" in type("zhongguo"))
                    syncPreference("blocked.txt", true)
                    CandidateCommand.refreshWords(this)
                    assertTrue(getCandidates(0, 6).none { it.text == "中国" })
                    assertFalse(word in type("ifbo"))
                    checkConsumers(app, available = false, blocked = true)
                    syncPreference("restored.txt", false)
                    CandidateCommand.refreshWords(this)
                    assertEquals(word, type("ifbo").first())
                    assertEquals("中国", type("zhongguo").first())
                    checkConsumers(app, available = true, blocked = false)
                    pairs.forgetPair("明天", word)
                    assertFalse(word in next("明天"))
                    assertTrue(word in next("今天"))
                    assertEquals(word, WordLearner.preferred(code))
                    assertEquals(1, WordLearner.clearLearned(dir, listOf(word)))
                    CandidateCommand.refreshWords(this)
                    assertFalse(word in type("ifbo"))
                    checkConsumers(app, available = false, blocked = false)
                    reset()
                }
                // 另一台设备仍有旧快照，也不会把已清除的词带回来。重学后立刻同步。
                WordLearner.learn("IfBoard")
                WordLearner.flush()
                assertNull(WordLearner.preferred(code))
                WordLearner.learn("IfBoard")
                IfboardSync.exchange(app, store, "Ifboard")
                assertEquals("IfBoard", WordLearner.preferred(code))
                val revision = WordLearner.clearVersion(code)
                val mine = store.files["Ifboard/" + IfboardSync.installationId(app) + "/" + snap]
                assertTrue(mine?.bytes?.decodeToString()?.contains("ifboard~$revision \tIfBoard\tc=2 ") == true)
                assertTrue("Ifboard/_settings/shared/" + WordLearner.CLEAR_FILE in store.files)
                if (InstrumentationRegistry.getArguments().getString("exportPersonal") == "true") {
                    val output = File(app.cacheDir, "phone-latest").apply { mkdirs() }
                    val rows = checkNotNull(mine).bytes.decodeToString().lineSequence()
                    check(rows.all { it.startsWith("#") || it.isBlank() || it.substringAfter('\t').substringBefore('\t').equals(word, true) })
                    File(output, snap).writeBytes(mine.bytes)
                    File(output, WordLearner.CLEAR_FILE).writeBytes(store.files.getValue("Ifboard/_settings/shared/" + WordLearner.CLEAR_FILE).bytes)
                }
                Log.i(TAG, "cleared, relearned, exported: IfBoard c=2")
            }
        } finally {
            VoiceRefiner.release()
            connection.runOnReady { reset(); focus(false); deactivate(app.applicationInfo.uid) }
            FcitxDaemon.disconnect(TAG)
            files.forEach { it.delete() }
            WordLearner.flush()
            state.delete()
            File(app.cacheDir, "personal-test-state_base_$block").delete()
        }
    }

    private companion object { const val TAG = "IfbPersonal" }
}
