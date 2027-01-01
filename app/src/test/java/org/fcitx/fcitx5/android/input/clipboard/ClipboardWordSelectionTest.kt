/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.clipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardWordSelectionTest {

    @Test
    fun repeatedWordsToggleIndependentlyAndKeepSourceOrder() {
        val words = ClipboardWordSelection("go home go now")
        assertEquals("", words.selectedText())
        words.toggle(2)
        assertFalse(words.isSelected(0))
        assertTrue(words.isSelected(2))
        words.toggle(1)
        assertEquals("home go", words.selectedText())
        words.toggle(2)
        words.toggle(3)
        assertEquals("home now", words.selectedText())
    }

    @Test
    fun adjacentWordsPreserveWhitespaceAndSelectAllRestoresOriginal() {
        val text = "  first\tsecond\r\nthird last  "
        val words = ClipboardWordSelection(text)
        assertEquals(4, words.size)
        words.toggle(1)
        words.toggle(2)
        assertEquals("second\r\nthird", words.selectedText())
        words.selectAll()
        assertEquals(text, words.selectedText())
        words.clear()
        assertEquals("", words.selectedText())
        assertTrue((0 until words.size).none(words::isSelected))
    }

    @Test
    fun chinesePunctuationCanBeSkippedWithoutInsertingSpaces() {
        val words = ClipboardWordSelection("今天，明天！")
        for (i in 0 until words.size) {
            if (words.token(i) != "，") words.toggle(i)
        }
        assertEquals("今天明天！", words.selectedText())
    }

    @Test
    fun characterModePreservesPartialWordsAndEmojiAcrossSwitches() {
        val words = ClipboardWordSelection("abc 明天🙂")
        words.toggle(0)
        words.setCharacterMode(true)
        assertEquals(listOf("a", "b", "c", "明", "天", "🙂"), (0 until words.size).map(words::token))
        assertEquals("abc", words.selectedText())
        words.toggle(1)
        words.toggle(2)
        words.toggle(5)
        assertEquals("a🙂", words.selectedText())
        words.setCharacterMode(false)
        assertEquals("a🙂", words.selectedText())
    }

    @Test
    fun blankTextHasNoSelectableTokens() {
        val words = ClipboardWordSelection(" \t\n")
        assertEquals(0, words.size)
        assertEquals("", words.selectedText())
    }

    @Test
    fun complexEmojiStayTogetherInCharacterMode() {
        val words = ClipboardWordSelection("👍🏽👨‍👩‍👧‍👦🇨🇳🇯🇵e\u0301")
        words.setCharacterMode(true)
        assertEquals(
            listOf("👍🏽", "👨‍👩‍👧‍👦", "🇨🇳", "🇯🇵", "e\u0301"),
            (0 until words.size).map(words::token)
        )
        words.toggle(1)
        words.toggle(2)
        assertEquals("👨‍👩‍👧‍👦🇨🇳", words.selectedText())
    }

    @Test
    fun switchingModeKeepsVisibleWordAndPreviewLimitDoesNotTruncatePaste() {
        val words = ClipboardWordSelection("one two three four")
        val first = words.setCharacterMode(true, firstVisible = 2)
        assertEquals(6, first)
        assertEquals(2, words.setCharacterMode(false, firstVisible = first + 1))
        words.selectAll()
        words.toggle(1)
        assertEquals("one th", words.selectedText(limit = 6))
        assertEquals("one three four", words.selectedText())
    }
}
