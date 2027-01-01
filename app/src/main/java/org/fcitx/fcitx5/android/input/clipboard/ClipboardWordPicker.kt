/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexboxLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.keyboard.pressRipple
import splitties.dimensions.dp
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import kotlin.math.abs

/** 附着在输入法窗口上，关闭时保留原来的剪贴板滚动位置和搜索内容。 */
internal class ClipboardWordPicker(
    private val service: FcitxInputMethodService,
    private val theme: Theme,
    private val source: String,
    private val onPaste: (String) -> Unit
) : Dialog(service, android.R.style.Theme_Material_Dialog_NoActionBar) {

    private var splitJob: Job? = null
    private lateinit var selection: ClipboardWordSelection
    private val accent = theme.genericActiveBackgroundColor
    private val surface = ColorUtils.setAlphaComponent(theme.barColor, 255)
    private val tile = ColorUtils.blendARGB(surface, theme.keyTextColor, 0.08f)

    private fun colors(normal: Int, active: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(active, normal)
    )

    private fun button(label: Int, fill: Int = surface, action: () -> Unit) = TextView(context).apply {
        setText(label)
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(10), 0, dp(10), 0)
        setTextColor(colors(theme.keyTextColor, theme.genericActiveForegroundColor))
        background = GradientDrawable().apply {
            cornerRadius = context.dp(12f)
            color = colors(fill, accent)
        }
        foreground = pressRipple(theme.keyPressHighlightColor, dp(12f))
        isFocusable = true
        setOnClickListener { action() }
    }

    private val words = button(R.string.ifb_pick_words, tile) { switchMode(false) }
    private val chars = button(R.string.ifb_pick_chars, tile) { switchMode(true) }
    private val tokenHeight = context.dp(38)
    private val tokenMargin = context.dp(3)
    private val list = object : RecyclerView(context) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            // 短句按内容收紧，长文只展示完整的几行，剩下的上下滚动。
            val row = tokenHeight + 2 * tokenMargin
            val room = resources.displayMetrics.heightPixels * 3 / 4 - dp(164)
            val rows = (room / row).coerceIn(1, 5)
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(rows * row, MeasureSpec.AT_MOST))
        }
    }.apply {
        layoutManager = FlexboxLayoutManager(context).apply { alignItems = AlignItems.FLEX_START }
        itemAnimator = null
        minimumHeight = tokenHeight + 2 * tokenMargin
        isVerticalScrollBarEnabled = true
        addOnItemTouchListener(SwipeSelection())
    }
    private val preview = TextView(context).apply {
        setHint(R.string.ifb_pick_hint)
        setHintTextColor(theme.altTextOnPanel)
        setTextColor(theme.keyTextColor)
        textSize = 14f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(8), 0, dp(8), 0)
    }
    private val selectAll = button(android.R.string.selectAll) {
        if (selection.hasSelection) selection.clear() else selection.selectAll()
        refresh(0, selection.size)
    }
    private val pasteAll = button(R.string.ifb_paste_all) { paste(source) }
    private val pasteSelection = button(R.string.ifb_paste_selection) {
        paste(selection.selectedText())
    }.apply { isSelected = true }

    init {
        setCanceledOnTouchOutside(true)
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                setText(R.string.ifb_pick_text)
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(theme.keyTextColor)
                setPaddingRelative(dp(8), 0, 0, 0)
            }, LayoutParams(0, wrapContent, 1f))
            addView(words, LayoutParams(wrapContent, dp(36)))
            addView(chars, LayoutParams(wrapContent, dp(36)).apply { marginStart = dp(4) })
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_gb_close)
                setColorFilter(theme.keyTextColor)
                scaleType = ImageView.ScaleType.CENTER
                background = pressRipple(theme.keyPressHighlightColor, dp(22f))
                contentDescription = context.getString(android.R.string.cancel)
                setOnClickListener { cancel() }
            }, LayoutParams(dp(44), dp(44)))
        }
        val actions = LinearLayout(context).apply {
            addView(selectAll, LayoutParams(wrapContent, matchParent))
            addView(View(context), LayoutParams(0, 0, 1f))
            addView(pasteAll, LayoutParams(wrapContent, matchParent))
            addView(pasteSelection, LayoutParams(wrapContent, matchParent))
        }
        val metrics = context.resources.displayMetrics
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isMotionEventSplittingEnabled = false
            setPadding(dp(12), dp(8), dp(12), dp(12))
            addView(header, LayoutParams(matchParent, dp(48)))
            addView(list, LayoutParams(matchParent, wrapContent))
            addView(preview, LayoutParams(matchParent, dp(52)))
            addView(actions, LayoutParams(matchParent, dp(44)))
        }
        setContentView(panel)
        window?.apply {
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(surface)
                cornerRadius = context.dp(22f)
            })
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply { y = context.dp(12) }
            setLayout(minOf(metrics.widthPixels - context.dp(24), context.dp(540)), LayoutParams.WRAP_CONTENT)
        }
        words.isSelected = true
        setReady(false)
    }

    override fun onStart() {
        super.onStart()
        splitJob = service.lifecycleScope.launch {
            selection = withContext(Dispatchers.Default) { ClipboardWordSelection(source) }
            list.adapter = TokenAdapter()
            setReady(true)
        }
    }

    override fun onStop() {
        splitJob?.cancel()
        super.onStop()
    }

    private fun setReady(ready: Boolean) {
        words.isEnabled = ready
        chars.isEnabled = ready
        selectAll.isEnabled = ready
        pasteSelection.isEnabled = false
        pasteSelection.alpha = 0.4f
    }

    private fun paste(text: String) {
        if (!isShowing || text.isEmpty()) return
        dismiss()
        onPaste(text)
    }

    private fun switchMode(byCharacter: Boolean) {
        if (chars.isSelected == byCharacter) return
        chars.isSelected = byCharacter
        words.isSelected = !byCharacter
        val first = (list.layoutManager as FlexboxLayoutManager).findFirstVisibleItemPosition()
        val position = selection.setCharacterMode(byCharacter, first)
        list.adapter = TokenAdapter()
        list.scrollToPosition(position)
    }

    private fun refresh(start: Int, count: Int) {
        list.adapter?.notifyItemRangeChanged(start, count)
        val any = selection.hasSelection
        selectAll.setText(if (any) R.string.clear else android.R.string.selectAll)
        pasteSelection.isEnabled = any
        pasteSelection.alpha = if (any) 1f else 0.4f
        preview.text = selection.selectedText(limit = 256)
    }

    private class Holder(val label: TextView) : RecyclerView.ViewHolder(label)

    private inner class TokenAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = selection.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val label = TextView(context).apply {
                textSize = 16f
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                minimumWidth = dp(38)
                gravity = Gravity.CENTER
                setTextColor(colors(theme.keyTextColor, theme.genericActiveForegroundColor))
                setPadding(dp(10), 0, dp(10), 0)
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(10f)
                    color = colors(tile, accent)
                }
                foreground = pressRipple(theme.keyPressHighlightColor, dp(10f))
                layoutParams = FlexboxLayoutManager.LayoutParams(wrapContent, tokenHeight).apply {
                    setMargins(tokenMargin, tokenMargin, tokenMargin, tokenMargin)
                }
            }
            return Holder(label).also { holder ->
                label.setOnClickListener {
                    val i = holder.bindingAdapterPosition
                    if (i != RecyclerView.NO_POSITION) {
                        selection.toggle(i)
                        refresh(i, 1)
                    }
                }
            }
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.label.text = selection.token(position)
            holder.label.isSelected = selection.isSelected(position)
        }
    }

    /** 横向起滑时沿途选中或取消，纵向起滑交给列表滚动。 */
    private inner class SwipeSelection : RecyclerView.SimpleOnItemTouchListener() {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var last = RecyclerView.NO_POSITION
        private var selecting = false

        private fun position(e: MotionEvent) =
            list.findChildViewUnder(e.x, e.y)?.let(list::getChildAdapterPosition) ?: RecyclerView.NO_POSITION

        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    last = position(e)
                }
                MotionEvent.ACTION_MOVE -> if (last != RecyclerView.NO_POSITION) {
                    val dx = abs(e.x - downX)
                    val dy = abs(e.y - downY)
                    if (dy > slop && dy >= dx) last = RecyclerView.NO_POSITION
                    else if (dx > slop) {
                        selecting = !selection.isSelected(last)
                        update(position(e).takeIf { it >= 0 } ?: last)
                        return true
                    }
                }
            }
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
            if (e.actionMasked == MotionEvent.ACTION_MOVE || e.actionMasked == MotionEvent.ACTION_UP) {
                val index = position(e)
                if (index != RecyclerView.NO_POSITION && index != last) update(index)
            }
        }

        private fun update(index: Int) {
            val start = minOf(last, index)
            val end = maxOf(last, index)
            for (i in start..end) if (selection.isSelected(i) != selecting) selection.toggle(i)
            last = index
            refresh(start, end - start + 1)
        }
    }
}
