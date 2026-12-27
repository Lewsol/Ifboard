/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 键盘上方那条拼音放在哪、第一个候选字从哪开始
 */
package org.fcitx.fcitx5.android.input.preedit

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum
import kotlin.math.ceil
import kotlin.math.sqrt

enum class PreeditPlace(override val stringRes: Int) : ManagedPreferenceEnum {
    /** 1.7.4 及以前的样子：拼音让开圆角，候选不动，两边对不齐 */
    Classic(R.string.ifb_preedit_place_classic),

    /** 拼音不动，第一个候选跟着往右 */
    Align(R.string.ifb_preedit_place_align),

    /** 候选不动，拼音往左，底边顺着键盘的圆角 */
    Attached(R.string.ifb_preedit_place_attached),

    /** 候选不动，拼音是一颗悬在键盘上面的小胶囊 */
    Capsule(R.string.ifb_preedit_place_capsule);

    /** 拼音条里文字左右的留白 */
    val padDp get() = if (this == Capsule) 12 else 10

    /**
     * @param corner 键盘顶角的圆角半径，直角是 0
     * @param side 键盘左右的留白
     * @param barLeft 候选栏从哪开始；单手靠右时很大，横屏让开摄像头时也会大一些
     * @param pad 拼音条里文字左边的留白
     * @param lead 第一个候选字平时离候选栏左边多远
     * @param lift 小胶囊离键盘多高
     */
    fun spot(corner: Int, side: Int, barLeft: Int, pad: Int, lead: Int, lift: Int): PreeditSpot {
        val clear = maxOf(side, corner)
        if (this == Classic) return PreeditSpot(clear, null, 0, clear)
        val text = if (this == Align) maxOf(clear + pad, barLeft + lead) else maxOf(pad, barLeft + lead)
        val margin = text - pad
        return PreeditSpot(
            margin = margin,
            lead = text - barLeft,
            shift = when (this) {
                Attached -> arcDepth(corner, margin)
                Capsule -> -lift
                else -> 0
            },
            // 很长的拼音右边也一样：贴着圆角的要和左边对称，不贴的要让开圆角
            end = if (this == Align) clear else minOf(margin, maxOf(side, corner))
        )
    }

    companion object {
        /** 离键盘左边 [x] 的地方，圆角比键盘上沿低多少 */
        fun arcDepth(corner: Int, x: Int): Int {
            if (x >= corner) return 0
            val r = corner.toDouble()
            val d = r - x
            return ceil(r - sqrt(r * r - d * d)).toInt()
        }
    }
}

/**
 * @param margin 拼音条左边离键盘左边多远
 * @param lead 第一个候选字离候选栏左边多远；null 是照原来的样子在格子里居中
 * @param shift 拼音条往下伸多少，伸到圆角后面补住缺口；负数是往上抬
 * @param end 拼音条右边最多到离键盘右边多远
 */
data class PreeditSpot(val margin: Int, val lead: Int?, val shift: Int, val end: Int)
