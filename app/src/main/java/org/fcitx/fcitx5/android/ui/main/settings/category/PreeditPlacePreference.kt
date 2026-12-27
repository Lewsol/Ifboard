/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 拼音放在哪。四种样子各画一小块键盘，点哪张用哪张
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
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.PanelCorners
import org.fcitx.fcitx5.android.input.preedit.PreeditPlace
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi

class PreeditPlacePreference(context: Context) : Preference(context) {

    private val pref = ThemeManager.prefs.preeditPlace

    init {
        key = pref.key
        isPersistent = false
        layoutResource = R.layout.ifb_pref_accent
        setTitle(R.string.ifb_preedit_place)
        setSummary(R.string.ifb_preedit_place_summary)
        isSelectable = false
    }

    fun refresh() {
        // 拼音写进输入框以后上面那条就不出现了，免得选了半天看不到变化
        val inline = AppPrefs.getInstance().keyboard.preeditInline.getValue()
        setSummary(if (inline) R.string.ifb_preedit_place_inline else R.string.ifb_preedit_place_summary)
        notifyChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val box = holder.findViewById(R.id.ifb_accent_box) as LinearLayout
        box.removeAllViews()
        val columns = if (context.resources.configuration.screenWidthDp >= 840) 4 else 2
        PreeditPlace.entries.chunked(columns).forEach { places ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            places.forEachIndexed { i, place ->
                row.addView(tile(place), LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(12f) })
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
        }
    }

    private fun dp(v: Float) = WarmPaperUi.dp(context, v)

    private fun tile(place: PreeditPlace): View {
        val p = WarmPaperUi.palette(context)
        val selected = pref.getValue() == place
        val name = context.getString(place.stringRes)
        val frame = FrameLayout(context).apply {
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dp(14f).toFloat()
                setStroke(dp(2f), if (selected) p.brand else Color.TRANSPARENT)
            }
            addView(Sketch(context, place), FrameLayout.LayoutParams(-1, dp(92f)))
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
                if (pref.getValue() == place) return@setOnClickListener
                pref.setValue(place)
                notifyChanged()
            }
        }
    }

    /** 键盘左上角那一块，位置和真的键盘用同一套算法 */
    @SuppressLint("ViewConstructor")
    private class Sketch(context: Context, private val place: PreeditPlace) : View(context) {
        private val theme: Theme = ThemeManager.activeTheme
        private val density = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.candidateTextColor }
        private val shape = Path()

        init {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp(10f))
            }
        }

        private fun dp(v: Float) = v * density

        private fun Canvas.write(s: String, x: Float, middle: Float, size: Float) {
            text.textSize = dp(size)
            drawText(s, x, middle - (text.ascent() + text.descent()) / 2, text)
        }

        override fun onDraw(canvas: Canvas) {
            val corner = if (ThemeManager.prefs.panelCorners.getValue()) dp(PanelCorners.RADIUS_DP) else 0f
            val spot = place.spot(corner.toInt(), 0, 0, dp(place.padDp.toFloat()).toInt(), dp(14f).toInt(), dp(6f).toInt())
            val lead = (spot.lead ?: dp(14f).toInt()).toFloat()
            val top = dp(36f)
            canvas.drawColor(if (theme.isDark) 0xff5b6068.toInt() else 0xffcdd8e2.toInt())
            // 主题的底色可能是半透明的，这里没有东西可透
            fill.color = theme.backgroundColor or 0xff000000.toInt()

            val left = spot.margin.toFloat()
            text.textSize = dp(15f)
            val right = left + text.measureText(PINYIN) + 2 * dp(place.padDp.toFloat())
            val bar = dp(26f)
            if (place == PreeditPlace.Capsule) {
                canvas.drawRoundRect(left, top - bar + spot.shift, right, top + spot.shift, bar / 2, bar / 2, fill)
            } else {
                val r = dp(8f)
                shape.rewind()
                shape.addRoundRect(left, top - bar, right, top + spot.shift, floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), Path.Direction.CW)
                canvas.drawPath(shape, fill)
            }
            canvas.write(PINYIN, left + dp(place.padDp.toFloat()), top - bar / 2 + spot.shift.coerceAtMost(0), 15f)

            shape.rewind()
            shape.addRoundRect(0f, top, width + corner, height + corner, corner, corner, Path.Direction.CW)
            canvas.drawPath(shape, fill)

            var x = lead
            for (word in arrayOf("你好", "拟好", "你", "呢")) {
                canvas.write(word, x, top + dp(24f), 18f)
                x += text.measureText(word) + dp(14f)
                fill.color = theme.dividerColor
                canvas.drawRect(x, top + dp(13f), x + dp(1f), top + dp(35f), fill)
                x += dp(14f)
            }
            fill.color = theme.keyBackgroundColor
            for (i in 0..9) {
                val l = dp(5f + i * 36f)
                canvas.drawRoundRect(l, top + dp(46f), l + dp(30f), height + dp(20f), dp(7f), dp(7f), fill)
            }
        }
    }

    private companion object {
        const val PINYIN = "ni hao"
    }
}
