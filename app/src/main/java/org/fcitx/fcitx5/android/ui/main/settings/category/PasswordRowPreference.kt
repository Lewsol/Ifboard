/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 输入密码时那排数字放在哪。四种样子各画一小块键盘，点哪张用哪张
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.PanelCorners
import org.fcitx.fcitx5.android.input.bar.PasswordRow
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi

class PasswordRowPreference(context: Context) : Preference(context) {

    private val pref = AppPrefs.getInstance().keyboard.passwordRow

    init {
        key = pref.key
        isPersistent = false
        layoutResource = R.layout.ifb_pref_accent
        setTitle(R.string.ifb_password_row)
        setSummary(R.string.ifb_password_row_summary)
        isSelectable = false
    }

    /** 主题或顶部圆角改过以后重画四张预览图 */
    fun refresh() = notifyChanged()

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val box = holder.findViewById(R.id.ifb_accent_box) as LinearLayout
        box.removeAllViews()
        val columns = if (context.resources.configuration.screenWidthDp >= 840) 4 else 2
        PasswordRow.entries.chunked(columns).forEach { rows ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            rows.forEachIndexed { i, mode ->
                row.addView(tile(mode), LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(12f) })
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
        }
    }

    private fun dp(v: Float) = WarmPaperUi.dp(context, v)

    private fun tile(mode: PasswordRow): View {
        val p = WarmPaperUi.palette(context)
        val selected = pref.getValue() == mode
        val name = context.getString(mode.stringRes)
        val frame = FrameLayout(context).apply {
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dp(14f).toFloat()
                setStroke(dp(2f), if (selected) p.brand else Color.TRANSPARENT)
            }
            addView(Sketch(context, mode), FrameLayout.LayoutParams(-1, dp(92f)))
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isSelected = selected
            contentDescription = name
            addView(frame, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(context).apply {
                text = name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(if (selected) p.text else p.muted)
                if (selected) typeface = WarmPaperUi.MEDIUM
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4f) })
            WarmPaperUi.pressScale(this, 0.97f)
            setOnClickListener {
                if (pref.getValue() == mode) return@setOnClickListener
                pref.setValue(mode)
                notifyChanged()
            }
        }
    }

    /** 键盘上半部的缩略示意图，配色和顶部圆角跟着当前主题走 */
    @SuppressLint("ViewConstructor")
    private class Sketch(context: Context, private val mode: PasswordRow) : View(context) {
        private val theme: Theme = ThemeManager.activeTheme
        private val density = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.keyTextColor
            textAlign = Paint.Align.CENTER
        }
        private val shape = Path()

        init {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp(10f))
            }
        }

        private fun dp(v: Float) = v * density

        private fun Canvas.writeCentered(s: String, cx: Float, cy: Float, size: Float) {
            text.textSize = dp(size)
            drawText(s, cx, cy - (text.ascent() + text.descent()) / 2f, text)
        }

        /** 菜单键：四个小圆角方块 */
        private fun Canvas.drawMenuIcon(cx: Float, cy: Float, totalSize: Float, color: Int) {
            fill.color = color
            val gap = totalSize * 0.2f
            val cell = (totalSize - gap) / 2f
            val r = dp(0.9f)
            val left = cx - totalSize / 2f
            val top = cy - totalSize / 2f
            for (row in 0..1) {
                for (col in 0..1) {
                    val l = left + col * (cell + gap)
                    val t = top + row * (cell + gap)
                    drawRoundRect(l, t, l + cell, t + cell, r, r, fill)
                }
            }
        }

        /** 菜单栏一排小图标：最左是菜单键，右边一排小圆点 */
        private fun Canvas.drawToolbar(w: Float, cy: Float, iconColor: Int) {
            drawMenuIcon(dp(15f), cy, dp(8f), iconColor)
            fill.color = ColorUtils.setAlphaComponent(iconColor, 0xB8)
            val dots = 5
            val startX = dp(35f)
            val endX = w - dp(15f)
            val step = if (dots > 1) (endX - startX) / (dots - 1) else 0f
            val r = dp(2.6f)
            for (i in 0 until dots) {
                drawCircle(startX + i * step, cy, r, fill)
            }
        }

        /** 迷你剪贴板图标（凸块用） */
        private fun Canvas.drawClipboardIcon(cx: Float, cy: Float, color: Int) {
            val bw = dp(6.4f)
            val bh = dp(7.6f)
            val l = cx - bw / 2f
            val t = cy - bh / 2f + dp(0.6f)
            stroke.color = color
            stroke.strokeWidth = dp(1.1f)
            drawRoundRect(l, t, l + bw, t + bh, dp(1.2f), dp(1.2f), stroke)
            fill.color = color
            val cw = dp(3.4f)
            val ch = dp(1.7f)
            drawRoundRect(cx - cw / 2f, t - dp(0.9f), cx + cw / 2f, t - dp(0.9f) + ch, dp(0.8f), dp(0.8f), fill)
        }

        /** 纤细的「‹」返回菜单箭头 */
        private fun Canvas.drawBackArrow(cx: Float, cy: Float, color: Int) {
            stroke.color = color
            stroke.strokeWidth = dp(1.4f)
            val halfH = dp(4f)
            val halfW = dp(2.2f)
            shape.rewind()
            shape.moveTo(cx + halfW, cy - halfH)
            shape.lineTo(cx - halfW, cy)
            shape.lineTo(cx + halfW, cy + halfH)
            drawPath(shape, stroke)
        }

        /** 一排 1..0 真数字；[withKeyBg] 为 true 时画出独立键帽（单独一排用） */
        private fun Canvas.drawDigits(left: Float, right: Float, topY: Float, bottomY: Float, withKeyBg: Boolean) {
            val cy = (topY + bottomY) / 2f
            val slot = (right - left) / DIGITS.length
            val gap = dp(2f)
            val r = dp(3.6f)
            text.color = theme.keyTextColor
            for (i in DIGITS.indices) {
                val l = left + i * slot
                if (withKeyBg) {
                    fill.color = theme.keyBackgroundColor
                    drawRoundRect(l + gap / 2f, topY, l + slot - gap / 2f, bottomY, r, r, fill)
                }
                writeCentered(DIGITS[i].toString(), l + slot / 2f, cy, if (withKeyBg) 9.5f else 10f)
            }
        }

        /** 一排字母键；[letters] 为空时只画底排露出的键帽 */
        private fun Canvas.drawKeyRow(w: Float, topY: Float, keyH: Float, letters: String?) {
            val count = letters?.length ?: 9
            val side = if (letters != null) dp(5f) else dp(11f)
            val gap = dp(2.2f)
            val keyW = (w - side * 2 - gap * (count - 1)) / count
            val r = dp(4f)
            val cy = topY + keyH / 2f
            text.color = ColorUtils.setAlphaComponent(theme.keyTextColor, 0xD8)
            for (i in 0 until count) {
                val l = side + i * (keyW + gap)
                fill.color = theme.keyBackgroundColor
                drawRoundRect(l, topY, l + keyW, topY + keyH, r, r, fill)
                if (letters != null) {
                    writeCentered(letters[i].toString(), l + keyW / 2f, cy, 9.2f)
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val corner = if (ThemeManager.prefs.panelCorners.getValue()) dp(PanelCorners.RADIUS_DP) else 0f
            // 主题的底色可能是半透明的，这里没有东西可透
            val panel = theme.backgroundColor or 0xff000000.toInt()
            val iconColor = theme.altTextOnPanel

            canvas.drawColor(if (theme.isDark) 0xff5b6068.toInt() else 0xffcdd8e2.toInt())

            val top = when (mode) {
                PasswordRow.Off -> dp(22f)
                PasswordRow.OwnRow -> dp(10f)
                PasswordRow.Arrow -> dp(22f)
                PasswordRow.Bump -> dp(28f)
            }

            // 键盘主体：上面两个角跟随顶部圆角设置，下面推出画布保持平直
            fill.color = panel
            shape.rewind()
            shape.addRoundRect(0f, top, w, h + corner, corner, corner, Path.Direction.CW)
            canvas.drawPath(shape, fill)

            when (mode) {
                PasswordRow.Off -> {
                    canvas.drawToolbar(w, top + dp(13f), iconColor)
                    canvas.drawKeyRow(w, top + dp(25f), dp(24f), LETTERS)
                    canvas.drawKeyRow(w, top + dp(52.5f), dp(24f), null)
                }
                PasswordRow.OwnRow -> {
                    canvas.drawToolbar(w, top + dp(12.5f), iconColor)
                    canvas.drawDigits(dp(5f), w - dp(5f), top + dp(23f), top + dp(45f), withKeyBg = true)
                    // 字母键露出一截，和真实键盘多占一排的感觉一致
                    canvas.drawKeyRow(w, top + dp(49f), dp(24f), LETTERS)
                }
                PasswordRow.Arrow -> {
                    val cy = top + dp(13.5f)
                    canvas.drawBackArrow(dp(11.5f), cy, iconColor)
                    canvas.drawDigits(dp(19f), w - dp(7f), top + dp(4f), top + dp(23f), withKeyBg = false)
                    canvas.drawKeyRow(w, top + dp(25f), dp(24f), LETTERS)
                    canvas.drawKeyRow(w, top + dp(52.5f), dp(24f), null)
                }
                PasswordRow.Bump -> {
                    // 凸块和键盘同色、左边缘对齐，往下盖住左上角弧线让两者连成一块
                    val bumpTop = dp(8f)
                    val bumpH = top - bumpTop
                    val bumpW = minOf(w - corner - dp(4f), dp(88f)).coerceAtLeast(dp(66f))
                    val br = dp(8f)
                    fill.color = panel
                    shape.rewind()
                    shape.addRoundRect(
                        0f, bumpTop, bumpW, top + corner,
                        floatArrayOf(br, br, br, br, 0f, 0f, 0f, 0f),
                        Path.Direction.CW
                    )
                    canvas.drawPath(shape, fill)

                    val bumpCy = bumpTop + bumpH / 2f
                    canvas.drawMenuIcon(dp(11.5f), bumpCy, dp(7.6f), iconColor)
                    canvas.drawClipboardIcon(dp(23.5f), bumpCy, iconColor)
                    fill.color = theme.dividerColor
                    canvas.drawRect(dp(31.5f), bumpCy - dp(4.8f), dp(32.5f), bumpCy + dp(4.8f), fill)

                    // 账号建议小胶囊
                    val chipL = dp(36.5f)
                    val chipR = (bumpW - dp(6f)).coerceAtLeast(chipL + dp(14f))
                    val chipH = dp(10.5f)
                    val chipT = bumpCy - chipH / 2f
                    fill.color = theme.clipboardEntryColor
                    canvas.drawRoundRect(chipL, chipT, chipR, chipT + chipH, chipH / 2f, chipH / 2f, fill)
                    fill.color = ColorUtils.setAlphaComponent(theme.keyTextColor, 0x70)
                    val linePad = dp(4.5f)
                    if (chipR - chipL > linePad * 2 + dp(4f)) {
                        val lineH = dp(2.2f)
                        canvas.drawRoundRect(
                            chipL + linePad, bumpCy - lineH / 2f,
                            chipR - linePad, bumpCy + lineH / 2f,
                            lineH / 2f, lineH / 2f, fill
                        )
                    }

                    canvas.drawDigits(dp(7f), w - dp(7f), top + dp(3.5f), top + dp(21.5f), withKeyBg = false)
                    canvas.drawKeyRow(w, top + dp(23.5f), dp(23f), LETTERS)
                    canvas.drawKeyRow(w, top + dp(50f), dp(23f), null)
                }
            }
        }
    }

    private companion object {
        const val DIGITS = "1234567890"
        const val LETTERS = "qwertyuiop"
    }
}
