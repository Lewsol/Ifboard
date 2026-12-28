/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 扫码配对。显示二维码或扫别人的，连上以后由有配对信息的那台点「允许」，再问要不要把设置搬过来。
 */
package org.fcitx.fcitx5.android.ui.setup

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.zxing.common.BitMatrix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.UserDataManager
import org.fcitx.fcitx5.android.ifboard.Features
import org.fcitx.fcitx5.android.ifboard.IfboardHttp
import org.fcitx.fcitx5.android.ifboard.MoveSettings
import org.fcitx.fcitx5.android.ifboard.SyncPlan
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipRelay
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync
import org.fcitx.fcitx5.android.ifboard.clipsync.CloudDrive
import org.fcitx.fcitx5.android.ifboard.clipsync.JoinFlow
import org.fcitx.fcitx5.android.ifboard.clipsync.JoinLink
import org.fcitx.fcitx5.android.ifboard.clipsync.JoinSession
import org.fcitx.fcitx5.android.ifboard.clipsync.JoinTicket
import org.fcitx.fcitx5.android.ifboard.clipsync.PairingCode
import org.fcitx.fcitx5.android.ifboard.clipsync.RelayDeployer
import org.fcitx.fcitx5.android.ifboard.clipsync.SyncInvite
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import org.fcitx.fcitx5.android.ui.common.showWarm
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.toast
import timber.log.Timber
import java.io.File
import java.io.IOException

class JoinActivity : AppCompatActivity() {

    private lateinit var ui: GuideUi
    private lateinit var column: LinearLayout
    private lateinit var scroll: ScrollView
    private var scan: ScanView? = null
    private var work: Job? = null
    private var session: JoinSession? = null
    /** 正在换设置：这时退出会留下换到一半的 */
    private var locked = false

    private val sp by lazy { PreferenceManager.getDefaultSharedPreferences(this) }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) scanPage() else noCamera()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Ifboard_Page)
        super.onCreate(savedInstanceState)
        WarmPaperUi.enableEdgeToEdge(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ui = GuideUi(this)
        val toolbar = Toolbar(this).apply { elevation = 0f }
        column = GuideColumn(this)
        scroll = ScrollView(this).apply {
            clipToPadding = false
            addView(column, ViewGroup.LayoutParams(-1, -2))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(WarmPaperUi.palette(context).canvas)
            addView(toolbar, LinearLayout.LayoutParams(-1, -2))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            toolbar.setPadding(bars.left, bars.top, bars.right, 0)
            scroll.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = ""
        WarmPaperUi.styleGlassToolbar(toolbar)
        onBackPressedDispatcher.addCallback(this) { leave() }

        val text = intent.getStringExtra(EXTRA_TICKET)
        when {
            text != null -> onScanned(text, fromCamera = false)
            intent.getBooleanExtra(EXTRA_SHOW, false) -> {
                val gives = intent.getBooleanExtra(EXTRA_GIVES, true)
                if (!gives && ClipSync.isPaired()) confirmReplace { showPage(gives = false) }
                else showPage(gives = gives && ClipSync.isPaired())
            }
            hasCamera() -> scanPage()
            else -> askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        leave()
        return true
    }

    override fun onResume() {
        super.onResume()
        if (hasCamera()) scan?.start()
    }

    override fun onPause() {
        scan?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        session?.close()
        super.onDestroy()
    }

    private fun leave() {
        if (locked) return toast("正在换上设置，请等一下")
        finish()
    }

    private fun page(title: String, note: String) {
        scan?.stop()
        scan = null
        column.removeAllViews()
        scroll.scrollTo(0, 0)
        ui.heading(column, title, note)
    }

    // ---------------------------------------------------------------- 扫码

    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun noCamera() {
        page("没有相机权限", "扫码要用相机，画面只在这台手机上认码，不会保存。也可以返回上一页，改用粘贴。")
        ui.button(column, "再试一次", primary = true) {
            // 系统不再弹窗的，只能去设置里开
            if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) askCamera.launch(Manifest.permission.CAMERA)
            else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        ui.button(column, "已经允许了，开始扫码", primary = false) { if (hasCamera()) scanPage() else toast("还没有相机权限") }
    }

    private lateinit var status: TextView

    private fun scanPage() {
        page("扫一扫", "对准另一台设备上 Ifboard 显示的二维码。")
        val v = ScanView(this, onCode = { onScanned(it, fromCamera = true) }, onError = { ui.show(status, it, error = true) })
        column.addView(v, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        status = ui.status(column)
        ui.show(status, "二维码在那台设备的「同步设置向导」里：已经设置好的选「再加一台设备」，新设备选「我已经在别的设备上设置过」。")
        scan = v
        v.start()
    }

    private fun onScanned(text: String, fromCamera: Boolean) {
        fun wrong(why: String) {
            if (fromCamera) {
                ui.show(status, why, error = true)
                column.postDelayed({ scan?.again() }, 1500)
            } else failed(why)
        }
        when (val p = JoinTicket.parse(text)) {
            is JoinTicket.Parsed.Ok -> {
                val t = p.ticket
                when {
                    // 差十分钟以上才不试：两台设备的钟可能不一样准
                    t.expired(System.currentTimeMillis() - 10 * 60_000) -> wrong(EXPIRED)
                    !t.gives && !ClipSync.isPaired() -> wrong("两台设备都还没有设置过同步。先在其中一台上选「这是第一台设备」，设置好再扫码")
                    t.gives && ClipSync.isPaired() -> confirmReplace { connect(t) }
                    else -> connect(t)
                }
            }
            JoinTicket.Parsed.TooNew -> wrong("那台设备的 Ifboard 版本更新，这台要先升级")
            JoinTicket.Parsed.Broken ->
                wrong(if (SyncInvite.parse(text) != null) "这是配对信息，不是二维码里的内容。请返回上一页，粘贴到「配对信息」里" else "这不是 Ifboard 的二维码")
        }
    }

    private fun confirmReplace(onYes: () -> Unit) {
        scan?.stop()
        AlertDialog.Builder(this)
            .setTitle("换成那台设备的配对？")
            .setMessage("这台已经配对过了。继续的话，会改用那台设备的配对信息，和原来那些设备的同步会断开。")
            .setPositiveButton("继续") { _, _ -> onYes() }
            .setNegativeButton("取消") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()
            .showWarm()
    }

    private fun connect(t: JoinTicket) {
        page("正在连接…", "两台设备要在同一个 Wi-Fi 里，或者已经在用 Cloudflare 中转。")
        go {
            val s = JoinLink.connect(t, JoinFlow.hello(ClipSync.deviceLabel()))
                ?: return@go failed(if (t.expired(System.currentTimeMillis())) EXPIRED else UNREACHABLE)
            session = s
            if (t.gives) joinPeer(s) else givePeer(s)
        }
    }

    // ---------------------------------------------------------------- 显示二维码

    private fun showPage(gives: Boolean) {
        page(
            if (gives) "让新设备扫这个码" else "用设置好的手机扫这个码",
            if (gives) "在新手机上打开 Ifboard 的「同步设置向导」，选「我已经在别的设备上设置过」，再点「扫一扫」。"
            else "在已经设置好的手机上打开 Ifboard 的「同步设置向导」，选「再加一台设备」，再点「扫一扫」。"
        )
        val me = JoinFlow.hello(ClipSync.deviceLabel())
        // 只有免费中转的地址能放进二维码；自建中继的地址里有访问密钥
        val relay = ClipSync.relayUrl()?.let { ClipRelay.web(it) }
            ?.takeIf { gives && it.startsWith("https://") && !SyncInvite.isSelfHosted(it) }
        go {
            val host = withContext(Dispatchers.IO) { JoinLink.Host(PairingCode.generate(), gives, me, relay) }
            val ticket = host.ticket()
            if (ticket.lan.isEmpty() && relay == null) {
                host.close()
                return@go failed("这台设备没有连上 Wi-Fi。连到和另一台设备同一个 Wi-Fi 再试")
            }
            val text = ticket.text()
            val qr = QrView(this@JoinActivity, QrCode.encode(text))
            column.addView(qr, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
            val left = ui.label(column, "").apply { gravity = Gravity.CENTER }
            ui.label(column, "这个码能让别的设备加入你的同步，别截图发给别人。用过一次、过了 5 分钟或离开这一页，它就作废。")
            ui.button(column, "复制，粘贴到另一台设备", primary = false) { SyncSetupActivity.copySecret(this@JoinActivity, text) }
            val clock = launch {
                for (sec in JoinTicket.VALID_MIN * 60 downTo 0) {
                    left.text = "还有 %d:%02d".format(sec / 60, sec % 60)
                    delay(1000)
                }
            }
            val s = host.await()
            clock.cancel()
            if (s == null) {
                page("这个码已经作废", "为了安全，二维码只在 5 分钟里有效。")
                ui.button(column, "换一个码", primary = true) { showPage(gives) }
                return@go
            }
            session = s
            if (gives) givePeer(s) else joinPeer(s)
        }
    }

    // ---------------------------------------------------------------- 给配对信息

    private suspend fun givePeer(s: JoinSession) {
        val answer = CompletableDeferred<Boolean>()
        page("让「${s.peerName}」加入？", "允许以后，它能看到你同步的剪贴板、词库和文件。")
        ui.card(column, "核对数字  ${s.code}", "那台设备上显示的数字应该一样。不一样，或者不是你自己的设备，就不要允许。")
        ui.button(column, "允许", primary = true) { answer.complete(true) }
        ui.button(column, "不允许", primary = false) { answer.complete(false) }
        val ok = kotlinx.coroutines.withTimeoutOrNull(JoinFlow.DECIDE_MS) { answer.await() } == true
        val code = ClipSync.pairingCode()
        if (!ok || code == null) {
            JoinFlow.deny(s)
            return finish()
        }
        page("正在加入…", "")
        val relay = ClipSync.relayUrl()?.let { ClipRelay.web(it) }
        val joined = try {
            JoinFlow.allow(s, JoinFlow.Invite(code, relay, SyncPlan.method().key))
        } catch (e: IOException) {
            Timber.w(e, "lost while joining")
            s.close()
            // 配对信息可能已经送到，只是回话没收到
            page("连接断开了", "「${s.peerName}」可能已经加入，看那台设备上的提示。没有加入的话，再来一次。")
            ui.button(column, "关闭", primary = true) { finish() }
            return
        }
        if (!joined) {
            s.close()
            return failed("「${s.peerName}」没有加入成功，原因看那台设备上的提示")
        }
        page("「${s.peerName}」已经加入", "它会问要不要把这台的设置搬过去。选好之前，先别关掉这一页。")
        val st = ui.status(column)
        val moved = JoinFlow.serve(
            s,
            build = { kind, limit -> MoveSettings.pack(this, full = kind == JoinFlow.FULL, limit = limit) },
            onProgress = { p -> runOnUiThread { ui.show(st, if (p == 0) "正在整理设置和词库…" else "正在搬过去 $p%") } }
        )
        page("好了", if (moved) "设置已经搬到「${s.peerName}」。" else "「${s.peerName}」已经加入同步。")
        ui.button(column, "完成", primary = true) { finish() }
    }

    // ---------------------------------------------------------------- 加入

    private suspend fun joinPeer(s: JoinSession) {
        page("等「${s.peerName}」点「允许」", "请看那台设备的屏幕。")
        ui.card(column, "核对数字  ${s.code}", "两边显示的数字应该一样。")
        val invite = JoinFlow.awaitInvite(s) ?: return s.close().also { failed("那台设备没有允许加入") }
        page("正在加入…", "")
        val login = try {
            accept(invite)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            runCatching { JoinFlow.joined(s, false) }
            s.close()
            return failed(e.message ?: "没有加入成功，什么都没有改")
        }
        setResult(RESULT_OK)
        try {
            JoinFlow.joined(s, true)
        } catch (e: IOException) {
            Timber.w(e, "lost after joining")
            s.close()
            return done(login, "这台已经加入同步，但和「${s.peerName}」的连接断开了，设置没有搬过来。", "想搬设置的话，可以在那台设备上备份，再到这台恢复。")
        }
        askMove(s, login)
    }

    /** 换上配对信息。返回还要在这台上登录的同步方式 */
    private suspend fun accept(i: JoinFlow.Invite): SyncPlan.Method? {
        val method = SyncPlan.Method.of(i.method) ?: SyncPlan.Method.Lan
        if (method.isRelay) {
            val relay = checkNotNull(i.relay) { "那台设备没有给中转地址，什么都没有改" }
            val up = withContext(Dispatchers.IO) { RelayDeployer("", ByteArray(0), IfboardHttp.shared).isUp(relay) }
            check(up) { "这台设备连不上中转地址，什么都没有改。检查网络后再试一次" }
            sp.edit { putString(if (method == SyncPlan.Method.SelfHosted) ClipSync.PREF_SELF_HOSTED_URL else ClipSync.PREF_RELAY_URL, relay) }
        }
        if (ClipSync.pairingCode() != i.code) ClipSync.setPairingCode(i.code)
        val ready = loggedIn(method)
        SyncPlan.setMethod(if (ready) method else SyncPlan.Method.Lan)
        if (!Features.syncEnabled) Features.setSyncEnabled(true)
        ClipSync.onRelayConfigChanged()
        ClipSync.setEnabled(true)
        return method.takeIf { !ready }
    }

    private suspend fun askMove(s: JoinSession, login: SyncPlan.Method?) {
        val full = s.peerPlat == "android"
        val answer = CompletableDeferred<Boolean>()
        page(
            "已经加入", "要把「${s.peerName}」上的设置也搬过来吗？只搬这一次，以后各用各的。"
        )
        ui.card(
            column, "会搬过来",
            if (full) "全部设置、主题、词库、短语和剪贴板历史。会换掉这台现在的，换之前自动存一份，不满意可以换回来。换好后 Ifboard 会重新打开。"
            else "模糊音、全拼还是双拼、主色、自动同步的时间，还有学过的词、短语和个人补全词条。词是加进来的，这台原来的词还在。搬之前自动存一份，不满意可以换回来。"
        )
        val st = ui.status(column)
        val yes = ui.button(column, "搬过来", primary = true) { answer.complete(true) }
        val no = ui.button(column, "不用", primary = false) { answer.complete(false) }
        if (!answer.await()) {
            JoinFlow.bye(s)
            return done(login, "这台已经加入同步。")
        }
        yes.visibility = View.GONE
        no.visibility = View.GONE
        ui.show(st, "那台设备正在整理设置和词库，可能要一会儿…")
        val file = File.createTempFile("ifb-got", ".zip", cacheDir)
        try {
            withContext(Dispatchers.IO) {
                JoinFlow.fetch(s, if (full) JoinFlow.FULL else JoinFlow.SHARED, file) { p -> runOnUiThread { ui.show(st, "正在搬过来 $p%") } }
            }
            JoinFlow.bye(s)
            ui.show(st, "正在换上，请不要关掉…")
            locked = true
            if (full) {
                // 换完要重新打开应用，这一页就没了：先记下，打开以后再提醒
                login?.let { loginFile(this).writeText(it.key) }
                return replaceAll(file)
            }
            // 开始换了就要做完，不能因为这一页被系统重建而停在一半
            val left = withContext(NonCancellable) { MoveSettings.apply(this@JoinActivity, file) }
            done(
                login, if (left.isEmpty()) "设置已经搬过来了。" else "设置已经搬过来，除了：${left.joinToString("、")}。",
                "不满意的话，在「备份与恢复」里点「换回恢复之前的样子」。"
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.w(e, "move settings failed")
            loginFile(this).delete() // 下面当场就提醒了
            s.close()
            if (e is MoveSettings.Halfway) done(
                login, "这台已经加入同步，但设置只搬了一部分：${e.message}。",
                "想回到搬之前的样子，在「备份与恢复」里点「换回恢复之前的样子」。"
            )
            else done(login, "这台已经加入同步，但设置没有搬过来：${e.message ?: "出错了"}。", "可以在那台设备上备份，再到这台恢复。")
        } finally {
            locked = false
            file.delete()
        }
    }

    /** 整份换上，和「从文件恢复」一样要重新打开应用。开始了就要做完，不能停在换到一半的样子 */
    private suspend fun replaceAll(file: File) = withContext(NonCancellable) {
        val app = applicationContext
        withContext(Dispatchers.IO) {
            // 恢复时直接读设置文件，刚换上的配对信息要先写到盘上
            sp.edit().commit()
            FcitxDaemon.stopForRestore()
            try {
                UserDataManager.import(file.inputStream()).getOrThrow()
            } catch (e: UserDataManager.HalfwayException) {
                file.delete()
                AppUtil.showRestartNotification(app)
                withContext(Dispatchers.Main) { app.toast(e.message.orEmpty()) }
                delay(2000)
                AppUtil.exit()
            } catch (e: Exception) {
                FcitxDaemon.startFcitx()
                throw e
            }
            file.delete()
        }
        AppUtil.showRestartNotification(app)
        app.toast("设置已经搬过来，正在重新打开")
        delay(600)
        AppUtil.exit()
    }

    private fun done(login: SyncPlan.Method?, text: String, more: String = "") {
        loginFile(this).delete() // 下面就有登录按钮，不用再提醒
        page("好了", listOf(text, more).filter { it.isNotEmpty() }.joinToString("\n"))
        if (login != null) {
            ui.label(column, loginHint(login))
            ui.button(column, "登录 ${login.label}", primary = true) {
                startActivity(loginIntent(this, login))
                finish()
            }
        }
        ui.button(column, if (login != null) "以后再说" else "完成", primary = login == null) { finish() }
    }

    // ---------------------------------------------------------------- 小工具

    private fun failed(why: String) {
        page("没有连上", why)
        if (intent.getStringExtra(EXTRA_TICKET) == null && !intent.getBooleanExtra(EXTRA_SHOW, false))
            ui.button(column, "重新扫码", primary = true) { scanPage() }
        ui.button(column, "关闭", primary = false) { finish() }
    }

    private fun go(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        work?.cancel()
        work = lifecycleScope.launch {
            try {
                block()
            } catch (e: IOException) {
                Timber.w(e, "join failed")
                session?.close()
                failed((e as? JoinFlow.Lost)?.let { "和那台设备的连接断开了，请重新来一次" } ?: "连接出错了，请重新来一次")
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /** 白底黑码，深色模式也一样，不然有的相机认不出 */
    @SuppressLint("ViewConstructor")
    private class QrView(ctx: Context, private val m: BitMatrix) : FrameLayout(ctx) {
        private val ink = Paint().apply { color = Color.BLACK }

        init {
            background = GradientDrawable().apply {
                cornerRadius = WarmPaperUi.dpf(ctx, 24f)
                setColor(Color.WHITE)
            }
            contentDescription = "配对二维码"
            setWillNotDraw(false)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val side = MeasureSpec.makeMeasureSpec(minOf(MeasureSpec.getSize(widthMeasureSpec), WarmPaperUi.dp(context, 300f)), MeasureSpec.EXACTLY)
            super.onMeasure(side, side)
        }

        override fun onDraw(canvas: Canvas) {
            // 四周留 4 格白边；每格取整数像素，边缘才清楚
            val cell = width / (m.width + 8)
            val off = (width - cell * m.width) / 2
            for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) {
                canvas.drawRect((off + x * cell).toFloat(), (off + y * cell).toFloat(), (off + (x + 1) * cell).toFloat(), (off + (y + 1) * cell).toFloat(), ink)
            }
        }
    }

    companion object {
        private const val EXTRA_SHOW = "show"
        private const val EXTRA_GIVES = "gives"
        private const val EXTRA_TICKET = "ticket"
        private const val EXPIRED = "这个二维码已经过期。请在那台设备上点「换一个码」"
        private const val UNREACHABLE = "连不上那台设备。可能是二维码已经用过或过期，也可能两台设备不在同一个 Wi-Fi。" +
            "有的 Wi-Fi（酒店、公司、访客网络）不让设备互相连接，这时请改用粘贴配对信息"

        private fun loggedIn(m: SyncPlan.Method) = when (m) {
            SyncPlan.Method.WebDav -> SyncPlan.webdavFilled()
            SyncPlan.Method.OneDrive -> CloudDrive.isLoggedIn()
            else -> true
        }

        fun loginHint(m: SyncPlan.Method) = "那台设备用的是 ${m.label}。在这台上也登录同一个账号，不在同一个 Wi-Fi 时才能同步。"

        fun loginIntent(ctx: Context, m: SyncPlan.Method): Intent =
            SyncSetupActivity.intent(ctx, if (m == SyncPlan.Method.OneDrive) SyncSetupActivity.OPEN_ONEDRIVE else SyncSetupActivity.OPEN_WEBDAV)

        /** 设置会整份换掉，所以不记在设置里 */
        private fun loginFile(ctx: Context) = File(ctx.filesDir, "join_login.txt")

        /** 整份搬完设置、重新打开应用以后，还要在这台上登录的同步方式。只说一次 */
        fun takeLogin(ctx: Context): SyncPlan.Method? {
            val f = loginFile(ctx)
            if (!f.isFile) return null
            val m = runCatching { SyncPlan.Method.of(f.readText().trim()) }.getOrNull()
            f.delete()
            return m?.takeIf { !loggedIn(it) }
        }

        fun scan(ctx: Context) = Intent(ctx, JoinActivity::class.java)

        /** [gives]：这台给配对信息；false 是这台想加入 */
        fun show(ctx: Context, gives: Boolean): Intent = Intent(ctx, JoinActivity::class.java).putExtra(EXTRA_SHOW, true).putExtra(EXTRA_GIVES, gives)

        /** 粘贴来的二维码内容，和扫到一样处理 */
        fun ticket(ctx: Context, text: String): Intent = Intent(ctx, JoinActivity::class.java).putExtra(EXTRA_TICKET, text)
    }
}
