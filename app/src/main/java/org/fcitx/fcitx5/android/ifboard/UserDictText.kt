// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 字表索引只读，每次转换各自持有文件的行号、YAML 头状态和累计计数。 */
class UserDictText private constructor(private var handle: Long) : AutoCloseable {
    data class Coded(val code: String, val text: String, val position: Int, val weight: Double = 0.0)
    data class Report(val words: Int, val bad: Int, val codes: Int = 0)

    override fun close() {
        if (handle != 0L) {
            NativeCore.freeDictionary(handle)
            handle = 0
        }
    }

    internal fun convert(
        lines: Sequence<String>,
        codeSink: (Coded) -> Unit = {},
        batchChars: Int = 65536,
        sink: (String, String) -> Unit
    ): Report {
        val state = IntArray(5)
        val batch = StringBuilder()

        fun flush() {
            val (words, codes) = NativeCore.convert(handle, state, batch.toString().toByteArray())
                ?: error("无法解析词库")
            batch.clear()

            for (line in words.decodeToString().lineSequence()) {
                if (line.isNotEmpty()) sink(line.substringBefore('\t'), line.substringAfter('\t'))
            }
            for (line in codes.decodeToString().lineSequence()) {
                if (line.isEmpty()) continue

                val fields = line.split('\t')
                val position = fields[1].toInt()
                val weight = fields[2].toDoubleOrNull() ?: 0.0
                for (i in 3 until fields.size) {
                    codeSink(Coded(fields[0], fields[i], position, weight))
                }
            }
        }

        for (line in lines) {
            batch.append(line).append('\n')
            if (batch.length >= batchChars) flush()
        }
        if (batch.isNotEmpty()) flush()

        return Report(words = state[2], bad = state[4], codes = state[3])
    }

    companion object {
        internal fun from(charTable: Sequence<String>): UserDictText {
            val handle = NativeCore.newDictionary(charTable.joinToString("\n").toByteArray())
            check(handle != 0L) { "无法读取雾凇字表" }
            return UserDictText(handle)
        }

        fun codeLine(c: Coded) = "${c.code}\t${c.position}\t${c.weight}\t${c.text}"

        /** 老词库常是 GBK 或 UTF-16，按内容认编码 */
        fun decode(bytes: ByteArray): String {
            if (bytes.size >= 2) {
                val a = bytes[0].toInt() and 0xFF
                val b = bytes[1].toInt() and 0xFF
                if (a == 0xFF && b == 0xFE) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                if (a == 0xFE && b == 0xFF) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
            return try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("GB18030"))
            }
        }
    }
}
