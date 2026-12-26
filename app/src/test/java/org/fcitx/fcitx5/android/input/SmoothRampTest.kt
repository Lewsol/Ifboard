/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothRampTest {
    private fun ByteArray.at(x: Int, y: Int, c: Int, width: Int = SmoothRamp.TILE) = this[(y * width + x) * 4 + c].toInt() and 0xff

    @Test
    fun `every threshold appears once`() {
        val all = (0 until 64).map { SmoothRamp.threshold(it % 8, it / 8) }.sorted()
        assertEquals((0 until 64).map { (it + 0.5f) / 64 }, all)
    }

    /** 深色键盘那层高光：没有哪一段整行同色还占很多行，也就看不到横纹 */
    @Test
    fun `dark highlight has no flat bands`() {
        val h = 760
        val px = SmoothRamp.pixels(0xffffff, intArrayOf(0x12, 0, 0), h, false)
        var flat = 0
        var most = 0
        for (y in 0 until h / 2 - 16) {
            val same = (1 until 8).all { px.at(it, y, 3) == px.at(0, y, 3) }
            flat = if (same) flat + 1 else 0
            most = maxOf(most, flat)
        }
        assertTrue("连着 $most 行整行同色", most <= 4)
    }

    @Test
    fun `each block averages to the wanted alpha`() {
        val h = 760
        val px = SmoothRamp.pixels(0xffffff, intArrayOf(0x12, 0, 0), h, false)
        for (block in 0 until h / 8) {
            val mean = (0 until 64).sumOf { px.at(it % 8, block * 8 + it / 8, 3) } / 64f
            val want = (0x12 * (1 - (block * 8 + 4f) / h * 2)).coerceAtLeast(0f)
            assertEquals("第 $block 块", want, mean, 0.1f)
        }
    }

    @Test
    fun `colour never exceeds alpha`() {
        for (horizontal in listOf(false, true)) {
            val px = SmoothRamp.pixels(0x20a0ff, intArrayOf(0, 0xC8, 0xF0), 200, horizontal)
            assertEquals(200 * 8 * 4, px.size)
            for (i in px.indices step 4) for (c in 0..2) assertTrue((px[i + c].toInt() and 0xff) <= (px[i + 3].toInt() and 0xff))
        }
    }

    @Test
    fun `horizontal ramp runs left to right`() {
        val px = SmoothRamp.pixels(0x202021, intArrayOf(0xF0, 0xD8, 0), 100, true)
        assertTrue(px.at(0, 0, 3, 100) in 0xEE..0xF0)
        assertTrue(px.at(99, 0, 3, 100) <= 4)
    }
}
