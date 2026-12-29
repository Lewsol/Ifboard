/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.bar

import org.fcitx.fcitx5.android.input.bar.ui.IdleUi.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 四种样式 × 图标开关 × 各种情况全部排一遍 */
class BarLookTest {

    private val yesNo = listOf(false, true)

    private data class Case(
        val row: PasswordRow, val pad: Boolean, val choice: NumbersChoice, val copied: Boolean,
        val present: Boolean, val compact: Boolean, val picked: Boolean?, val empty: Boolean, val menu: Boolean
    ) {
        val look = BarLook.of(row, pad, choice, copied, present, compact, picked, empty, menu)
        /** 选项关着、又被划走了：说好了不再出现 */
        val dismissed = picked == false && (!compact || row == PasswordRow.Bump && !pad)
    }

    private val all = buildList {
        for (row in PasswordRow.entries) for (pad in yesNo) for (choice in NumbersChoice.entries) for (copied in yesNo)
            for (present in yesNo) for (compact in yesNo) for (picked in listOf(null, true, false)) for (empty in yesNo) for (menu in yesNo)
                add(Case(row, pad, choice, copied, present, compact, picked, empty, menu))
    }

    /** 账号露出来的地方：图标、长条、小点、凸块 */
    private fun BarLook.places() = listOf(icon, state == State.InlineSuggestion, dot, bumpAccounts).count { it }

    @Test
    fun accountsShowInExactlyOnePlace() = all.forEach {
        assertEquals(it.toString(), if (it.present && !it.dismissed) 1 else 0, it.look.places())
    }

    @Test
    fun bumpKeepsAccountsOutOfTheBar() = all.filter { it.row == PasswordRow.Bump && !it.pad }.forEach {
        assertFalse(it.toString(), it.look.icon)
        assertTrue(it.toString(), it.look.state == State.Toolbar || it.look.state == State.Empty)
    }

    @Test
    fun iconNeverSharesTheBarWithNumbers() = all.forEach {
        if (it.look.state == State.NumberRow) assertFalse(it.toString(), it.look.icon)
        if (it.look.icon) assertFalse(it.toString(), it.look.dot)
    }

    @Test
    fun arrowAlwaysLeadsToTheOtherSide() = all.filter { it.row == PasswordRow.Arrow && !it.pad && !it.menu }.forEach {
        assertTrue(it.toString(), it.look.arrow)
        when (it.choice) {
            NumbersChoice.Show -> assertEquals(it.toString(), State.NumberRow, it.look.state)
            NumbersChoice.Hide -> assertTrue(it.toString(), it.look.state != State.NumberRow)
            NumbersChoice.Auto -> {}
        }
    }

    @Test
    fun menuSideShowsAccountsAfterTappingTheArrow() {
        for (compact in yesNo) {
            val look = BarLook.of(PasswordRow.Arrow, false, NumbersChoice.Hide, false, true, compact, null, false, false)
            assertTrue(look.icon || look.state == State.InlineSuggestion)
        }
    }

    /** 开着磁贴时数字不能盖住关掉它的那个叉，账号还照样看得到 */
    @Test
    fun openMenuKeepsTheBar() = all.filter { it.menu }.forEach {
        assertFalse(it.toString(), it.look.arrow)
        assertTrue(it.toString(), it.look.state != State.NumberRow)
    }

    @Test
    fun onlyArrowPutsNumbersInTheBar() = all.filter { it.row != PasswordRow.Arrow || it.pad }.forEach {
        assertTrue(it.toString(), it.look.state != State.NumberRow)
        assertFalse(it.toString(), it.look.arrow)
    }

    @Test
    fun outsidePasswordFieldsNothingChanged() {
        fun look(copied: Boolean = false, present: Boolean = false, compact: Boolean = false, picked: Boolean? = null) =
            BarLook.of(PasswordRow.Off, false, NumbersChoice.Auto, copied, present, compact, picked, false, false)
        assertEquals(State.Toolbar, look().state)
        assertEquals(State.Clipboard, look(copied = true, present = true).state)
        assertEquals(State.InlineSuggestion, look(present = true).state)
        assertTrue(look(present = true, compact = true).icon)
        assertEquals(State.InlineSuggestion, look(present = true, compact = true, picked = true).state)
        // 关着「缩成一个图标」时划走就是不要了，不再变成小图标
        assertFalse(look(present = true, picked = false).icon)
    }
}
