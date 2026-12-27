/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AltTextTest {
    private fun c(v: Long) = v.toInt()

    private val white = c(0xffffffff)
    private val black = c(0xff1b1b1d)

    /** 有的手机给的动态取色：功能键深底白字，白字写到白键上就看不见了 */
    private val deepKeys = ThemePreset.PlainLight.copy(altKeyBackgroundColor = c(0xff6a6f7c), altKeyTextColor = white)

    @Test
    fun invisibleTextFallsBackToKeyText() {
        assertEquals(deepKeys.keyTextColor, deepKeys.altTextOnKey)
        assertEquals(deepKeys.keyTextColor, deepKeys.altTextOnPanel)
        // 功能键自己的字不动
        assertEquals(white, deepKeys.altKeyTextColor)
    }

    /** 内置皮肤本来都看得清，一个都不能变 */
    @Test
    fun builtinThemesStayTheSame() {
        val all = ThemePreset::class.java.declaredMethods
            .filter { it.returnType == Theme.Builtin::class.java && it.parameterCount == 0 }
            .map { it.invoke(ThemePreset) as Theme.Builtin }
        assertTrue(all.size >= 13)
        for (t in all) {
            assertEquals(t.name, t.altKeyTextColor, t.altTextOnKey)
            assertEquals(t.name, t.altKeyTextColor, t.altTextOnPanel)
        }
    }

    /** 背景是图片的皮肤，不知道后面是什么，听皮肤自己的 */
    @Test
    fun seeThroughPanelsKeepTheirColor() {
        val glass = deepKeys.copy(barColor = 0x26ffffff, keyBackgroundColor = 0x26ffffff)
        assertEquals(white, glass.altTextOnPanel)
        assertEquals(white, glass.altTextOnKey)
    }

    @Test
    fun onlySwapsWhenItHelps() {
        assertEquals(black, PlateColor.visible(white, black, c(0xfff7f7f7)))
        assertEquals(c(0xff6e6e6e), PlateColor.visible(c(0xff6e6e6e), black, white))
        // 两个都看不清时不换
        assertEquals(c(0xfff0f0f0), PlateColor.visible(c(0xfff0f0f0), white, white))
    }

    @Test
    fun overBlends() {
        assertEquals(white, PlateColor.over(white, black))
        assertEquals(c(0xff808080), PlateColor.over(c(0x80ffffff), c(0xff000000)))
        assertEquals(0x26, PlateColor.over(0x26ffffff, 0) ushr 24)
    }
}
