/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.status

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import splitties.dimensions.dp

/**
 * 一格磁贴：图标在左、名字在右。悬浮、单手时键盘变窄，格子放不下四五个字的名字，
 * 就收紧留白、字小一号；还放不下的长名字自己再缩小一点，不用省略号
 *
 * @param iconDp [icon] 平时占多宽
 * @param gapDp 图标和名字平时隔多远
 */
@SuppressLint("ViewConstructor")
class TilePill(
    context: Context, private val icon: View, private val iconDp: Int, private val gapDp: Int, font: Typeface?
) : LinearLayout(context) {

    val label = AutoScaleTextView(context).apply {
        scaleMode = AutoScaleTextView.Mode.Proportional
        isSingleLine = true
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        font?.let { typeface = it }
    }

    private var narrow = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        addView(icon, LayoutParams(0, dp(iconDp)))
        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        fit()
    }

    private fun fit() {
        if (narrow) setPaddingRelative(dp(12), 0, dp(10), 0) else setPaddingRelative(dp(18), 0, dp(14), 0)
        icon.layoutParams.width = dp(if (narrow) 22 else iconDp)
        // 正在排版时改 marginStart 要到下一次才算数，同一列的字会对不齐；内边距马上生效
        label.setPaddingRelative(dp(if (narrow) 8 else gapDp), 0, 0, 0)
        label.textSize = if (narrow) 13f else 14f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val now = isNarrow(MeasureSpec.getSize(widthMeasureSpec) / resources.displayMetrics.density)
        if (narrow != now) {
            narrow = now
            fit()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    companion object {
        /**
         * 悬浮、单手时一格大约 130～145dp，五个字的名字在原来的留白里放不下。
         * 普通键盘在 360dp 宽的手机上一格有 159dp，不会算进来
         */
        fun isNarrow(pillWidthDp: Float) = pillWidthDp < 155

        /** 磁贴面板每行放几个，看面板自己多宽：悬浮、单手时比屏幕窄得多 */
        fun columns(panelWidthDp: Float) = if (panelWidthDp >= 600) 4 else if (panelWidthDp >= 480) 3 else 2
    }
}
