/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.preedit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 单位都当成 dp */
class PreeditPlaceTest {
    private fun spot(place: PreeditPlace, corner: Int = 24, side: Int = 0, barLeft: Int = side) =
        place.spot(corner, side, barLeft, place.padDp, lead = 14, lift = 6)

    /** 拼音的字、第一个候选字，各离键盘左边多远 */
    private fun PreeditPlace.lines(s: PreeditSpot, barLeft: Int) = s.margin + padDp to barLeft + s.lead!!

    @Test
    fun classicStaysAsItWas() {
        assertEquals(PreeditSpot(24, null, 0, 24), spot(PreeditPlace.Classic))
        assertEquals("直角", 0, spot(PreeditPlace.Classic, corner = 0).margin)
        assertEquals("悬浮", 18, spot(PreeditPlace.Classic, corner = 18, side = 5).margin)
        assertNull(spot(PreeditPlace.Classic).lead)
    }

    @Test
    fun theOthersAlwaysLineUp() {
        for (place in PreeditPlace.entries - PreeditPlace.Classic)
            for (corner in listOf(0, 18, 24)) for (side in listOf(0, 5, 20)) for (barLeft in listOf(side, side + 60, side + 100)) {
                val s = spot(place, corner, side, barLeft)
                val (pinyin, word) = place.lines(s, barLeft)
                assertEquals("$place 圆角 $corner 留白 $side 候选栏 $barLeft", pinyin, word)
                assertTrue(s.margin >= 0 && s.lead!! >= 10)
            }
    }

    @Test
    fun candidatesOnlyMoveWhenAskedTo() {
        assertEquals(34, spot(PreeditPlace.Align).lead)
        assertEquals("直角时本来就能对齐", 14, spot(PreeditPlace.Align, corner = 0).lead)
        assertEquals(14, spot(PreeditPlace.Attached).lead)
        assertEquals(14, spot(PreeditPlace.Capsule).lead)
        assertEquals("单手靠右时已经离开圆角", 14, spot(PreeditPlace.Align, barLeft = 60).lead)
    }

    @Test
    fun attachedReachesDownBehindTheCorner() {
        assertEquals(PreeditPlace.arcDepth(24, 4), spot(PreeditPlace.Attached).shift)
        assertTrue(spot(PreeditPlace.Attached).shift in 10..12)
        assertEquals("直角没有缺口", 0, spot(PreeditPlace.Attached, corner = 0).shift)
        assertEquals("单手靠右，不碰圆角", 0, spot(PreeditPlace.Attached, barLeft = 60).shift)
        assertEquals("这时右边要让开圆角", 24, spot(PreeditPlace.Attached, barLeft = 60).end)
        assertEquals(24, PreeditPlace.arcDepth(24, 0))
        assertEquals(0, PreeditPlace.arcDepth(24, 24))
    }

    @Test
    fun capsuleFloats() {
        for (corner in listOf(0, 18, 24)) assertEquals(-6, spot(PreeditPlace.Capsule, corner).shift)
    }
}
