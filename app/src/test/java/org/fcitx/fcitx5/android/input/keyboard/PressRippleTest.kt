/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PressRippleTest {
    private val t = PressRipple.Timing

    @Test
    fun spreadGrowsToFull() {
        val steps = (0..t.SPREAD_MS step 20).map(t::spread)
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a })
        assertTrue(steps.first() > 0f)
        assertEquals(1f, t.spread(t.SPREAD_MS), 0f)
        assertEquals(1f, t.spread(60_000), 0f)
    }

    /** 松手够久一定是 0，不管中间掉了多少帧 */
    @Test
    fun alwaysFadesOut() {
        assertEquals(1f, t.fade(0), 0f)
        assertEquals(0f, t.fade(t.FADE_MS), 0f)
        assertEquals(0f, t.fade(60_000), 0f)
    }

    @Test
    fun neverStrongerThanHalf() {
        assertEquals(0x1f, t.cap(0x1f))
        assertEquals(0x80, t.cap(0xff))
    }
}
