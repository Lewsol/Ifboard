/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 按键水波纹，自己画。
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import kotlin.math.hypot
import kotlin.math.max

/**
 * 系统的 RippleDrawable 把动画交给渲染线程，有的系统上（澎湃 OS 4.0.8，issue #5）松手后会停在半路，
 * 按键一直亮着。这里每一帧都按「按下、松开过了多久」现算，松手后还会定时清一次，不会留下残影。
 * @param animated 关了动画就直接亮、直接灭
 * @param shape 波纹不能画出去的范围
 */
class PressRipple(
    @ColorInt color: Int,
    private val animated: Boolean,
    private val shape: (Path, Rect) -> Unit
) : Drawable() {

    private val rgb = color
    private val strength = Timing.cap(Color.alpha(color))
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    private var pressed = false
    private var downAt = 0L
    private var upAt = 0L
    /** 正在显示：按着，或者松手后还没淡完 */
    private var visibleNow = false
    private var spotX = Float.NaN
    private var spotY = Float.NaN
    private var startX = 0f
    private var startY = 0f
    private var fade = 0xff

    private val clear = Runnable { if (!pressed) stop() }

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        var enabled = false
        var down = false
        for (s in state) {
            if (s == android.R.attr.state_enabled) enabled = true
            if (s == android.R.attr.state_pressed) down = true
        }
        down = down && enabled
        if (down == pressed) return false
        pressed = down
        val now = SystemClock.uptimeMillis()
        unscheduleSelf(clear)
        if (down) {
            downAt = now
            startX = if (spotX.isNaN()) bounds.exactCenterX() else spotX
            startY = if (spotY.isNaN()) bounds.exactCenterY() else spotY
            visibleNow = true
        } else {
            upAt = now
            if (!animated) visibleNow = false
            else scheduleSelf(clear, now + Timing.FADE_MS + 40)
        }
        invalidateSelf()
        return true
    }

    private fun stop() {
        unscheduleSelf(clear)
        if (!visibleNow) return
        visibleNow = false
        invalidateSelf()
    }

    /** 键盘收起、换布局时，系统要求立刻跳到最终状态 */
    override fun jumpToCurrentState() {
        super.jumpToCurrentState()
        if (!pressed) stop()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        if (!visible) stop()
        return super.setVisible(visible, restart)
    }

    override fun setHotspot(x: Float, y: Float) {
        spotX = x
        spotY = y
    }

    override fun onBoundsChange(bounds: Rect) {
        path.rewind()
        shape(path, bounds)
    }

    override fun draw(canvas: Canvas) {
        if (!visibleNow) return
        val now = SystemClock.uptimeMillis()
        val left = if (pressed) 1f else Timing.fade(now - upAt)
        if (left <= 0f) {
            visibleNow = false
            return
        }
        paint.color = ColorUtils.setAlphaComponent(rgb, (strength * left * fade / 255f).toInt())
        val spread = if (animated) Timing.spread(now - downAt) else 1f
        if (spread >= 1f) {
            canvas.drawPath(path, paint)
        } else {
            val b = bounds
            // 从手指按下的地方铺到最远的角
            val far = hypot(max(startX - b.left, b.right - startX), max(startY - b.top, b.bottom - startY))
            val saved = canvas.save()
            canvas.clipPath(path)
            canvas.drawCircle(startX, startY, far * spread, paint)
            canvas.restoreToCount(saved)
        }
        if (spread < 1f || !pressed) invalidateSelf()
    }

    override fun setAlpha(alpha: Int) {
        if (fade == alpha) return
        fade = alpha
        invalidateSelf()
    }

    override fun getAlpha() = fade

    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    /** 只和时间有关的部分，单独放着好测 */
    object Timing {
        const val SPREAD_MS = 200L
        const val FADE_MS = 160L

        /** 按下后铺开了多少，1 是铺满 */
        fun spread(ms: Long): Float {
            val t = (ms.toFloat() / SPREAD_MS).coerceIn(0f, 1f)
            val rest = 1f - t
            return 0.25f + 0.75f * (1f - rest * rest * rest)
        }

        /** 松手后还剩多亮，0 是没了 */
        fun fade(ms: Long): Float = (1f - ms.toFloat() / FADE_MS).coerceIn(0f, 1f)

        /** 和系统波纹一样，最浓只到一半，免得盖住字 */
        fun cap(alpha: Int) = alpha.coerceAtMost(0x80)
    }
}

/** 圆角矩形的水波纹；「关闭动画」打开时直接亮、直接灭 */
fun pressRipple(@ColorInt color: Int, radius: Float = 0f): Drawable = pressRipple(color, insetRoundShape(0, 0, radius))

/** 有底色的按钮：波纹画在底色 [fill] 上面、文字下面 */
fun pressRippleOn(fill: Drawable, @ColorInt color: Int, radius: Float): Drawable =
    LayerDrawable(arrayOf(fill, pressRipple(color, radius)))

/** 图标按钮：以按钮正中为圆心，半径最大 [maxRadius]，按钮小就跟着小 */
fun circlePressRipple(@ColorInt color: Int, maxRadius: Float = Float.MAX_VALUE): Drawable = pressRipple(color) { path, b ->
    path.addCircle(b.exactCenterX(), b.exactCenterY(), minOf(maxRadius, b.width() / 2f, b.height() / 2f), Path.Direction.CW)
}

private fun pressRipple(@ColorInt color: Int, shape: (Path, Rect) -> Unit): Drawable =
    PressRipple(color, !AppPrefs.getInstance().advanced.disableAnimation.getValue(), shape)
