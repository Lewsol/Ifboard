/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import org.junit.Assert.assertEquals
import org.junit.Test

class MixedSpacingTest {
    @Test
    fun keepsLettersAndDigitsTogether() {
        assertEquals("用 AI 写了 3 篇", MixedSpacing().format("用AI写了3篇").text)
        assertEquals("第 2 代 iPhone15Pro 到了", MixedSpacing().format("第2代iPhone15Pro到了").text)
        assertEquals("A1 中文 B2", MixedSpacing().format("A1中文B2").text)
    }

    @Test
    fun leavesWhitespacePunctuationAndNumbersIntact() {
        val original = "版本 v1.2.3，下午 3:30 见！\n（ABC）  5,000.25\t元😊abc"
        assertEquals(original, MixedSpacing().format(original).text)
        assertEquals("约 3.14 米", MixedSpacing().format("约3.14米").text)
        assertEquals("值 12:30。", MixedSpacing().format("值12:30。").text)
        assertEquals("", MixedSpacing("前", "Q").format("").text)
    }

    @Test
    fun spacesBothSidesOfTheReplacement() {
        assertEquals(" AB12 ", MixedSpacing("中文", "名字").format("AB12").text)
        assertEquals(" 年 ", MixedSpacing("2026", "12").format("年").text)
        assertEquals("A", MixedSpacing("前 ", " 后").format("A").text)
        assertEquals(" B ", MixedSpacing("前", "后").format(" B ").text)
        assertEquals("𠮷 X 𠮷", MixedSpacing().format("𠮷X𠮷").text)
        assertEquals(" X ", MixedSpacing("𠮷", "𠮷").format("X").text)
    }

    @Test
    fun composingWordAndFinalCommitHaveTheSameSpacing() {
        val context = MixedSpacing("用", "写")
        for (word in listOf("", "A", "AI", "AI2", "AI2。", "中文", "（", "🙂")) {
            val prefix = if (context.needsPrefix(word)) " " else ""
            val suffix = if (context.needsSuffix(word)) " " else ""
            val committed = if (MixedSpacing.mayNeedSpace(word)) context.format(word).text else word
            assertEquals(prefix + word + suffix, committed)
        }
    }

    @Test
    fun consecutiveKeysUseThePreviousCursor() {
        var before = "买"
        var after = "吧"
        var atSuffix = false
        for (key in listOf("A", "B", "1", "2", "个")) {
            val (text, cursor, suffix, remove) = MixedSpacing(before, after).format(key, atAutoSuffix = atSuffix)
            val offset = if (cursor == -1) text.length else cursor
            before += text.take(offset)
            if (remove) after = after.drop(1)
            after = text.drop(offset) + after
            atSuffix = suffix
            if (key == "2") assertEquals("买 AB12| 吧", "$before|$after")
        }
        assertEquals("买 AB12 个|吧", "$before|$after")
    }

    @Test
    fun onlyRemovesAnAutomaticSpaceAtTheSamePosition() {
        val spacing = MixedSpacing("2", " 吧")
        assertEquals(true, spacing.format(" ", atAutoSuffix = true).removeOldSuffix)
        assertEquals(true, spacing.format("，", atAutoSuffix = true).removeOldSuffix)
        assertEquals(false, spacing.format("个").removeOldSuffix)
        assertEquals(false, MixedSpacing("2", "吧").format("个", atAutoSuffix = true).removeOldSuffix)
        assertEquals(false, MixedSpacing("前", " 吧").format("个", atAutoSuffix = true).removeOldSuffix)
    }

    @Test
    fun mapsTheEngineCursorThroughInsertedSpaces() {
        val spacing = MixedSpacing("前", "后")
        assertEquals(MixedSpacing.Insertion(" abc ", 1, true), spacing.format("abc", 0))
        assertEquals(MixedSpacing.Insertion(" abc ", 3, true), spacing.format("abc", 2))
        assertEquals(MixedSpacing.Insertion(" abc ", 4, true), spacing.format("abc", 3))
        assertEquals(MixedSpacing.Insertion(" A 中 B ", 5, true), spacing.format("A中B", 2))
        assertEquals(MixedSpacing.Insertion(" A", -1), MixedSpacing("前").format("A"))
    }
}
