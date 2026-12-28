/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Item
import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Options
import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用户自己排的底排 */
class BottomRowOrderTest {
    private val default = "more:15,comma:10,lang:10,space,period:10,return:15"
    private fun parse(raw: String) = BottomRow.parse(raw, t9 = false)
    private fun row(o: Options, rows: List<List<KeyDef>> = TextKeyboard.Layout) = BottomRow.apply(rows, o).last()
    private fun widths(row: List<KeyDef>) = row.map { Math.round(it.appearance.percentWidth * 100) }

    @Test
    fun roundTrip() {
        assertEquals(default, BottomRow.serialize(parse(default)!!, t9 = false))
        val t9 = "comma,lang,space,more,period"
        assertEquals(t9, BottomRow.serialize(BottomRow.parse(t9, t9 = true)!!, t9 = true))
    }

    @Test
    fun brokenOrdersAreIgnored() {
        for (bad in listOf(
            "", "  ", "abc", "more:15", "more:15,comma:10,lang:10,period:10,return:15", // 没空格
            "more:15,comma:10,lang:10,space,period:10", // 没回车
            "more:15,more:15,comma:10,lang:10,space,period:10,return:15",
            "more:15,symbols:12,comma:10,lang:10,space,period:10,return:15",
            "symbols:12,comma:10,lang:10,space,period:10,return:15", // 只有半边
            "more:99,comma:10,lang:10,space,period:10,return:15",
            "more:3,comma:10,lang:10,space,period:10,return:15",
            "more:x,comma:10,lang:10,space,period:10,return:15",
            "more:25,comma:25,lang:25,space,period:10,return:15" // 空格没地方
        )) assertNull(bad, parse(bad))
        assertNull(BottomRow.parse("more,comma,lang,space,period,return", t9 = true))
    }

    @Test
    fun orderedRowKeepsEveryKeyAndWidth() {
        val row = row(Options(order = parse("lang:8,more:20,period:10,space,comma:10,return:12")))
        assertTrue(row[0] is LanguageKey && row[1] is LayoutSwitchKey && row[2] is SymbolKey)
        assertTrue(row[3] is SpaceKey && row[4] is CommaKey && row[5] is ReturnKey)
        assertEquals(listOf(8, 20, 10, 0, 10, 12), widths(row))
    }

    /** 排成默认的样子，和没排过的键一样 */
    @Test
    fun defaultOrderLooksLikeUntouched() {
        val row = row(Options(order = parse(default)))
        assertEquals(TextKeyboard.Layout.last().map { it::class to it.appearance.percentWidth }, row.map { it::class to it.appearance.percentWidth })
        assertEquals(TextKeyboard.Layout.last().map { it.appearance.variant }, row.map { it.appearance.variant })
    }

    @Test
    fun otherRowsStayTheSame() {
        val rows = BottomRow.apply(TextKeyboard.Layout, Options(order = parse(default)))
        for (i in 0 until rows.lastIndex) assertSame(TextKeyboard.Layout[i], rows[i])
    }

    @Test
    fun splitSwitchWinsInPlace() {
        val split = BottomRow.matchSplit(parse("comma:10,more:15,lang:10,space,period:10,return:15")!!, true)
        assertEquals(listOf(Item.Comma, Item.Symbols, Item.Numbers, Item.Lang, Item.Space, Item.Period, Item.Return), split.map { it.item })
        val back = BottomRow.matchSplit(split, false)
        assertEquals(listOf(Item.Comma, Item.More, Item.Lang, Item.Space, Item.Period, Item.Return), back.map { it.item })
        // 分开放在两头的也能合上
        val far = BottomRow.matchSplit(parse("numbers:11,comma:10,lang:10,space,period:10,symbols:12,return:13")!!, false)
        assertEquals(listOf(Item.More, Item.Comma, Item.Lang, Item.Space, Item.Period, Item.Return), far.map { it.item })
    }

    @Test
    fun splittingWideKeysLeavesRoomForSpace() {
        val wide = parse("more:15,comma:15,lang:15,space,period:15,return:20")!!
        val split = BottomRow.matchSplit(wide, true)
        assertTrue(split.sumOf { it.width } <= 80)
        assertTrue(split.filter { it.item != Item.Space }.all { it.width >= BottomRow.MIN_WIDTH })
    }

    @Test
    fun centeredPutsSpaceInTheMiddle() {
        for (lang in listOf(true, false)) {
            val order = BottomRow.centered(lang).filter { lang || it.item != Item.Lang }
            val at = order.indexOfFirst { it.item == Item.Space }
            assertEquals(order.take(at).sumOf { it.width }, order.drop(at).sumOf { it.width })
            assertEquals(BottomRow.centered(lang), parse(BottomRow.serialize(BottomRow.centered(lang), false)))
        }
    }

    @Test
    fun swapKeepsWidthsWhereTheyAre() {
        val swapped = BottomRow.swap(parse("more:15,comma:8,lang:10,space,period:12,return:15")!!, Item.Comma, Item.Period)
        assertEquals(Slot(Item.Period, 8), swapped[1])
        assertEquals(Slot(Item.Comma, 12), swapped[4])
    }

    @Test
    fun widthLimitLeavesSpace() {
        val order = parse(default)!!
        assertEquals(BottomRow.MAX_WIDTH, BottomRow.widthLimit(order, Item.Comma))
        val full = parse("more:25,comma:10,lang:10,space,period:10,return:25")!!
        assertEquals(10, BottomRow.widthLimit(full, Item.Comma))
    }

    /** 九键：默认顺序和没排过一模一样，两头一直是整格 */
    @Test
    fun t9KeepsItsGrid() {
        val plain = T9Keyboard.Layout.last()
        val same = row(Options(orderT9 = BottomRow.DefaultT9), T9Keyboard.Layout)
        assertEquals(plain.map { it::class to it.appearance.percentWidth }, same.map { it::class to it.appearance.percentWidth })
        for (order in listOf("period,comma,space,lang,more", "comma,symbols,space,numbers,lang,period")) {
            val slots = BottomRow.parse(order, t9 = true)!!
            val row = row(Options(split = "symbols" in order, orderT9 = slots), T9Keyboard.Layout)
            assertEquals(15, widths(row).first())
            assertEquals(15, widths(row).last())
        }
    }

    /** 两块互不影响；注音、笔画有自己的键，不照这里排 */
    @Test
    fun onlyTheRightKeyboardsFollow() {
        val o = Options(order = parse("lang:8,more:20,period:10,space,comma:10,return:12"))
        assertEquals(T9Keyboard.Layout.last().size, row(o, T9Keyboard.Layout).size)
        assertTrue(row(o, T9Keyboard.Layout).first() is LayoutSwitchKey)
    }
}
