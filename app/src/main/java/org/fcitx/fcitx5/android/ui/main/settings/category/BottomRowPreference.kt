/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 「底排按键」页里的一块：上面是能拖的底排，下面调宽度，再下面是快捷按钮
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import android.content.Context
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.keyboard.BottomRow
import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Item
import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Slot
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi

/** @param onChanged 改了一项：两块共用「分成两个键」的开关，另一块也要跟着刷新 */
class BottomRowPreference(
    context: Context, private val t9: Boolean, private val onChanged: () -> Unit
) : Preference(context) {

    private val kb = AppPrefs.getInstance().keyboard
    private val pref = AppPrefs.getInstance().internal.run { if (t9) bottomRowT9 else bottomRow }
    private var slots = BottomRow.slotsNow(t9)
    private var selected: Item? = null

    init {
        key = pref.key
        isPersistent = false
        layoutResource = R.layout.ifb_pref_accent
        setTitle(if (t9) R.string.ifb_bottom_row_t9 else R.string.ifb_bottom_row_letters)
        setSummary(if (t9) R.string.ifb_bottom_row_t9_summary else R.string.ifb_bottom_row_letters_summary)
        isSelectable = false
    }

    fun refresh() {
        slots = BottomRow.slotsNow(t9)
        if (slots.none { it.item == selected }) selected = null
        notifyChanged()
    }

    private fun save(order: List<Slot>) {
        pref.setValue(BottomRow.serialize(order, t9))
        onChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val box = holder.findViewById(R.id.ifb_accent_box) as LinearLayout
        box.removeAllViews()
        val p = WarmPaperUi.palette(context)
        val hint = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(p.text)
        }
        val bar = SeekBar(context).apply {
            progressTintList = ColorStateList.valueOf(p.brand)
            thumbTintList = ColorStateList.valueOf(p.brand)
        }
        lateinit var row: BottomRowView
        fun showSelected() {
            if (t9) return
            val item = selected
            val width = slots.firstOrNull { it.item == item }?.width ?: 0
            hint.text = when (item) {
                null -> "点一个键调它的宽度"
                Item.Space -> "空格占剩下的宽度，现在是 ${100 - slots.sumOf { it.width }}%"
                else -> "${item.label.removeSuffix("键")}键的宽度：$width%"
            }
            bar.visibility = if (item == null || item == Item.Space) View.GONE else View.VISIBLE
            if (item != null && item != Item.Space) {
                bar.max = BottomRow.widthLimit(slots, item) - BottomRow.MIN_WIDTH
                bar.progress = width - BottomRow.MIN_WIDTH
                bar.contentDescription = hint.text
            }
        }
        row = BottomRowView(context, t9, onReorder = { save(it) }, onSelect = {
            if (!t9) {
                selected = if (selected == it) null else it
                row.selected = selected
                showSelected()
            }
        })
        row.langShown = kb.showLangSwitchKey.getValue()
        row.slots = slots
        row.selected = selected
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val item = selected ?: return
                if (!fromUser) return
                slots = slots.map { if (it.item == item) it.copy(width = BottomRow.MIN_WIDTH + progress) else it }
                row.slots = slots
                hint.text = "${item.label.removeSuffix("键")}键的宽度：${BottomRow.MIN_WIDTH + progress}%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = seekBar.parent.requestDisallowInterceptTouchEvent(true)

            // 松手再存：键盘弹着的话每动一格都重建一次会卡
            override fun onStopTrackingTouch(seekBar: SeekBar) = save(slots)
        })
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
        if (!t9) {
            box.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
            box.addView(bar, LinearLayout.LayoutParams(-1, dp(40f)).apply { topMargin = dp(4f) })
            showSelected()
        }
        box.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips())
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
    }

    private fun dp(v: Float) = WarmPaperUi.dp(context, v)

    private fun chips() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        val all = listOfNotNull(
            if (t9) null else "空格居中" to ::center,
            "交换逗号和句号" to { save(BottomRow.swap(slots, Item.Comma, Item.Period)) },
            "恢复默认" to ::reset
        )
        all.forEachIndexed { i, (name, run) ->
            addView(chip(name, run), LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = dp(8f) })
        }
    }

    private fun chip(name: String, run: () -> Unit): View {
        val p = WarmPaperUi.palette(context)
        return TextView(context).apply {
            text = name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(p.brandInk)
            typeface = WarmPaperUi.MEDIUM
            gravity = Gravity.CENTER
            maxLines = 1
            minHeight = dp(40f)
            setPadding(dp(14f), 0, dp(14f), 0)
            background = WarmPaperUi.pillRipple(context, p.brandSoft)
            WarmPaperUi.pressScale(this, 0.97f)
            setOnClickListener { run() }
        }
    }

    /** 两边各放三个键才一样宽，所以「?123」要拆开 */
    private fun center() {
        kb.splitSymbolKey.setValue(true)
        save(BottomRow.centered(kb.showLangSwitchKey.getValue()))
    }

    private fun reset() {
        selected = null
        if (t9) return save(BottomRow.DefaultT9)
        kb.splitSymbolKey.setValue(false)
        kb.numberKeyFirst.setValue(false)
        kb.langKeyRight.setValue(false)
        pref.setValue("")
        onChanged()
    }
}
