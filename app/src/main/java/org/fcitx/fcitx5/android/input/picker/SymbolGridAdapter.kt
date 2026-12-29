/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.picker

import android.annotation.SuppressLint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.RecentlyUsed
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView.OnGestureListener
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.CommitAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.FcitxKeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener.Source
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance.Border
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance.Variant
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyView
import org.fcitx.fcitx5.android.input.popup.PopupAction
import org.fcitx.fcitx5.android.input.popup.PopupActionListener
import splitties.dimensions.dp

/**
 * 符号面板右侧网格适配器：一次只展示当前选中的单个分类。
 * 复用 TextKeyView 以沿用按键边框、圆角、按下水波纹与长按预览气泡。
 */
class SymbolGridAdapter(
    private val theme: Theme,
    private val keyActionListener: KeyActionListener,
    private val popupActionListener: PopupActionListener,
    recentlyUsedFileName: String,
    private val bordered: Boolean,
    private val policy: PickerPolicy
) : RecyclerView.Adapter<SymbolGridAdapter.ViewHolder>() {

    class ViewHolder(val keyView: TextKeyView) : RecyclerView.ViewHolder(keyView)

    private val popupOnKeyPress by AppPrefs.getInstance().keyboard.popupOnKeyPress

    // 沿用原有 key 名（Symbol），扩大上限以免裁剪老用户既有记录
    private val recentlyUsed = RecentlyUsed.of(recentlyUsedFileName, RECENT_LIMIT)

    private var items: List<String> = emptyList()

    var selectedCategory: Int = SymbolData.DEFAULT_CATEGORY_INDEX
        private set

    private var rowHeightPx: Int = 0

    private val keyAppearance = Appearance.Text(
        displayText = "",
        textSize = DEFAULT_TEXT_SIZE_DP,
        variant = Variant.Normal,
        border = if (bordered) Border.On else Border.Off
    )

    fun hasRecent(): Boolean = recentlyUsed.items.isNotEmpty()

    fun isEmpty(): Boolean = items.isEmpty()

    /** 数字键盘上就有，不占「最近」的位置 */
    fun insertRecent(text: String) {
        if (text.singleOrNull()?.let { it in '0'..'9' || it in '０'..'９' } != true) recentlyUsed.insert(text)
    }

    fun spanForPosition(position: Int, columns: Int): Int {
        val text = items.getOrNull(position) ?: return 1
        return SymbolData.spanFor(text, columns)
    }

    /** 根据右侧网格可视高度更新每行高度，保证横屏很矮时不压扁、大屏不拉得过高 */
    fun updateRowHeight(containerHeight: Int, recyclerView: RecyclerView) {
        if (containerHeight <= 0) return
        val ctx = recyclerView.context
        val computed = (containerHeight / VISIBLE_ROWS).toInt()
            .coerceIn(ctx.dp(MIN_ROW_HEIGHT_DP), ctx.dp(MAX_ROW_HEIGHT_DP))
        if (computed == rowHeightPx) return
        rowHeightPx = computed
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i)
            val lp = child.layoutParams
            if (lp != null && lp.height != computed) {
                lp.height = computed
                child.layoutParams = lp
            }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun selectCategory(index: Int) {
        selectedCategory = index.coerceIn(0, SymbolData.Categories.size)
        items = if (selectedCategory == 0) {
            recentlyUsed.items
        } else {
            SymbolData.Categories[selectedCategory - 1].symbols.filter(policy::filter)
        }
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val ctx = parent.context
        val height = if (rowHeightPx > 0) {
            rowHeightPx
        } else {
            val avail = parent.height - parent.paddingTop - parent.paddingBottom
            if (avail > 0) {
                (avail / VISIBLE_ROWS).toInt()
                    .coerceIn(ctx.dp(MIN_ROW_HEIGHT_DP), ctx.dp(MAX_ROW_HEIGHT_DP))
            } else {
                ctx.dp(FALLBACK_ROW_HEIGHT_DP)
            }
        }
        val keyView = TextKeyView(ctx, theme, keyAppearance).apply {
            // PopupComponent 以 view.id 为键跟踪预览气泡，列表复用视图必须各自持有唯一 id
            id = View.generateViewId()
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
            mainText.apply {
                scaleMode = AutoScaleTextView.Mode.Fit
                gravity = Gravity.CENTER
                updateLayoutParams<ConstraintLayout.LayoutParams> {
                    width = ConstraintLayout.LayoutParams.MATCH_CONSTRAINT
                    this.height = ConstraintLayout.LayoutParams.MATCH_CONSTRAINT
                }
                setPadding(hMargin + ctx.dp(5), vMargin + ctx.dp(2), hMargin + ctx.dp(5), vMargin + ctx.dp(2))
            }
        }
        return ViewHolder(keyView)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val transformed = policy.transform(item)
        val keyView = holder.keyView
        if (rowHeightPx > 0 && keyView.layoutParams.height != rowHeightPx) {
            keyView.layoutParams = keyView.layoutParams.apply { height = rowHeightPx }
        }
        val textSizeDp = if (transformed.length >= 3) COMPACT_TEXT_SIZE_DP else DEFAULT_TEXT_SIZE_DP
        keyView.apply {
            isEnabled = true
            mainText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, textSizeDp)
            mainText.text = transformed
            contentDescription = transformed
            setOnClickListener {
                keyActionListener.onKeyAction(CommitAction(transformed), Source.Keyboard)
            }
            // 没有相关符号可选的就不认长按：不白震一下，按住也还能滑动列表
            val popup = policy.popup(item)
            if (popup == null) setOnLongClickListener(null)
            else setOnLongClickListener { view ->
                if (view is KeyView) onItemLongClick(view, popup)
                false
            }
            swipeEnabled = true
            onGestureListener = OnGestureListener { view, event ->
                view as KeyView
                when (event.type) {
                    CustomGestureView.GestureType.Down -> {
                        onPopupShow(view, transformed)
                        // 不拦截按下事件，保证网格可以正常上下滚动
                        false
                    }
                    CustomGestureView.GestureType.Move -> {
                        onPopupChangeFocus(view.id, event.x, event.y)
                    }
                    CustomGestureView.GestureType.Up -> {
                        // 列表开始滚动触发 ACTION_CANCEL 时不误上屏，只收起预览气泡
                        val triggered = if (!view.lastGestureCancelled) onPopupTrigger(view.id) else false
                        popupActionListener.onPopupAction(PopupAction.DismissAction(view.id))
                        triggered
                    }
                }
            }
        }
    }

    private fun onItemLongClick(view: KeyView, popup: KeyDef.Popup.Keyboard) {
        if (!popupOnKeyPress) {
            view.updateBounds()
        }
        popupActionListener.onPopupAction(PopupAction.ShowKeyboardAction(view.id, popup, view.bounds))
    }

    private fun onPopupShow(view: KeyView, text: String) {
        if (!popupOnKeyPress) return
        view.updateBounds()
        popupActionListener.onPopupAction(PopupAction.PreviewAction(view.id, text, view.bounds))
    }

    private fun onPopupChangeFocus(viewId: Int, x: Float, y: Float): Boolean {
        val action = PopupAction.ChangeFocusAction(viewId, x, y)
        popupActionListener.onPopupAction(action)
        return action.outResult
    }

    private fun onPopupTrigger(viewId: Int): Boolean {
        val trigger = PopupAction.TriggerAction(viewId)
        popupActionListener.onPopupAction(trigger)
        val text = when (val action = trigger.outAction) {
            is FcitxKeyAction -> action.act
            is CommitAction -> action.text // 「……」和颜文字这种好几个字的
            else -> return false
        }
        keyActionListener.onKeyAction(CommitAction(text), Source.Keyboard)
        return true
    }

    companion object {
        private const val RECENT_LIMIT = 48
        private const val VISIBLE_ROWS = 4f
        private const val MIN_ROW_HEIGHT_DP = 40
        private const val MAX_ROW_HEIGHT_DP = 60
        private const val FALLBACK_ROW_HEIGHT_DP = 46
        private const val DEFAULT_TEXT_SIZE_DP = 19f
        private const val COMPACT_TEXT_SIZE_DP = 13.5f
    }
}
