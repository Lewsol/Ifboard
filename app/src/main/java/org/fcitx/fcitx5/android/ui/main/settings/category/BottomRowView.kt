/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 设置里能拖着换位置的底排
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.keyboard.BottomRow
import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Item
import org.fcitx.fcitx5.android.input.keyboard.BottomRow.Slot
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import kotlin.math.abs

/** 照键盘现在的颜色画一排；按住左右拖动换顺序，点一下选中 */
@SuppressLint("ViewConstructor")
class BottomRowView(
    context: Context,
    private val t9: Boolean,
    private val onReorder: (List<Slot>) -> Unit,
    private val onSelect: (Item) -> Unit
) : View(context) {

    var slots: List<Slot> = emptyList()
        set(value) {
            field = value
            describe()
            invalidate()
        }

    var selected: Item? = null
        set(value) {
            field = value
            invalidate()
        }

    /** 「显示语言切换键」关着时，键盘上没有它，这里画淡一点 */
    var langShown = true

    private val theme: Theme = ThemeManager.activeTheme
    private val palette = WarmPaperUi.palette(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = palette.brand
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()

    /** 每个键现在画在哪（左边、宽度）；换位置时慢慢挪过去 */
    private val shown = HashMap<Item, FloatArray>()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var pressed: Item? = null
    private var dragging = false
    private var downX = 0f
    private var grabX = 0f
    private var fingerX = 0f

    private fun dp(v: Float) = WarmPaperUi.dpf(context, v)
    private val pad get() = dp(4f)

    private fun describe() {
        contentDescription = "最下面一排，从左到右：" + slots.joinToString("、") { it.item.label }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(56f).toInt())

    /** 每个键应该在的位置 */
    private fun targets(): Map<Item, FloatArray> {
        val full = width - pad * 2
        val part = FloatArray(slots.size) { if (t9) BottomRow.t9Width(it, slots) else slots[it].width / 100f }
        val rest = (1f - part.sum()).coerceAtLeast(0f)
        var x = pad
        return slots.withIndex().associate { (i, s) ->
            val w = full * if (s.item == Item.Space) rest else part[i]
            s.item to floatArrayOf(x, w).also { x += w }
        }
    }

    override fun onDraw(canvas: Canvas) {
        // 主题的底色可能是半透明的，这里没有东西可透
        fill.color = theme.backgroundColor or 0xff000000.toInt()
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, dp(12f), dp(12f), fill)
        val targets = targets()
        shown.keys.retainAll(targets.keys)
        var moving = false
        for ((item, to) in targets) {
            val now = shown.getOrPut(item) { to.copyOf() }
            if (dragging && item == pressed) {
                now[1] = to[1]
                now[0] = (fingerX - grabX).coerceIn(pad, width - pad - to[1])
                continue
            }
            for (k in 0..1) {
                val gap = to[k] - now[k]
                if (abs(gap) < 0.5f) now[k] = to[k] else {
                    now[k] += gap * 0.28f
                    moving = true
                }
            }
        }
        // 拖着的那个画在最上面
        targets.keys.sortedBy { it == pressed && dragging }.forEach { drawKey(canvas, it, shown.getValue(it)) }
        if (moving) postInvalidateOnAnimation()
    }

    private fun drawKey(canvas: Canvas, item: Item, at: FloatArray) {
        rect.set(at[0] + dp(2.5f), dp(6f), at[0] + at[1] - dp(2.5f), height - dp(6f))
        val afterSpace = slots.indexOfFirst { it.item == item } > slots.indexOfFirst { it.item == Item.Space }
        // 和真键盘（KeyView）一样：「符」「123」先看自己的形状设置
        val pill = ThemeManager.prefs.letterKeyPill()
        val round = when (item) {
            Item.Symbols, Item.Numbers -> BottomRow.shapeNow().pill ?: pill
            Item.More, Item.Return -> pill
            else -> false
        }
        val radius = if (round && !t9) rect.height() / 2
        else dp((if (t9) ThemeManager.prefs.gridKeyRadiusDp() else ThemeManager.prefs.letterKeyRadiusDp()).toFloat())
            .coerceAtMost(rect.height() / 2)
        val (bg, fg) = when (item) {
            Item.Space -> theme.keyBackgroundColor to theme.keyTextColor
            Item.Lang -> (if (afterSpace) theme.altKeyBackgroundColor else theme.keyBackgroundColor) to theme.altKeyTextColor
            Item.Return -> theme.accentKeyBackgroundColor to theme.accentKeyTextColor
            else -> theme.altKeyBackgroundColor to theme.altKeyTextColor
        }
        fill.color = bg
        canvas.drawRoundRect(rect, radius, radius, fill)
        if (item == selected || dragging && item == pressed) canvas.drawRoundRect(rect, radius, radius, ring)
        val icon = when (item) {
            Item.Lang -> R.drawable.ic_baseline_language_24
            Item.Return -> R.drawable.ic_baseline_keyboard_return_24
            else -> 0
        }
        val cx = rect.centerX()
        val cy = rect.centerY()
        if (icon != 0) {
            val d = ContextCompat.getDrawable(context, icon)?.mutate() ?: return
            val r = dp(12f).coerceAtMost(rect.width() / 2 - dp(2f)).toInt()
            d.setTint(fg)
            d.alpha = if (item == Item.Lang && !langShown) 70 else 255
            d.setBounds(cx.toInt() - r, cy.toInt() - r, cx.toInt() + r, cy.toInt() + r)
            d.draw(canvas)
            return
        }
        val label = when (item) {
            Item.Comma -> "，"
            Item.Period -> "。"
            Item.Space -> "空格"
            else -> item.label
        }
        text.color = fg
        text.textSize = dp(if (item == Item.Comma || item == Item.Period) 22f else if (item == Item.Space) 13f else 16f)
        text.textSize = minOf(text.textSize, text.textSize * (rect.width() - dp(4f)) / text.measureText(label))
        canvas.drawText(label, cx, cy - (text.ascent() + text.descent()) / 2, text)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                fingerX = event.x
                lastStep = 0
                dragging = false
                pressed = targets().entries.firstOrNull { event.x >= it.value[0] && event.x < it.value[0] + it.value[1] }?.key
                grabX = event.x - (pressed?.let { targets().getValue(it)[0] } ?: 0f)
            }
            MotionEvent.ACTION_MOVE -> {
                val item = pressed ?: return true
                fingerX = event.x
                if (!dragging && abs(event.x - downX) > slop) {
                    dragging = true
                    // 拖的时候别让页面跟着滚
                    parent?.requestDisallowInterceptTouchEvent(true)
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                if (dragging) {
                    moveTo(item)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                val item = pressed
                if (dragging) {
                    dragging = false
                    onReorder(slots)
                } else if (item != null) {
                    performClick()
                    onSelect(item)
                }
                pressed = null
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) onReorder(slots)
                dragging = false
                pressed = null
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    /** 上一次换位置：往左 -1、往右 1，和当时手指的位置 */
    private var lastStep = 0
    private var stepX = 0f

    /** 拖着的键盖过旁边那个键的一半，就和它换位置 */
    private fun moveTo(item: Item) {
        val at = targets()
        val from = slots.indexOfFirst { it.item == item }
        val left = (fingerX - grabX).coerceIn(pad, width - pad - at.getValue(item)[1])
        val right = left + at.getValue(item)[1]
        val to = when {
            from > 0 && at.getValue(slots[from - 1].item).let { left < it[0] + it[1] / 2 } -> from - 1
            from < slots.lastIndex && at.getValue(slots[from + 1].item).let { right > it[0] + it[1] / 2 } -> from + 1
            else -> return
        }
        // 九键的宽度跟着位置走，换完以后可能又够得着换回去：手指真往回走了一段才换，不然来回换个没完
        if (to - from == -lastStep && abs(fingerX - stepX) < dp(8f)) return
        lastStep = to - from
        stepX = fingerX
        slots = slots.toMutableList().apply { add(to, removeAt(from)) }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        moveTo(item)
    }
}
