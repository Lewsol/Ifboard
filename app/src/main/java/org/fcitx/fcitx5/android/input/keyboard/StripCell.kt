/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 九键和数字键盘左边那一列里的一格
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.widget.TextViewCompat
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.theme.Theme

/**
 * 声音和振动跟其他按键走同一套。这一列能上下滑，系统会等一小会儿、确定不是在滑动才算按下，
 * 所以放在 [setPressed] 里：点一下、按住都有，翻列表时没有。
 */
@SuppressLint("ViewConstructor")
class StripCell(context: Context, theme: Theme, onTap: () -> Unit) : AppCompatTextView(context) {
    init {
        gravity = Gravity.CENTER
        setTextColor(theme.altKeyTextColor)
        GboardFont.get(context)?.let { typeface = it }
        background = pressRipple(theme.keyPressHighlightColor)
        // 系统自己的点按声不管 Ifboard 里的设置，关掉才不会响两次
        isSoundEffectsEnabled = false
        isClickable = true
        setOnClickListener { onTap() }
    }

    /** 用户填的几个字挤在一格里：自己缩小到放得下 */
    fun shrinkLong() {
        if (text.length <= 2) return
        maxLines = 1
        val max = Math.round(textSize / resources.displayMetrics.density).coerceAtLeast(10)
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 8, max, 1, TypedValue.COMPLEX_UNIT_DIP)
    }

    override fun setPressed(pressed: Boolean) {
        if (pressed && !isPressed) InputFeedbacks.tap(this)
        super.setPressed(pressed)
    }
}
