/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 同步设置向导。验证中继连通后再切换。
 */
package org.fcitx.fcitx5.android.ui.setup

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ifboard.Features
import org.fcitx.fcitx5.android.ifboard.IfboardSync
import org.fcitx.fcitx5.android.ifboard.SyncPlan
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipRelay
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync
import org.fcitx.fcitx5.android.ifboard.clipsync.JoinTicket
import org.fcitx.fcitx5.android.ifboard.clipsync.RelayDeployer
import org.fcitx.fcitx5.android.ifboard.clipsync.SyncInvite
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import org.fcitx.fcitx5.android.ui.common.showWarm
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class SyncSetupActivity : AppCompatActivity() {

    internal enum class Step { Start, Join, Method, Cloudflare, Address, SelfHosted, SelfHostedKey, Done }

    private lateinit var stack: ArrayList<Step>
    private lateinit var ui: GuideUi
    private lateinit var column: LinearLayout
    private lateinit var scroll: ScrollView

    /** 正在部署或测试时不响应重复点击 */
    private var busy = false

    /** 正在进行、可以按返回停下的等待；部署到一半不能停，这时是空的 */
    private var waiting: Job? = null

    /** 粘贴来的配对码。选好同步方式、连通之后才换上，中途退出时原来的配对不变 */
    private var pendingCode: String? = null
    private var verifiedServer: String? = null

    /** 扫码加入成功后，这个向导就做完了 */
    private val join = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) finish()
    }

    private val sp by lazy { PreferenceManager.getDefaultSharedPreferences(this) }
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private fun dp(v: Float) = WarmPaperUi.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Ifboard_Page)
        super.onCreate(savedInstanceState)
        WarmPaperUi.enableEdgeToEdge(this)
        ui = GuideUi(this)
        val toolbar = Toolbar(this).apply { elevation = 0f }
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(4f), dp(20f), dp(24f))
        }
        scroll = ScrollView(this).apply {
            clipToPadding = false
            // 旋转、分屏时本页不重建，宽度要跟着窗口重新量
            val frame = object : FrameLayout(context) {
                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                    column.layoutParams.width = minOf(MeasureSpec.getSize(widthSpec), dp(640f))
                    super.onMeasure(widthSpec, heightSpec)
                }
            }
            frame.addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
            addView(frame, ViewGroup.LayoutParams(-1, -2))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(WarmPaperUi.palette(context).canvas)
            addView(toolbar, LinearLayout.LayoutParams(-1, -2))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            toolbar.setPadding(bars.left, bars.top, bars.right, 0)
            scroll.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = ""
        WarmPaperUi.styleGlassToolbar(toolbar)
        onBackPressedDispatcher.addCallback(this) { back() }

        // 去浏览器建令牌时本页可能被系统回收，回来要停在原来那一步
        stack = restoreSteps(savedInstanceState?.getStringArrayList(STATE).orEmpty())
        if (stack.isEmpty()) stack += when (intent.getStringExtra(EXTRA_OPEN)) {
            OPEN_METHOD -> Step.Method
            OPEN_INVITE -> Step.Done
            OPEN_JOIN -> Step.Join
            OPEN_ADDRESS -> if (SyncPlan.method() == SyncPlan.Method.SelfHosted) Step.SelfHosted else Step.Address
            else -> Step.Start
        }
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE, stack.mapTo(ArrayList()) { it.name })
    }

    override fun onSupportNavigateUp(): Boolean {
        back()
        return true
    }

    private fun back() {
        if (busy) {
            waiting?.cancel() ?: toast("正在部署，请稍等")
            return
        }
        // 完成页往回只会回到已经做完的步骤，直接关掉
        if (stack.size <= 1 || stack.last() == Step.Done) return finish()
        stack.removeAt(stack.lastIndex)
        render()
    }

    /** 从设置页进来只改一项的，改完就回去 */
    private val quick get() = intent.getStringExtra(EXTRA_OPEN) == OPEN_ADDRESS

    private fun go(step: Step) {
        if (quick && step == Step.Done) {
            toast("已保存")
            return finish()
        }
        stack += step
        render()
    }

    private fun render() {
        column.removeAllViews()
        scroll.scrollTo(0, 0)
        when (stack.last()) {
            Step.Start -> start()
            Step.Join -> join()
            Step.Method -> method()
            Step.Cloudflare -> cloudflare()
            Step.Address, Step.SelfHosted -> address(stack.last() == Step.SelfHosted)
            Step.SelfHostedKey -> selfHostedKey(requireNotNull(verifiedServer))
            Step.Done -> done()
        }
    }

    // ---------------------------------------------------------------- 各步骤

    private fun start() {
        ui.heading(
            column, "同步设置",
            "让手机、电脑和平板互通剪贴板、词库和文件。大约要 5 分钟。"
        )
        if (ClipSync.isPaired()) {
            ui.card(column, "再加一台设备", "新设备扫一下二维码就能加入，也可以复制配对信息") { go(Step.Done) }
            ui.card(column, "修改同步方式", "现在用的是 ${SyncPlan.method().label}。换方式不会删掉已经填好的内容，配对信息也不变") { go(Step.Method) }
            ui.card(column, "加入别的设备", "改用另一台设备的配对信息，本机原来的配对会失效") { go(Step.Join) }
        } else {
            ui.card(column, "这是第一台设备", "从头设置。之后别的设备扫一下二维码就能加入") { go(Step.Method) }
            ui.card(column, "我已经在别的设备上设置过", "扫那台设备上的二维码，或者粘贴配对信息") { go(Step.Join) }
        }
    }

    private fun join() {
        ui.heading(
            column, "加入别的设备",
            "在已经设置好的设备上打开「同步与传输 → 同步设置向导 → 再加一台设备」，然后选一种办法。"
        )
        ui.card(column, "扫一扫", "扫那台设备上的二维码，不用打字。画面只在这台手机上认码，不保存") { join.launch(JoinActivity.scan(this)) }
        ui.card(column, "让那台手机来扫这台", "在这里显示二维码，用那台手机扫") { join.launch(JoinActivity.show(this, gives = false)) }
        ui.label(column, "也可以把那里的配对信息复制过来，粘贴到这里。只有 24 位配对码也行。")
        val edit = ui.edit(column, "配对信息", secret = true)
        pasteButton(edit)
        val status = ui.status(column)
        ui.button(column, "加入", primary = true) {
            if (JoinTicket.looksLike(edit.text.toString())) {
                join.launch(JoinActivity.ticket(this, edit.text.toString()))
                return@button
            }
            val info = SyncInvite.parse(edit.text.toString())
            if (info == null && SyncInvite.isDeviceId(edit.text.toString())) {
                ui.show(status, "这是设备号，不是配对信息。请在那台设备上点「复制配对信息」，再粘贴到这里", error = true)
            } else if (info == null) {
                ui.show(status, "内容不对。应该是 24 位字母和数字，后面可能还带着 @ 和一个网址", error = true)
            } else {
                val relay = info.relay
                if (relay != null) run(status) {
                    ui.show(status, "正在连接…")
                    val up = withContext(Dispatchers.IO) { RelayDeployer("", ByteArray(0), http).isUp(relay) }
                    check(up) { "连不上配对信息里的中转地址，什么都没有改。检查网络后再试一次" }
                    pendingCode = info.code
                    use(if (SyncInvite.isSelfHosted(relay)) SyncPlan.Method.SelfHosted else SyncPlan.Method.Cloudflare, relay)
                    go(Step.Done)
                } else if (ClipSync.isPaired() && intent.getStringExtra(EXTRA_OPEN) == OPEN_JOIN) {
                    // 从设置页进来只换配对码的，同步方式不用再选一遍
                    val fp = ClipSync.setPairingCode(info.code)
                    toast("已配对，钥匙指纹 $fp：请核对其他设备上的指纹是否相同", long = true)
                    finish()
                } else {
                    pendingCode = info.code
                    go(Step.Method)
                }
            }
        }
    }

    private fun method() {
        val now = SyncPlan.method().takeIf { ClipSync.isPaired() }
        ui.heading(column, "用什么来同步？", "以后可以换。中继连通后才会切换。")
        fun option(m: SyncPlan.Method, title: String, note: String, onClick: () -> Unit) {
            val card = ui.card(column, if (m == now) "$title · 正在用" else title, note, onClick)
            if (m == now) ui.select(card, true)
        }
        option(
            SyncPlan.Method.Cloudflare, "Cloudflare（推荐）",
            "复制后一两秒就到其他设备，词库和设置也走这里。用你自己的免费账号，下一步教你开通"
        ) {
            // 以前填过地址的，直接检查那个地址就行
            go(if (SyncPlan.relayFilled()) Step.Address else Step.Cloudflare)
        }
        option(
            SyncPlan.Method.SelfHosted, "自建中继服务器",
            "使用自己部署的 Ifboard 中继，跨网络同步剪贴板、词库、设置和文件"
        ) { go(Step.SelfHosted) }
        option(
            SyncPlan.Method.Lan, "只在同一个 Wi-Fi 里用",
            "不用注册任何账号。剪贴板和文件能互通，词库不同步"
        ) {
            use(SyncPlan.Method.Lan)
            go(Step.Done)
        }
    }

    private fun cloudflare() {
        ui.heading(column, "开通 Cloudflare 中转", "按顺序做三步。免费套餐就够用。")
        ui.card(column, "1. 注册或登录 Cloudflare", "点这里打开网页。已经有账号就直接登录") {
            open(RelayDeployer.SIGN_UP_URL)
        }
        ui.card(
            column, "2. 创建令牌",
            "点这里打开，权限已经替你选好。在页面底部继续，创建令牌，然后复制它"
        ) { open(RelayDeployer.TOKEN_URL) }
        ui.label(column, "3. 回到这里，粘贴令牌")
        val edit = ui.edit(column, "令牌", secret = true)
        pasteButton(edit)
        val status = ui.status(column)
        ui.show(status, "令牌只在这次部署时使用，不会保存。")
        ui.button(column, "开始部署", primary = true) { deploy(edit, status) }
        ui.button(column, "我已经有中转地址", primary = false) { if (!busy) go(Step.Address) }
    }

    private fun deploy(edit: EditText, status: TextView) {
        val token = edit.text.toString().trim()
        if (token.length < 20) {
            ui.show(status, "请先粘贴第 2 步复制的令牌", error = true)
            return
        }
        run(status, canStop = false) {
            val url = withContext(Dispatchers.IO) {
                val script = assets.open(RelayDeployer.ASSET).use { it.readBytes() }
                val deployer = RelayDeployer(token, script, http)
                val accounts = deployer.accounts()
                val account = if (accounts.size == 1) accounts[0] else withContext(Dispatchers.Main) { pick(accounts) }
                deployer.deploy(account) { runOnUiThread { ui.show(status, it) } }
            }
            use(SyncPlan.Method.Cloudflare, url)
            edit.setText("")
            forgetClip(token)
            ui.show(status, "部署好了，正在等新地址生效…（按返回可以不等）")
            val probe = lifecycleScope.async { waitUntilUp(url) }
            waiting = probe
            probe.join()
            if (probe.isCancelled || !probe.await()) toast("中转已经部署好，新地址可能要几分钟才生效", long = true)
            go(Step.Done)
        }
    }

    private suspend fun pick(accounts: List<RelayDeployer.Account>): RelayDeployer.Account =
        suspendCancellableCoroutine { c ->
            val dialog = AlertDialog.Builder(this)
                .setTitle("部署到哪个账号？")
                .setItems(accounts.map { it.name }.toTypedArray()) { _, i -> c.resume(accounts[i]) }
                .setOnCancelListener { c.cancel() }
                .create()
            c.invokeOnCancellation { runOnUiThread { runCatching { dialog.dismiss() } } }
            dialog.showWarm()
        }

    private suspend fun waitUntilUp(url: String): Boolean {
        val probe = RelayDeployer("", ByteArray(0), http)
        repeat(12) {
            if (withContext(Dispatchers.IO) { probe.isUp(url) }) return true
            delay(5000)
        }
        return false
    }

    private fun address(selfHosted: Boolean) {
        val key = if (selfHosted) ClipSync.PREF_SELF_HOSTED_URL else ClipSync.PREF_RELAY_URL
        val saved = sp.getString(key, null).orEmpty()
        ui.heading(
            column, if (selfHosted) "自建中继服务器" else "填写中转地址",
            if (selfHosted) "只填服务器域名，例如 relay.example.com。默认使用 HTTPS，验证通过后再填写访问密钥。"
            else "填已经部署好的地址，例如 https://ifboard-relay.xxx.workers.dev"
        )
        if (!selfHosted && saved.isNotBlank()) ui.label(column, "上次填的地址还留着，点下面的按钮就能接着用。")
        val value = if (selfHosted) verifiedServer ?: saved.substringBefore("/ifboard/") else saved
        val edit = ui.edit(column, if (selfHosted) "服务器域名" else "https://", value)
        if (selfHosted) pasteButton(edit)
        val status = ui.status(column)
        ui.button(column, if (selfHosted) "验证服务器" else "检查并使用", primary = true) {
            val raw = edit.text.toString().trim().trimEnd('/')
            val url = if (selfHosted) SyncInvite.serverOrigin(raw) else ClipRelay.normalize(raw)?.let { ClipRelay.web(it) }
            if (url == null || SyncInvite.isSelfHosted(url)) {
                ui.show(status, if (selfHosted) "请只填写服务器域名，可带端口，不要附加路径或密钥。公网服务器必须用 HTTPS" else "请检查中继地址和所选同步方式", error = true)
            } else run(status) {
                ui.show(status, "正在检查…")
                val up = withContext(Dispatchers.IO) { RelayDeployer("", ByteArray(0), http).isUp(url, serverOnly = selfHosted) }
                if (edit.text.toString().trim().trimEnd('/') != raw) {
                    ui.show(status, "地址已变更，请重新验证")
                    return@run
                }
                check(up) { if (selfHosted) "未能验证 Ifboard 中继，请检查域名、网络和服务器版本" else "连不上这个地址，或者它不是 Ifboard 的中转" }

                if (selfHosted) {
                    verifiedServer = url
                    go(Step.SelfHostedKey)
                } else {
                    use(SyncPlan.Method.Cloudflare, url)
                    go(Step.Done)
                }
            }
        }
        if (!selfHosted && saved.isNotBlank()) ui.button(column, "重新开通一个", primary = false) { if (!busy) go(Step.Cloudflare) }
    }

    private fun selfHostedKey(server: String) {
        val saved = sp.getString(ClipSync.PREF_SELF_HOSTED_URL, null).orEmpty().trimEnd('/')
        val savedKey = if (saved.substringBefore("/ifboard/") == server) saved.substringAfter("/ifboard/", "") else ""
        ui.heading(column, "填写访问密钥", "已验证 $server。请输入服务器上的 IFBOARD_KEY 值，密钥验证通过后才会保存。")
        val edit = ui.edit(column, if (savedKey.isEmpty()) "访问密钥" else "留空使用此服务器已保存的密钥", secret = true).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        pasteButton(edit)
        val status = ui.status(column)
        ui.button(column, "验证密钥并保存", primary = true) {
            val raw = edit.text.toString().trim()
            val url = SyncInvite.selfHostedUrl(server, raw.ifEmpty { savedKey })
            if (url == null) {
                ui.show(status, "请输入 64 位访问密钥，只包含数字和小写字母 a 到 f", error = true)
            } else run(status) {
                ui.show(status, "正在验证密钥…")
                val up = withContext(Dispatchers.IO) { RelayDeployer("", ByteArray(0), http).isUp(url) }
                check(edit.text.toString().trim() == raw) { "密钥已变更，请重新验证" }
                check(up) { "密钥验证失败，请检查密钥和网络。原配置未更改" }

                edit.text.clear()
                use(SyncPlan.Method.SelfHosted, url)
                go(Step.Done)
            }
        }
    }

    private fun done() {
        val main = SyncPlan.method()
        ui.heading(column, "设置好了", "同步方式：${main.label}")
        ClipSync.pairingCode()?.let { code ->
            val invite = SyncInvite.format(code, ClipSync.relayUrl()?.let { ClipRelay.web(it) })
            ui.label(column, "再加一台设备")
            ui.card(column, "显示二维码", "新手机扫一下就能加入，扫完还能把设置搬过去") { startActivity(JoinActivity.show(this, gives = true)) }
            ui.card(column, "扫一扫", "新电脑、新手机上也能显示二维码，用这台来扫") { startActivity(JoinActivity.scan(this)) }
            ui.label(column, "扫不了的，在新设备上打开 Ifboard 的同步设置向导，选「我已经在别的设备上设置过」，粘贴下面的配对信息。")
            ui.card(column, "配对信息", invite)
            ui.button(column, "复制配对信息", primary = true) { copySecret(this, invite) }
            ui.label(column, "拿到它的人能看到你同步的内容，只发给自己的设备。")
        }
        ui.label(column, "要同步什么")
        ui.toggle(column, "剪贴板", "复制的文字和图片互通", ClipSync.isEnabled()) { ClipSync.setEnabled(it) }
        if (IfboardSync.configured()) {
            ui.toggle(column, "自动同步词库和设置", "默认每天一次，时间和次数可以在「同步与传输」里改", sp.getBoolean("ifb_auto_sync_daily", true)) {
                sp.edit { putBoolean("ifb_auto_sync_daily", it) }
            }
        }
        ui.toggle(column, "文件传输", "关闭后不收发文件，菜单里也不再显示", Features.transferEnabled) {
            sp.edit { putBoolean(Features.PREF_TRANSFER, it) }
            Features.applyShareTarget()
        }
        ui.button(column, "完成", primary = true) { finish() }
    }

    // ---------------------------------------------------------------- 小工具

    private fun run(status: TextView, canStop: Boolean = true, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: CancellationException) {
                ui.show(status, "已取消")
            } catch (e: Exception) {
                ui.show(status, e.message ?: "出错了，请再试一次", error = true)
            } finally {
                busy = false
                waiting = null
            }
        }
        waiting = job.takeIf { canStop }
        job.start()
    }

    private fun pairIfNeeded() {
        if (!ClipSync.isPaired()) ClipSync.generatePairing()
    }

    /** 切换方式时保留另一种中继的地址。 */
    private fun use(m: SyncPlan.Method, relay: String? = null) {
        pendingCode?.let { ClipSync.setPairingCode(it) }
        pendingCode = null
        pairIfNeeded()
        if (relay != null) sp.edit {
            putString(if (m == SyncPlan.Method.SelfHosted) ClipSync.PREF_SELF_HOSTED_URL else ClipSync.PREF_RELAY_URL, relay)
        }
        SyncPlan.setMethod(m)
        if (!Features.syncEnabled) Features.setSyncEnabled(true)
        ClipSync.onRelayConfigChanged()
        ClipSync.setEnabled(true)
    }

    private val clipboard get() = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

    private fun pasteButton(edit: EditText) {
        ui.button(column, "粘贴", primary = false) {
            val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (text.isNullOrEmpty()) toast("剪贴板是空的") else edit.setText(text)
        }
    }

    /** 用完的令牌不留在剪贴板和剪贴板历史里 */
    private fun forgetClip(text: String) {
        runCatching {
            val now = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
            if (now == text && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            org.fcitx.fcitx5.android.data.clipboard.ClipboardManager.forget(text)
        }
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast("没有找到浏览器") }
    }

    private fun toast(text: String, long: Boolean = false) =
        Toast.makeText(this, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    companion object {
        private const val STATE = "steps"
        const val EXTRA_OPEN = "open"
        const val OPEN_METHOD = "method"
        const val OPEN_INVITE = "invite"
        const val OPEN_JOIN = "join"
        const val OPEN_ADDRESS = "address"

        internal fun restoreSteps(saved: List<String>): ArrayList<Step> {
            // 域名验证结果只保存在内存中，恢复时跳过密钥页和旧版已移除的页面。
            val steps = saved.mapNotNullTo(ArrayList()) { key -> Step.entries.firstOrNull { it.name == key } }
            steps.remove(Step.SelfHostedKey)

            // 配对码不写进系统的页面存档，配对尚未完成时回到粘贴那一步。
            val join = steps.indexOf(Step.Join)
            if (join >= 0 && steps.last() in listOf(Step.Method, Step.Cloudflare, Step.Address, Step.SelfHosted)) {
                steps.subList(join + 1, steps.size).clear()
            }

            return steps
        }

        /** 复制配对信息：标成敏感内容，系统不显示预览，剪贴板历史和同步也不收 */
        internal fun copySecret(ctx: android.content.Context, text: String) {
            val clip = ClipData.newPlainText("Ifboard", text)
            clip.description.extras = PersistableBundle().apply {
                putBoolean(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ClipDescription.EXTRA_IS_SENSITIVE
                    else "android.content.extra.IS_SENSITIVE", true
                )
            }
            (ctx.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show()
        }

        fun intent(ctx: android.content.Context, open: String? = null): Intent =
            Intent(ctx, SyncSetupActivity::class.java).apply { if (open != null) putExtra(EXTRA_OPEN, open) }
    }
}
