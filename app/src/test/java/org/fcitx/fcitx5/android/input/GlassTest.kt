/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import org.junit.Assert.assertEquals
import org.junit.Test

class GlassTest {
    /** 30% 就是自动时最常见的浓淡；再怎么调也不会透到看不清字 */
    @Test
    fun manualLevelStaysReadable() {
        assertEquals(Glass.ALPHA, Glass.manualAlpha(30), 0.001f)
        assertEquals(1f, Glass.manualAlpha(0), 0f)
        assertEquals(Glass.ALPHA_MIN, Glass.manualAlpha(50), 0.001f)
        assertEquals(Glass.ALPHA_MIN, Glass.manualAlpha(95), 0f)
    }

    /** 并进高光以后，盖在任何画面上都和「先铺玻璃、再盖一层高光」一样 */
    @Test
    fun sheenFoldsIntoTheTint() {
        for (dark in listOf(false, true)) for (alpha in listOf(0.5f, 0.7f, 0.95f)) for (behind in listOf(0, 120, 255)) {
            val panel = if (dark) 0x21 else 0xe6
            val s = Glass.sheenTop(dark)
            val twice = (behind * (1 - alpha) + panel * alpha) * (1 - s) + 255 * s
            val (c, a) = Glass.withSheen(0xff000000.toInt() or panel * 0x010101, alpha, dark)
            assertEquals(twice, behind * (1 - a) + (c and 0xff) * a, 1f)
            assertEquals(0xff, c ushr 24)
        }
    }
}
