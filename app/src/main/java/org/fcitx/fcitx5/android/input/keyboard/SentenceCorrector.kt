// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.ifboard.WordLearner
import org.fcitx.fcitx5.android.input.keyboard.TypoCorrector.Suggestion

/**
 * 长句只修一处。先分别从两端分词，只有能接上左右两段的音节才值得尝试。
 * 改动的音节可与两侧合成词，比较的是整条路径，前后文不必在整词表里。
 */
internal object SentenceCorrector {
    private data class Path(val text: String, val score: Float)
    private val empty = Path("", 0f)
    private const val MIN_PROMOTE_PRIOR = 9f
    private const val MIN_VALID_GAIN = 2f

    // 小鹤在首个非法键对处停止展开，最后一个音节和余下编码可能连写成「chijf」。
    private fun alignFlypy(input: String, tokens: List<String>): List<String>? {
        var at = 0
        return tokens.mapIndexed { i, token ->
            val code = if (i == tokens.lastIndex) {
                val tail = input.substring(at)
                val raw = tail.drop(2)
                if (token != tail && !(tail.length >= 2 && token.endsWith(raw) &&
                        GlideTyping.flypy(token.removeSuffix(raw)) == tail.take(2))) return null
                tail
            } else GlideTyping.flypy(token) ?: token
            if (!input.startsWith(code, at)) return null
            at += code.length
            code
        }.takeIf { at == input.length }
    }

    private fun blocked(word: String): Boolean {
        for (i in word.indices) for (end in i + 2..word.length) {
            if (WordLearner.isBlocked(word.substring(i, end))) return true
        }
        return false
    }

    fun suggest(
        input: String, mode: GlideTyping.Mode, dict: GlideTyping.Dict, top: String, preedit: String?,
        ambiguous: Boolean, tapDrop: (Int, Char) -> Float
    ): List<Suggestion> {
        val words = dict.codeToIdx ?: return emptyList()
        val syllables = dict.validSyllables ?: return emptyList()
        val fly = mode == GlideTyping.Mode.Flypy
        val n = input.length
        val maxWord = if (fly) 8 else 18
        val maxSyl = if (fly) 2 else 6
        if (input in words || top.any { it !in '\u3400'..'\u9fff' }) return emptyList()

        // 有已选汉字、分隔符或编辑后触点与拼音不一致时不做整句替换。小鹤可显示展开的全拼。
        val tokens = preedit?.split(' ')?.filter { it.isNotEmpty() }
        val parts = when {
            tokens == null -> null
            tokens.joinToString("") == input -> tokens
            fly -> alignFlypy(input, tokens) ?: return emptyList()
            else -> return emptyList()
        }
        val offsets = parts?.takeIf { it.size == top.length }?.runningFold(0) { len, s -> len + s.length }
        val valid = if (fly) n % 2 == 0 && input.chunked(2).all { it in syllables }
            else TypoCorrector.pinyinSyllableCount(input) >= 0
        if (valid && !ambiguous) return emptyList()
        if (!fly && !valid && TypoCorrector.pinyinSyllableCount(input, true) == 0) return emptyList()

        // 每多切一个词付一次代价，避免「一」「起」两份单字词频压过「一起」。
        fun weight(id: Int) = dict.prior(id) - if (dict.outputs[id].length == 1) 17f else 16f
        val left = arrayOfNulls<Path>(n + 1)
        val right = arrayOfNulls<Path>(n + 1)
        left[0] = empty
        right[n] = empty
        fun extend(paths: Array<Path?>, from: Int, step: Int) {
            val prev = paths[from] ?: return
            val limit = minOf(maxWord, if (step > 0) n - from else from)
            for (len in 2..limit step (if (fly) 2 else 1)) {
                val to = from + step * len
                val code = input.substring(minOf(from, to), maxOf(from, to))
                val id = words[code] ?: continue
                val score = prev.score + weight(id)
                if (score <= (paths[to]?.score ?: Float.NEGATIVE_INFINITY)) continue
                val word = dict.outputs[id]
                if (WordLearner.isBlocked(word)) continue
                paths[to] = Path(if (step > 0) prev.text + word else word + prev.text, score)
            }
        }
        for (i in 0 until n) extend(left, i, 1)
        val partial = fly && n % 2 == 1 && left[n - 1] != null
        for (i in n downTo 1) extend(right, i, -1)

        var best: Suggestion? = null
        // [a,b) 是改动音节，向两边各试至多一个词长。未改动处优先沿用引擎选的同音字和专名。
        fun consider(a: Int, b: Int, replacement: String, cost: Float) {
            val delta = replacement.length - (b - a)
            for (start in maxOf(0, b + delta - maxWord)..a) {
                val prefix = left[start] ?: continue
                for (end in b..minOf(n, start + maxWord - delta)) {
                    val suffix = right[end] ?: continue
                    val code = input.substring(start, a) + replacement + input.substring(b, end)
                    val id = words[code] ?: continue
                    val word = dict.outputs[id]
                    if (word.length < 2) continue
                    val score = prefix.score + weight(id) + suffix.score - cost
                    if (score <= (best?.score ?: Float.NEGATIVE_INFINITY)) continue
                    val before = offsets?.indexOf(start) ?: -1
                    val after = offsets?.indexOf(end) ?: -1
                    val text = (if (before >= 0) top.take(before) else prefix.text) + word +
                        (if (after >= 0) top.substring(after) else suffix.text)
                    if (WordLearner.isBlocked(text) || blocked(word)) continue
                    val promote = !valid && !partial && !TypoCorrector.fuzzyEnabled && dict.prior(id) >= MIN_PROMOTE_PRIOR
                    best = Suggestion(text, input.replaceRange(a, b, replacement), promote, score, code)
                }
            }
        }

        // 小鹤前面的键对都合法时不要拆开重试整句。只给末字补漏键，或检查最后一词的连击。
        val first = if (partial) maxOf(0, n - 5) else 0
        for (a in first until n) {
            if (left[a] == null) continue
            // 两个音节交界也可能打反，如 chi fan → chf ian。
            if (!valid && !partial) {
                for (cut in a + (if (fly) 2 else 1)..minOf(n - 1, a + maxSyl)) {
                    if (input[cut] == input[cut - 1]) continue
                    val l = input.substring(a, cut - 1) + input[cut]
                    if (l !in syllables) continue
                    for (b in cut + 1..minOf(n, cut + maxSyl)) {
                        if (right[b] == null) continue
                        val r = input[cut - 1] + input.substring(cut + 1, b)
                        if (r in syllables) consider(a, b, l + r, TypoCorrector.SWAP_COST)
                    }
                }
            }
            for (b in a + 1..minOf(n, a + maxSyl + 1)) {
                if (right[b] == null) continue
                val old = input.substring(a, b)
                fun check(s: String, cost: Float) {
                    if (s in syllables) consider(a, b, s, cost)
                }
                if (old.length <= maxSyl && (!fly || old.length == 2)) {
                    for (i in old.indices) {
                        // 合法长句只允许落在边界的邻键作为备选。
                        for (c in 'a'..'z') {
                            if (c == old[i]) continue
                            val drop = tapDrop(a + i, c)
                            if (drop <= (if (valid) 1.5f else 8.5f)) {
                                check(old.replaceRange(i, i + 1, c.toString()), drop)
                            }
                        }
                        if (!valid && i > 0 && old[i - 1] != old[i]) {
                            check(old.replaceRange(i - 1, i + 1, "${old[i]}${old[i - 1]}"), TypoCorrector.SWAP_COST)
                        }
                    }
                }
                if (valid) continue
                for (i in old.indices) {
                    if (old.getOrNull(i - 1) == old[i]) continue
                    val twice = old.getOrNull(i + 1) == old[i]
                    if (partial && !twice) continue
                    check(old.removeRange(i, i + 1), if (twice) TypoCorrector.DOUBLE_COST else TypoCorrector.EXTRA_COST)
                }
                if (old.length < maxSyl && (!partial || b == n)) {
                    for (i in 0..old.length) for (c in 'a'..'z') {
                        if (i > 0 && old[i - 1] == c) continue
                        check(old.replaceRange(i, i, c.toString()), TypoCorrector.MISS_COST)
                    }
                }
            }
        }
        val result = best ?: return emptyList()
        if (result.word == top || valid && result.score < (left[n]?.score ?: 0f) + MIN_VALID_GAIN) return emptyList()
        return listOf(result)
    }
}
