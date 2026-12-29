/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 输入密码时菜单栏最左边的小箭头，点一下在数字和菜单栏之间换
 */
package org.fcitx.fcitx5.android.input.bar.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.widget.ImageView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.circlePressRipple
import org.fcitx.fcitx5.android.utils.alpha
import splitties.dimensions.dp

@SuppressLint("ViewConstructor")
class SideArrow(context: Context, theme: Theme) : CustomGestureView(context) {

    private val image = ImageView(context).apply {
        isClickable = false
        isFocusable = false
        scaleType = ImageView.ScaleType.CENTER
        imageTintList = ColorStateList.valueOf(theme.keyTextColor.alpha(0.75f))
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.genericActiveBackgroundColor or 0xff000000.toInt()
    }

    /** 菜单栏那边有账号可以填：点一个小点提醒，不往数字里挤 */
    var dot = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** 现在显示的是菜单栏，点了换成数字 */
    var toNumbers = true
        set(value) {
            field = value
            image.setImageResource(
                if (value) R.drawable.ic_baseline_keyboard_arrow_right_24 else R.drawable.ic_baseline_keyboard_arrow_left_24
            )
            contentDescription = if (value) "显示数字" else "显示菜单栏"
        }

    init {
        background = circlePressRipple(theme.keyPressHighlightColor, dp(16f))
        addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        toNumbers = true
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (dot) canvas.drawCircle(width / 2f + dp(6f), height / 2f - dp(9f), dp(2.5f), dotPaint)
    }

    companion object {
        const val WIDTH_DP = 24
    }
}
