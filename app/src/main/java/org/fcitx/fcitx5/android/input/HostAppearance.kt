/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.annotation.ColorInt
import androidx.core.content.edit
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.HostLook
import org.fcitx.fcitx5.android.data.theme.Plate
import org.fcitx.fcitx5.android.data.theme.PlateColor
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.utils.appContext
import java.util.concurrent.Executors
import kotlin.system.measureTimeMillis

/**
 * 判断当前应用的输入框是深色还是浅色，让键盘跟着走。
 *
 * Android 14 起，输入框会把自己的文字颜色告诉输入法（[CursorAnchorInfo.getTextAppearanceInfo]），不需要任何权限：
 * 浅色的字说明底是深色，深色的字说明底是浅色；字色正好是系统壁纸色板里的颜色，说明这个应用跟着壁纸变色。
 * 原生输入框和 Chromium 会报，Compose、Flutter 目前不报，这时退回到跟随系统。
 * 结果按「包名 + 系统昼夜」记在本机，下次弹出键盘时直接用，避免先闪一下错的颜色。
 * 开了精确取色（[HostColorService]）的，再把底板换成键盘上沿那一行的真实颜色；
 * 键盘的第一帧会等一等截图的结果（最多 [HOLD_MS]），颜色定了才露面。
 * 判断不对的应用可以在键盘面板的「配色」里单独指定，指定过的不再自动判断。
 */
object HostAppearance {
    private const val PREFS = "ifb_host_look"

    /** 用户给某个应用指定的配色 */
    enum class Choice(val label: String) {
        Auto("自动"), Light("浅色"), Dark("深色"), Wallpaper("壁纸色")
    }

    private var currentPkg: String? = null
    private var currentField = 0
    private var waitingFor: String? = null

    private val worker = Executors.newSingleThreadExecutor()

    // 开机后还没解锁时（锁屏输密码）也会用到键盘，只能读设备加密区
    private val sp: SharedPreferences by lazy {
        FcitxApplication.getInstance().directBootAwareContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    private fun luminance(r: Double, g: Double, b: Double): Double {
        fun lin(c: Double) = if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    }

    /** @return 深色底 true、浅色底 false；字色不深不浅时判断不了，返回 null */
    fun isDarkFromTextColor(@ColorInt color: Int): Boolean? {
        val a = (color ushr 24 and 0xff) / 255.0
        val rgb = intArrayOf(color ushr 16 and 0xff, color ushr 8 and 0xff, color and 0xff).map { it / 255.0 }
        // 半透明的字：和它最可能的底色叠一下再看
        fun over(bg: Double) = rgb.map { it * a + bg * (1 - a) }.let { (r, g, b) -> luminance(r, g, b) }
        return when {
            over(0.0) >= 0.55 -> true
            over(1.0) <= 0.18 -> false
            else -> null
        }
    }

    /** 字色是不是壁纸色板里的颜色。灰、黑、白谁都会用，说明不了什么，不算 */
    fun isWallpaperColor(@ColorInt color: Int, palette: Collection<Int>): Boolean {
        val rgb = color and 0xffffff
        val ch = listOf(rgb ushr 16, rgb ushr 8 and 0xff, rgb and 0xff)
        return ch.max() - ch.min() >= 4 && palette.any { it and 0xffffff == rgb }
    }

    private fun systemPalette(ctx: Context): List<Int> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return emptyList()
        return listOf(
            android.R.color.system_on_surface_dark, android.R.color.system_on_surface_light,
            android.R.color.system_on_background_dark, android.R.color.system_on_background_light,
            android.R.color.system_on_surface_variant_dark, android.R.color.system_on_surface_variant_light,
            android.R.color.system_neutral1_50, android.R.color.system_neutral1_100,
            android.R.color.system_neutral1_900
        ).map(ctx::getColor)
    }

    private fun autoKey(pkg: String) = "auto|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}"
    private fun choiceKey(pkg: String) = "set|$pkg"

    /** 这个输入框自己报过的字色。同一个应用里可以有的页面深、有的页面浅 */
    private fun fieldTextKey(pkg: String) = "$FIELD_TEXT$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}|$currentField"

    /** 以前记下的字色：先看这个输入框自己的；没报过就看整个应用的，但各页面说法不一时不能拿来猜 */
    private fun textRecord(pkg: String): String? =
        sp.getString(fieldTextKey(pkg), null) ?: sp.getString(autoKey(pkg), null)?.takeIf { it != MIXED }

    private fun rememberText(pkg: String, now: String) {
        val app = mergeText(sp.getString(autoKey(pkg), null), sp.getString(fieldTextKey(pkg), null), now)
        sp.edit {
            if (!sp.contains(fieldTextKey(pkg))) trim(FIELD_TEXT)
            putString(fieldTextKey(pkg), now)
            putString(autoKey(pkg), app)
        }
    }

    /**
     * 整个应用该记成什么
     * @param app 应用原来的记录
     * @param field 这个输入框原来的记录
     */
    internal fun mergeText(app: String?, field: String?, now: String): String = when {
        app == null || app == now -> now
        // 同一个输入框变了：应用自己换了深浅，以前的都过时了
        field != null && field != now -> now
        // 只差是不是壁纸色，深浅一样
        app != MIXED && decode(app).dark == decode(now).dark -> now
        else -> MIXED
    }

    // ---------------------------------------------------------------- 按应用用直角

    private fun squareKey(pkg: String) = "$SQUARE$pkg"

    /** 正在输入的应用要不要用直角 */
    val squareHere: Boolean get() = currentPkg?.let { sp.contains(squareKey(it)) } == true

    /** 「此应用直角」只在总开关开着、知道是哪个应用时有用 */
    val canSquare: Boolean get() = currentPkg != null && ThemeManager.prefs.panelCorners.getValue()

    /** @return 改完以后是不是直角 */
    fun toggleSquare(): Boolean {
        val pkg = currentPkg ?: return false
        setSquare(pkg, !squareHere)
        keyboard()?.refreshShape()
        return squareHere
    }

    fun setSquare(pkg: String, on: Boolean) = sp.edit { if (on) putBoolean(squareKey(pkg), true) else remove(squareKey(pkg)) }

    fun squareApps(): List<String> = sp.all.keys.filter { it.startsWith(SQUARE) }.map { it.removePrefix(SQUARE) }

    /** 横屏时一边常是摄像头的黑边，和竖屏分开记 */
    private val turned
        get() = if (appContext.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "|land" else ""

    /** 同一个应用里不同输入框旁边的颜色常常不一样，分开记 */
    private fun plateKey(pkg: String) = "edge|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}|$currentField$turned"

    /** 有的应用每次给的输入框编号都不一样，按输入框找不到时用这个应用最近一次的 */
    private fun lastKey(pkg: String) = "last|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}$turned"

    /**
     * 上次在这里取到的颜色。一起记着当时的字色：字色还和那时一样就照用，
     * 变了又和底色配不上，说明应用换了深浅，记住的已经过时
     */
    private fun savedPlate(pkg: String): Plate? {
        val here = sp.getString(plateKey(pkg), null)
        val s = here ?: sp.getString(lastKey(pkg), null) ?: return null
        val plate = Plate.decode(s.substringBefore('|')) ?: return null
        // 鲜艳的颜色是那一个页面才有的，不能带到别的输入框去
        if (here == null && plate.vivid) return null
        val text = textRecord(pkg) ?: return plate
        return plate.takeIf { s.substringAfter('|', "") == text || PlateColor.readable(it.color, decode(text).dark!!) }
    }

    private fun encode(look: HostLook) = (if (look.dark == true) "dark" else "light") + if (look.wallpaper) "+w" else ""
    private fun decode(s: String) = HostLook(s.startsWith("dark"), s.endsWith("+w"))

    /** 「配色」只在能起作用时出现：开着跟随应用，并且深浅主题是自动切换的 */
    val canChoose: Boolean
        get() = currentPkg != null && usable

    val usable: Boolean
        get() = ThemeManager.prefs.followHostAppearance.getValue() && ThemeManager.prefs.followSystemDayNightTheme.getValue()

    /** 当前应用的指定配色 */
    var choice: Choice
        get() = currentPkg?.let { choiceOf(it) } ?: Choice.Auto
        set(value) {
            val pkg = currentPkg ?: return
            sp.edit { if (value == Choice.Auto) remove(choiceKey(pkg)) else putString(choiceKey(pkg), value.name) }
            apply(lookFor(pkg))
        }

    private fun choiceOf(pkg: String) =
        sp.getString(choiceKey(pkg), null)?.let { n -> Choice.entries.find { it.name == n } } ?: Choice.Auto

    private fun lookFor(pkg: String): HostLook {
        val auto = textRecord(pkg)?.let(::decode)?.takeIf { believable(pkg, it.dark) } ?: HostLook()
        return when (choiceOf(pkg)) {
            Choice.Auto -> {
                // 关掉精确取色以后，以前取到的也不再用
                val plate = if (HostColorService.instance != null) fresh ?: savedPlate(pkg) else null
                // 刚看到的颜色比以前记的字色新：同一个浏览器里，上个网页是浅的，这个可以是深的
                val dark = auto.dark?.takeIf { plate == null || PlateColor.readable(plate.color, it) }
                auto.copy(dark = dark, plate = plate)
            }
            Choice.Light -> HostLook(dark = false)
            Choice.Dark -> HostLook(dark = true)
            Choice.Wallpaper -> HostLook(auto.dark, wallpaper = true)
        }
    }

    /** 正在因为应用的颜色换主题：键盘用淡入淡出，不硬切 */
    var switching = false
        private set

    /** 深浅变了会重建键盘，记下耗时方便查卡顿 */
    private fun apply(look: HostLook) {
        // 还没露面就直接换，露面以后才需要过渡。系统说「窗口已显示」时第一帧还没画，不能只看它
        switching = windowVisible && holdListener == null
        val ms = measureTimeMillis {
            ThemeManager.setHostLook(look)
            // 固定皮肤不会为了页面颜色重建，两个角自己跟上
            if (ThemeManager.activeTheme !is Theme.Monet) keyboard()?.refreshCorners()
        }
        switching = false
        if (ms > 1) HostColorService.trace { "switched to $look in $ms ms" }
    }

    /** 上次开始输入时是横屏还是竖屏：转过屏，刚看到的颜色就不算数了 */
    private var currentTurn = ""

    /** 开始在 [pkg] 里输入：先用上次记住的，再向输入框要一次字色 */
    fun onStart(info: EditorInfo, ic: InputConnection?) {
        val pkg = info.packageName
        waitingFor = null
        if (pkg != currentPkg || info.fieldId != currentField || turned != currentTurn) {
            fresh = null
            doubt = null
            edges = null
        }
        currentTurn = turned
        webField = isWeb(info.inputType)
        seenChecked = null
        currentPkg = pkg
        currentField = info.fieldId
        textDark = null
        keyboard()?.refreshShape()
        // 键盘画出来之前先去读，第一次就能用上
        if (pkg != null) {
            declaredPage(pkg, true)
            declaredPage(pkg, false)
            if (!ThemeManager.isSystemDark) declaredPage(pkg, true, night = true)
        }
        lookPending = false
        if (!ThemeManager.prefs.followHostAppearance.getValue()) return
        apply(pkg?.let(::lookFor) ?: HostLook())
        if (pkg == null || ic == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        waitingFor = pkg
        // 这个请求要等应用答复（应用卡住时最长 2 秒），不能放在主线程，否则键盘会跟着卡
        worker.execute {
            // 网页刚获得焦点时可能还没有数据，所以一直等到第一次有字色为止，拿到就取消
            val mode = InputConnection.CURSOR_UPDATE_IMMEDIATE or InputConnection.CURSOR_UPDATE_MONITOR
            // 微信、Chromium 不认带筛选的写法，退回不筛选的
            val filtered = ic.requestCursorUpdates(mode, InputConnection.CURSOR_UPDATE_FILTER_TEXT_APPEARANCE)
            val ok = filtered || ic.requestCursorUpdates(mode)
            HostColorService.trace { "request $pkg filtered=$filtered ok=$ok" }
        }
    }

    /**
     * @param stopMonitor 实体键盘模式要靠同一个回调定位候选窗，那时不能取消
     * @return 这次知道了应用是深是浅
     */
    fun onCursorAnchorInfo(ctx: Context, info: CursorAnchorInfo, ic: InputConnection?, stopMonitor: Boolean): Boolean {
        val pkg = waitingFor ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val color = info.textAppearanceInfo?.textColor ?: return false
        val dark = isDarkFromTextColor(color)
        val wallpaper = isWallpaperColor(color, systemPalette(ctx))
        HostColorService.trace { "text $pkg #${Integer.toHexString(color)} dark=$dark wallpaper=$wallpaper" }
        waitingFor = null
        if (stopMonitor && ic != null) worker.execute { ic.requestCursorUpdates(0) }
        if (dark == null) return false
        textDark = dark.takeIf { believable(pkg, dark) }
        // 猜的颜色和字色配不上，是猜错了
        if (!seen && fresh?.let { p -> textDark?.let { PlateColor.readable(p.color, it) } } == false) fresh = null
        rememberText(pkg, encode(HostLook(dark, wallpaper)))
        // 还没露面、截图也快好了：等它来了一起换，少重建一次键盘
        if (holding) lookPending = true else apply(lookFor(pkg))
        return true
    }

    fun onFinish() {
        waitingFor = null
        main.removeCallbacks(sampleTask)
        main.removeCallbacks(lateTask)
    }

    // ---------------------------------------------------------------- 精确取色
    //
    // 键盘露面前先截一次猜颜色（约 0.05 秒，键盘还在滑上来）；弹出动画走完再截一次，取上沿外面的真实颜色。
    // 对过答案以后记住这个应用该信哪个猜法，下次多半一露面就是对的。

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var keyboard: () -> InputView? = { null }
    private fun keyboardBounds() = keyboard()?.dockedBoundsOnScreen()

    /** 凸块立着时，应用让到了它的上沿以外 */
    private fun ledge(): HostColorService.Ledge? {
        val k = keyboard() ?: return null
        val h = k.bumpRoomPx.takeIf { it > 0 } ?: return null
        return HostColorService.Ledge(h, k.bumpRightOnScreen() ?: return null)
    }

    private fun gapKey(pkg: String) = "beside|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}|$currentField$turned"

    /** 凸块旁边露出来的是不是应用的窗口底色，和页面对不上，得补。看不到页面颜色时不补 */
    val fillGap: Boolean
        get() = HostColorService.instance != null && choice == Choice.Auto && currentPkg?.let(::gapKnown) == true

    private var gapAnswer: Pair<String, Boolean>? = null

    /** 应用更新过就当没量过，它可能改了让位的办法 */
    private fun gapKnown(pkg: String): Boolean {
        val key = gapKey(pkg)
        gapAnswer?.takeIf { it.first == key }?.let { return it.second }
        return (sp.contains(key) && sp.getLong(key, 0L) == updatedAt(pkg)).also { gapAnswer = key to it }
    }

    private fun updatedAt(pkg: String) =
        runCatching { appContext.packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(0L)

    private var gapSeen: Int? = null

    /** 补上以后就看不到底下了，所以只在没补的时候量，而且要连着两次都一样才算 */
    private fun learnGap(pkg: String, gap: Int?, plate: Plate?) {
        val before = gapSeen
        gapSeen = gap
        if (fillGap || gap == null || plate == null) return
        if (before == null || !PlateColor.near(before, gap, 2)) return scheduleSample(RETRY_MS)
        sp.edit {
            if (!sp.contains(gapKey(pkg))) trim("beside|")
            putLong(gapKey(pkg), updatedAt(pkg))
        }
        gapAnswer = null
        keyboard()?.invalidate()
    }
    private var windowVisible = false
    private var shownAt = 0L
    private var touched = false
    private var triesLeft = 0

    /** 这次弹出看到或猜到的颜色，比以前记的新 */
    private var fresh: Plate? = null

    /** [fresh] 是真的在键盘上沿看到的，不是猜的 */
    private var seen = false

    /** 这次弹出已经和记住的颜色对过了 */
    private var counted = false

    /** 这个输入框这次报的字色说明底是深是浅 */
    private var textDark: Boolean? = null
    private var guess: HostColorService.Guess? = null
    private var topKey = "top"
    private var lastShot = 0L
    private val sampleTask = Runnable { sample() }
    private val lateTask = Runnable { lookAgain() }

    fun onWindowVisible(visible: Boolean) {
        windowVisible = visible
        if (!visible) {
            touched = false
            doubt = null
            behindDoubted = false
            fresh = null
            seen = false
            counted = false
            pressing = false
            edges = null
            main.removeCallbacks(lateTask)
        }
    }

    private fun isWeb(type: Int) = type and EditorInfo.TYPE_MASK_CLASS == EditorInfo.TYPE_CLASS_TEXT &&
        type and EditorInfo.TYPE_MASK_VARIATION == EditorInfo.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT

    /**
     * 没看到页面颜色时，圆角外面补什么。
     * 不能让应用往键盘下面多铺一条来露出它自己：底部的搜索框、工具栏会被切掉，
     * 有的系统收键盘时只往下推上报的那么高，还会剩一条在屏幕底部
     * @param dark 键盘是深是浅
     * @return null 表示不用补，露出来的就是应用自己的页面
     */
    fun likelyPage(dark: Boolean): Plate? {
        val pkg = currentPkg ?: return Plate(likelyColor(dark))
        // 上次在这个输入框看到的颜色多半还对。网页的输入框都是同一个编号，不能算
        if (!webField) seenBefore(pkg)?.let { return it }
        val hostDark = hostDark(pkg, dark)
        val page = declaredPage(pkg, hostDark)
        return when {
            page == AppPage.BRAND -> Plate(likelyColor(hostDark))
            page == AppPage.SHOW_THROUGH || drawsBehindKeyboard(pkg) -> null
            else -> Plate(page ?: likelyColor(hostDark))
        }
    }

    /** 键盘后面垫着应用的品牌色：玻璃要盖浓，不然整块键盘都染上颜色 */
    private fun onBrand(pkg: String) = pages[pageKey(pkg, hostDark(pkg, ThemeManager.isSystemDark))] == AppPage.BRAND

    /**
     * 键盘的深浅可以单独指定，这里要看应用自己的。
     * 关掉「跟随应用」以后不再问字色，以前记的可能早就过时：应用自己也写明有这种底色才信，不然和键盘保持一致
     */
    private fun hostDark(pkg: String, keyboardDark: Boolean): Boolean {
        val told = textDark ?: textRecord(pkg)?.let(::decode)?.dark?.takeIf { believable(pkg, it) } ?: return keyboardDark
        return if (ThemeManager.prefs.followHostAppearance.getValue() || declares(pkg, told) == true) told else keyboardDark
    }

    /**
     * 浅色的字多半说明页面是深的，但也可能只是写在彩色标题栏上。
     * 系统是浅色、应用写明的底色全是浅的、连深色模式都没有做，就不信
     */
    private fun believable(pkg: String, dark: Boolean?) = dark != true || ThemeManager.isSystemDark ||
        trustLightText(declares(pkg, false), declares(pkg, true), declares(pkg, true, night = true))

    /** 三项分别是应用写明了：浅色底、深色底、夜间的深色底。没读到是 null */
    internal fun trustLightText(light: Boolean?, dark: Boolean?, nightDark: Boolean?) =
        !(light == true && dark == false && nightDark == false)

    /** 应用有没有写明这种深浅的底色；还没读到时为 null */
    private fun declares(pkg: String, dark: Boolean, night: Boolean = ThemeManager.isSystemDark): Boolean? =
        pages[pageKey(pkg, dark, night)]?.let { it != UNDECLARED && it != AppPage.BRAND }

    private fun pageKey(pkg: String, dark: Boolean, night: Boolean = ThemeManager.isSystemDark) =
        "$PAGE|$pkg|${if (night) "night" else "day"}|$dark"

    /** 应用在主题里写明的底色，或者 [AppPage.SHOW_THROUGH]；读过的记着，应用更新后重读 */
    private fun declaredPage(pkg: String, dark: Boolean, night: Boolean = ThemeManager.isSystemDark): Int? {
        val key = pageKey(pkg, dark, night)
        pages[key]?.let { return it.takeIf { c -> c != UNDECLARED } }
        if (!pagesAsked.add(key)) return null
        pageReader.execute {
            val app = FcitxApplication.getInstance()
            val version = runCatching { app.packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(0L)
            val saved = sp.getString(key, null)?.split('|')?.takeIf { it.size == 2 && it[0] == version.toString() }
            val color = saved?.get(1)?.toIntOrNull() ?: (AppPage.read(app, pkg, dark, night) ?: UNDECLARED).also {
                sp.edit {
                    putString(key, "$version|$it")
                    trim("$PAGE|")
                }
            }
            HostColorService.trace { "page $pkg dark=$dark ${Integer.toHexString(color)}" }
            main.post {
                pages[key] = color
                if (pkg == currentPkg) recheckText(pkg)
                if (color != UNDECLARED && pkg == currentPkg) keyboard()?.let {
                    it.invalidate()
                    if (color == AppPage.BRAND) it.fadeGlassTo(glassAlpha(it.theme.backgroundColor))
                }
            }
        }
        return null
    }

    /** 刚读到应用写明的底色：先前信了的字色可能不该信 */
    private fun recheckText(pkg: String) {
        if (textDark != null && !believable(pkg, textDark)) textDark = null
        if (!ThemeManager.prefs.followHostAppearance.getValue() || touched || ThemeManager.hostLook.dark != true) return
        if (believable(pkg, true)) return
        if (holding) lookPending = true else apply(lookFor(pkg))
    }

    private val pages = HashMap<String, Int>()
    private val pagesAsked = HashSet<String>()

    /** 不和 [worker] 共用：那个可能正等着应用答复 */
    private val pageReader by lazy { Executors.newSingleThreadExecutor() }

    /** 多数应用输入栏的浅灰白、深灰 */
    private fun likelyColor(dark: Boolean) = if (dark) 0xff181818.toInt() else 0xfffafafa.toInt()

    private var webField = false
    private var seenChecked: Pair<String, Plate?>? = null

    /** 指定了深浅、所以键盘没跟着页面走，或者精确取色是被系统关掉的。用户自己关掉的不算 */
    private fun seenBefore(pkg: String): Plate? {
        val key = plateKey(pkg)
        seenChecked?.let { if (it.first == key) return it.second }
        val on = HostColorService.instance != null || ExactColorKeeper.isLost(FcitxApplication.getInstance())
        val plate = if (on) savedPlate(pkg) else null
        seenChecked = key to plate
        return plate
    }

    private val fullScreenApps = HashMap<String, Boolean>()

    /** 按安卓 16 的规矩做的应用，画面一定铺到屏幕最底下，键盘只是盖在上面。目标版本是 15 的还可以申请例外，不能算 */
    private fun drawsBehindKeyboard(pkg: String): Boolean = Build.VERSION.SDK_INT >= 35 && fullScreenApps.getOrPut(pkg) {
        runCatching { FcitxApplication.getInstance().packageManager.getApplicationInfo(pkg, 0).targetSdkVersion >= 36 }.getOrDefault(false)
    }

    /** 看到的深浅和现在的键盘相反，等下一次截图也这么说才换 */
    private var doubt: Plate? = null

    /** 玻璃后面的颜色和记住的对不上过一次 */
    private var behindDoubted = false

    private var holdFrom = 0L
    private var holdUntil = 0L
    private var holdListener: ViewTreeObserver.OnPreDrawListener? = null
    private var lookPending = false
    private val holding get() = SystemClock.uptimeMillis() < holdUntil

    /** @param wait 颜色还没定，先不画第一帧：没画好系统就不会开始弹出动画，看到的第一眼就是对的颜色 */
    private fun watchFirstFrame(decor: View, wait: Boolean) {
        holdFrom = SystemClock.uptimeMillis()
        holdUntil = if (wait) holdFrom + HOLD_MS else 0L
        holdListener?.let(decor.viewTreeObserver::removeOnPreDrawListener)
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            private var firstTry = 0L

            override fun onPreDraw(): Boolean {
                val now = SystemClock.uptimeMillis()
                if (firstTry == 0L) firstTry = now
                if (now < holdUntil) return false
                holdListener = null
                // 截图没赶上：字色已经说明的深浅先用上
                if (lookPending) main.post(::releaseFirstFrame)
                HostColorService.trace { "first frame ready at ${firstTry - holdFrom} ms, drawn at ${now - holdFrom} ms" }
                decor.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        }
        holdListener = listener
        decor.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun releaseFirstFrame() {
        holdUntil = 0L
        if (!lookPending) return
        lookPending = false
        currentPkg?.let { apply(lookFor(it)) }
    }

    /**
     * 键盘弹出（或换了输入框）
     * @param decor 键盘窗口的根视图
     * @param navBar 底部手势条或导航键的高度
     * @param landscape 横屏时键盘停的位置不一样，分开记
     * @param keyboard 现在的键盘；换颜色会重建，每次都要重新取
     */
    fun onShown(decor: View, navBar: Int, landscape: Boolean, keyboard: () -> InputView?) {
        // 没开精确取色也要：读到应用写明的底色以后得重画
        this.keyboard = keyboard
        main.removeCallbacks(sampleTask)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val service = HostColorService.instance ?: return
        // 固定皮肤不跟着页面换色，但圆角外面补的颜色一样要真的看过
        val fixed = ThemeManager.activeTheme !is Theme.Monet && ThemeManager.prefs.followHostAppearance.getValue()
        if (!canChoose && !fixed || choice != Choice.Auto) return
        topKey = if (landscape) "top|land" else "top"
        touched = false
        gapSeen = null
        gapAnswer = null
        triesLeft = SAMPLE_TRIES
        val now = SystemClock.uptimeMillis()
        if (!windowVisible) {
            // 应用常在一瞬间连着通知两三次，只截第一次
            if (now - shownAt > SETTLE_MS) {
                shownAt = now
                guess = null
                val pkg = currentPkg ?: return
                lastShot = now
                // 颜色一直没变过的应用照记住的来，不用等
                watchFirstFrame(decor, webField || savedPlate(pkg)?.vivid != false || sp.getInt(steadyKey(pkg), 0) < STEADY_TIMES)
                service.sampleBefore(navBar, sp.getInt(topKey, 0)) { g ->
                    main.post {
                        onGuess(pkg, g)
                        releaseFirstFrame()
                    }
                }
            }
        }
        main.removeCallbacks(lateTask)
        main.postDelayed(lateTask, LATE_MS)
        // 等弹出动画走完
        scheduleSample(if (now - shownAt < SETTLE_MS) shownAt + SETTLE_MS - now else RETRY_MS)
    }

    /** 系统不许两次截屏挨得太近，太早的请求会直接失败 */
    private fun scheduleSample(delay: Long) {
        main.removeCallbacks(sampleTask)
        main.postDelayed(sampleTask, maxOf(delay, lastShot + SHOT_INTERVAL_MS - SystemClock.uptimeMillis()))
    }

    /** 横屏翻了个面，等应用排好再看一眼圆角旁边的颜色 */
    fun onFlipped() {
        edges = null
        main.removeCallbacks(lateTask)
        main.postDelayed(lateTask, LATE_MS)
    }

    /** 手指按着的时候可能有按键气泡挡在上沿外面，不看；打字停下来再看，这时页面可能已经变了（发送按钮变绿、列表换了一屏） */
    fun onTouch(down: Boolean) {
        if (down) touched = true
        pressing = down
        if (down) main.removeCallbacks(lateTask) else lookSoon()
    }

    /** 应用里的内容变了，停下来以后再看一眼圆角外面 */
    fun lookSoon() {
        if (pressing || !windowVisible || HostColorService.instance == null) return
        main.removeCallbacks(lateTask)
        main.postDelayed(lateTask, IDLE_MS)
    }

    private var pressing = false

    /** 真的看到过的、两个角正上方那一行；没看到时为 null，照 [Plate] 补 */
    var edges: HostColorService.Edges? = null
        private set

    private fun guessKey(pkg: String) = "guess|$pkg"

    /** 连着几次记住的颜色都是对的 */
    private fun steadyKey(pkg: String) = "steady|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}"

    private fun onGuess(pkg: String, g: HostColorService.Guess) {
        if (currentPkg != pkg || touched || fresh != null) return
        guess = g
        val learned = sp.getString(guessKey(pkg), null)
        fresh = pickGuess(learned, savedPlate(pkg).takeIf { trustSaved(webField, learned) }, g, textDark) ?: return
        apply(lookFor(pkg))
    }

    /**
     * 网页的输入框编号都一样，记住的是上一个网页的颜色，不能拿来比。
     * 除非对过答案、页面上哪儿都没有真正的颜色：浏览器会在键盘上面插一条自己的工具条，它的颜色不跟着网页走
     */
    internal fun trustSaved(web: Boolean, learned: String?) = !web || learned == GUESS_NONE

    /**
     * 露面前该用哪个颜色
     * @param learned 这个应用以前对答案的结果
     * @param saved 以前在这里取到的颜色
     * @return null 表示照 [saved] 来
     */
    internal fun pickGuess(learned: String?, saved: Plate?, g: HostColorService.Guess, textDark: Boolean?): Plate? {
        fun ok(p: Plate?) = p?.takeIf { textDark == null || PlateColor.readable(it.color, textDark) }
        val line = ok(g.line)
        val bottom = ok(g.bottom)
        // 键盘直接盖在页面上时是 line，输入栏被顶上来时是 bottom；后一种 line 是聊天背景，深浅多半也一样
        if (saved == null) return if (learned == GUESS_BOTTOM) bottom ?: line else line ?: bottom
        // 记住的颜色很鲜艳，这一页里却找不到：是同一个应用别的页面留下的
        if (saved.vivid && g.looks.isNotEmpty() && g.looks.none { PlateColor.near(it.left, saved.left, 12) && PlateColor.near(it.right, saved.right, 12) })
            return line ?: bottom ?: g.looks.first()
        return when (learned) {
            GUESS_LINE -> line
            GUESS_BOTTOM -> bottom
            GUESS_NONE -> null
            // 还没对过答案就信上次的，除非整页的深浅都反过来了
            else -> line?.takeIf {
                val dark = PlateColor.isDark(it.color, null)
                bottom != null && dark == PlateColor.isDark(bottom.color, null) && dark != PlateColor.isDark(saved.color, null)
            }
        }
    }

    /** 拿真实颜色对答案；两个都对时看不出该信哪个，保持原样 */
    private fun learnGuess(pkg: String, truth: Plate) {
        val g = guess ?: return
        guess = null
        val bottom = g.bottom?.near(truth) == true
        val line = g.line?.near(truth) == true
        if (bottom && line && sp.getString(guessKey(pkg), null) != GUESS_NONE) return
        sp.edit { putString(guessKey(pkg), if (line) GUESS_LINE else if (bottom) GUESS_BOTTOM else GUESS_NONE) }
    }

    /** 截图里键盘最上面那条该是什么颜色。玻璃和跟随壁纸的底板都是底色；图片皮肤说不准，为 null */
    private fun panelColor(theme: Theme, glass: Float?): Int? =
        if (glass != null || theme is Theme.Monet) theme.backgroundColor
        else theme.topColor(ThemeManager.prefs.keyBorder.getValue())

    private fun sample() {
        // 凸块正在升降，应用也还在让位，等停稳
        if (keyboard()?.bumpMoving == true) return scheduleSample(RETRY_MS)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || triesLeft-- <= 0) return
        val service = HostColorService.instance ?: return
        val pkg = currentPkg ?: return
        val theme = ThemeManager.activeTheme
        val rect = keyboardBounds() ?: return
        val key = plateKey(pkg)
        val current = ThemeManager.hostLook.plate
        val glass = keyboard()?.glass
        val sheen = Glass.sheenTop(theme.isDark)
        lastShot = SystemClock.uptimeMillis()
        val ledge = ledge()
        service.sampleAbove(rect, panelColor(theme, glass), glass, sheen, keyboard()?.glassSeams(), ledge) { r ->
            main.post {
                // 等结果的时候已经换了应用或输入框
                if (currentPkg != pkg || plateKey(pkg) != key) return@post
                HostColorService.trace { "keyboard at $rect plate ${current?.encode()}" }
                // 截图的时候键盘还在变高变矮：位置对不上，读到的不是上沿
                if (keyboardBounds() != rect || ledge() != ledge) {
                    scheduleSample(RETRY_MS)
                    return@post
                }
                if (sp.getInt(topKey, 0) != rect.top) sp.edit { putInt(topKey, rect.top) }
                when (r) {
                    HostColorService.Result.NotReady -> scheduleSample(RETRY_MS)
                    is HostColorService.Result.Sampled -> {
                        if (glass != null) learnBehind(pkg, r, theme.backgroundColor, glass)
                        if (ledge != null) learnGap(pkg, r.gap, r.plate)
                        edges = r.edges
                        keyboard()?.invalidate()
                        onSampled(pkg, key, r.plate, current)
                        keyboard()?.let { it.fadeGlassTo(glassAlpha(it.theme.backgroundColor)) }
                    }
                }
            }
        }
    }

    /**
     * 键盘弹出以后页面才从网络加载完，圆角外面补的颜色就过时了：晚一点再看一眼，只重涂两个角，不动键盘。
     * 每次弹出都看一次：按「连着几次没变」来省的话，浏览器里换个网页就补不上了
     */
    private fun lookAgain() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !windowVisible || pressing || choice != Choice.Auto) return
        val service = HostColorService.instance ?: return
        val pkg = currentPkg ?: return
        val key = plateKey(pkg)
        val view = keyboard() ?: return
        if (view.bumpMoving) return lookSoon()
        val theme = ThemeManager.activeTheme
        val rect = keyboardBounds() ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastShot < SHOT_INTERVAL_MS) {
            main.postDelayed(lateTask, lastShot + SHOT_INTERVAL_MS - now)
            return
        }
        lastShot = now
        val ledge = ledge()
        service.sampleAbove(rect, panelColor(theme, view.glass), view.glass, Glass.sheenTop(theme.isDark), view.glassSeams(), ledge) { r ->
            main.post {
                if (!windowVisible || pressing || currentPkg != pkg || plateKey(pkg) != key || keyboard() !== view || keyboardBounds() != rect || ledge() != ledge) return@post
                val plate = (r as? HostColorService.Result.Sampled)?.plate ?: return@post
                if (ledge != null) learnGap(pkg, r.gap, plate)
                edges = r.edges
                val changed = view.recolorCorners(plate)
                HostColorService.trace { "late ${plate.encode()} changed $changed" }
            }
        }
    }

    // 玻璃后面垫的不一定是页面：给键盘让位的应用露出来的是它的窗口底色，有时是黑的，透出来就发灰发脏。
    // 截图里正好有键盘自己的颜色，倒推出后面是什么，和面板差得越多玻璃就越浓，记下来下次直接用。

    /** 同一个应用里，有的页面给键盘让位、有的铺到键盘后面，垫着的颜色不一样，按输入框分开记 */
    private fun behindKey(pkg: String) = "behind|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}|$currentField"

    /** 没记过这个输入框时，用这个应用最近一次的 */
    private fun lastBehindKey(pkg: String) = "behind|$pkg|${if (ThemeManager.isSystemDark) "night" else "day"}"

    private fun learnBehind(pkg: String, r: HostColorService.Result.Sampled, panel: Int, glass: Float) {
        val own = r.own
        HostColorService.trace { "glass $glass own ${own?.let(Integer::toHexString)} panel ${Integer.toHexString(panel)} picture ${r.picture}" }
        val behind = when {
            r.picture -> PICTURE
            own == null -> return
            // 盖得太浓时倒推出来的全是误差，只看和记住的对不对得上。
            // 刚露面时应用可能还没让位，对不上要再看一次；还是对不上才忘掉，回到中间的浓度重新量
            glass >= 0.95f -> {
                val saved = savedBehind(pkg)
                val fits = saved != null && saved != PICTURE && PlateColor.near(own, PlateColor.blend(saved, panel, glass.toDouble()), 2)
                val again = behindDoubted
                behindDoubted = !fits && !again
                if (fits) return
                if (!again) return scheduleSample(SETTLE_MS)
                sp.edit {
                    remove(behindKey(pkg))
                    remove(lastBehindKey(pkg))
                }
                scheduleSample(SETTLE_MS)
                return
            }
            else -> PlateColor.behind(own, panel, glass)
        }
        sp.edit {
            if (!sp.contains(behindKey(pkg))) trim("behind|")
            putInt(behindKey(pkg), behind)
            putInt(lastBehindKey(pkg), behind)
        }
    }

    /**
     * 面板是 [panel] 时玻璃该多浓。
     * 能截图但还没量过的应用先盖浓，量完合适再变透：后面的颜色合得来，变透时看不出变化；反过来会先看到一下脏灰
     */
    fun glassAlpha(@ColorInt panel: Int): Float {
        val prefs = ThemeManager.prefs
        if (!prefs.glassAuto.getValue()) return Glass.manualAlpha(prefs.glassClear.getValue())
        // 悬浮时后面就是应用的画面，不是让位露出来的窗口底色，按标准的玻璃来，不用盖浓
        if (AppPrefs.getInstance().keyboard.floatingNow) return Glass.ALPHA
        val pkg = currentPkg
        if (!ThemeManager.prefs.followHostAppearance.getValue())
            return if (pkg != null && onBrand(pkg)) Glass.ALPHA_MAX else Glass.ALPHA
        if (pkg == null || ThemeManager.hostLook.plate == null)
            return if (ThemeManager.hostMismatch || pkg != null && onBrand(pkg)) Glass.ALPHA_MAX else Glass.ALPHA_UNSEEN
        // 后面就是壁纸、图片：玻璃本来就该透着它，盖浓了反而看不出是玻璃
        return when (val behind = savedBehind(pkg)) {
            null -> Glass.ALPHA_UNSEEN
            PICTURE -> Glass.ALPHA
            else -> PlateColor.glassAlpha(behind, panel, Glass.ALPHA, Glass.ALPHA_MAX)
        }
    }

    /** 有的应用每次给的输入框编号都不一样，别让记录越攒越多 */
    private fun SharedPreferences.Editor.trim(kind: String) {
        val saved = sp.all.keys.filter { it.startsWith(kind) }
        if (saved.size > MAX_PLATES) saved.take(saved.size / 2).forEach(::remove)
    }

    private fun savedBehind(pkg: String): Int? =
        listOf(behindKey(pkg), lastBehindKey(pkg)).firstOrNull(sp::contains)?.let { sp.getInt(it, PICTURE) }

    private fun onSampled(pkg: String, key: String, plate: Plate?, current: Plate?) {
        // 深浅反过来是最显眼的变化，截到一次弹窗、动画的中间画面就换，键盘会闪一下又变回来
        if (plate != null && PlateColor.isDark(plate.color, textDark) != ThemeManager.activeTheme.isDark && doubt?.near(plate) != true) {
            doubt = plate
            scheduleSample(RETRY_MS)
            return
        }
        doubt = null
        fresh = plate
        seen = plate != null
        if (plate != null) learnGuess(pkg, plate)
        val asRemembered = plate != null && savedPlate(pkg)?.near(plate) == true
        sp.edit {
            // 一次弹出会取好几次色，只有露面后的第一次算数
            if (!asRemembered) putInt(steadyKey(pkg), 0)
            else if (!counted) putInt(steadyKey(pkg), minOf(sp.getInt(steadyKey(pkg), 0) + 1, STEADY_TIMES))
            counted = true
            // 字色说是浅底、上沿却是黑的（或反过来）：多半是输入框的一圈描边，这次照用，但别带到下个页面
            if (plate == null || textDark?.let { PlateColor.readable(plate.color, it) } == false) {
                remove(key)
                remove(lastKey(pkg))
            } else {
                val value = plate.encode() + "|" + textRecord(pkg).orEmpty()
                putString(key, value)
                putString(lastKey(pkg), value)
            }
            if (plate != null && !sp.contains(key)) trim("edge|")
        }
        // 已经在打字了就不当场换，重建键盘会打断输入；下次弹出直接用
        if (touched) {
            if (plate != null) keyboard()?.recolorCorners(plate)
            return
        }
        if (plate != null && current != null && plate.near(current)) return
        if (plate == null && ThemeManager.hostLook.plate == null) return
        apply(lookFor(pkg))
        // 应用自己也可能还在变（面板展开、换色动画），再确认一次
        scheduleSample(SETTLE_MS)
    }

    private const val SHOT_INTERVAL_MS = 345L

    private const val STEADY_TIMES = 3

    /** 第一帧最多等截图这么久 */
    private const val HOLD_MS = 100L

    /** 弹出动画差不多走完的时间 */
    private const val SETTLE_MS = 350L
    private const val RETRY_MS = 150L

    /** 晚看的那一眼：多数页面这时已经加载完 */
    private const val LATE_MS = 1500L

    /** 打字停下来这么久再看 */
    private const val IDLE_MS = 700L

    /** 读法变了就换个名字，以前记的不再用 */
    private const val PAGE = "page3"

    private const val FIELD_TEXT = "text|"
    private const val SQUARE = "square|"

    /** 同一个应用里有的输入框说深、有的说浅 */
    internal const val MIXED = "mixed"

    /** 应用没有写明底色 */
    private const val UNDECLARED = 0

    /** 玻璃后面不是一个颜色，是真实画面。真的颜色都不透明，不会是 0 */
    private const val PICTURE = 0
    private const val SAMPLE_TRIES = 6
    private const val MAX_PLATES = 400
    internal const val GUESS_LINE = "line"
    internal const val GUESS_BOTTOM = "bottom"
    internal const val GUESS_NONE = "none"
}
