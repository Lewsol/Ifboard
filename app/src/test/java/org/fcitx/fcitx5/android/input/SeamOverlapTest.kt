/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeamOverlapTest {

    /** 交界那个像素两边各盖一半多一点，叠起来透过去的光要和旁边一样多 */
    @Test
    fun seamLooksLikeItsSurroundings() {
        for (alpha in listOf(0.5f, 0.7f, 0.92f, 0.98f)) {
            val cover = (PanelCorners.seamOverlap(alpha) * 0.4142f + 1f) / 2f
            val through = (1f - alpha * cover) * (1f - alpha * cover)
            assertEquals("浓淡 $alpha", 1f - alpha, through, 0.002f)
        }
    }

    @Test
    fun clearerGlassOverlapsLess() {
        val steps = listOf(0.3f, 0.5f, 0.7f, 0.9f, 1f).map(PanelCorners::seamOverlap)
        assertEquals(steps.sorted(), steps)
        assertTrue("最多也就多盖一个像素", steps.last() * 0.4142f <= 1.001f)
        assertTrue(steps.first() > 0f)
    }
}
