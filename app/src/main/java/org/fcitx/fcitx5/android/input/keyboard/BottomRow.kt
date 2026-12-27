/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 底排怎么摆 —— 「?123」拆不拆成「符」和「123」，地球键放在空格左边还是句号右边。
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

object BottomRow {

    /** 按下「符」一定去符号页，不管上次停在九宫格数字 */
    const val Symbols = "Symbols"

    /** 「符」和「123」的形状。@param pill 两头全圆；null 是和回车一样，跟着按键形状走 */
    enum class Shape(override val stringRes: Int, val pill: Boolean?) : ManagedPreferenceEnum {
        LikeReturn(R.string.ifb_split_key_shape_return, null),
        Round(R.string.ifb_split_key_shape_round, true),
        Square(R.string.ifb_split_key_shape_square, false)
    }

    fun shapeNow() = AppPrefs.getInstance().keyboard.splitKeyShape.getValue()

    data class Options(
        val split: Boolean = false,
        val langRight: Boolean = false,
        val numberFirst: Boolean = false,
        val shape: Shape = Shape.LikeReturn
    )

    fun current() = with(AppPrefs.getInstance().keyboard) {
        val split = splitSymbolKey.getValue()

        Options(
            split = split,
            langRight = langKeyRight.getValue() && showLangSwitchKey.getValue(),
            numberFirst = split && numberKeyFirst.getValue(),
            shape = if (split) splitKeyShape.getValue() else Shape.LikeReturn
        )
    }

    /** 只动有「?123」的那一排，别的排原样 */
    fun apply(rows: List<List<KeyDef>>, o: Options): List<List<KeyDef>> {
        if (o == Options()) return rows
        return rows.map { row -> if (row.any(::isSymbolSwitch)) arrange(row, o) else row }
    }

    private fun isSymbolSwitch(d: KeyDef) = d is LayoutSwitchKey && d.to == GboardSymbolKeyboard.Page1Name

    private fun arrange(row: List<KeyDef>, o: Options): List<KeyDef> {
        val out = ArrayList<KeyDef>(row.size + 1)
        // 多出来的一个键，从原来的「?123」和回车上匀出宽度，空格才不会太窄
        val five = row.lastOrNull() is ReturnKey
        for (d in row) when {
            !o.split || d.appearance.frame != null -> out += d
            isSymbolSwitch(d) -> {
                val symbols = LayoutSwitchKey("符", Symbols, if (five) 0.12f else 0.13f).apply { appearance.splitKey = true }
                val numbers = LayoutSwitchKey("123", NumberKeyboard.Name, if (five) 0.11f else 0.13f).apply { appearance.splitKey = true }

                out += if (o.numberFirst) numbers else symbols
                out += if (o.numberFirst) symbols else numbers
            }
            five && d is ReturnKey && d.appearance.percentWidth > 0.13f -> out += ReturnKey(0.13f)
            else -> out += d
        }
        if (o.langRight) {
            val lang = out.indexOfFirst { it is LanguageKey }
            if (lang >= 0) {
                // 左右都是功能键，跟着用功能键的颜色，不然一块白夹在中间
                val old = out.removeAt(lang).appearance
                val key = LanguageKey(old.percentWidth, KeyDef.Appearance.Variant.Alternative).apply { appearance.frame = old.frame }
                // 回车在这一排就放在它左边；九键的回车在上面一排，放到最后
                val at = out.indexOfLast { it is ReturnKey }
                out.add(if (at >= 0) at else out.size, key)
            }
        }
        return out
    }
}
