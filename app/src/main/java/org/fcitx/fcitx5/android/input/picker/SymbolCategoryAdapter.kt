/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.picker

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.GboardFont
import org.fcitx.fcitx5.android.input.keyboard.pressRipple
import org.fcitx.fcitx5.android.input.keyboard.pressRippleOn
import org.fcitx.fcitx5.android.input.keyboard.radiusDrawable
import splitties.dimensions.dp

/**
 * 符号面板左侧竖排分类列表。
 * 分类文字使用 AutoScaleTextView.Mode.Fit，确保系统字体放大到 2 倍时也不会被裁切。
 */
class SymbolCategoryAdapter(
    private val categories: List<String>,
    private val theme: Theme,
    private val onSelect: (Int) -> Unit
) : RecyclerView.Adapter<SymbolCategoryAdapter.ViewHolder>() {

    class ViewHolder(val root: CustomGestureView, val label: AutoScaleTextView) :
        RecyclerView.ViewHolder(root)

    private val keyRipple by ThemeManager.prefs.keyRippleEffect

    var selectedIndex: Int = SymbolData.DEFAULT_CATEGORY_INDEX
        private set

    fun select(index: Int) {
        val clamped = index.coerceIn(0, (categories.size - 1).coerceAtLeast(0))
        if (clamped == selectedIndex) return
        val previous = selectedIndex
        selectedIndex = clamped
        notifyItemChanged(previous)
        notifyItemChanged(clamped)
    }

    override fun getItemCount(): Int = categories.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val ctx = parent.context
        val label = AutoScaleTextView(ctx).apply {
            scaleMode = AutoScaleTextView.Mode.Fit
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
        }
        val root = CustomGestureView(ctx).apply {
            isClickable = true
            isFocusable = true
            soundEffect = InputFeedbacks.SoundEffect.Standard
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ctx.dp(38)
            ).apply {
                setMargins(ctx.dp(4), ctx.dp(2), ctx.dp(4), ctx.dp(2))
            }
            addView(
                label,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        return ViewHolder(root, label)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val name = categories[position]
        val selected = position == selectedIndex
        val ctx = holder.root.context
        val radius = ctx.dp(CORNER_RADIUS_DP)
        val baseTypeface = GboardFont.get(ctx) ?: Typeface.DEFAULT

        holder.label.apply {
            text = name
            setTextColor(if (selected) theme.genericActiveForegroundColor else theme.altTextOnPanel)
            setTypeface(baseTypeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }

        holder.root.apply {
            isSelected = selected
            contentDescription = if (selected) "${name}，已选中" else name
            background = if (selected) {
                val fill = GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(theme.genericActiveBackgroundColor)
                }
                if (keyRipple) pressRippleOn(fill, theme.keyPressHighlightColor, radius) else fill
            } else {
                if (keyRipple) {
                    pressRipple(theme.keyPressHighlightColor, radius)
                } else {
                    StateListDrawable().apply {
                        addState(
                            intArrayOf(android.R.attr.state_pressed),
                            radiusDrawable(radius, theme.keyPressHighlightColor)
                        )
                    }
                }
            }
            setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onSelect(pos)
            }
        }
    }

    companion object {
        private const val CORNER_RADIUS_DP = 24f
    }
}
