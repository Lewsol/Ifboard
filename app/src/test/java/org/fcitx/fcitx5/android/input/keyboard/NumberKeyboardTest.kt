/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberKeyboardTest {
    private val rows = NumberKeyboard.layoutFor(true)
    private fun label(k: KeyDef) = (k.appearance as? KeyDef.Appearance.Text)?.displayText

    /** 逗号、句号和数字键一样宽，上下对齐 */
    @Test
    fun punctuationLinesUpWithDigits() {
        assertEquals(listOf("1", "4", "7", ","), rows.map { label(it[1]) })
        assertEquals(listOf("2", "5", "8", "0"), rows.map { label(it[2]) })
        assertEquals(listOf("3", "6", "9", "."), rows.map { label(it[3]) })
        rows.forEach { row ->
            assertEquals(5, row.size)
            assertEquals(rows[0][0].appearance.percentWidth, row[0].appearance.percentWidth, 0f)
            assertEquals(rows[0][4].appearance.percentWidth, row[4].appearance.percentWidth, 0f)
            // 0 是平分剩下的宽度
            assertTrue(row.subList(1, 4).all { it.appearance.percentWidth == 0f })
        }
    }

    /** 关掉开关：回到原来的排法，每一排的宽度正好占满 */
    @Test
    fun classicLayoutIsUntouched() {
        val old = NumberKeyboard.layoutFor(false)
        assertEquals(listOf("返回", ",", "!?#", "0", "=", ".", null), old[3].map(::label))
        assertEquals("%", label(old[0].last()))
        assertTrue(old[1].last() is MiniSpaceKey)
        assertTrue(old[2].last() is BackspaceKey)
        assertEquals(0.15f, old[1].last().appearance.percentWidth, 0f)
        assertEquals(0.15f, old[2].last().appearance.percentWidth, 0f)
        val bottom = old[3].dropLast(1).sumOf { it.appearance.percentWidth.toDouble() }
        assertEquals(0.85, bottom, 0.001)
    }

    /** 退格不挨着句号和回车 */
    @Test
    fun backspaceIsAwayFromReturn() {
        assertTrue(rows[0].last() is BackspaceKey)
        assertTrue(rows[1].last() is MiniSpaceKey)
        assertTrue(rows[2].last() is LayoutSwitchKey)
        assertTrue(rows[3].last() is ReturnKey)
    }
}
