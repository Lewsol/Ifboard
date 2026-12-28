/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class PunctCapsTest {
    @Test
    fun symbolPageFollowsLanguage() {
        val marks = listOf("!", "?", ":", ";", ",", ".", "(", ")", "[", "]", "<", ">")
        assertEquals(listOf("！", "？", "：", "；", "，", "。", "（", "）", "【", "】", "《", "》"), marks.map { PunctCaps.ofSymbolPage(it, true) })
        assertEquals(marks, marks.map { PunctCaps.ofSymbolPage(it, false) })
        // 没有中文写法的、本来就是中文的，两边一样
        for (same in listOf("@", "#", "5", "、", "“", "+", "12\n34")) assertEquals(same, PunctCaps.ofSymbolPage(same, true))
    }

    @Test
    fun dotAndColonAfterDigitsStayAscii() {
        assertEquals(".", PunctCaps.typedOnSymbolPage(".", '3', true))
        assertEquals(":", PunctCaps.typedOnSymbolPage(":", '2', true))
        assertEquals("，", PunctCaps.typedOnSymbolPage(",", '3', true))
        assertEquals("。", PunctCaps.typedOnSymbolPage(".", '好', true))
        assertEquals("。", PunctCaps.typedOnSymbolPage(".", null, true))
    }
}
