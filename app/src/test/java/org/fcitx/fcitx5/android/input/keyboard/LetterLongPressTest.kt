package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.input.keyboard.LetterLongPress.Mark
import org.fcitx.fcitx5.android.input.popup.PopupKeyboardUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LetterLongPressTest {

    private val down = SwipeSymbolDirection.Down
    private val both = SwipeSymbolDirection.Both
    private val copy = KeySwipeBinding.Command(KeySwipeCommand.Copy)
    private val none = KeySwipeBinding.Command(KeySwipeCommand.None)

    private fun marks(
        symbol: String, up: KeySwipeBinding? = null, down: KeySwipeBinding? = null,
        dir: SwipeSymbolDirection = this.down, custom: List<String>? = null, show: Boolean = true
    ) = LetterLongPress.marks(symbol, up, down, dir, custom, show)

    /** 什么都没设过：和以前一样 */
    @Test
    fun defaultIsBuiltInSymbol() {
        for (d in SwipeSymbolDirection.entries) assertEquals(listOf(Mark("@")), marks("@", dir = d))
        assertEquals(emptyList<Mark>(), marks(""))
    }

    /** 长按的符号就是键帽上标的那个：同一套设置，两边算出来必须一样 */
    @Test
    fun matchesKeycap() {
        val sides = listOf(null, KeySwipeBinding.Symbol("~"), KeySwipeBinding.Symbol("“", exact = true), KeySwipeBinding.Text("谢谢"), none)
        for (dir in SwipeSymbolDirection.entries) for (u in sides) for (d in sides) {
            val cap = SwipeHints.of("@", u, d, dir, onlyCustom = false)
            assertEquals("$dir $u $d", setOf(cap.upper, cap.lower) - "", marks("@", u, d, dir).map { it.text }.toSet())
        }
        // 搜狗习惯：A 键标的是 ~，长按不能还是 @
        assertEquals(listOf(Mark("~")), marks("@", down = KeySwipeActions.Sogou['a']))
        assertEquals(listOf(Mark("“", exact = true)), marks("/", down = KeySwipeActions.Sogou['h']))
    }

    /** 滑一下是动作的键，原来的符号还能长按出来 */
    @Test
    fun commandKeepsBuiltIn() {
        assertEquals(listOf(Mark("@")), marks("@", down = copy))
        assertEquals(listOf(Mark("@")), marks("@", up = KeySwipeActions.LetterUp['a'], dir = both))
    }

    /** 键上标的是数字的，不算符号；自己换过的才带 */
    @Test
    fun digitIsNotAMark() {
        assertEquals(emptyList<Mark>(), marks("1"))
        assertEquals(listOf(Mark("!", true)), marks("1", down = KeySwipeBinding.Text("!")))
    }

    @Test
    fun switchAndCustom() {
        assertEquals(emptyList<Mark>(), marks("@", show = false))
        assertEquals(emptyList<Mark>(), marks("@", down = KeySwipeBinding.Text("谢谢"), show = false))
        // 自己填的，开关关着也带；填成空的就不带
        assertEquals(listOf(Mark("#", true), Mark("好的", true)), marks("@", custom = listOf("#", "好的"), show = false))
        assertEquals(emptyList<Mark>(), marks("@", custom = emptyList()))
    }

    private fun show(p: LetterLongPress.Parts) = LetterLongPress.arrange(p)?.run {
        (listOf(near) + above).joinToString(" | ") { row -> row.joinToString(" ") { it.text } }
    }

    @Test
    fun arranged() {
        val at = listOf(Mark("@"))
        val tones = "ā á ǎ à".split(' ')
        assertEquals("s S *", show(LetterLongPress.Parts("s", letters = listOf("S"), marks = listOf(Mark("*")))))
        assertEquals("a A @ | ā á ǎ à", show(LetterLongPress.Parts("a", letters = listOf("A"), marks = at, accents = tones)))
        // 第一排默认是数字；数字关了就轮到字母自己
        assertEquals("3 e E", show(LetterLongPress.Parts("e", "3", true, listOf("E"))))
        assertEquals("e E", show(LetterLongPress.Parts("e", null, true, listOf("E"))))
        // 键上没标数字的，数字不抢默认
        assertEquals("q Q 1", show(LetterLongPress.Parts("q", "1", false, listOf("Q"))))
        // 只剩自己就不弹
        assertNull(show(LetterLongPress.Parts("s")))
        assertEquals("s | à", show(LetterLongPress.Parts("s", accents = listOf("à", "s"))))
        // 放不下的符号排到声调上面，一个都不少，也不重复
        val many = "@ # $ % ^ & * a".split(' ').map { Mark(it, true) }
        assertEquals("a A @ # $ | ā á ǎ à | % ^ & *", show(LetterLongPress.Parts("a", letters = listOf("A"), marks = many, accents = tones)))
        assertEquals(true, LetterLongPress.arrange(LetterLongPress.Parts("e", "3", true))!!.near[1].self)
    }

    /** 每一格都放对地方：默认的在手指那列，每个只出现一次，滑到空格子选最近的 */
    @Test
    fun cellsOnScreen() {
        fun order(columns: Int, focus: Int) = IntArray(columns).also {
            var n = 0
            for (c in listOf(focus) + (1 until columns).flatMap { d -> listOf(focus + d, focus - d) }) if (c in 0 until columns) it[c] = n++
        }
        for (near in 1..5) for (above in listOf(emptyList(), listOf(4), listOf(5), listOf(5, 3), listOf(5, 5, 1))) {
            val columns = maxOf(near, above.maxOrNull() ?: 0)
            for (focus in 0 until columns) {
                val rows = PopupKeyboardUi.letterRows(columns, order(columns, focus), focus, near, above)
                assertEquals(0, rows[0][focus])
                assertEquals((0 until near + above.sum()).toList(), rows.flatMap { it.toList() }.filter { it >= 0 }.sorted())
                for (r in rows) for (c in 0 until columns) assertEquals(true, PopupKeyboardUi.nearestInRow(r, c) in r.filter { it >= 0 })
            }
        }
        // 靠左边的 a：声调从左往右就是一声到四声
        assertEquals(listOf(3, 4, 5, 6), PopupKeyboardUi.letterRows(4, order(4, 0), 0, 3, listOf(4))[1].toList())
    }

    /** 总开关只管字母键 */
    @Test
    fun switchOnlyCoversLetters() {
        fun explicit(items: String, letter: String? = null) = KeyDef.Popup.Keyboard.Explicit(items.split(' ').toTypedArray(), letter)
        assertEquals(true, LetterLongPress.isLetterMenu(KeyDef.Popup.Keyboard.Preset("Q")))
        assertEquals(true, LetterLongPress.isLetterMenu(explicit("1 a A", "日")))
        assertEquals(true, LetterLongPress.isLetterMenu(explicit("-", "ㄦ")))
        for (s in listOf(".", "1", "-", "$")) assertEquals(false, LetterLongPress.isLetterMenu(KeyDef.Popup.Keyboard.Preset(s)))
        assertEquals(false, LetterLongPress.isLetterMenu(explicit("。 ， 、 ；")))
    }

    @Test
    fun storage() {
        val map = mapOf('b' to emptyList(), 'a' to listOf("@", "=", "谢谢"))
        assertEquals("a=@ = 谢谢\nb=", LetterLongPress.serialize(map))
        assertEquals(map, LetterLongPress.parse(LetterLongPress.serialize(map)))
        assertEquals(emptyMap<Char, List<String>>(), LetterLongPress.parse(""))
        assertEquals(mapOf('c' to listOf("x")), LetterLongPress.parse("乱写\n1=2\nc=x"))
        assertEquals(LetterLongPress.MAX_COUNT, LetterLongPress.split((1..20).joinToString(" ")).size)
        assertEquals(listOf("a", "b"), LetterLongPress.split("  a b\n a "))
    }

    @Test
    fun englishSymbolsAreKeptApart() {
        val map = mapOf('a' to listOf("。", "，"), 'b' to emptyList(), 'c' to listOf("谢谢"))
        val en = mapOf('a' to listOf(".", ","))
        val raw = LetterLongPress.serialize(map, en)
        assertEquals(map, LetterLongPress.parse(raw))
        assertEquals(en, LetterLongPress.parse(raw, "~="))
        // 没填英文的，存下来和以前一样
        assertEquals("a=。 ，\nb=\nc=谢谢", LetterLongPress.serialize(map))
    }
}
