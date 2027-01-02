/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.view.MotionEvent
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.input.LocalLayout
import org.fcitx.fcitx5.android.input.keyboard.CandidateSlider
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.input.keyboard.TypoCorrector
import org.fcitx.fcitx5.android.input.keyboard.GlideAlternates
import org.fcitx.fcitx5.android.input.keyboard.GlideTyping
import org.fcitx.fcitx5.android.input.keyboard.GboardSpell
import org.fcitx.fcitx5.android.input.keyboard.KeyboardCatalog
import org.fcitx.fcitx5.android.ifboard.WordLearner
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidatesPagingSource
import org.fcitx.fcitx5.android.input.candidates.expanded.decoration.FlexboxVerticalDecoration
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AlwaysFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AutoFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.NeverFillWidth
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import kotlin.math.max

class HorizontalCandidateComponent :
    UniqueViewComponent<HorizontalCandidateComponent, RecyclerView>(), InputBroadcastReceiver {

    private val context by manager.context()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val inputView by manager.inputView()
    private val bar: KawaiiBarComponent by manager.must()

    private val fillStyle by AppPrefs.getInstance().keyboard.horizontalCandidateStyle
    private val maxSpanCountPref
        get() = AppPrefs.getInstance().keyboard.run {
            if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT ||
                floatingNow
            ) {
                expandedCandidateGridSpanCount
            } else {
                expandedCandidateGridSpanCountLandscape
            }
        }

    // Since expanded candidate window is created once the expand button was clicked,
    // we need to replay the last offset
    private val _expandedCandidateOffset = MutableSharedFlow<Int>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val expandedCandidateOffset = _expandedCandidateOffset.asSharedFlow()

    private fun refreshExpanded(childCount: Int) {
        _expandedCandidateOffset.tryEmit(childCount)
        bar.expandButtonStateMachine.push(
            ExpandedCandidatesUpdated,
            ExpandedCandidatesEmpty to (adapter.total == childCount)
        )
    }

    /** 第一个候选字离候选栏左边多远，和上面的拼音对齐；null 是照常居中 */
    var lead: Int? = null
        set(value) {
            if (field == value) return
            field = value
            if (adapter.itemCount > 0) adapter.notifyItemChanged(0)
        }

    val adapter: HorizontalCandidateViewAdapter by lazy {
        object : HorizontalCandidateViewAdapter(theme) {
            override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                holder.ui.setLead(if (position == 0) lead else null)
                holder.itemView.setOnClickListener {
                    val engineIndex = engineIdx.getOrElse(holder.idx) { holder.idx }
                    selectCandidate(engineIndex, holder.candidate.text)
                }
                holder.itemView.setOnLongClickListener {
                    val engineIndex = engineIdx.getOrElse(holder.idx) { holder.idx }
                    showActions(holder, engineIndex)
                    true
                }
            }

            override fun onViewRecycled(holder: CandidateViewHolder) {
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                super.onViewRecycled(holder)
            }
        }
    }

    fun showActions(holder: CandidateViewHolder, index: Int) {
        val word = holder.candidate
        val position = if (index >= 0) index else adapter.candidates.indexOfFirst { it.text == word.text }
        inputView.showCandidateActionMenu(index, word, holder.ui.root, position) {
            // 只有额外备选发生变化时，Rime 可能不会发新事件。
            lastEngineData?.let(::onCandidateUpdate)
        }
    }

    /** 首行和展开面板按同一份引擎索引处理点选。 */
    fun selectCandidate(engineIndex: Int, word: String) {
        if (engineIndex < 0 && WordLearner.isBlocked(word)) return
        if (engineIndex >= 0) {
            if (typoCorrection) TypoCorrector.onEngineCandidateSelected(word)
            if (english && WordLearner.allowedFor(service.currentInputEditorInfo)) WordLearner.learn(word)
            org.fcitx.fcitx5.android.data.RecentlyUsed.recordEmojiCandidate(word)
            fcitx.launchOnReady { it.select(engineIndex) }
        } else if (engineIndex == -3) {
            // 滑行输入的备选词：直接上屏并清空当前 Rime 输入
            val glideMode = GlideAlternates.mode
            GlideAlternates.current.firstOrNull { it.word == word }?.let { alt ->
                // 滑行猜错被改选：记住，下次同样的手势更偏向这个词
                if (glideMode != null) org.fcitx.fcitx5.android.input.keyboard.GlideLearner.onPicked(glideMode, alt.code, alt.word)
            }
            GlideAlternates.clear()
            primaryCorrectionWord = null
            TypoCorrector.clear()
            service.commitCandidate(word)
            fcitx.launchOnReady { it.reset() }
        } else if (engineIndex == -2) {
            commitCorrection(word)
        } else if (engineIndex == -4) {
            // 学到的词 / 个人补全词条：整个替换正在打的词
            if (WordLearner.allowedFor(service.currentInputEditorInfo)) WordLearner.learn(word)
            service.commitText(if ('\n' in word) word else "$word ")
            fcitx.launchOnReady { it.reset() }
        } else {
            // Gboard style correction from the system spell checker
            if (WordLearner.allowedFor(service.currentInputEditorInfo)) WordLearner.learn(word)
            service.commitText("$word ")
            fcitx.launchOnReady { it.reset() }
        }
    }

    private val layoutManager by lazy {
        object : CandidateRowLayoutManager() {
            override fun minItemWidth() =
                if (fillStyle == AutoFillWidth) width / maxSpanCountPref.getValue() - dividerDrawable.intrinsicWidth else 0

            override fun stretch(allFit: Boolean) = when (fillStyle) {
                NeverFillWidth -> false
                AlwaysFillWidth -> true
                // 候选少又全摆得下时靠左排，不拉宽
                AutoFillWidth -> !allFit || adapter.candidates.size >= maxSpanCountPref.getValue()
            }

            override fun onRowLaidOut(count: Int) {
                // 滑动选词翻过去的那几排只是临时的，展开面板仍从第一排之后接着
                if (first == 0) refreshExpanded(count)
            }

            // 展开面板开着时后面的候选都在面板里
            override fun scrollable() = barScroll && !bar.candidatesExpanded &&
                (shown < adapter.candidates.size || hasMore())

            override fun onNearEnd() = loadMore()
        }
    }

    // ---------------------------------------------------------------- 左右拖着看更多

    private val barScroll by AppPrefs.getInstance().keyboard.candidateBarScroll
    /** 引擎的候选已经取到第几个 */
    private var fetched = 0
    private var exhausted = false
    private var loading: Job? = null

    fun expandedSource(shown: Int) = CandidatesPagingSource(
        adapter.candidates, engineIdx, shown, fetched,
        total = if (exhausted) fetched else lastEngineData?.total ?: 0,
        english = english
    ) { from, limit -> fcitx.runOnReady { getCandidates(from, limit) } }

    private fun hasMore(): Boolean {
        val data = lastEngineData ?: return false
        return !exhausted && data.candidates.isNotEmpty() && (data.total < 0 || fetched < data.total)
    }

    private fun loadMore() {
        if (loading?.isActive == true || !hasMore()) return
        val data = lastEngineData
        val from = fetched
        loading = service.lifecycleScope.launch {
            val more = fcitx.runOnReady { getCandidates(from, MORE) }
            // 取的时候又打了字：这批已经不对了
            if (lastEngineData !== data || fetched != from) return@launch
            val have = adapter.candidates.mapTo(HashSet()) { it.text }
            val words = ArrayList<CandidateWord>(more.size)
            val idx = ArrayList<Int>(more.size)
            more.forEachIndexed { i, c ->
                if ((!english || !WordLearner.isBlocked(c.text)) && have.add(c.text)) {
                    words.add(c)
                    idx.add(from + i)
                }
            }
            fetched = from + more.size
            if (more.size < MORE) exhausted = true
            // 序号要和显示的位置一一对应
            engineIdx = IntArray(adapter.candidates.size) { engineIdx.getOrElse(it) { i -> i } } + idx
            adapter.append(words)
        }
    }

    fun resetScroll() {
        view.stopScroll()
        layoutManager.resetScroll()
    }

    private val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    override val view by lazy {
        object : RecyclerView(context) {
            private var laying = false
            // 大小由候选栏定死，换候选时只重排自己（见 LocalLayout）
            private val local = LocalLayout(this) {
                measure(
                    MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
                )
                layout(left, top, right, bottom)
            }

            override fun requestLayout() {
                // 父类构造时就会调用 requestLayout，那时 local 还没建好；判空会被 R8 当成多余的删掉，所以先看有没有挂到界面上
                if (laying || !isAttachedToWindow || !local.request()) super.requestLayout()
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                laying = true
                super.onLayout(changed, l, t, r, b)
                laying = false
            }

            override fun onDetachedFromWindow() {
                local.cancel()
                super.onDetachedFromWindow()
            }

            // 上下滑：展开候选、收起面板（像 iPhone 的键盘那样）
            private val pull = CandidatePull(dp(10f), dp(22f))

            private fun track(e: MotionEvent) {
                pull.handle(e, bar::canPullCandidates) {
                    InputFeedbacks.hapticFeedback(this)
                    bar.onCandidatesPulled(it)
                }
                // 刚按住惯性滚动时，列表已经当成左右拖了：改成下滑后要让它停下
                if (pull.active && scrollState != SCROLL_STATE_IDLE) stopScroll()
            }

            private var lastDx = 0

            override fun onScrolled(dx: Int, dy: Int) {
                lastDx = dx
            }

            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                // 惯性滚动快停了：这一下当成停稳后按的，点选和下滑都照常；还滚得快时，点一下只是停住
                if (e.actionMasked == MotionEvent.ACTION_DOWN && scrollState == SCROLL_STATE_SETTLING &&
                    kotlin.math.abs(lastDx) < dp(2f)
                ) stopScroll()
                track(e)
                return pull.active || super.onInterceptTouchEvent(e)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(e: MotionEvent): Boolean {
                track(e)
                return pull.active || super.onTouchEvent(e)
            }
        }.apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            id = R.id.candidate_view
            itemAnimator = null
            setHasFixedSize(true)
            // 每按一个键整排候选都会换掉，回收池默认只留 5 个格子，不够一排
            recycledViewPool.setMaxRecycledViews(0, 24)
            adapter = this@HorizontalCandidateComponent.adapter
            layoutManager = this@HorizontalCandidateComponent.layoutManager
            addItemDecoration(FlexboxVerticalDecoration(dividerDrawable))
        }
    }

    private val service by manager.inputMethodService()
    private var english = false
    private var typoCorrection = false
    private var primaryCorrectionWord: String? = null
    private var correctionInput = ""
    private var panelPreedit = FormattedText.Empty
    private var corrections: Map<String, TypoCorrector.Suggestion> = emptyMap()
    private val spell by lazy { GboardSpell(context) }
    // maps displayed position -> engine candidate index (-1 for injected corrections, -2 for Flypy typos)
    private var engineIdx: IntArray = IntArray(0)
    private var lastEngineData: FcitxEvent.CandidateListEvent.Data? = null
    private var cachedClientPreedit: FormattedText = FormattedText.Empty

    // ---------------------------------------------------------------- 滑动选词

    /** 每一排从第几个开始，滑回来时照原路翻回去 */
    private val pageStarts = ArrayList<Int>()

    val slider = object : CandidateSlider {
        override fun available() = view.isAttachedToWindow && adapter.candidates.isNotEmpty()

        override fun highlight(index: Int): Int {
            // 刚才拖到后面去了：从头开始选
            if (layoutManager.scrolled) resetScroll()
            val at = index.coerceAtMost(adapter.candidates.size - 1)
            if (at >= 0) {
                if (at >= layoutManager.first + layoutManager.shown && layoutManager.shown > 0) {
                    pageStarts.add(layoutManager.first)
                    layoutManager.first = at
                } else if (at < layoutManager.first) {
                    var start = 0
                    while (pageStarts.isNotEmpty()) {
                        start = pageStarts.removeAt(pageStarts.size - 1)
                        if (start <= at) break
                    }
                    layoutManager.first = start
                }
            }
            mark(at)
            return at
        }

        override fun pick() {
            val at = adapter.pickedIndex
            val holder = if (at >= 0) view.findViewHolderForAdapterPosition(at) else null
            if (holder != null) {
                // 和点它一样处理：纠错词、滑行备选、学词都走同一条路
                holder.itemView.performClick()
                cancel()
            } else if (at >= 0) {
                // 刚翻过去还没摆出来：等这一帧摆好再选
                view.post {
                    view.findViewHolderForAdapterPosition(at)?.itemView?.performClick()
                    cancel()
                }
            } else cancel()
        }

        override fun cancel() {
            mark(-1)
            pageStarts.clear()
            layoutManager.first = 0
        }

        private fun mark(at: Int) {
            adapter.pickedIndex = at
            for (i in 0 until view.childCount) {
                val h = view.getChildViewHolder(view.getChildAt(i)) as? CandidateViewHolder ?: continue
                h.ui.picked = at >= 0 && h.idx == at
            }
        }
    }

    fun commitPrimaryCorrection(): Boolean {
        val word = primaryCorrectionWord ?: return false
        return commitCorrection(word)
    }

    private fun commitCorrection(word: String): Boolean {
        val correction = corrections[word] ?: return false
        if (correctionInput != TypoCorrector.typedNow()) return false
        primaryCorrectionWord = null
        TypoCorrector.onCorrectionSelected(correction.code, correction.wordCode)
        service.commitCandidate(word)
        fcitx.launchOnReady { it.reset() }
        return true
    }

    fun learnLiteralOnSpace() {
        if (!typoCorrection) {
            TypoCorrector.clear()
            return
        }
        val top = lastEngineData?.candidates?.firstOrNull()?.text
        if (!top.isNullOrEmpty()) {
            TypoCorrector.onEngineCandidateSelected(top)
        } else {
            TypoCorrector.onLiteralCommitted()
        }
    }

    override fun onImeUpdate(ime: InputMethodEntry) {
        english = KeyboardCatalog.isEnglish(ime.uniqueName)
        if (english) WordLearner.prepare(context)
        // 朙月使用引擎内的繁体词库纠错，避免简体触摸词典再次覆盖首选。
        val schema = ime.subMode.run { "$name $label" }
        typoCorrection = ime.uniqueName == "rime" && "朙月拼音" !in schema && "明月拼音" !in schema &&
            TextKeyboard.rimeGlideMode(schema) != null
        primaryCorrectionWord = null
        if (!typoCorrection) TypoCorrector.clear()
        if (!english) spell.close()
    }

    override fun onClientPreeditUpdate(data: FormattedText) {
        cachedClientPreedit = data
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        panelPreedit = data.preedit
        if (typoCorrection) {
            val clientEmpty = cachedClientPreedit.isEmpty()
            if (data.preedit.isEmpty() && data.auxUp.isEmpty() && clientEmpty) {
                TypoCorrector.clear()
            }
        }
    }

    override fun onPreeditEmptyStateUpdate(empty: Boolean) {
        GlideAlternates.composing = !empty
        if (empty) {
            cachedClientPreedit = FormattedText.Empty
            panelPreedit = FormattedText.Empty
            GlideAlternates.clear()
            primaryCorrectionWord = null
            corrections = emptyMap()
            correctionInput = ""
            lastEngineData = null
            TypoCorrector.clear()
        }
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        corrections = emptyMap()
        correctionInput = ""
        val fixedEnd = data.candidates.indexOfLast { it.comment.startsWith("↑") } + 1
        val mode = GlideAlternates.mode.takeIf { GlideAlternates.current.isNotEmpty() } ?: TypoCorrector.mode
        val schema = if (mode == GlideTyping.Mode.Flypy) "double_pinyin_flypy" else "rime_ice"
        val code = GlideAlternates.bestCode.ifEmpty { if (typoCorrection) TypoCorrector.typedNow() else "" }
        fun adjusted(word: String) = WordLearner.adjusted(schema, code, word) ||
            (fixedEnd > 0 && (0 until fixedEnd).any { data.candidates[it].text == word })
        val alts = GlideAlternates.current.filterNot { adjusted(it.word) || WordLearner.isBlocked(it.word) }
        if (alts.isNotEmpty() && data.candidates.isNotEmpty()) {
            // 滑行输入：Rime 首选之后插入解码器的其他候选词（Gboard 式一键改选）
            lastEngineData = data
            primaryCorrectionWord = null
            val keep = maxOf(1, fixedEnd)
            val merged = ArrayList<CandidateWord>(data.candidates.size + alts.size)
            val idx = ArrayList<Int>(data.candidates.size + alts.size)
            for (i in 0 until keep) { merged.add(data.candidates[i]); idx.add(i) }
            val altWords = HashSet<String>()
            alts.forEach {
                if (it.word != data.candidates[0].text && altWords.add(it.word)) {
                    merged.add(CandidateWord("", it.word, "")); idx.add(-3)
                }
            }
            for (i in keep until data.candidates.size) {
                val c = data.candidates[i]
                if (c.text !in altWords) { merged.add(c); idx.add(i) }
            }
            engineIdx = idx.toIntArray()
            show(merged.toTypedArray())
            return
        }
        lastEngineData = data
        primaryCorrectionWord = null
        engineIdx = IntArray(data.candidates.size) { it }
        if (typoCorrection) {
            val preedit = panelPreedit.toString().ifEmpty { cachedClientPreedit.toString() }
            // 直接提交额外候选会重置整段组字，不可覆盖已选的前半句。
            val sugs = if (preedit.any { it != ' ' && it !in 'a'..'z' }) emptyList()
                else TypoCorrector.suggest(data.candidates, preedit = preedit).filterNot { adjusted(it.word) }
            if (sugs.isNotEmpty()) {
                correctionInput = TypoCorrector.typedNow()
                corrections = sugs.associateBy { it.word }
                val sugWords = sugs.map { it.word }.toSet()
                val promote = fixedEnd == 0 && sugs[0].promotePrimary
                val merged = ArrayList<CandidateWord>(data.candidates.size + sugs.size)
                val idx = ArrayList<Int>(data.candidates.size + sugs.size)
                if (promote) {
                    sugs.forEach { merged.add(CandidateWord("", it.word, "")); idx.add(-2) }
                    data.candidates.forEachIndexed { i, c ->
                        if (c.text !in sugWords) { merged.add(c); idx.add(i) }
                    }
                    primaryCorrectionWord = sugs[0].word
                } else {
                    val keep = minOf(data.candidates.size, maxOf(1, fixedEnd))
                    for (i in 0 until keep) { merged.add(data.candidates[i]); idx.add(i) }
                    sugs.forEach { merged.add(CandidateWord("", it.word, "")); idx.add(-2) }
                    for (i in keep until data.candidates.size) {
                        val c = data.candidates[i]
                        if (c.text !in sugWords) { merged.add(c); idx.add(i) }
                    }
                }
                engineIdx = idx.toIntArray()
                show(merged.toTypedArray())
                return
            }
        }
        if (!english) {
            show(data.candidates)
            return
        }
        // 英文键盘：学到的词与个人补全词条插在首选之后（像 Gboard 那样补全整个词）
        val allowLearn = WordLearner.allowedFor(service.currentInputEditorInfo)
        val typed = if (allowLearn) cachedClientPreedit.toString().trim() else ""
        val comps = if (typed.isNotEmpty()) buildList {
            WordLearner.preferred(typed)?.takeIf { it != typed }?.let(::add)
            addAll(WordLearner.complete(typed))
        } else emptyList()
        val baseCands = ArrayList<CandidateWord>(data.candidates.size + comps.size)
        val baseIdx = ArrayList<Int>(data.candidates.size + comps.size)
        val seen = comps.mapTo(HashSet()) { it.lowercase() }
        fun addBase(i: Int) {
            val c = data.candidates[i]
            // 屏蔽只影响推荐，完整手打的原文仍可上屏。
            if (c.text != typed && WordLearner.isBlocked(c.text)) return
            if (!seen.add(c.text.lowercase())) return
            baseCands.add(c)
            baseIdx.add(i)
        }
        if (data.candidates.isNotEmpty()) addBase(0)
        comps.forEach { baseCands.add(CandidateWord("", it, "")); baseIdx.add(-4) }
        for (i in 1 until data.candidates.size) addBase(i)
        engineIdx = baseIdx.toIntArray()
        show(baseCands.toTypedArray())
        if (!allowLearn) return
        val word = data.candidates.firstOrNull()?.text ?: return
        if (word.length < 2 || !word.all { it.isLetter() || it == '\'' }) return
        // 用户自己常打的词不当成拼错
        if (WordLearner.isKnown(word) || WordLearner.isBlocked(word) || WordLearner.isKnown(typed)) return
        spell.query(word) { r ->
            if (lastEngineData !== data || !r.looksLikeTypo || r.suggestions.isEmpty()) return@query
            val sugs = r.suggestions.asSequence().filterNot(WordLearner::isBlocked)
                .map { WordLearner.preferred(it) ?: it }
                .filter { seen.add(it.lowercase()) }.take(3).toList()
            if (sugs.isEmpty() || baseCands.isEmpty()) return@query
            val keep = maxOf(1, baseIdx.indexOfLast { it == -4 } + 1)
            val merged = baseCands.take(keep).toMutableList()
            val idx = baseIdx.take(keep).toMutableList()
            sugs.forEach { merged.add(CandidateWord("", it, "")); idx.add(-1) }
            for (i in keep until baseCands.size) { merged.add(baseCands[i]); idx.add(baseIdx[i]) }
            engineIdx = idx.toIntArray()
            show(merged.toTypedArray())
        }
    }

    private fun show(candidates: Array<CandidateWord>) {
        // 候选换了，滑到一半的位置不再作数
        if (adapter.pickedIndex >= 0 || layoutManager.first != 0) slider.cancel()
        resetScroll()
        loading?.cancel()
        fetched = lastEngineData?.candidates?.size ?: 0
        exhausted = false
        // 额外候选可能同时取代了原有项，总数只加合并后的净变化。
        val total = lastEngineData?.total ?: 0
        adapter.updateCandidates(candidates, if (total < 0) total else total + candidates.size - fetched)
        // 没有候选时不会走到布局
        if (candidates.isEmpty()) {
            refreshExpanded(0)
        }
    }

    companion object {
        /** 往后拖时每次取多少个 */
        private const val MORE = 48
    }
}
