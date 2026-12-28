/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

/** 字母键上标哪些小字：上滑、下滑各能滑出什么 */
object SwipeHints {

    /**
     * @param upper 标在字母上面的，空的就不标
     * @param action [upper] 是用户自己设的（可能是「复制」这样的词）
     * @param lower 上滑和下滑不一样时，下滑的标在字母下面
     * @param middle 上面特意没标，字母留在键中间
     * @param symbol [upper] 是用户换上来的符号，和自带的数字一样大
     */
    data class Hint(
        val upper: String, val action: Boolean, val lower: String = "", val middle: Boolean = false, val symbol: Boolean = false
    )

    private val Letter = KeySwipeBinding.Command(KeySwipeCommand.Letter)

    fun of(
        symbol: String, up: KeySwipeBinding?, down: KeySwipeBinding?, dir: SwipeSymbolDirection, onlyCustom: Boolean
    ): Hint {
        if (dir != SwipeSymbolDirection.Both || up?.short == down?.short) {
            return Hint(down?.short ?: symbol, down != null, middle = down == Letter, symbol = down is KeySwipeBinding.Symbol)
        }
        // 没改过的那个方向照样能滑，只是不标出来
        val rest = if (onlyCustom) "" else symbol
        return Hint(up?.short ?: rest, up != null, down?.short ?: rest, middle = up == Letter || up == null && onlyCustom, symbol = up is KeySwipeBinding.Symbol)
    }

    fun of(letter: Char?, symbol: String, dir: SwipeSymbolDirection, onlyCustom: Boolean): Hint = of(
        symbol,
        letter?.let { KeySwipeActions.get(it, true, dir) },
        letter?.let { KeySwipeActions.get(it, false, dir) },
        dir, onlyCustom
    )
}
