/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeySwipeActionsTest {
    @Test
    fun roundTripKeepsCommandsAndText() {
        val map = mapOf(
            'a' to KeySwipeBinding.Command(KeySwipeCommand.SelectAll),
            'm' to KeySwipeBinding.Text("第一行\n第二行 C:\\new = x"),
            'z' to KeySwipeBinding.Text("text:a=b")
        )
        assertEquals(map, KeySwipeActions.parse(KeySwipeActions.serialize(map)))
    }

    @Test
    fun unknownOrBrokenLinesFallBackToDefault() {
        val parsed = KeySwipeActions.parse("a=future_action\n\nb\n1=copy\nc=text:\nd=copy")
        assertEquals(mapOf('d' to KeySwipeBinding.Command(KeySwipeCommand.Copy)), parsed)
        assertTrue(KeySwipeActions.parse("").isEmpty())
    }

    @Test
    fun oldClearBindingsFallBackToDefault() {
        val raw = "B^=delete_all\na=delete_all\nc=copy"
        assertTrue(KeySwipeActions.parse(raw, up = true).isEmpty())
        assertEquals(mapOf('c' to KeySwipeBinding.Command(KeySwipeCommand.Copy)), KeySwipeActions.parse(raw))
    }

    @Test
    fun upSwipesAreKeptApartFromOldOnes() {
        val main = mapOf('a' to KeySwipeBinding.Command(KeySwipeCommand.SelectAll))
        val up = mapOf('a' to KeySwipeBinding.Text("^=x"), 'q' to KeySwipeBinding.Command(KeySwipeCommand.Copy))
        val raw = KeySwipeActions.serialize(main, up)
        assertEquals(main, KeySwipeActions.parse(raw))
        assertEquals(up, KeySwipeActions.parse(raw, up = true))
        // 旧版存下的没有上滑
        assertTrue(KeySwipeActions.parse("a=copy", up = true).isEmpty())
    }

    @Test
    fun keysWithoutActionCanDoNothing() {
        val none = KeySwipeBinding.Command(KeySwipeCommand.None)
        assertEquals(null, KeySwipeActions.resolve(null, silent = false))
        assertEquals(none, KeySwipeActions.resolve(null, silent = true))
        val text = KeySwipeBinding.Text("x")
        assertEquals(text, KeySwipeActions.resolve(text, silent = true))
        assertEquals(mapOf('g' to none), KeySwipeActions.parse("g=none"))
    }

    @Test
    fun commandIdsAreUnique() {
        assertEquals(KeySwipeCommand.entries.size, KeySwipeCommand.entries.map { it.id }.toSet().size)
    }

    @Test
    fun englishTextIsKeptApartSoOldVersionsStillReadTheRest() {
        val main = mapOf('a' to KeySwipeBinding.Text("。", en = "."), 'b' to KeySwipeBinding.Text("\\甲\n乙", en = "x\\n\ny"))
        val up = mapOf('a' to KeySwipeBinding.Text("？", en = "?"), 'b' to KeySwipeBinding.Text("好"))
        val raw = KeySwipeActions.serialize(main, up)
        assertEquals(main, KeySwipeActions.parse(raw))
        assertEquals(up, KeySwipeActions.parse(raw, up = true))
        // 旧版本只认第二个字符是「=」或接着「^=」的行
        val seenByOld = raw.lines().filter { it[1] == '=' || it.startsWith("^=", 1) }
        assertEquals(4, seenByOld.size)
        // 没填英文的，存下来和以前一个字都不差
        assertEquals("a=text:x", KeySwipeActions.serialize(mapOf('a' to KeySwipeBinding.Text("x"))))
        // 只剩英文那行、或者前面是别的动作：不认
        assertTrue(KeySwipeActions.parse("a~=text:x").isEmpty())
        assertEquals(KeySwipeBinding.Command(KeySwipeCommand.Copy), KeySwipeActions.parse("a=copy\na~=text:x")['a'])
    }

    @Test
    fun languageDecidesWhichTextComesOut() {
        val b = KeySwipeBinding.Text("。", en = ".")
        assertEquals(KeySwipeBinding.Text("。"), KeySwipeActions.inLanguage(b, english = false))
        assertEquals(KeySwipeBinding.Text("."), KeySwipeActions.inLanguage(b, english = true))
        val same = KeySwipeBinding.Text("谢谢")
        assertEquals(same, KeySwipeActions.inLanguage(same, english = true))
        assertEquals(null, KeySwipeActions.inLanguage(null, english = true))
    }
}
