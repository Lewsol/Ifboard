/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.bar.ui.idle

import android.content.Context
import android.text.TextUtils
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.pressRipple
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalMargin
import splitties.views.dsl.core.wrapContent
import androidx.core.view.updateLayoutParams
import splitties.views.horizontalPadding
import splitties.views.imageDrawable

class ClipboardSuggestionUi(override val ctx: Context, private val theme: Theme) : Ui {

    private val icon = imageView {
        imageDrawable = drawable(R.drawable.ic_clipboard)!!.apply {
            setTint(theme.altTextOnPanel)
        }
    }

    private val thumb = imageView {
        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(4).toFloat())
            }
        }
        visibility = android.view.View.GONE
    }

    val text = textView {
        isSingleLine = true
        maxWidth = dp(168)
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(theme.altTextOnPanel)
    }

    private val layout = constraintLayout {
        val spacing = dp(4)
        add(icon, lParams(dp(20), dp(20)) {
            startOfParent(spacing)
            before(thumb)
            centerVertically()
        })
        add(thumb, lParams(dp(24), dp(24)) {
            after(icon, spacing)
            before(text)
            centerVertically()
        })
        add(text, lParams(wrapContent, wrapContent) {
            after(thumb, spacing)
            endOfParent(spacing)
            centerVertically()
            constrainedWidth = true
        })
    }

    val suggestionView = CustomGestureView(ctx).apply {
        add(layout, lParams(wrapContent, matchParent))
        background = pressRipple(theme.keyPressHighlightColor)
    }

    /** 不想用这条：点 ×，或者往左右划掉。只收起提示，剪贴板里还留着 */
    var onDismiss: (() -> Unit)? = null

    val closeButton = ToolButton(ctx, R.drawable.ic_gb_close, theme).apply {
        id = android.view.View.generateViewId()
        contentDescription = "不用这条"
        setOnClickListener { onDismiss?.invoke() }
    }

    /** 粘贴，然后把这条删掉。设置里打开才有 */
    var onPasteOnce: (() -> Unit)? = null

    private val onceButton = CustomGestureView(ctx).apply {
        val label = ctx.getString(R.string.ifb_paste_once)
        contentDescription = label
        add(textView {
            text = label
            textSize = 13f
            isSingleLine = true
            setTextColor(theme.genericActiveForegroundColor)
            horizontalPadding = dp(12)
            gravity = android.view.Gravity.CENTER
        }, lParams(wrapContent, matchParent))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(theme.genericActiveBackgroundColor)
        }
        foreground = pressRipple(theme.keyPressHighlightColor)
        clipToOutline = true
        visibility = android.view.View.GONE
        setOnClickListener { onPasteOnce?.invoke() }
    }

    /** 按钮出现时文字让出一点位置，窄屏上才排得下 */
    fun showPasteOnce(on: Boolean) {
        onceButton.visibility = if (on) android.view.View.VISIBLE else android.view.View.GONE
        text.maxWidth = ctx.dp(if (on) 96 else 168)
        // 三样排成一串，悬浮、单手这种窄的时候 × 才不会被挤出去；没有按钮时照旧
        onceButton.updateLayoutParams<androidx.constraintlayout.widget.ConstraintLayout.LayoutParams> {
            endToEnd = if (on) -1 else 0
            endToStart = if (on) closeButton.id else -1
        }
        closeButton.updateLayoutParams<androidx.constraintlayout.widget.ConstraintLayout.LayoutParams> { endToEnd = if (on) 0 else -1 }
    }

    override val root = constraintLayout {
        add(suggestionView, lParams(wrapContent, matchConstraints) {
            startOfParent()
            before(onceButton)
            horizontalChainStyle = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.CHAIN_PACKED
            centerVertically()
            verticalMargin = dp(4)
            constrainedWidth = true
        })
        add(onceButton, lParams(wrapContent, dp(30)) {
            after(suggestionView)
            endOfParent()
            centerVertically()
            marginStart = dp(4)
        })
        add(closeButton, lParams(dp(36), dp(36)) {
            after(onceButton)
            centerVertically()
        })
    }

    init {
        var downX = 0f
        suggestionView.swipeEnabled = true
        suggestionView.swipeThresholdX = ctx.dp(8f)
        suggestionView.swipeThresholdY = ctx.dp(800f)
        suggestionView.onGestureListener = CustomGestureView.OnGestureListener { v, e ->
            // 卡片跟着手指走，坐标要换回屏幕上的才不会来回抖
            val x = e.x + v.translationX
            when (e.type) {
                CustomGestureView.GestureType.Down -> {
                    v.animate().cancel()
                    downX = x
                    false
                }
                CustomGestureView.GestureType.Move -> {
                    val dx = x - downX
                    if (e.totalX == 0) false else {
                        v.translationX = dx
                        v.alpha = (1f - kotlin.math.abs(dx) / ctx.dp(220f)).coerceIn(0.2f, 1f)
                        true
                    }
                }
                CustomGestureView.GestureType.Up -> {
                    val dx = x - downX
                    if (!e.consumed) return@OnGestureListener false
                    val away = !(v as CustomGestureView).lastGestureCancelled && kotlin.math.abs(dx) > ctx.dp(56f)
                    v.animate().translationX(if (away) (if (dx > 0) 1 else -1) * ctx.dp(240f) else 0f)
                        .alpha(if (away) 0f else 1f).setDuration(140L)
                        .withEndAction { if (away) onDismiss?.invoke() }.start()
                    true
                }
            }
        }
    }

    fun showText(content: CharSequence) {
        thumb.setImageDrawable(null)
        thumb.visibility = android.view.View.GONE
        icon.visibility = android.view.View.VISIBLE
        text.text = content
        playEnterAnimation()
    }

    fun showImage(bitmap: android.graphics.Bitmap?, label: CharSequence) {
        if (bitmap != null) {
            thumb.setImageBitmap(bitmap)
            thumb.visibility = android.view.View.VISIBLE
            icon.visibility = android.view.View.GONE
        } else {
            thumb.setImageDrawable(null)
            thumb.visibility = android.view.View.GONE
            icon.visibility = android.view.View.VISIBLE
        }
        text.text = label
        playEnterAnimation()
    }

    private fun playEnterAnimation() {
        suggestionView.animate().cancel()
        suggestionView.alpha = 0f
        suggestionView.translationX = 0f
        suggestionView.scaleX = 0.94f
        suggestionView.scaleY = 0.94f
        suggestionView.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(150L)
            .start()
    }
}
