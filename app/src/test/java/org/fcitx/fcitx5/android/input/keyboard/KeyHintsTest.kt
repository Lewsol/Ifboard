/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 键上标的小字、整排填写、左边一条的符号 */
class KeyHintsTest {
    private val copy = KeySwipeBinding.Command(KeySwipeCommand.Copy)
    private val letter = KeySwipeBinding.Command(KeySwipeCommand.Letter)
    private val both = SwipeSymbolDirection.Both
    private val up = SwipeSymbolDirection.Up

    /** 默认设置下和以前一样 */
    @Test
    fun defaultHintsAreUnchanged() {
        assertEquals(SwipeHints.Hint("@", false), SwipeHints.of("@", null, null, up, false))
        assertEquals(SwipeHints.Hint("复制", true), SwipeHints.of("@", copy, copy, both, false))
        assertEquals(SwipeHints.Hint("复制", true, "@"), SwipeHints.of("@", copy, null, both, false))
        assertEquals(SwipeHints.Hint("@", false, "复制"), SwipeHints.of("@", null, copy, both, false))
    }

    @Test
    fun onlyCustomHidesTheOtherSide() {
        assertEquals("", SwipeHints.of("@", copy, null, both, true).lower)
        assertEquals("", SwipeHints.of("@", null, copy, both, true).upper)
        // 两边都没设过的键照旧标原来的符号
        assertEquals(SwipeHints.Hint("@", false), SwipeHints.of("@", null, null, both, true))
    }

    @Test
    fun letterIsNotWrittenTwice() {
        val h = SwipeHints.of("@", letter, null, both, false)
        assertEquals("" to "@", h.upper to h.lower)
        assertTrue(h.middle)
    }

    @Test
    fun lettersCase() {
        assertFalse(LettersCase.Off.upper(true) || LettersCase.Off.upper(false) || LettersCase.Chinese.upper(false))
        assertTrue(LettersCase.Chinese.upper(true) && LettersCase.Always.upper(true) && LettersCase.Always.upper(false))
    }

    @Test
    fun sogouPresetSurvivesSaving() {
        val map = KeySwipeActions.Sogou
        assertEquals(('a'..'z').toSet() - "qwertyuiop".toSet(), map.keys)
        assertEquals("~!@#%“”*?()-_:;/", "asdfghjklzxcvbnm".map { map.getValue(it).short }.joinToString(""))
        assertEquals(map, KeySwipeActions.parse(KeySwipeActions.serialize(map)))
        assertTrue(SwipeHints.of("1", null, map['d'], up, false).symbol)
        // 用户自己填的字不变大小
        assertFalse(SwipeHints.of("1", null, KeySwipeBinding.Text("@"), up, false).symbol)
    }

    private val row = "asd"
    private val symbols = mapOf('a' to "@", 's' to "#", 'd' to "")
    private fun parse(text: String, old: Map<Char, KeySwipeBinding> = emptyMap(), silent: Boolean = false) =
        KeySwipeRows.parse(text, row, old, symbols, silent)

    @Test
    fun rowRoundTrip() {
        val old = mapOf('a' to copy, 's' to KeySwipeBinding.Text("a b"), 'q' to copy)
        val text = KeySwipeRows.format(row, old, symbols, false)
        assertEquals("{复制} {保留} {无}", text)
        assertEquals(KeySwipeRows.Result.Ok(old), parse(text, old))
        // 没设过的一排原样存回去，不能多出动作
        assertEquals(KeySwipeRows.Result.Ok(emptyMap()), parse(KeySwipeRows.format(row, emptyMap(), symbols, false)))
        assertEquals(KeySwipeRows.Result.Ok(emptyMap()), parse(KeySwipeRows.format(row, emptyMap(), symbols, true), silent = true))
    }

    @Test
    fun rowEditing() {
        val old = mapOf('a' to copy, 'q' to copy)
        assertEquals(
            KeySwipeRows.Result.Ok(mapOf('q' to copy, 's' to KeySwipeBinding.Text("你好"), 'd' to KeySwipeBinding.Text("{"))),
            parse("  @ 你好\n{ ", old)
        )
        assertEquals(KeySwipeRows.Result.WrongCount(3, 2), parse("1 2"))
        assertEquals(KeySwipeRows.Result.Unknown("{飞}"), parse("1 {飞} 3"))
    }

    /** 每个动作都能写成一行再读回来 */
    @Test
    fun everyCommandHasItsOwnName() {
        for (c in KeySwipeCommand.entries) {
            val old = mapOf('a' to KeySwipeBinding.Command(c))
            val text = KeySwipeRows.format(row, old, symbols, false)
            assertEquals(3, text.split(' ').size)
            assertEquals(c.name, KeySwipeRows.Result.Ok(old), parse(text))
        }
    }

    @Test
    fun stripSymbols() {
        assertEquals(listOf("+", "元", "￥"), StripSymbols.parse(" +  元\n￥ + "))
        assertTrue(StripSymbols.parse("  \n").isEmpty())
        assertEquals("一二三四五六七八", StripSymbols.parse("一二三四五六七八九十").single())
        assertEquals("abcdefg", StripSymbols.parse("abcdefg😀").single())
        assertEquals(StripSymbols.MAX_COUNT, StripSymbols.parse((1..200).joinToString(" ")).size)
        assertEquals("-", StripSymbols.typed("−"))
        assertEquals(16, StripSymbols.Number.builtIn.size)
        for (s in StripSymbols.entries) assertEquals(s.builtIn, StripSymbols.parse(s.builtIn.joinToString(" ")))
    }
}
