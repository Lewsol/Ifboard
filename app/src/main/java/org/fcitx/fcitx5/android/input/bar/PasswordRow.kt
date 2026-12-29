/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 输入密码时那排数字放在哪
 */
package org.fcitx.fcitx5.android.input.bar

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum
import org.fcitx.fcitx5.android.input.bar.ui.IdleUi

enum class PasswordRow(override val stringRes: Int) : ManagedPreferenceEnum {
    /** 不显示 */
    Off(R.string.ifb_password_row_off),

    /** 菜单栏照常在，数字在它下面单独占一排，键盘高一排 */
    OwnRow(R.string.ifb_password_row_own),

    /** 数字占着菜单栏，最左边一个小箭头换来换去 */
    Arrow(R.string.ifb_password_row_arrow),

    /** 数字占着菜单栏，菜单键和账号从键盘左上角凸出来 */
    Bump(R.string.ifb_password_row_bump);

    /** 手机横屏时再多一排就没地方看字了，改用小箭头 */
    fun fitting(low: Boolean) = if (this == OwnRow && low) Arrow else this

    companion object {
        /** 没选过时：以前关掉数字行的仍然不显示，其他人都用小箭头 */
        fun initial(oldSwitch: Boolean) = if (oldSwitch) Arrow else Off
    }
}

/** 自动填充建议现在该是什么样子。只有这几条规则，免得一会儿缩一会儿冒出来 */
enum class AutofillFace {
    None, Icon, Strip;

    companion object {
        /**
         * @param present 这个输入框有建议
         * @param compact 设置里选了「缩成一个图标」
         * @param choice 在这个输入框里点开（true）或划走（false）过；null 是没动过
         */
        fun of(present: Boolean, compact: Boolean, choice: Boolean?) = when {
            !present -> None
            choice ?: !compact -> Strip
            // 选了缩小的，划走就缩回图标；没选的，划走就是不要了
            compact -> Icon
            else -> None
        }
    }
}

/** 用户点了小箭头，或者左右滑过数字 */
enum class NumbersChoice { Auto, Show, Hide }

/**
 * 没在打字时菜单栏该摆什么。全部情况只在这里定，别处不再各自判断，
 * 不然容易出现两边都有账号、或者两边都没有
 */
data class BarLook(
    val state: IdleUi.State,
    /** 菜单栏里有自动填充的小图标 */
    val icon: Boolean,
    /** 最左边有小箭头 */
    val arrow: Boolean,
    /** 小箭头上有小点：账号在菜单栏那一边 */
    val dot: Boolean,
    /** 凸块里有账号 */
    val bumpAccounts: Boolean
) {
    companion object {
        /**
         * @param row 这个输入框里数字放在哪，不是密码框时是 [PasswordRow.Off]
         * @param numberPad 现在是九宫格数字键盘，不用再摆一排数字
         * @param copied 刚复制了东西，要提示粘贴
         * @param empty 菜单栏收起了，什么按钮都不放
         * @param menuOpen 正开着磁贴，菜单栏要留着关掉它的那个叉
         */
        fun of(
            row: PasswordRow, numberPad: Boolean, choice: NumbersChoice, copied: Boolean,
            present: Boolean, compact: Boolean, picked: Boolean?, empty: Boolean, menuOpen: Boolean
        ): BarLook {
            // 九宫格自己有数字，凸块沉下去了，账号要回到菜单栏里
            val bump = row == PasswordRow.Bump && !numberPad
            val arrow = row == PasswordRow.Arrow && !numberPad && !menuOpen
            // 凸块自己能收能展，不看「缩成一个图标」；账号只出现在一个地方，菜单栏里就不放了
            val face = if (bump) AutofillFace.None else AutofillFace.of(present, compact, picked)
            val state = when {
                arrow && choice == NumbersChoice.Show -> IdleUi.State.NumberRow
                // 有凸块时数字一直摆着，刚复制的到剪贴板里拿
                copied && !bump -> IdleUi.State.Clipboard
                face == AutofillFace.Strip -> IdleUi.State.InlineSuggestion
                arrow && choice != NumbersChoice.Hide -> IdleUi.State.NumberRow
                empty -> IdleUi.State.Empty
                else -> IdleUi.State.Toolbar
            }
            val hasAccounts = face != AutofillFace.None
            val onNumbers = state == IdleUi.State.NumberRow
            return BarLook(
                state = state,
                icon = hasAccounts && !onNumbers && state != IdleUi.State.InlineSuggestion,
                arrow = arrow,
                dot = hasAccounts && onNumbers,
                bumpAccounts = bump && present && picked != false
            )
        }
    }
}
