/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.status

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TilePillTest {
    /** 一格里去掉左右间隔后有多宽 */
    private fun pill(panel: Float) = (panel - 22) / TilePill.columns(panel) - 10

    @Test
    fun columnsFollowPanelNotScreen() {
        assertEquals(2, TilePill.columns(305f)) // 悬浮，横屏竖屏都一样
        assertEquals(2, TilePill.columns(360f))
        assertEquals(3, TilePill.columns(500f))
        assertEquals(4, TilePill.columns(800f))
    }

    @Test
    fun onlyNarrowPanelsAreTightened() {
        for (normal in listOf(360f, 400f, 411f, 700f, 800f, 1280f)) assertFalse("$normal", TilePill.isNarrow(pill(normal)))
        for (narrow in listOf(280f, 305f, 330f, 339f)) assertTrue("$narrow", TilePill.isNarrow(pill(narrow)))
    }
}
