/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 和键盘有关的设置页右下角的「试打」：点一下弹出键盘，边改边看
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import java.util.WeakHashMap

@SuppressLint("ViewConstructor", "SetTextI18n")
class TryKeyboardBar(private val activity: Activity) : LinearLayout(activity) {

    private val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private val p = WarmPaperUi.palette(activity)

    /** 用户想让键盘开着：中途弹了选项框，关掉以后要接着弹出来 */
    private var wanted = false
    private var seen = false

    private val field = EditText(activity).apply {
        hint = "在这里试打"
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        isSingleLine = true
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(p.text)
        setHintTextColor(p.muted)
        setPadding(dp(18f), 0, dp(18f), 0)
        background = GradientDrawable().apply {
            cornerRadius = dp(24f).toFloat()
            setColor(p.surface)
            setStroke(maxOf(1, dp(1f)), p.borderStrong)
        }
        elevation = dp(3f).toFloat()
        isVisible = false
    }

    private val button = TextView(activity).apply {
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = WarmPaperUi.MEDIUM
        setPadding(dp(22f), 0, dp(22f), 0)
        elevation = dp(3f).toFloat()
        WarmPaperUi.pressScale(this, 0.96f)
        setOnClickListener { if (wanted) close() else open() }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        clipToPadding = false
        // 留出阴影的位置
        setPadding(0, dp(SHADOW_DP), 0, dp(SHADOW_DP))
        addView(field, LayoutParams(0, dp(48f), 1f).apply { marginEnd = dp(8f) })
        addView(button, LayoutParams(-2, dp(48f)))
        render()
    }

    private fun dp(v: Float) = WarmPaperUi.dp(activity, v)

    private fun render() {
        button.text = if (wanted) "收起" else "试打"
        button.setTextColor(if (wanted) p.surface else p.onBrand)
        button.background = WarmPaperUi.pillRipple(activity, if (wanted) p.textSecondary else p.brand)
        field.isVisible = wanted
    }

    private fun open() {
        if (!org.fcitx.fcitx5.android.utils.InputMethodUtil.isSelected()) {
            Toast.makeText(activity, "先把当前键盘切换成 Ifboard", Toast.LENGTH_SHORT).show()
            return
        }
        wanted = true
        seen = false
        render()
        show()
    }

    private fun show() {
        field.requestFocus()
        field.post { if (wanted) imm.showSoftInput(field, 0) }
    }

    fun close() {
        if (!wanted) return
        wanted = false
        imm.hideSoftInputFromWindow(windowToken, 0)
        field.clearFocus()
        field.setText("")
        render()
    }

    private val onWindowFocus = ViewTreeObserver.OnWindowFocusChangeListener { has ->
        if (has && wanted) {
            // 关掉选项框时键盘可能一直没收，那就不会再通知一次「弹出来了」
            seen = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            show()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 键盘弹出时页面不整个往上推，自己让出位置，才能一边看键盘一边滚设置
        val use = users.getOrPut(activity) { intArrayOf(0, activity.window.attributes.softInputMode) }
        use[0]++
        activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        viewTreeObserver.addOnWindowFocusChangeListener(onWindowFocus)
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            lift(insets)
            insets
        }
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnWindowFocusChangeListener(onWindowFocus)
        if (wanted) imm.hideSoftInputFromWindow(windowToken, 0)
        // 翻页时新的一页先来、旧的后走，最后一个走了才还原
        users[activity]?.let {
            if (--it[0] == 0) {
                activity.window.setSoftInputMode(it[1])
                users.remove(activity)
            }
        }
        super.onDetachedFromWindow()
    }

    private fun lift(insets: WindowInsetsCompat) {
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        val bars = maxOf(
            insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
            insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).bottom
        )
        val shown = insets.isVisible(WindowInsetsCompat.Type.ime())
        if (shown) seen = true
        // 用返回键收起了键盘：按钮也回到「试打」。弹着选项框时窗口没有焦点，不算
        else if (wanted && seen && hasWindowFocus()) close()
        val bottom = maxOf(ime, bars) + dp(14f - SHADOW_DP)
        updateLayoutParams<FrameLayout.LayoutParams> { if (bottomMargin != bottom) bottomMargin = bottom }
    }

    companion object {
        /** 列表底下要多空出来的，免得最后一项被按钮挡住 */
        const val ROOM_DP = 62f
        private const val SHADOW_DP = 8f

        /** 这个窗口里有几页带着「试打」，和原来的键盘弹出方式 */
        private val users = WeakHashMap<Activity, IntArray>()
    }
}
