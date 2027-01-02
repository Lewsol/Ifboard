// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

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
import org.fcitx.fcitx5.android.input.candidates.CandidateCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class CandidateOrderTest {
    /** 仅在带 Rime 的全新独立调试包中运行，不接触正式版和已有偏好。 */
    @Test
    fun reorderThenCommit(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(RimeSchemas.userDir(app), CandidateOrder.FILE)
        assumeTrue(app.packageName.endsWith(".debug") && !file.exists())
        assumeTrue(File(app.applicationInfo.nativeLibraryDir, "librime.so").isFile)
        val connection = FcitxDaemon.connect("CandidateOrderTest")
        try {
            withTimeout(180_000) {
                connection.runOnReady {
                    activate(app.applicationInfo.uid, app.packageName)
                    activateIme("rime")
                    focus()
                    try {
                        suspend fun type(s: String) {
                            reset()
                            for (c in s) sendKey(c)
                        }
                        do {
                            delay(300)
                            type("wx")
                        } while (getCandidates(0, 5).size < 3)
                        val original = getCandidates(0, 30).map { it.text }
                        val pick = original.indexOf("微信").takeIf { it > 0 } ?: 2
                        val word = original[pick]
                        CandidateCommand.Pin.send(this, pick)
                        assertEquals(word, getCandidates(0, 1).single().text)
                        assertTrue(getCandidates(0, 1).single().comment.startsWith("↑"))
                        assertEquals(1, getCandidates(0, 30).count { it.text == word })
                        assertEquals("wx", CandidateOrder.parse(file.readText()).single().code)
                        type("w")
                        assertTrue(getCandidates(0, 5).none { it.comment.startsWith("↑") })
                        sendKey('x')
                        assertEquals(word, getCandidates(0, 1).single().text)
                        CandidateCommand.Down.send(this, 0)
                        assertEquals(word, getCandidates(0, 2)[1].text)
                        CandidateCommand.Up.send(this, 1)
                        assertEquals(word, getCandidates(0, 1).single().text)
                        CandidateCommand.Reset.send(this, 0)
                        assertEquals(original, getCandidates(0, 30).map { it.text })
                        CandidateCommand.Hide.send(this, pick)
                        assertTrue(getCandidates(0, 30).none { it.text == word })
                        CandidateCommand.Pin.send(this, 1, "测试备选")
                        assertEquals("测试备选", getCandidates(0, 1).single().text)
                        val commit = async(start = CoroutineStart.UNDISPATCHED) {
                            eventFlow.filterIsInstance<FcitxEvent.CommitStringEvent>().first().data.text
                        }
                        sendKey(' ')
                        assertEquals("测试备选", withTimeout(5000) { commit.await() })
                    } finally {
                        reset()
                        focus(false)
                        deactivate(app.applicationInfo.uid)
                    }
                }
            }
        } finally {
            FcitxDaemon.disconnect("CandidateOrderTest")
            file.delete()
        }
    }
}
