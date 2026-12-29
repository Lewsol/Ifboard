/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 输入密码时从键盘左上角凸出来的一块，放菜单键、剪贴板和密码管理器的账号
 */
package org.fcitx.fcitx5.android.input.bar.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.isVisible
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.Glass
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.bar.ui.idle.InlineSuggestionsUi
import splitties.dimensions.dp
import kotlin.math.abs
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
class BumpUi(context: Context, private val theme: Theme) : ViewGroup(context) {

    val menuButton = ToolButton(context, R.drawable.ic_gb_grid_view, theme)
    val clipboardButton = ToolButton(context, R.drawable.ic_clipboard, theme).apply {
        contentDescription = context.getString(R.string.clipboard)
    }
    private val divider = View(context).apply { setBackgroundColor(theme.dividerColor) }
    val accounts = InlineSuggestionsUi(context).apply {
        root.visibility = GONE
        onContentChanged = { this@BumpUi.settle() }
    }

    private val key = dp(KawaiiBarComponent.HEIGHT)

    private val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(menuButton, LinearLayout.LayoutParams(key, key))
        addView(clipboardButton, LinearLayout.LayoutParams(key, key))
        addView(divider, LinearLayout.LayoutParams(dp(1), dp(20)).apply { marginStart = dp(4); marginEnd = dp(6) })
        // 账号条自己就带着密码管理器的图标，这里不再放一个
        addView(accounts.root, LinearLayout.LayoutParams(0, key))
    }

    /** 真正看得见的那一块；玻璃铺在它上面，宽度跟着动画走 */
    val body = FrameLayout(context).apply {
        clipChildren = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height + corner.roundToInt(), corner)
        }
        clipToOutline = true
        addView(row, FrameLayout.LayoutParams(-2, -1))
        // 空白的地方点了不要漏给后面的应用
        isClickable = true
    }

    init {
        // 左右那一点弧线画在这一块外面
        setWillNotDraw(false)
        clipChildren = false
        layoutDirection = LAYOUT_DIRECTION_LTR
        // 悬浮时抬高了才有影子
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(body.left, 0, body.right, height, corner)
        }
        addView(body)
        visibility = INVISIBLE
    }

    private val noAnimation get() = AppPrefs.getInstance().advanced.disableAnimation.getValue() ||
        !ValueAnimator.areAnimatorsEnabled()
    private val easing = PathInterpolator(0.3f, 0f, 0.1f, 1f)

    // ---------------------------------------------------------------- 摆在哪

    private var corner = 0f
    /** 和键盘连着的地方往外弯的小弧；直角键盘不弯 */
    private val flare get() = if (corner > 0f) dp(FLARE_DP).toFloat() else 0f
    /** 左边紧贴键盘的边：不弯，直接连下去 */
    private var flush = true
    val flushLeft get() = flush
    /** 伸到键盘圆角后面、补住缺口的那一截 */
    private var tuck = 0
    private var maxBody = 0

    /**
     * @param bar 看得见的部分多高
     * @param drop 菜单键要往下落多少才正好落在菜单栏的菜单键上；上面可能临时开着翻译面板，所以每次动之前现量
     */
    fun place(corner: Float, flush: Boolean, menuPad: Int, tuck: Int, maxBody: Int, bar: Int, drop: () -> Int) {
        this.corner = corner
        this.flush = flush
        this.tuck = tuck
        this.maxBody = maxBody
        measureDrop = drop
        this.drop = drop()
        row.setPadding(menuPad, 0, dp(END_PAD_DP), 0)
        (row.layoutParams as FrameLayout.LayoutParams).height = bar
        body.invalidateOutline()
        invalidateOutline()
        settle(animate = false)
        applyRise()
    }

    /** 占的高度：看得见的部分加上藏在圆角后面的 */
    fun heightFor(bar: Int, tuck: Int) = bar + tuck

    // ---------------------------------------------------------------- 展开、收回

    /** 点菜单键收回去了，只剩菜单键 */
    var folded = false
        set(value) {
            if (field == value) return
            field = value
            settle()
        }

    /** 这个输入框有账号可以选 */
    var hasAccounts = false
        set(value) {
            if (field == value) return
            field = value
            settle()
        }

    /** 现在露出多宽 */
    private var shown = 0
    private var widthAnimator: ValueAnimator? = null

    private fun accountsShown() = hasAccounts && !folded

    private fun bodyWidth(): Int {
        val menu = row.paddingLeft + key + row.paddingRight
        if (folded) return menu
        val both = menu + key
        if (!hasAccounts) return both
        val fixed = both + dp(1 + 4 + 6)
        val list = accounts.contentWidth().coerceAtMost(maxBody - fixed)
        // 账号还在路上：先不撑开，免得空着一大块
        if (list <= 0) return both
        (accounts.root.layoutParams as LinearLayout.LayoutParams).width = list
        return fixed + list
    }

    private fun settle(animate: Boolean = true) {
        tintMenu()
        clipboardButton.isClickable = !folded
        clipboardButton.importantForAccessibility = if (folded) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
        val to = bodyWidth()
        val on = accountsShown() && to > row.paddingLeft + key * 2 + row.paddingRight
        divider.isVisible = on
        widthAnimator?.cancel()
        // 账号由系统画在单独一层，动的时候跟不上，停稳了再出来
        accounts.root.visibility = when {
            !on -> GONE
            rise == 1f && shown == to -> VISIBLE
            else -> INVISIBLE
        }
        requestLayout()
        if (shown == to) return
        if (!animate || noAnimation || !isShown || rise == 0f || shown == 0) return setBody(to, done = true)
        widthAnimator = ValueAnimator.ofInt(shown, to).apply {
            duration = WIDTH_MS
            interpolator = easing
            addUpdateListener { setBody(it.animatedValue as Int, done = it.animatedFraction >= 1f) }
            start()
        }
    }

    /** 展开时是主色；沉下去的路上变回平常的颜色，落到菜单栏上才接得住 */
    private fun tintMenu() = menuButton.setIconColor(
        androidx.core.graphics.ColorUtils.blendARGB(
            theme.keyTextColor, theme.genericActiveBackgroundColor or 0xff000000.toInt(), if (folded) 0f else rise
        )
    )

    private fun setBody(w: Int, done: Boolean) {
        shown = w
        body.right = body.left + w
        body.invalidateOutline()
        invalidateOutline()
        Glass.invalidateBlur(body)
        invalidate()
        onShapeChanged?.invoke()
        if (!done) return
        syncAccounts()
        // 能点的范围变了，让系统重新问一遍
        requestLayout()
    }

    private fun syncAccounts() {
        if (accounts.root.visibility == GONE) return
        accounts.root.visibility = if (rise == 1f && shown == bodyWidth()) VISIBLE else INVISIBLE
    }

    // ---------------------------------------------------------------- 升起、下沉

    /** 1 是完全凸出来，0 是沉到键盘后面看不见 */
    var rise = 0f
        private set
    private var drop = 0
    private var measureDrop: () -> Int = { 0 }
    private var riseAnimator: ValueAnimator? = null

    /** 正要去的方向：升起来，还是沉下去 */
    var risen = false
        private set

    /** 每一帧都告诉外面：菜单栏要跟着淡入淡出，菜单键要跟着落 */
    var onRise: ((rise: Float, drop: Float) -> Unit)? = null
    var onShapeChanged: (() -> Unit)? = null

    fun setRisen(up: Boolean, animate: Boolean) {
        val moving = riseAnimator?.isRunning == true
        if (risen == up && (moving || rise == (if (up) 1f else 0f))) {
            if (!animate && moving) riseAnimator?.end()
            return
        }
        risen = up
        riseAnimator?.cancel()
        drop = measureDrop()
        val to = if (up) 1f else 0f
        if (!animate || noAnimation) {
            rise = to
            applyRise()
            requestLayout()
            return
        }
        // 走到一半又反过来：从现在的位置接着走，时间也按剩下的路算
        riseAnimator = ValueAnimator.ofFloat(rise, to).apply {
            duration = (RISE_MS * abs(to - rise)).toLong().coerceAtLeast(80L)
            interpolator = easing
            addUpdateListener {
                rise = it.animatedValue as Float
                applyRise()
                if (it.animatedFraction >= 1f) requestLayout()
            }
            start()
        }
        // 一露头就能点，不用等升完
        requestLayout()
    }

    /** 能点的范围，相对这个视图。还在往上升时就按升好以后的位置算，手快的不会点到后面的应用 */
    fun touchBounds() = visibleBounds(wings = false).apply {
        if (risen) offset(0, -(drop * (1f - rise)).roundToInt())
    }

    private fun applyRise() {
        visibility = if (rise > 0f) VISIBLE else INVISIBLE
        translationY = tuck + drop * (1f - rise)
        if (rise < 1f) {
            if (accounts.root.visibility == VISIBLE) accounts.root.visibility = INVISIBLE
        } else syncAccounts()
        tintMenu()
        Glass.invalidateBlur(body)
        invalidate()
        onRise?.invoke(rise, drop.toFloat())
        onShapeChanged?.invoke()
    }

    /** 收起时不留动画，免得键盘重建后还在跑 */
    fun stop() {
        riseAnimator?.cancel()
        widthAnimator?.cancel()
    }

    // ---------------------------------------------------------------- 画

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        color = Color.TRANSPARENT
    }
    private val path = Path()

    /** 不是玻璃时这一块自己有底色；是玻璃时只给旁边的小弧用 */
    fun setTint(color: Int, solid: Boolean) {
        fill.color = color
        if (solid) body.background = ColorDrawable(color or 0xff000000.toInt())
        invalidate()
    }

    fun setRim(color: Int) {
        line.color = color
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        // 里面按最宽的排，外面露多少由动画说了算
        body.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val x = if (flush) 0 else flare.roundToInt()
        body.layout(x, 0, x + shown, b - t)
    }

    /** 键盘的外形，用父视图里的坐标写进来 */
    var keyboardShape: ((Path) -> Unit)? = null
    private val behind = Path()

    /** 沉下去的部分就像到了键盘后面。悬浮时这一块带着高度，系统画它时不管父视图的裁剪，只能自己裁 */
    override fun draw(canvas: Canvas) {
        val shape = keyboardShape ?: return super.draw(canvas)
        shape(behind)
        behind.offset(-x, -y)
        val saved = canvas.save()
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) canvas.clipOutPath(behind)
        else canvas.clipPath(behind, android.graphics.Region.Op.DIFFERENCE)
        super.draw(canvas)
        canvas.restoreToCount(saved)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val bottom = (height - tuck).toFloat()
        val left = body.left.toFloat()
        val right = body.right.toFloat()
        val f = flare
        if (f > 0f) {
            path.rewind()
            wing(right, bottom, f)
            if (!flush) wing(left, bottom, -f)
            canvas.drawPath(path, fill)
        }
        super.dispatchDraw(canvas)
    }

    /** 细亮边和键盘的一样画在最上面，流光从它下面过 */
    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        if (line.color == Color.TRANSPARENT) return
        val bottom = (height - tuck).toFloat()
        val left = body.left.toFloat()
        val right = body.right.toFloat()
        val f = flare
        val inset = line.strokeWidth / 2
        val r = (corner - inset).coerceAtLeast(0f)
        path.rewind()
        if (flush || f == 0f) path.moveTo(left + inset, height.toFloat())
        else {
            path.moveTo(left - f, bottom + inset)
            path.quadTo(left + inset, bottom + inset, left + inset, bottom - f)
        }
        path.lineTo(left + inset, r + inset)
        if (r > 0f) path.arcTo(left + inset, inset, left + inset + 2 * r, inset + 2 * r, 180f, 90f, false)
        path.lineTo(right - r - inset, inset)
        if (r > 0f) path.arcTo(right - inset - 2 * r, inset, right - inset, inset + 2 * r, 270f, 90f, false)
        path.lineTo(right - inset, bottom - f)
        if (f > 0f) path.quadTo(right - inset, bottom + inset, right + f, bottom + inset)
        canvas.drawPath(path, line)
    }

    /** 直角里的一小块凹弧，[w] 是负的就朝左 */
    private fun wing(x: Float, bottom: Float, w: Float) {
        path.moveTo(x, bottom - abs(w))
        path.quadTo(x, bottom, x + w, bottom)
        path.lineTo(x, bottom)
        path.close()
    }

    /** 看得见的范围，相对这个视图；[wings] 连旁边的小弧也算上 */
    fun visibleBounds(wings: Boolean): Rect {
        val f = if (wings) flare.roundToInt() else 0
        return Rect(if (flush) body.left else body.left - f, 0, body.right + f, height - tuck)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    companion object {
        const val RISE_MS = 260L
        private const val WIDTH_MS = 220L
        const val FLARE_DP = 12
        private const val END_PAD_DP = 8

        /** 右边除了键盘的圆角和小弧，再留多宽 */
        const val RIGHT_ROOM_DP = 4
    }
}
