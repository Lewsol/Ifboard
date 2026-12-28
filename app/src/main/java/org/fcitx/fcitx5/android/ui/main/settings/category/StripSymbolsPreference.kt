/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 数字键盘、九键左边那一条放哪些符号
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.preference.Preference
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.keyboard.StripSymbols
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import org.fcitx.fcitx5.android.ui.common.showWarm

class StripSymbolsPreference(context: Context, private val strip: StripSymbols, @StringRes title: Int) : Preference(context) {

    init {
        key = strip.pref.key
        isPersistent = false
        isIconSpaceReserved = false
        isSingleLineTitle = false
        setTitle(title)
        render()
    }

    private fun render() {
        summary = strip.now().joinToString(" ")
    }

    override fun onClick() {
        val editor = EditText(context).apply {
            // 不用联想和自动大写，填什么就是什么
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            maxLines = 5
            setText(strip.now().joinToString(" "))
            setSelection(text.length)
        }
        val box = FrameLayout(context).apply {
            val pad = WarmPaperUi.dp(context, 20f)
            setPadding(pad, WarmPaperUi.dp(context, 8f), pad, 0)
            // 内容短的时候窗口会缩得很窄，三个按钮挤在一起
            minimumWidth = WarmPaperUi.dp(context, 320f)
            addView(editor)
        }
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(R.string.ifb_strip_hint)
            .setView(box)
            .setPositiveButton("保存") { _, _ -> save(editor.text.toString()) }
            .setNeutralButton("恢复默认") { _, _ -> save("") }
            .setNegativeButton("取消", null)
            .create()
            .showWarm()
        editor.requestFocus()
    }

    private fun save(text: String) {
        strip.save(text)
        render()
    }
}
