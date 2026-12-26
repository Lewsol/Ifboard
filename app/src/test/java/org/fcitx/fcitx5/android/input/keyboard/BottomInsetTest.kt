/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class BottomInsetTest {
    private fun inset(
        reported: Int, tappable: Int = 0, landscape: Boolean = true, buttons: Boolean = false, overlaid: Boolean = false
    ) = KeyboardLayoutMetrics.bottomInsetPx(reported, tappable, landscape, buttons, overlaid, 3f)

    @Test
    fun landscapeLeavesOnlyTheHandle() {
        assertEquals(60, inset(144)) // 系统报 48dp
        assertEquals(60, inset(60)) // 小米报 20dp，不变
        assertEquals(0, inset(0)) // 用户隐藏了小白条
        assertEquals(42, inset(0, overlaid = true)) // vivo
        assertEquals(42, inset(0, overlaid = true, buttons = true))
    }

    private fun system(
        nav: Int, gesture: Int, tappable: Int = 0, misreports: Boolean = false, flush: Boolean = false, buttons: Boolean = false
    ) = KeyboardLayoutMetrics.systemBottomPx(nav, gesture, tappable, misreports, flush) { buttons }

    @Test
    fun hiddenHandleLeavesNoGap() {
        assertEquals("隐藏了小白条，手势区还报 32dp", 0, system(nav = 0, gesture = 96))
        assertEquals("小白条还在", 96, system(nav = 72, gesture = 96))
        assertEquals("小米", 60, system(nav = 60, gesture = 60))
        assertEquals("LineageOS 把导航条报成 0", 96, system(nav = 0, gesture = 96, misreports = true))
        assertEquals("系统在键盘下面画了按钮", 144, system(nav = 0, gesture = 144, buttons = true))
        assertEquals(0, system(nav = 0, gesture = 0, buttons = true))
    }

    @Test
    fun flushOnlyDropsTheGestureArea() {
        assertEquals(0, system(nav = 72, gesture = 96, flush = true))
        assertEquals(0, system(nav = 0, gesture = 96, flush = true, misreports = true))
        assertEquals("三键导航不能盖住", 144, system(nav = 144, gesture = 144, tappable = 144, flush = true))
        assertEquals("系统画的按钮不能盖住", 144, system(nav = 144, gesture = 144, flush = true, buttons = true))
    }

    @Test
    fun realButtonsKeepTheirRoom() {
        assertEquals(144, inset(144, tappable = 144))
        assertEquals(144, inset(144, buttons = true))
        assertEquals(144, inset(144, landscape = false))
    }
}
