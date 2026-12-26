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
}
