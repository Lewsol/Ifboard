/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.clipboard

import java.text.BreakIterator
import java.util.BitSet
import java.util.Locale

/** 选区按原文位置记录，重复的词各自独立，切换按词和按字时也不会丢失选区。 */
internal class ClipboardWordSelection(val text: String) {
    private val selected = BitSet(text.length)
    private val characters = ArrayList<IntRange>()
    private val wordStarts = BitSet(text.length)
    private var selectableLength = 0

    init {
        // Android 的 java.text.BreakIterator 使用系统 ICU 词典，兼容 API 23。
        val words = BreakIterator.getWordInstance(Locale.SIMPLIFIED_CHINESE)
        words.setText(text)
        var boundary = words.first()
        while (boundary != BreakIterator.DONE) {
            wordStarts.set(boundary)
            boundary = words.next()
        }

        val chars = BreakIterator.getCharacterInstance(Locale.ROOT)
        chars.setText(text)
        var start = chars.first()
        var end = chars.next()
        while (end != BreakIterator.DONE) {
            // 较旧的系统可能在肤色修饰符、旗帜或组合表情中间断开。
            if (end == text.length || !joinsEmoji(start, end)) {
                if (!text[start].isWhitespace()) {
                    characters.add(start until end)
                    selectableLength += end - start
                }
                start = end
            }
            end = chars.next()
        }
    }

    private fun joinsEmoji(start: Int, end: Int): Boolean {
        val next = text.codePointAt(end)
        return next == 0x200D || text[end - 1] == '\u200D' || next in 0x1F3FB..0x1F3FF ||
            (next in 0x1F1E6..0x1F1FF && end - start == 2 && text.codePointAt(start) in 0x1F1E6..0x1F1FF)
    }

    // 按字选了一个词的一部分时，只在选区边界额外断开，避免切回按词后扩大选区。
    private fun groupWords(): List<IntRange> = buildList {
        var start = 0
        for ((i, char) in characters.withIndex()) {
            val next = characters.getOrNull(i + 1)
            if (next == null || char.last + 1 != next.first || wordStarts[next.first] ||
                selected[char.first] != selected[next.first]
            ) {
                add(characters[start].first..char.last)
                start = i + 1
            }
        }
    }

    private var tokens: List<IntRange> = groupWords()
    val size get() = tokens.size
    val hasSelection get() = !selected.isEmpty
    private val allSelected get() = hasSelection && selected.cardinality() == selectableLength

    fun token(index: Int) = text.substring(tokens[index])
    fun isSelected(index: Int) = selected[tokens[index].first]

    /** 通过原文偏移找回正在看的词。 */
    fun setCharacterMode(enabled: Boolean, firstVisible: Int = 0): Int {
        val offset = tokens.getOrNull(firstVisible)?.first ?: 0
        tokens = if (enabled) characters else groupWords()
        val position = tokens.binarySearchBy(offset) { it.first }
        return if (position >= 0) position else (-position - 2).coerceAtLeast(0)
    }

    fun toggle(index: Int) {
        val range = tokens[index]
        selected.flip(range.first, range.last + 1)
    }

    fun selectAll() {
        for (range in tokens) selected.set(range.first, range.last + 1)
    }

    fun clear() = selected.clear()

    /** 预览只拼接能显示的开头，真正粘贴时才取完整选区。 */
    fun selectedText(limit: Int = Int.MAX_VALUE): String {
        if (allSelected) return text.take(limit)
        return buildString {
            var end = 0
            var start = selected.nextSetBit(0)
            while (start >= 0 && length < limit) {
                if (end > 0) {
                    // 相邻的词保留原空格、换行。跳过一段英文时避免把两边的单词粘起来。
                    if ((end until start).all { text[it].isWhitespace() }) {
                        append(text, end, end + minOf(start - end, limit - length))
                    } else if (text[end - 1].isAsciiWord() && text[start].isAsciiWord() &&
                        (end until start).any { text[it].isWhitespace() }
                    ) {
                        append(' ')
                    }
                }
                end = selected.nextClearBit(start)
                append(text, start, start + minOf(end - start, limit - length))
                start = selected.nextSetBit(end)
            }
        }
    }

    private fun Char.isAsciiWord() = code < 128 && isLetterOrDigit()
}
