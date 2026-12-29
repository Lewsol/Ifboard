/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.bar

import org.junit.Assert.assertEquals
import org.junit.Test

class PasswordRowTest {

    @Test
    fun initialFollowsOldSwitch() {
        assertEquals("以前开着的老用户默认改用小箭头", PasswordRow.Arrow, PasswordRow.initial(true))
        assertEquals("以前关掉的老用户仍然不显示", PasswordRow.Off, PasswordRow.initial(false))
    }

    @Test
    fun fittingOnlyFallbackOwnRowWhenLow() {
        for (row in PasswordRow.entries) {
            assertEquals("空间够高时都按原样显示", row, row.fitting(low = false))
        }
        assertEquals(PasswordRow.Off, PasswordRow.Off.fitting(low = true))
        assertEquals("矮屏下单独一排太挤，改用小箭头", PasswordRow.Arrow, PasswordRow.OwnRow.fitting(low = true))
        assertEquals(PasswordRow.Arrow, PasswordRow.Arrow.fitting(low = true))
        assertEquals(PasswordRow.Bump, PasswordRow.Bump.fitting(low = true))
    }

    @Test
    fun autofillFaceWhenNothingPresent() {
        for (compact in listOf(false, true)) {
            for (choice in listOf(null, true, false)) {
                assertEquals(
                    "没有建议时一律不显示 (compact=$compact, choice=$choice)",
                    AutofillFace.None,
                    AutofillFace.of(present = false, compact = compact, choice = choice)
                )
            }
        }
    }

    @Test
    fun autofillFaceWhenPresentAndExpanded() {
        assertEquals(AutofillFace.Strip, AutofillFace.of(present = true, compact = false, choice = null))
        assertEquals(AutofillFace.Strip, AutofillFace.of(present = true, compact = false, choice = true))
        assertEquals("关着缩小图标时，划走这次就不再出现", AutofillFace.None, AutofillFace.of(present = true, compact = false, choice = false))
    }

    @Test
    fun autofillFaceWhenPresentAndCompact() {
        assertEquals(AutofillFace.Icon, AutofillFace.of(present = true, compact = true, choice = null))
        assertEquals(AutofillFace.Strip, AutofillFace.of(present = true, compact = true, choice = true))
        assertEquals("开着缩小图标时，划走缩回图标", AutofillFace.Icon, AutofillFace.of(present = true, compact = true, choice = false))
    }
}
