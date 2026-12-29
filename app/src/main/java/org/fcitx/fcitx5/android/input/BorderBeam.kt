/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 边框流光。一段淡淡的光沿着键盘边缘走，可以只在弹出时走一圈，也可以一直走着
 */
package org.fcitx.fcitx5.android.input

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.RoundedCorner
import android.view.View
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.common.AppAccent
import org.fcitx.fcitx5.android.ui.common.Motion
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/**
 * 只在播放时挂在 [view] 上，播完就撤掉，平时没有任何开销。
 * 光动一下整块键盘都要重画，几十个按键挨个画很费电；所以播放时把 [content]（按键区）存成一张图，每帧只贴一次
 * 一直亮着的两种：开头几秒按屏幕刷新率画，之后转得慢，每秒只画一二十次；键盘收起、省电模式下都不画
 */
class BorderBeam(private val view: View, private val content: View, private val dark: Boolean) {

    private val light = Light()
    private var animator: ValueAnimator? = null
    private var drawnAt = 0L
    private val mode = ThemeManager.prefs.borderBeamMode.getValue().let {
        val saving = view.context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        if (saving) Mode.Once else it
    }

    /** 不能叫 level：[Light] 里会取到 Drawable 自己的 level，永远是 0 */
    private val brightness = ThemeManager.prefs.borderBeamLevel.getValue() / 100f

    /** 开头那几秒过去以后的慢速 */
    private val cruise = object : Runnable {
        override fun run() {
            val shown = view.isShown
            val now = SystemClock.uptimeMillis()
            val calm = if (mode == Mode.Always) calm(now - touchedAt) else 0f
            if (shown) {
                // 转得慢，就是起点跟着往后挪一点
                startedAt += ((now - ranAt).coerceIn(0L, IDLE_MS) * calm * (1 - Mode.Always.lapMs / Mode.Faint.lapMs)).toLong()
                light.time = elapsed().toFloat()
            }
            ranAt = now
            // 对齐屏幕刷新，间隔才均匀
            view.postOnAnimationDelayed(this, if (shown) mode.frameMs + ((Mode.Faint.frameMs - mode.frameMs) * calm).toLong() else IDLE_MS)
        }
    }

    private var ranAt = 0L

    /** 正挂在键盘上，边缘的颜色是掺了光的 */
    val showing get() = light.callback != null

    private fun elapsed() = SystemClock.uptimeMillis() - startedAt

    private val follow = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        light.setBounds(0, 0, v.width, v.height)
    }

    /**
     * 键盘左上角的凸块，位置相对键盘
     * @param base 它的底边；沉下去时在键盘上沿以下
     * @param flare 和键盘连着的地方往外弯多少
     * @param flush 左边和键盘的左边是一条线
     */
    data class Ledge(
        val left: Float, val top: Float, val right: Float, val base: Float, val corner: Float, val flare: Float, val flush: Boolean
    )

    /** 光在凸块上的那一段画在凸块自己身上：键盘的圆角会把外面的都裁掉 */
    private var ledgeView: View? = null
    private var ledge: () -> Ledge? = { null }

    private val followLedge = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reshapeLedge() }

    fun setLedge(v: View, shape: () -> Ledge?) {
        ledgeView?.run {
            overlay.remove(ledgeLight)
            removeOnLayoutChangeListener(followLedge)
        }
        ledgeView = v
        ledge = shape
        v.addOnLayoutChangeListener(followLedge)
        if (showing) v.overlay.add(ledgeLight)
        reshapeLedge()
    }

    /** 凸块升降、变宽时每一帧都叫一次 */
    fun reshapeLedge() {
        val v = ledgeView ?: return
        if (!showing) return
        ledgeLight.setBounds(0, 0, v.width, v.height)
        light.invalidateSelf()
        ledgeLight.invalidateSelf()
    }

    private val ledgeLight = object : Drawable() {
        override fun draw(canvas: Canvas) {
            val v = ledgeView ?: return
            val shape = ledge() ?: return
            val saved = canvas.save()
            canvas.translate(view.x - v.x, view.y - v.y)
            // 键盘自己的那几条边由键盘画，别画两遍
            canvas.clipRect(shape.left - shape.flare, shape.top, shape.right + shape.flare, shape.corner.coerceAtLeast(1f))
            light.drawJoined(canvas)
            canvas.restoreToCount(saved)
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private var topRadius = 0f
    private var bottomRadius = 0f

    /** @param floating 悬浮时四个角都是 [top]；贴底时下面两个角跟着屏幕的圆角走 */
    fun setCorners(top: Float, floating: Boolean) {
        topRadius = top
        this.floating = floating
        bottomRadius = if (floating) top else screenCorner()
        light.reshape()
    }

    private var floating = false

    /** 屏幕圆角切到键盘下边的那一截。直角屏、键盘下面还有导航栏时是 0，光走直角 */
    private fun screenCorner(): Float {
        val display = view.display ?: return 0f
        val radius = reportedCorner(display)
        if (radius <= 0) return 0f
        val size = Point().also { @Suppress("DEPRECATION") display.getRealSize(it) }
        val at = IntArray(2).also(view::getLocationOnScreen)
        return cornerAbove(radius, size.y - at[1] - view.height).toFloat()
    }

    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun reportedCorner(display: Display): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            display.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.let { if (it > 0) return it }
        }
        // 安卓 11 及以下没有接口，厂家把数值写在系统资源里；写了 0 就是直角屏
        return listOf("rounded_corner_radius_bottom", "rounded_corner_radius").firstNotNullOfOrNull { name ->
            Resources.getSystem().run {
                getIdentifier(name, "dimen", "android").takeIf { it != 0 }?.let(::getDimensionPixelSize)?.takeIf { it > 0 }
            }
        } ?: 0
    }

    /** 从头播一次 */
    fun play() {
        startedAt = SystemClock.uptimeMillis()
        touched()
        resume()
    }

    /** 换配色会重建键盘，新键盘接着上一个的进度往下走，不从头再来 */
    fun resume() {
        val from = elapsed()
        if (startedAt == 0L || !Motion.enabled || !ValueAnimator.areAnimatorsEnabled()) return
        if (mode == Mode.Once && from >= DURATION_MS) return
        stop()
        if (!floating) screenCorner().let {
            if (it != bottomRadius) {
                bottomRadius = it
                light.reshape()
            }
        }
        light.setBounds(0, 0, view.width, view.height)
        view.addOnLayoutChangeListener(follow)
        view.overlay.add(light)
        ledgeView?.overlay?.add(ledgeLight)
        reshapeLedge()
        content.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        ranAt = SystemClock.uptimeMillis()
        if (from >= DURATION_MS || mode == Mode.Dim) return cruise.run()
        animator = ValueAnimator.ofFloat(0f, DURATION_MS.toFloat()).apply {
            duration = DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                // 柔和的光每秒 60 次就够顺，120Hz 的屏幕隔一帧画一次
                val now = AnimationUtils.currentAnimationTimeMillis()
                if (now - drawnAt >= MIN_FRAME_MS) {
                    drawnAt = now
                    light.time = it.animatedValue as Float
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator !== animation) return // 是被 stop() 停掉的
                    animator = null
                    ranAt = SystemClock.uptimeMillis()
                    if (mode == Mode.Once) stop() else cruise.run()
                }
            })
            start()
            currentPlayTime = from
        }
    }

    /** 撤下来。键盘重建时由新的那个接着播 */
    fun stop() {
        val running = animator
        animator = null
        running?.cancel()
        view.removeCallbacks(cruise)
        view.removeOnLayoutChangeListener(follow)
        view.overlay.remove(light)
        ledgeView?.overlay?.remove(ledgeLight)
        content.setLayerType(View.LAYER_TYPE_NONE, null)
        light.release()
    }

    /** 键盘收起来了，这一次就算播完 */
    fun finish() {
        stop()
        startedAt = 0L
    }

    private inner class Light : Drawable() {
        private val dp = view.resources.displayMetrics.density
        private val colors = palette()
        private val shader = SweepGradient(0f, 0f, colors, null)
        private val spin = Matrix()
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2 * dp
            alpha = 230
        }
        private val glow = Paint().apply { shader = this@Light.shader }
        private val strip = Rect()
        private var reach = 0
        private var edge = Path()

        /** 沿边走到每一小段时，在 [shader] 里对应的角度；从左下角起，顺时针 */
        private var headings = FloatArray(0)
        private var mask: Bitmap? = null

        private fun palette(): IntArray {
            val accent = AppAccent.current.tones(view.context, dark).fill
            return when (ThemeManager.prefs.borderBeamColor.getValue()) {
                Tint.Accent -> colors(accent, dark)
                // 白页面、黑页面没有颜色可取，光也不能是灰的
                Tint.Host -> colors(ThemeManager.hostLook.plate?.color?.takeIf(::colorful) ?: accent, dark)
                Tint.Custom -> colors(ThemeManager.prefs.borderBeamCustom.getValue(), dark)
                Tint.Rainbow -> rainbow(dark)
            }
        }

        var time = 0f
            set(value) {
                field = value
                invalidateSelf()
                if (joined != null) ledgeLight.invalidateSelf()
            }

        override fun onBoundsChange(bounds: Rect) = reshape()

        fun reshape() {
            val w = bounds.width()
            val h = bounds.height()
            mask = null
            joined = null
            if (w <= 0 || h <= 0) return
            val inset = line.strokeWidth / 2
            edge = Path().apply {
                val t = (topRadius - inset).coerceAtLeast(0f)
                val b = (bottomRadius - inset).coerceAtLeast(0f)
                addRoundRect(
                    inset, inset, w - inset, h - inset,
                    floatArrayOf(t, t, t, t, b, b, b, b), Path.Direction.CW
                )
            }
            headings = headings(PathMeasure(edge, false), w / 2f, h / 2f)
            // 光离边最远能到哪：晕开的那一圈，加上圆角往里弯进去的一截
            reach = (24 * dp + 0.3f * maxOf(topRadius, bottomRadius)).toInt().coerceAtMost(h / 2)
        }

        private fun headings(measure: PathMeasure, cx: Float, cy: Float): FloatArray {
            val at = FloatArray(2)
            val raw = FloatArray(STEPS) {
                measure.getPosTan(measure.length * it / STEPS, at, null)
                Math.toDegrees(atan2((at[1] - cy) / cy, (at[0] - cx) / cx).toDouble()).toFloat()
            }
            return unwrap(raw, START_DEGREES)
        }

        fun release() {
            mask = null
            joined = null
        }

        private var joined: Joined? = null
        private var joinedAt = 0L

        /**
         * 键盘和凸块连成的一圈。这个形状有个往里拐的角，照角度上色的 [shader] 在那里会乱，
         * 改成照沿边走的路程上色；键盘自己的那几条边，颜色和没有凸块时一样
         */
        private inner class Joined(val shape: Ledge, val rough: Boolean) {
            private val inset = line.strokeWidth / 2
            private val points = if (rough) ROUGH_POINTS else POINTS
            private val cellDp = if (rough) ROUGH_CELL_DP else CELL_DP

            /** 合并没成功时为 false，照没有凸块画 */
            var usable = true
                private set
            private val outline = longest(Path(edge).apply {
                fun join(p: Path) {
                    if (!op(p, Path.Op.UNION)) usable = false
                }
                val s = shape
                val r = (s.corner - inset).coerceAtLeast(0f)
                val deep = (maxOf(topRadius, s.top + 2 * r + inset) + 2 * dp).coerceAtMost(bounds.height() - inset)
                join(Path().apply {
                    addRoundRect(
                        s.left + inset, s.top + inset, s.right - inset, deep, floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), Path.Direction.CW
                    )
                })
                if (s.flare > 0f) {
                    join(wing(s.right - inset, s.base + inset, s.flare + inset))
                    if (!s.flush) join(wing(s.left + inset, s.base + inset, -s.flare - inset))
                }
            })

            /** 合并时偶尔会多出碎渣，只要最长的那一圈 */
            private fun longest(all: Path): Path {
                val measure = PathMeasure(all, true)
                var best = Path()
                var length = 0f
                do {
                    if (measure.length > length) {
                        length = measure.length
                        best = Path().also {
                            measure.getSegment(0f, length, it, true)
                            it.close()
                        }
                    }
                } while (measure.nextContour())
                if (length <= 0f) usable = false
                return best
            }

            /** 凸块和键盘交界处的小凹弧；往里、往下多盖一点，合起来才没有缝 */
            private fun wing(x: Float, y: Float, w: Float) = Path().apply {
                val into = if (w > 0) -2 * dp else 2 * dp
                moveTo(x, y - abs(w))
                quadTo(x, y, x + w, y)
                lineTo(x + w, y + 4 * dp)
                lineTo(x + into, y + 4 * dp)
                lineTo(x + into, y - abs(w))
                close()
            }

            private val originY = minOf(0f, floor(shape.top))
            private val xs = FloatArray(points)
            private val ys = FloatArray(points)
            private val headings = trace()

            /** 晕开的光，四分之一大小 */
            private val haze = Bitmap.createBitmap(
                ceil(bounds.width() / SHRINK.toFloat()).toInt(), ceil((bounds.height() - originY) / SHRINK).toInt(), Bitmap.Config.ALPHA_8
            ).also {
                Canvas(it).apply {
                    scale(1f / SHRINK, 1f / SHRINK)
                    translate(0f, -originY)
                    clipPath(outline)
                    drawPath(outline, hazePaint())
                }
            }
            private val hazeAt = android.graphics.RectF(0f, originY, haze.width * SHRINK.toFloat(), originY + haze.height * SHRINK)

            // 每一小格离哪一段边最近，就用那一段的颜色
            private val cell = cellDp * dp
            private val cols = ceil(bounds.width() / cell).toInt() + 1
            private val rows = ceil((bounds.height() - originY) / cell).toInt() + 1
            private val turns = nearest()
            private val lit = turns.indices.filter { !turns[it].isNaN() }.toIntArray()
            private val pixels = IntArray(cols * rows)
            // 屏幕可能还在画上一帧，轮流用两张
            private val fields = Array(2) { Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888) }
            private var turn = 0
            private var shownAt = Float.NaN
            private val place = Matrix().apply {
                setScale(cell, cell)
                postTranslate(0f, originY)
            }
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            private val stroke = Paint(paint).apply {
                style = Paint.Style.STROKE
                strokeWidth = line.strokeWidth
            }

            /** 沿着这一圈均匀取点，顺时针；返回每一点对应的角度 */
            private fun trace(): FloatArray {
                val measure = PathMeasure(outline, true)
                val at = FloatArray(2)
                for (k in 0 until points) {
                    measure.getPosTan(measure.length * k / points, at, null)
                    xs[k] = at[0]
                    ys[k] = at[1]
                }
                if (!clockwise(xs, ys)) {
                    xs.reverse()
                    ys.reverse()
                }
                val cx = bounds.width() / 2f
                val cy = bounds.height() / 2f
                val raw = FloatArray(points) {
                    if (outside(xs[it], ys[it], cx, cy) > 1f) Float.NaN
                    else Math.toDegrees(atan2((ys[it] - cy) / cy, (xs[it] - cx) / cx).toDouble()).toFloat()
                }
                val first = startOf(raw, START_DEGREES) ?: run {
                    usable = false
                    return FloatArray(points + 1)
                }
                rotate(xs, first)
                rotate(ys, first)
                return bridge(raw, first)
            }

            /** 离键盘自己的边有多远，外面是正的 */
            private fun outside(x: Float, y: Float, cx: Float, cy: Float): Float {
                val r = ((if (y < cy) topRadius else bottomRadius) - inset).coerceAtLeast(0f)
                val qx = abs(x - cx) - (cx - inset) + r
                val qy = abs(y - cy) - (cy - inset) + r
                return minOf(maxOf(qx, qy), 0f) + hypot(maxOf(qx, 0f), maxOf(qy, 0f)) - r
            }

            private fun nearest(): FloatArray {
                val out = FloatArray(cols * rows) { Float.NaN }
                val best = FloatArray(cols * rows) { Float.MAX_VALUE }
                val far = ceil(HAZE_DP / cellDp).toInt() + 1
                for (k in 0 until points) {
                    val px = xs[k] / cell - 0.5f
                    val py = (ys[k] - originY) / cell - 0.5f
                    val u = headings[k] / 360f
                    for (y in maxOf(0, (py - far).toInt())..minOf(rows - 1, (py + far).toInt())) {
                        val dy = (y - py) * (y - py)
                        for (x in maxOf(0, (px - far).toInt())..minOf(cols - 1, (px + far).toInt())) {
                            val d = dy + (x - px) * (x - px)
                            val i = y * cols + x
                            if (d < best[i]) {
                                best[i] = d
                                out[i] = u
                            }
                        }
                    }
                }
                return out
            }

            fun draw(canvas: Canvas, strength: Float) {
                if (time != shownAt) {
                    shownAt = time
                    val shift = HEAD - heading(headings, angle(time, mode) / 360f) / 360f
                    for (i in lit) {
                        val u = turns[i] + shift
                        pixels[i] = ramp[((u - floor(u)) * RAMP).toInt() % RAMP]
                    }
                    turn = 1 - turn
                    fields[turn].setPixels(pixels, 0, cols, 0, 0, cols, rows)
                    // 换了内容要重新包一层，不然画的还是旧的
                    val field = BitmapShader(fields[turn], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(place) }
                    paint.shader = field
                    stroke.shader = field
                }
                paint.alpha = (HAZE_ALPHA * strength).toInt()
                stroke.alpha = (line.alpha * strength).toInt()
                canvas.drawBitmap(haze, null, hazeAt, paint)
                canvas.drawPath(outline, stroke)
            }
        }

        private val ramp by lazy {
            IntArray(RAMP) {
                val at = it * (colors.size - 1f) / RAMP
                ColorUtils.blendARGB(colors[at.toInt()], colors[at.toInt() + 1], at - at.toInt())
            }
        }

        private fun hazePaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 8 * dp
            maskFilter = BlurMaskFilter(9 * dp, BlurMaskFilter.Blur.NORMAL)
        }

        /** @return 现在没有凸块时为 false */
        fun drawJoined(canvas: Canvas): Boolean {
            val shape = ledge()
            if (shape == null) {
                joined = null
                return false
            }
            if (bounds.isEmpty) return true
            val strength = strength(time, mode) * brightness
            if (strength <= 0f) return true
            val now = SystemClock.uptimeMillis()
            var j = joined
            if (j == null || j.shape != shape) {
                // 正在升降、变宽：每一帧都要重算，先算粗一点，停下来再算细
                j = Joined(shape, rough = j != null)
                joinedAt = now
            } else if (j.rough && now - joinedAt > SETTLED_MS) j = Joined(shape, rough = false)
            joined = j
            if (!j.usable) return false
            j.draw(canvas, strength)
            return true
        }

        /**
         * 细线和晕开的光只算一次，存成一张透明度图；每帧只是给它换个颜色。
         * 算一张要几十毫秒，正好卡在键盘弹出来的时候：同样大小的留着下次用；第一次在后台算，光本来就是慢慢亮起来的
         * @return 还在算，为 null
         */
        private fun mask(): Bitmap? {
            mask?.let { return it }
            val shape = Shape(bounds.width(), bounds.height(), topRadius, bottomRadius, dark)
            kept?.let { (s, image) -> if (s == shape) return image.also { mask = it } }
            if (time > FADE_IN_MS) return buildMask(edge, bounds).also {
                mask = it
                kept = shape to it
            }
            if (waiting != shape) {
                waiting = shape
                val outline = Path(edge)
                val size = Rect(bounds)
                painter.execute {
                    val image = runCatching { buildMask(outline, size) }.getOrNull()
                    view.post {
                        if (waiting == shape) waiting = null
                        if (image != null) kept = shape to image
                        invalidateSelf()
                    }
                }
            }
            return null
        }

        private var waiting: Shape? = null

        private fun buildMask(edge: Path, bounds: Rect) = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ALPHA_8).also {
            // 晕开的部分本来就是糊的，用四分之一大小算，快得多
            val haze = Bitmap.createBitmap(
                (bounds.width() / SHRINK).coerceAtLeast(1), (bounds.height() / SHRINK).coerceAtLeast(1), Bitmap.Config.ALPHA_8
            )
            Canvas(haze).apply {
                scale(1f / SHRINK, 1f / SHRINK)
                drawPath(edge, hazePaint())
            }
            Canvas(it).apply {
                drawBitmap(haze, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = HAZE_ALPHA })
                drawPath(edge, line)
            }
            haze.recycle()
        }

        private val HAZE_ALPHA = if (dark) 153 else 128

        override fun draw(canvas: Canvas) {
            if (drawJoined(canvas)) return
            val strength = strength(time, mode) * brightness
            if (strength <= 0f || bounds.isEmpty || headings.isEmpty()) return
            // 先转再拉成键盘的长宽比：走长边和短边一样从容
            spin.setRotate(heading(headings, angle(time, mode) / 360f) - HEAD * 360f)
            spin.postScale(bounds.width() / 2f, bounds.height() / 2f)
            spin.postTranslate(bounds.exactCenterX(), bounds.exactCenterY())
            shader.setLocalMatrix(spin)
            glow.alpha = (255 * strength).toInt()
            val image = mask() ?: return
            val w = bounds.width()
            val h = bounds.height()
            // 中间一大片没有光，只画四条边
            fun side(l: Int, t: Int, r: Int, b: Int) {
                strip.set(l, t, r, b)
                canvas.drawBitmap(image, strip, strip, glow)
            }
            side(0, 0, w, reach)
            side(0, h - reach, w, h)
            side(0, reach, reach, h - reach)
            side(w - reach, reach, w, h - reach)
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** @param frameMs 开头几秒之后隔多久画一次，比 3 次、6 次刷新（60Hz）略短，刚好落在那一次上 @param lapMs 那时走一圈要多久 @param rest 那时有多亮 */
    enum class Mode(override val stringRes: Int, val frameMs: Long, val lapMs: Float, val rest: Float) : ManagedPreferenceEnum {
        Once(R.string.ifb_beam_once, 0L, 2400f, 0f),
        Always(R.string.ifb_beam_always, 45L, 7000f, 0.8f),
        Faint(R.string.ifb_beam_faint, 95L, 12000f, 0.24f), // 又淡又慢，每秒 10 次就看不出一格一格
        Dim(R.string.ifb_beam_dim, 95L, 12000f, 0.24f) // 从头到尾都淡，没有开头那几秒
    }

    enum class Tint(override val stringRes: Int) : ManagedPreferenceEnum {
        Accent(R.string.ifb_beam_accent),
        Host(R.string.ifb_beam_host),
        Rainbow(R.string.ifb_beam_rainbow),
        Custom(R.string.ifb_beam_custom)
    }

    companion object {
        val enabled get() = ThemeManager.prefs.borderBeam.getValue()

        const val DURATION_MS = 3200L
        private const val FADE_IN_MS = 350f
        private const val FADE_OUT_MS = 900f
        private const val LAP_MS = 2400f
        private const val SHRINK = 4
        private const val MIN_FRAME_MS = 10L
        private const val IDLE_MS = 500L

        private var startedAt = 0L

        private var touchedAt = 0L

        /** 手碰到键盘了 */
        fun touched() {
            touchedAt = SystemClock.uptimeMillis()
        }

        private const val CALM_AFTER_MS = 30_000L
        private const val CALM_EASE_MS = 3000f

        /** 键盘开着却 [idle] 毫秒没碰过，多半只是在看：慢慢转缓，画得也少一半。0 是照常，1 是最缓 */
        fun calm(idle: Long): Float = smooth((idle - CALM_AFTER_MS) / CALM_EASE_MS)

        private data class Shape(val width: Int, val height: Int, val top: Float, val bottom: Float, val dark: Boolean)

        /** 上一次算好的底图。键盘大小几乎不变，每次弹出都能接着用 */
        private var kept: Pair<Shape, Bitmap>? = null
        private val painter by lazy { Executors.newSingleThreadExecutor() }

        /** 系统内存紧张时扔掉，下次再算 */
        fun trim() {
            kept = null
        }

        private fun smooth(x: Float) = x.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

        /** 起步是渐变，开头几秒过去再慢慢落到 [Mode.rest]；只播一次的落到 0 */
        fun strength(ms: Float, mode: Mode = Mode.Once): Float {
            val fadeIn = smooth(ms / FADE_IN_MS)
            if (mode == Mode.Dim) return fadeIn * mode.rest
            return fadeIn * (mode.rest + (1 - mode.rest) * smooth((DURATION_MS - ms) / FADE_OUT_MS))
        }

        /** 从左下角出发，顺时针。暗下来的同时慢慢减速，不会突然一顿 */
        fun angle(ms: Float, mode: Mode = Mode.Once): Float {
            if (mode == Mode.Dim) return ms / mode.lapMs * 360f
            val brake = DURATION_MS - FADE_OUT_MS
            val slow = (ms - brake).coerceIn(0f, FADE_OUT_MS)
            val laps = minOf(ms, DURATION_MS.toFloat()) / LAP_MS +
                (1 / mode.lapMs - 1 / LAP_MS) * slow * slow / (2 * FADE_OUT_MS) +
                (ms - DURATION_MS).coerceAtLeast(0f) / mode.lapMs
            return laps * 360f
        }

        /** 键盘离屏幕底边 [gap] 时，半径 [radius] 的屏幕圆角还剩多少切到它；导航栏把键盘垫高后就用不着圆角了 */
        fun cornerAbove(radius: Int, gap: Int): Int = (radius - gap.coerceAtLeast(0)).coerceAtLeast(0)

        fun colorful(@ColorInt color: Int): Boolean {
            val rgb = intArrayOf(color ushr 16 and 0xff, color ushr 8 and 0xff, color and 0xff)
            return rgb.max() - rgb.min() >= 24
        }

        /**
         * 把一圈角度接成连续递增的，第一个是离 [start] 最近的那段
         * @param raw 顺时针一圈，每段 -180～180
         */
        fun unwrap(raw: FloatArray, start: Float): FloatArray {
            val first = raw.indices.minBy { abs((raw[it] - start + 540) % 360 - 180) }
            val out = FloatArray(raw.size + 1)
            out[0] = raw[first]
            for (i in 1..raw.size) out[i] = out[i - 1] + ((raw[(first + i) % raw.size] - out[i - 1]) % 360 + 360) % 360
            return out
        }

        /** 屏幕坐标（y 朝下）里，这一圈点是不是顺时针 */
        fun clockwise(xs: FloatArray, ys: FloatArray): Boolean {
            var area = 0.0
            for (i in xs.indices) {
                val n = (i + 1) % xs.size
                area += xs[i].toDouble() * ys[n] - xs[n].toDouble() * ys[i]
            }
            return area > 0
        }

        private fun rotate(a: FloatArray, by: Int) {
            val old = a.copyOf()
            for (i in a.indices) a[i] = old[(i + by) % old.size]
        }

        /** 离 [start] 最近的那一点；NaN 是不在键盘自己边上的点 */
        fun startOf(raw: FloatArray, start: Float): Int? =
            raw.indices.filter { !raw[it].isNaN() }.minByOrNull { abs((raw[it] - start + 540) % 360 - 180) }

        /** 和 [unwrap] 一样接成连续递增的；中间 NaN 的那一段（凸块）照路程均匀补上 */
        fun bridge(raw: FloatArray, first: Int): FloatArray {
            val out = FloatArray(raw.size + 1)
            out[0] = raw[first]
            var last = 0
            for (i in 1..raw.size) {
                val v = raw[(first + i) % raw.size]
                if (v.isNaN()) continue
                val step = ((v - out[last]) % 360 + 360) % 360
                // 差一丁点往回的是误差，不是又转了一圈
                out[i] = out[last] + if (step > 350f) 0f else step
                for (k in last + 1 until i) out[k] = out[last] + (out[i] - out[last]) * (k - last) / (i - last)
                last = i
            }
            return out
        }

        /** 走了 [laps] 圈时光头的角度。按边长匀速走，拐角和长边一样快 */
        fun heading(headings: FloatArray, laps: Float): Float {
            val at = (laps - floor(laps)) * (headings.size - 1)
            val i = at.toInt().coerceAtMost(headings.size - 2)
            return headings[i] + (headings[i + 1] - headings[i]) * (at - i)
        }

        /** 光带在 [t]（0～1 圈）处有多亮：头在 [head]，前面很快暗下去，后面拖一条越来越淡的尾巴 */
        fun band(t: Float, head: Float, tail: Float): Float {
            var behind = head - t
            if (behind < -0.5f) behind += 1f
            if (behind > 0.5f) behind -= 1f
            return when {
                behind < -FRONT || behind > tail -> 0f
                behind < 0 -> smooth(1 + behind / FRONT)
                else -> (1 - behind / tail).let { it * it }
            }
        }

        /** 一整圈都有颜色，亮处还是只有一段 */
        private fun rainbow(dark: Boolean) = IntArray(COLORS + 1) {
            val t = it / COLORS.toFloat()
            val light = band(t, HEAD, TAIL)
            val color = ColorUtils.HSLToColor(floatArrayOf((210f + t * 360f) % 360f, 0.85f, glare(light, dark)))
            ColorUtils.setAlphaComponent(color, (60 + 195 * light).toInt())
        }

        /** 光头最亮的一点偏白，像真的光 */
        private fun glare(light: Float, dark: Boolean) =
            if (dark) 0.66f + 0.2f * light * light * light else 0.55f + 0.08f * light * light * light

        /** 主光带从主色渐变到相邻的颜色，对面再跟一段弱的。主色是灰的就还是灰的 */
        private fun colors(@ColorInt accent: Int, dark: Boolean): IntArray {
            val hsl = FloatArray(3).also { ColorUtils.colorToHSL(accent, it) }
            val saturation = if (hsl[1] < 0.12f) hsl[1] else hsl[1].coerceIn(0.6f, 0.9f)
            return IntArray(COLORS + 1) {
                val t = it / COLORS.toFloat()
                val main = band(t, HEAD, TAIL)
                val echo = band(t, HEAD + 0.5f, TAIL * 0.6f) * 0.35f
                // 头上是主色，越往尾巴越往旁边的颜色走
                val turn = if (main >= echo) (HEAD - t).coerceAtLeast(0f) / TAIL * -55f else 45f
                val light = maxOf(main, echo)
                val color = ColorUtils.HSLToColor(floatArrayOf((hsl[0] + turn + 360) % 360, saturation, glare(light, dark)))
                ColorUtils.setAlphaComponent(color, (255 * light).toInt())
            }
        }

        private const val COLORS = 60

        /** 光头在颜色圈里的位置、尾巴和前沿各占多少圈 */
        const val HEAD = 0.42f
        private const val TAIL = 0.38f
        private const val FRONT = 0.05f
        private const val STEPS = 180

        /** 有凸块时沿边取多少点、颜色分多少级、每格多大、光最远晕到哪 */
        private const val POINTS = 720
        private const val RAMP = 512
        private const val CELL_DP = 3f
        private const val ROUGH_POINTS = 360
        private const val ROUGH_CELL_DP = 6f
        private const val SETTLED_MS = 60L
        private const val HAZE_DP = 24f
        private const val START_DEGREES = 135f
    }
}
