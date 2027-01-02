/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 让语音认识用户常用的词（人名、术语、自己加的词）。词只在手机上用，不上传。
 */
package org.fcitx.fcitx5.android.ifboard.voice

import android.content.Context
import org.fcitx.fcitx5.android.ifboard.ChineseUserDict
import org.fcitx.fcitx5.android.ifboard.WordLearner
import org.fcitx.fcitx5.android.ifboard.CompletionsStore
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object VoiceHotwords {
    const val PREF = "ifb_voice_hotwords"
    private const val MAX_CHINESE = 300
    private const val MAX_ENGLISH = 100
    private const val MIN_COUNT = 2

    /** 给识别器用的两个文件：热词表和分词表；没有可用的词时返回 null */
    fun prepare(ctx: Context, model: VoiceModel.Files): Pair<File, File>? = try {
        val bpe = model.bpe
        if (bpe == null) null else {
            val dir = File(ctx.cacheDir, "voice").apply { mkdirs() }
            val vocab = File(model.tokens.parentFile, "bpe.vocab")
            if (vocab.length() == 0L) vocab.writeText(vocabText(bpe.readBytes()))
            val tokens = model.tokens.useLines { l -> l.map { it.substringBefore(' ') }.toHashSet() }
            val lines = personalLines(
                WordLearner.rimeDir(ctx),
                ChineseUserDict.list(ctx).asSequence().filter { it.count >= MIN_COUNT }.map { it.text },
                tokens
            )
            val file = File(dir, "hotwords.txt")
            if (lines.isEmpty()) {
                file.delete()
                null
            } else file.apply { writeText(lines.joinToString("\n", postfix = "\n")) } to vocab
        }
    } catch (e: Exception) {
        Timber.w(e, "voice hotwords skipped")
        null
    }

    internal fun personalLines(rimeDir: File, chinese: Sequence<String>, tokens: Set<String>): List<String> {
        val blocked = WordLearner.readBlocked(rimeDir)
        val text = File(rimeDir, WordLearner.MANUAL_FILE).takeIf { it.isFile }?.readText().orEmpty()
        val manual = CompletionsStore.parse(text.removePrefix("\uFEFF")).entries.asSequence()
            .filterNot { it.isAlias }.map { it.value }
        val english = WordLearner.listLearned(rimeDir).asSequence().filter { it.count >= MIN_COUNT }.map { it.word }
        // 先按词去重和屏蔽，再分词、截断，避免大小写变体或超额词挤掉真正可用的热词。
        return lines(
            (manual + chinese).filterNot { it.lowercase() in blocked }.distinct(),
            (manual + english).filterNot { it.lowercase() in blocked }.distinctBy { it.lowercase() },
            tokens
        )
    }

    /**
     * 每行一个词，汉字之间用空格隔开。识别库只要遇到一个编不进去的字就会作废整张表，
     * 所以模型不认识的字、数字和符号都先去掉。
     */
    fun lines(chinese: Sequence<String>, english: Sequence<String>, tokens: Set<String>): List<String> {
        val zh = chinese
            .filter { w -> w.length in 2..8 && w.all { it in '\u4e00'..'\u9fff' && "▁$it" in tokens } }
            .take(MAX_CHINESE).map { it.toList().joinToString(" ") }
        val en = english
            .filter { w -> w.length in 3..24 && w.all { it in 'a'..'z' || it in 'A'..'Z' } }
            .take(MAX_ENGLISH)
        return (zh + en).distinct().toList()
    }

    private val englishToken = Regex("""(?<![A-Za-z0-9_@./'-])[A-Za-z]{2,24}(?![A-Za-z0-9_@/'-]|\.[A-Za-z0-9])""")

    /** 精准模型偶尔仍会把专名听成两个词。只对本次加载的、带大写的热词恢复写法。 */
    fun restoreNames(text: String, hotwords: String?): String {
        if (hotwords.isNullOrEmpty()) return text
        val names = hotwords.lineSequence().filter { it.any { c -> c in 'A'..'Z' } }.associateBy { it.lowercase() }
        if (names.isEmpty()) return text
        val parts = englishToken.findAll(text).toList()
        return buildString {
            var start = 0
            for ((index, part) in parts.withIndex()) {
                if (part.range.first < start) continue
                val key = part.value.lowercase()
                val next = parts.getOrNull(index + 1)
                val end = part.range.last + 1
                // 只合并两个完整片段，中间恰好一个空格。保留标点、网址、邮箱、数字型号和换行。
                val joined = if (next != null && next.range.first == end + 1 && text[end] == ' ')
                    names[key + next.value.lowercase()]?.takeIf { it.length >= 6 }
                else null
                val name = joined ?: names[key] ?: continue
                append(text, start, part.range.first)
                append(name)
                start = if (joined == null) end else checkNotNull(next).range.last + 1
            }
            append(text, start, text.length)
        }
    }

    /** 从 sentencepiece 的 bpe.model（protobuf）里取出「片段 分数」表，识别库要的是这种文本格式 */
    fun vocabText(model: ByteArray): String {
        val out = StringBuilder()
        val b = ByteBuffer.wrap(model).order(ByteOrder.LITTLE_ENDIAN)
        while (b.hasRemaining()) {
            val key = varint(b)
            if (key == 10) { // ModelProto.pieces
                val end = varint(b).let { it + b.position() }
                var piece = ""
                var score = 0f
                while (b.position() < end) {
                    when (val k = varint(b)) {
                        10 -> piece = ByteArray(varint(b)).also { b.get(it) }.toString(Charsets.UTF_8)
                        21 -> score = b.float
                        else -> skip(b, k)
                    }
                }
                out.append(piece).append('\t').append(score).append('\n')
            } else skip(b, key)
        }
        return out.toString()
    }

    private fun varint(b: ByteBuffer): Int {
        var r = 0L
        var shift = 0
        while (true) {
            val c = b.get().toInt()
            r = r or ((c and 0x7f).toLong() shl shift)
            if (c >= 0) return r.toInt()
            shift += 7
        }
    }

    private fun skip(b: ByteBuffer, key: Int) {
        val n = when (key and 7) {
            0 -> { varint(b); 0 }
            1 -> 8
            2 -> varint(b)
            5 -> 4
            else -> error("bad bpe.model")
        }
        b.position(b.position() + n)
    }
}
