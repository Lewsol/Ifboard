/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.TypedValue
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.annotation.UiThreadTest
import androidx.test.platform.app.InstrumentationRegistry
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.candidates.expanded.PagingCandidateViewAdapter
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateViewAdapter
import org.fcitx.fcitx5.android.input.handwriting.InkBar
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.wrapToUniqueComponent
import org.mechdancer.dependency.plusAssign
import splitties.views.dsl.core.withTheme
import kotlin.math.ceil
import kotlin.math.roundToInt

class CandidateFontSizeTest {
    @Test
    @UiThreadTest
    fun softKeyboardCandidatesUseConfiguredFontSize() = checkCandidates(1f)

    @Test
    @UiThreadTest
    fun largeSystemFontFitsFixedCandidateRows() = checkCandidates(2f)

    private fun checkCandidates(fontScale: Float) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
            .createConfigurationContext(Configuration().apply { this.fontScale = fontScale })
            .withTheme(R.style.Theme_InputViewTheme)
        assertEquals(fontScale, context.resources.configuration.fontScale, 0.01f)

        val parent = FrameLayout(context)
        val theme = ThemeManager.activeTheme
        val ink = InkBar(context, theme) {}
        val bar = KawaiiBarComponent()
        val scope = DynamicScope()
        scope += context.wrapToUniqueComponent()
        scope += theme.wrapToUniqueComponent()
        scope += PopupComponent()
        scope += CommonKeyActionListener()
        scope += HorizontalCandidateComponent()
        scope += bar

        val prefs = AppPrefs.getInstance()
        val size = prefs.keyboard.candidateFontSize
        val original = size.getValue()
        val floating = prefs.candidates.fontSize.getValue()

        assertEquals(20, size.defaultValue)
        try {
            for (sp in listOf(12, 28, size.defaultValue)) {
                size.setValue(sp)
                val expected = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), context.resources.displayMetrics
                )

                fun ViewGroup.checkCandidate(word: String): TextView {
                    val text = descendants.filterIsInstance<TextView>().single { it.text.toString() == word }
                    assertEquals(expected, text.textSize, 0.01f)
                    text.checkRow(40)
                    text.checkRow(44)
                    return text
                }

                val horizontal = HorizontalCandidateViewAdapter(theme).onCreateViewHolder(parent, 0)
                val expanded = PagingCandidateViewAdapter(theme).onCreateViewHolder(parent, 0)
                for (holder in listOf(horizontal, expanded)) {
                    holder.update(0, CandidateWord("", "你好世界", ""))
                    holder.ui.root.checkCandidate("你好世界").checkRow(40, maxWidthDp = 36)
                    holder.update(0, CandidateWord("", "ying", ""))
                    holder.ui.root.checkCandidate("ying")
                }

                // 连续刷新同一个手写候选条，覆盖已有候选格复用的情况
                ink.show(listOf("你", "你好"))
                ink.checkCandidate("你")
                ink.checkCandidate("你好")

                bar.showGlideCandidates(listOf("你好"))
                bar.view.checkCandidate("你好")
                bar.showGlideAlternates("good", listOf("food")) {}
                bar.view.checkCandidate("good")
                bar.view.checkCandidate("food")
                bar.showCompletions(listOf("wang0326")) {}
                bar.view.checkCandidate("wang0326")

                assertEquals(floating, prefs.candidates.fontSize.getValue())
            }
        } finally {
            size.setValue(original)
            scope.clear()
        }
    }

    private fun TextView.checkRow(heightDp: Int, maxWidthDp: Int? = null) {
        val density = resources.displayMetrics.density
        val rowHeight = (heightDp * density).roundToInt()
        val limit = maxWidthDp?.let { (it * density).roundToInt() }
        val widthSpec = limit?.let { MeasureSpec.makeMeasureSpec(it, MeasureSpec.AT_MOST) }
            ?: MeasureSpec.UNSPECIFIED
        measure(widthSpec, MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY))
        layout(0, 0, measuredWidth, measuredHeight)
        assertEquals(rowHeight, height)

        val metrics = paint.fontMetrics
        val scale = minOf(1f, rowHeight / (metrics.bottom - metrics.top))
        val word = text.toString()
        val naturalWidth = if (word.codePointCount(0, word.length) == 1) {
            val bounds = Rect()
            paint.getTextBounds(word, 0, word.length, bounds)
            bounds.width()
        } else {
            ceil(paint.measureText(word)).toInt()
        }

        val expectedWidth = ceil(naturalWidth * scale).toInt() + paddingLeft + paddingRight
        assertEquals(limit ?: maxOf(minimumWidth, expectedWidth), width)

        // 画布四周留白，检查父容器原本会裁掉的笔画
        val bitmap = Bitmap.createBitmap(width + 2 * height, height * 3, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap).apply { translate(rowHeight.toFloat(), rowHeight.toFloat()) })
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        assertTrue(pixels.any { it != 0 })
        val overflow = pixels.indices.firstOrNull { i ->
            pixels[i] != 0 && (i / bitmap.width !in height until 2 * height ||
                i % bitmap.width !in height until height + width)
        }
        assertEquals("$text / ${width}×$height", null, overflow)
    }
}
