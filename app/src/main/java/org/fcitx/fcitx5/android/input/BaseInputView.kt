/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input

import android.view.View
import android.os.Build
import android.view.WindowInsets
import android.widget.PopupMenu
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.ifboard.CandidateOrder
import org.fcitx.fcitx5.android.ifboard.CompletionsStore
import org.fcitx.fcitx5.android.ifboard.IfboardSync
import org.fcitx.fcitx5.android.ifboard.WordLearner
import org.fcitx.fcitx5.android.input.candidates.CandidateCommand
import org.fcitx.fcitx5.android.input.keyboard.KeyboardCatalog
import org.fcitx.fcitx5.android.ifboard.predict.NextWords
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePrefs
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.styledColorCompat
import splitties.views.dsl.core.withTheme

abstract class BaseInputView(
    val service: FcitxInputMethodService,
    val fcitx: FcitxConnection,
    val theme: Theme
) : ConstraintLayout(service) {

    /**
     * Update UI (from cached events in FcitxAPI) to match fcitx's state, before ready to receive real events
     */
    protected abstract fun onStartHandleFcitxEvent()

    protected abstract fun handleFcitxEvent(it: FcitxEvent<*>)

    private var eventHandlerJob: Job? = null

    private fun setupFcitxEventHandler() {
        eventHandlerJob = service.lifecycleScope.launch {
            fcitx.runImmediately { eventFlow }.collect {
                handleFcitxEvent(it)
            }
        }
    }

    var handleEvents = false
        set(value) {
            field = value
            if (field) {
                onStartHandleFcitxEvent()
                if (eventHandlerJob == null) {
                    setupFcitxEventHandler()
                }
            } else {
                eventHandlerJob?.cancel()
                eventHandlerJob = null
            }
        }

    private fun triggerCandidateAction(idx: Int, actionIdx: Int) {
        fcitx.runIfReady { triggerCandidateAction(idx, actionIdx) }
    }

    private var candidateActionMenu: PopupMenu? = null

    val themedContext = context.withTheme(R.style.Theme_InputViewTheme)

    fun showCandidateActionMenu(
        idx: Int, candidate: CandidateWord, view: View, position: Int = idx,
        paged: Boolean = false, onOrderChanged: (() -> Unit)? = null
    ) {
        candidateActionMenu?.dismiss()
        candidateActionMenu = null
        val text = candidate.text
        val editor = service.currentInputEditorInfo
        service.lifecycleScope.launch {
            val ime = fcitx.runImmediately { inputMethodEntryCached }
            val rime = ime.uniqueName == "rime" && WordLearner.allowedFor(editor) &&
                position >= 0 && text.isNotEmpty() && text.none { it.isISOControl() }
            val canBlock = (rime || KeyboardCatalog.isEnglish(ime.uniqueName)) && WordLearner.allowedFor(editor) &&
                text.codePointCount(0, text.length) > 1 && text.none { it.isISOControl() } && !text.trimStart().startsWith('#')
            val actions = if (idx >= 0) fcitx.runOnReady { getCandidateActions(idx) } else emptyArray()
            if ((!rime && !canBlock && actions.isEmpty()) || !view.isAttachedToWindow) return@launch
            val preedit = fcitx.runImmediately { clientPreeditCached to inputPanelCached.preedit }
            fun current() = editor === service.currentInputEditorInfo && view.isAttachedToWindow &&
                fcitx.runImmediately { ime == inputMethodEntryCached && preedit == (clientPreeditCached to inputPanelCached.preedit) }
            fun adjust(command: CandidateCommand) {
                if (!current()) return
                service.postFcitxJob {
                    if (ime != inputMethodEntryCached) return@postFcitxJob
                    if (!paged && idx >= 0 && getCandidates(idx, 1).firstOrNull()?.text != text) return@postFcitxJob
                    val dir = WordLearner.rimeDir(context)
                    val file = dir.resolve(CandidateOrder.FILE)
                    val before = file.length()
                    command.send(this, if (idx < 0) position else idx, text.takeIf { idx < 0 }, paged)
                    val phrase = command == CandidateCommand.Phrase
                    val saved = if (phrase) runCatching {
                        CompletionsStore.parse(WordLearner.readManual(context)).entries.any { it.value == text }
                    }.getOrDefault(false) else file.length() != before
                    if (saved) {
                        if (!phrase) WordLearner.reloadOrder(dir)
                        IfboardSync.requestLightPush(context)
                    }
                    withContext(Dispatchers.Main) {
                        if (editor !== service.currentInputEditorInfo) return@withContext
                        when {
                            !saved -> Toast.makeText(context, "当前方案或编码无法执行此操作", Toast.LENGTH_SHORT).show()
                            phrase -> Toast.makeText(context, "已添加到常用语", Toast.LENGTH_SHORT).show()
                            idx < 0 || command == CandidateCommand.Hide -> onOrderChanged?.invoke()
                        }
                    }
                }
            }
            InputFeedbacks.hapticFeedback(view, longPress = true)
            val menuContext = service.keyboardMenuContext()
            candidateActionMenu = KeyboardPopupMenu(service, view).apply {
                menu.add(buildSpannedString {
                    bold {
                        color(menuContext.styledColorCompat(android.R.attr.colorAccent)) {
                            append(text)
                        }
                    }
                }).apply {
                    isEnabled = false
                }
                if (rime) {
                    val fixed = candidate.comment.startsWith("↑")
                    if (position > 0 || !fixed || paged) menu.item("置顶") { adjust(CandidateCommand.Pin) }
                    if (fixed) menu.item("取消固定") { adjust(CandidateCommand.Reset) }
                    if (position > 0 || paged) menu.item("提高优先级") { adjust(CandidateCommand.Up) }
                    menu.item("降低优先级") { adjust(CandidateCommand.Down) }
                    menu.item("添加到常用语") { adjust(CandidateCommand.Phrase) }
                    if (text.codePointCount(0, text.length) > 1) {
                        val chars = menu.addSubMenu("取字")
                        val boundaries = java.text.BreakIterator.getCharacterInstance()
                        boundaries.setText(text)
                        var start = boundaries.first()
                        var end = boundaries.next()
                        while (end != java.text.BreakIterator.DONE) {
                            val part = text.substring(start, end)
                            chars.item(part) {
                                if (current()) {
                                    service.commitCandidate(part)
                                    service.postFcitxJob { reset() }
                                }
                            }
                            start = end
                            end = boundaries.next()
                        }
                    }
                    menu.item("此编码下不再显示") { adjust(CandidateCommand.Hide) }
                }
                if (canBlock) menu.item("不再推荐这个词") {
                    if (!current()) return@item null
                    service.lifecycleScope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { WordLearner.blockWords(WordLearner.rimeDir(context), listOf(text)) > 0 }
                                .getOrDefault(false)
                        }
                        if (!saved) {
                            Toast.makeText(context, "未能保存屏蔽设置", Toast.LENGTH_SHORT).show()
                        } else {
                            IfboardSync.requestLightPush(context)
                            if (current()) {
                                if (rime) service.postFcitxJob { CandidateCommand.refreshWords(this) }
                                if (!rime || idx < 0) onOrderChanged?.invoke()
                            }
                        }
                    }
                }
                actions.forEach { action ->
                    if (ime.uniqueName == "rime" && action.id == 0) {
                        // 英文和短语的旧「忘记」会直接屏蔽，不能拿它当作清除词频。
                        if (rime && text.any { Character.isIdeographic(it.code) }) menu.item("清除学习记录") {
                            if (!current()) return@item null
                            service.postFcitxJob {
                                if (ime != inputMethodEntryCached) return@postFcitxJob
                                if (!paged && getCandidates(idx, 1).firstOrNull()?.text != text) return@postFcitxJob
                                CandidateCommand.clearFrequency(this, idx)
                                NextWords.clearWord(context, text)
                            }
                        }
                    } else menu.item(action.text) {
                        if (current()) triggerCandidateAction(idx, action.id)
                    }
                }
                setOnDismissListener {
                    candidateActionMenu = null
                }
                show()
            }
        }
    }

    private val navbarBackground by ThemeManager.prefs.navbarBackground

    protected fun getNavBarBottomInset(windowInsets: WindowInsets): Int {
        // 小米系统的底部条盖在键盘上，手势条也算在它里面
        MiuiBottomBar.height.let { if (it > 0) return it }
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val full = navbarBackground == ThemePrefs.NavbarBackground.Full
        // vivo 横屏的小白条不管导航栏选哪种背景都画在键盘上，照样要让开
        if (!full && !(landscape && vivo)) return 0
        val insets = WindowInsetsCompat.toWindowInsetsCompat(windowInsets)
        val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        val tappable = insets.getInsets(WindowInsetsCompat.Type.tappableElement()).bottom
        val flush = flushBottom
        val insetsBottom = org.fcitx.fcitx5.android.input.keyboard.KeyboardLayoutMetrics.systemBottomPx(
            navBarPx = navBars.bottom,
            gesturePx = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).bottom.takeIf { it > 0 }
                ?: insets.getInsets(WindowInsetsCompat.Type.systemGestures()).bottom,
            tappablePx = tappable,
            misreports = navBarMisreported,
            flush = flush,
            systemButtons = { systemDrawsButtons(rootView) }
        )
        if (!landscape) return insetsBottom
        if (!full && insetsBottom > 0) return 0 // 系统自己留了位置
        return org.fcitx.fcitx5.android.input.keyboard.KeyboardLayoutMetrics.bottomInsetPx(
            reportedPx = insetsBottom,
            tappablePx = tappable,
            landscape = true,
            systemButtons = systemDrawsButtons(rootView),
            overlaidHandle = !flush && insetsBottom <= 0 && navBars.left == 0 && navBars.right == 0 && vivo,
            density = resources.displayMetrics.density
        )
    }

    /** 原生系统会在输入法窗口底部画「收起」「切换键盘」两个按钮 */
    private fun systemDrawsButtons(v: android.view.View): Boolean = when {
        v === this || v.visibility != VISIBLE -> false
        v.javaClass.name.endsWith("navigationbar.KeyButtonView") -> v.width > 0 && v.height > 0
        v is android.view.ViewGroup -> (0 until v.childCount).any { systemDrawsButtons(v.getChildAt(it)) }
        else -> false
    }

    private val flushBottom by org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().keyboard.flushBottom

    /** LineageOS 21 起，小白条还在，导航条高度却报成 0 */
    private val navBarMisreported by lazy { context.packageManager.hasSystemFeature("org.lineageos.android") }

    /** vivo 横屏手势导航时系统报底部高度为 0，小白条却画在键盘上 */
    private val vivo = Build.MANUFACTURER.equals("vivo", ignoreCase = true)

    private val ignoreSystemWindowInsets by AppPrefs.getInstance().advanced.ignoreSystemWindowInsets

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ignoreSystemWindowInsets) {
            // suppress view's own onApplyWindowInsets
            setOnApplyWindowInsetsListener { _, insets -> insets }
        } else {
            // on API 35+, we must call requestApplyInsets() manually after replacing views,
            // otherwise View#onApplyWindowInsets won't be called. ¯\_(ツ)_/¯
            requestApplyInsets()
        }
    }

    override fun onDetachedFromWindow() {
        handleEvents = false
        super.onDetachedFromWindow()
    }
}
