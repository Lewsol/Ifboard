// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import androidx.test.platform.app.InstrumentationRegistry
import org.fcitx.fcitx5.android.core.data.DataManager
import org.fcitx.fcitx5.android.data.pinyin.dict.SougouDictionary
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipMessage
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipSyncCrypto
import org.fcitx.fcitx5.android.ifboard.clipsync.PinDoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SharedCoreTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun data(path: String) = instrumentation.context.assets.open(path).bufferedReader().use { it.readText() }

    @Test
    fun sharedImportInDifferentBatches() {
        UserDictText.from(data("user_dict/characters.tsv").lineSequence()).use { parser ->
            for (size in listOf(1, 40, 65536)) {
                val words = StringBuilder()
                val codes = StringBuilder()
                val report = parser.convert(data("user_dict/import.txt").lineSequence(), {
                    codes.appendLine(UserDictText.codeLine(it))
                }, size) { word, syllables -> words.appendLine("$word\t$syllables") }

                assertEquals(UserDictText.Report(12, 1, 6), report)
                assertEquals(data("user_dict/words.tsv"), words.toString())
                val expected = data("user_dict/parsed.codes")
                assertEquals(expected.lines().filter { it.isNotEmpty() }.map {
                    val f = it.split('\t')
                    listOf(f[0], f[1], f[2].toDouble().toString(), f[3]).joinToString("\t")
                }, codes.lines().filter { it.isNotEmpty() })
            }

            val codes = mutableListOf<UserDictText.Coded>()
            val emoji = "🙂".repeat(100)
            val report = parser.convert(sequenceOf("x=1,$emoji", "x=1,${emoji}字", "x=1,#\$datetime"), codes::add) { _, _ -> }
            assertEquals(1, report.codes)
            assertEquals(emoji, codes.single().text)

            val large = parser.convert(generateSequence { "你好 nihao" }.take(100_000)) { word, syllables ->
                assertEquals("你好", word)
                assertEquals("ni hao", syllables)
            }
            assertEquals(UserDictText.Report(100_000, 0, 0), large)
        }
    }

    @Test
    fun scelAndLibImeRoundTrip() {
        val dir = File(instrumentation.targetContext.cacheDir, "ifb-scel-test").apply { mkdirs() }
        try {
            // 一个词组，两个音节。保留原有的 scel2org5 和 LibIME 二进制转换入口。
            val input = ByteBuffer.allocate(0x1540 + 64).order(ByteOrder.LITTLE_ENDIAN)
            input.putInt(0x1540).putInt(0x01534344).putInt(1)
            input.putInt(0x120, 1)
            input.position(0x1540)
            input.putInt(2)
            input.putShort(0).putShort(4).put("ni".toByteArray(Charsets.UTF_16LE))
            input.putShort(1).putShort(6).put("hao".toByteArray(Charsets.UTF_16LE))
            input.putShort(1).putShort(4).putShort(0).putShort(1)
            input.putShort(4).put("你好".toByteArray(Charsets.UTF_16LE)).putShort(0)
            val src = File(dir, "test.scel").apply { writeBytes(input.array().copyOf(input.position())) }

            System.loadLibrary("native-lib")
            val dict = SougouDictionary(src).toLibIMEDictionary()
            dict.disable()
            assertTrue(dict.file.name.endsWith(".dict.disable"))
            dict.enable()
            val exported = dict.toTextDictionary().file
            UserDictText.from(data("user_dict/characters.tsv").lineSequence()).use { parser ->
                exported.useLines { lines ->
                    val report = parser.convert(lines) { word, syllables ->
                        assertEquals("你好", word)
                        assertEquals("ni hao", syllables)
                    }
                    assertEquals(UserDictText.Report(1, 0, 0), report)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun normalizeWithReleaseTable() {
        val ctx = instrumentation.targetContext
        assumeTrue(ctx.assets.list("usr/share/rime-data/cn_dicts").orEmpty().contains("8105.dict.yaml"))
        DataManager.sync()
        val dir = File(ctx.cacheDir, "ifb-native-dict-test").apply { mkdirs() }
        try {
            val src = File(dir, "input.ini")
            val words = File(dir, "out.txt")
            val codes = File(dir, "out.codes")
            src.writeBytes("你好 nihao\r\naaod=1,腌\r\nyx,1=me@example.com".toByteArray(Charsets.UTF_16))
            assertEquals(UserDictText.Report(1, 0, 2), UserDicts.normalize(src, words, codes))
            assertEquals("你好 ni'hao 0\n", words.readText())
            assertEquals("aaod\t1\t0.0\t腌\nyx\t1\t0.0\tme@example.com\n", codes.readText())

            src.writeText("aaod=1,腌")
            assertEquals(UserDictText.Report(0, 0, 1), UserDicts.normalize(src, words, codes))
            assertEquals("", words.readText())
            for ((text, message) in listOf("" to "文件里没有找到词", "你 ni'xx'y" to "认不出这份词库的编码")) {
                src.writeText(text)
                assertEquals(message, assertThrows(IllegalStateException::class.java) {
                    UserDicts.normalize(src, words, codes)
                }.message)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun offlineReplayAndEncryptedRestart() {
        fun doc(name: String) = PinDoc.decode(data("pins/$name.json").toByteArray())!!
        val initial = doc("v1")
        val offline = doc("offline")
        val expected = doc("merged")
        assertEquals("f30b90f743c7ea3b", initial.digest)
        assertEquals("e3b0c44298fc1c14", PinDoc().digest)
        val packet = ClipMessage.of("pins", body = offline.encode()).encode()
        val received = PinDoc.decode(ClipMessage.decode(packet)!!.body)!!
        val merged = PinDoc.merge(initial, received, 5000)
        assertEquals(expected.items, merged.items)
        assertEquals(expected.items, PinDoc.merge(received, initial, 5000).items)

        val key = ByteArray(32) { it.toByte() }
        val sealed = ClipSyncCrypto.seal(key, merged.encode())
        val restored = PinDoc.decode(ClipSyncCrypto.open(key, sealed))!!
        assertEquals(expected.items, PinDoc.merge(restored, offline, 6000).items)
        assertEquals(expected.digest, restored.digest)
        val pinned = restored.pin("abc", 1)
        assertEquals(2001L, PinDoc.merge(initial, pinned, 6000).items.getValue(PinDoc.key("abc")).ts)
    }

    @Test
    fun conflictsExpiryAndOversizedExistingDocument() {
        val live = PinDoc().pin("x", 10)
        val a = live.unpin("x", false, 20)
        val b = live.unpin("x", true, 20)
        for ((left, right) in listOf(a to b, b to a)) {
            assertEquals(left.items, PinDoc.merge(left, right, 30).items)
            assertEquals(left.items, PinDoc.merge(left, live, PinDoc.TOMBSTONE_MS + 19).items)
            assertTrue(PinDoc.merge(left, live, PinDoc.TOMBSTONE_MS + 20).items.isEmpty())
            val tied = PinDoc().pin("x", 20)
            assertEquals(tied.items, PinDoc.merge(left, tied, 30).items)
        }

        val big = PinDoc.Record("字".repeat(22000), true, false, 10)
        val items = (0..500).associate { it.toString() to big }
        val all = PinDoc.merge(PinDoc(items), PinDoc(), 30)
        assertEquals(501, all.live.size)
        assertSame(big, all.items["0"])
        assertNull(NativeCore.mergePins(byteArrayOf(1), 0))
        assertNull(NativeCore.pinsDigest(byteArrayOf(1)))
        assertEquals(0L, NativeCore.newDictionary(byteArrayOf(-1)))
    }
}
