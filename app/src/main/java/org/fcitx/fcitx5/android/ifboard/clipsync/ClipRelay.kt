package org.fcitx.fcitx5.android.ifboard.clipsync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.fcitx.fcitx5.android.ifboard.IfboardHttp
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Cloudflare 中转（cloudflare/relay）：一条 WebSocket，按配对码派生的房间号与其他设备互通。
 * 只收发密文（ClipSyncCrypto.seal(enc, …)），中转本身看不到内容。
 *
 *   wss://<中转地址>/v1/<room>?dev=<设备号>
 *   二进制帧 = 一条加密消息；文本 "ping" → "pong" 保活（由中转运行时直接应答，不计费）。
 */
internal class ClipRelay(
    private val scope: CoroutineScope,
    /** replay = 刚连上时中转补发的旧内容（收到 "replayed" 之前），调用方据此判断是否比本机剪贴板更新 */
    private val onMessage: (ByteArray, Boolean) -> Unit,
    /** 中转发来文本 "files"：别的设备刚写入了文件存储（词库 / 设置） */
    private val onFilesChanged: () -> Unit,
    /** 中转发来文本 "xfer <xid>"：有设备经云中转给本机发了文件 */
    private val onXferNotice: (String) -> Unit,
    /** 中转发来文本 "pins"：别的设备改了剪贴板固定条目 */
    private val onPinsChanged: () -> Unit,
    private val onStateChanged: (connected: Boolean, unexpected: Boolean) -> Unit,
    /** 别的设备留下的内容都补完了：可以把本机没发出去的补发出去 */
    private val onReplayed: () -> Unit = {},
    private val isForeground: () -> Boolean = { true }
) {
    companion object {
        /** 单条密文上限（与中转一致）；更大的内容走局域网 */
        const val MAX_MSG = 1024 * 1024
        private const val PING_FG_MS = 45_000L
        /** 键盘收起仅后台保活时心跳放慢，减少蜂窝无线电唤醒；弹键盘会立刻发 sync 验活 */
        private const val PING_BG_MS = 90_000L
        private const val DEAD_FG_MS = 120_000L
        private const val DEAD_BG_MS = 210_000L
        private const val CONNECT_TIMEOUT_MS = 5_000L
        /** 发出 "sync" 后这么久没收到 "replayed"，说明连接已死（熄屏、切网后常见）：断开重连 */
        private const val SYNC_TIMEOUT_MS = 4_000L
        /** 发出内容后等中转应答的时间：基数，另按每秒 50 KB 加上传完的时间 */
        private const val CONFIRM_TIMEOUT_MS = 8_000L

        private val http by lazy {
            IfboardHttp.shared.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }

        /** 用户填的地址（https://… 或 wss://…，可省略协议）→ 规范化的 wss 基址；不合法返回 null */
        fun normalize(raw: String?): String? {
            val s = raw?.trim()?.ifEmpty { null } ?: return null
            // 输入法会把句首变成大写（Https://），所以不分大小写
            val scheme = s.substringBefore("://", "").lowercase()
            val rest = if ("://" in s) s.substringAfter("://") else s
            val web = when (scheme) {
                "", "https", "wss" -> "https://$rest"
                "http", "ws" -> "http://$rest"
                else -> return null
            }
            val url = web.toHttpUrlOrNull() ?: return null
            // 不加密的地址只许是局域网里的
            if (!url.isHttps && !org.fcitx.fcitx5.android.ifboard.IfboardHttp.isLanHost(url.host)) return null
            // 从浏览器复制时常带着 /health：检查页不是地址的一部分
            val path = url.encodedPath.trimEnd('/').removeSuffix("/health").trimEnd('/')
            if ("/ifboard/" in path && !SyncInvite.isSelfHosted(path)) return null
            val host = if (':' in url.host) "[${url.host}]" else url.host
            val port = if (url.port == okhttp3.HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
            return (if (url.isHttps) "wss://" else "ws://") + host + port + path
        }

        /** 规范化后的地址换成网页用的 https:// 写法 */
        fun web(normalized: String): String = "http" + normalized.removePrefix("ws")
    }

    private class Conn(val endpoint: String) {
        @Volatile var ws: WebSocket? = null
        @Volatile var open = false
        @Volatile var closed = false
        @Volatile var lastRecvMs = System.currentTimeMillis()
        @Volatile var replaying = true
        var syncCheck: Job? = null
        val opened = CompletableDeferred<Boolean>()
        var pinger: Job? = null

        private var pings = 0L
        private var pongs = 0L
        private val waiting = ArrayList<Pair<Long, CompletableDeferred<Boolean>>>()

        /** 发一个 ping；返回的等到它的 pong 才完成 */
        @Synchronized
        fun ping(): CompletableDeferred<Boolean> {
            val d = CompletableDeferred<Boolean>()
            if (ws?.send("ping") != true) return d.apply { complete(false) }
            waiting += ++pings to d
            return d
        }

        @Synchronized
        fun pong() {
            pongs++
            waiting.removeAll { (n, d) -> (n <= pongs).also { if (it) d.complete(true) } }
        }

        @Synchronized
        fun gone() {
            waiting.forEach { it.second.complete(false) }
            waiting.clear()
        }
    }

    @Volatile
    private var conn: Conn? = null

    val isConnected: Boolean get() = conn?.open == true

    /** 中转还在补发（没连着时为 false） */
    val isReplaying: Boolean get() = conn?.let { it.open && it.replaying } == true

    /** 保证连到这个地址（地址变了就重连）；已连上时什么也不做 */
    @Synchronized
    fun ensure(base: String, room: String, dev: String) {
        val endpoint = "$base/v1/$room?dev=$dev"
        conn?.let { c ->
            if (c.endpoint == endpoint && !c.closed) return
            close(c)
        }
        val c = Conn(endpoint)
        conn = c
        val req = runCatching { Request.Builder().url(endpoint.replaceFirst("ws", "http")).build() }.getOrElse {
            Timber.w("clip relay: bad url")
            c.closed = true
            c.opened.complete(false)
            return
        }
        c.ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@ClipRelay) {
                    if (c.closed) {
                        runCatching { webSocket.close(1000, null) }
                        return
                    }
                    c.open = true
                    c.lastRecvMs = System.currentTimeMillis()
                    c.opened.complete(true)
                    c.pinger = scope.launch {
                        while (isActive && !c.closed) {
                            delay(if (isForeground()) PING_FG_MS else PING_BG_MS)
                            if (c.closed) break
                            val deadMs = if (isForeground()) DEAD_FG_MS else DEAD_BG_MS
                            if (System.currentTimeMillis() - c.lastRecvMs > deadMs) {
                                Timber.i("clip relay: no pong, reconnect")
                                webSocket.cancel()
                                break
                            }
                            c.ping()
                        }
                    }
                }
                Timber.i("clip relay: connected")
                onStateChanged(true, false)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (conn !== c) return
                c.lastRecvMs = System.currentTimeMillis()
                if (bytes.size in 1..MAX_MSG) runCatching { onMessage(bytes.toByteArray(), c.replaying) }
                    .onFailure { Timber.w(it, "clip relay: handle message failed") }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (conn !== c) return
                c.lastRecvMs = System.currentTimeMillis()
                if (text == "pong") {
                    c.pong()
                } else if (text == "replayed") {
                    c.replaying = false
                    c.syncCheck?.cancel()
                    runCatching(onReplayed).onFailure { Timber.w(it, "clip relay: replayed callback failed") }
                } else if (text == "files") {
                    runCatching(onFilesChanged).onFailure { Timber.w(it, "clip relay: files callback failed") }
                } else if (text == "pins") {
                    runCatching(onPinsChanged).onFailure { Timber.w(it, "clip relay: pins callback failed") }
                } else if (text.startsWith("xfer ")) {
                    runCatching { onXferNotice(text.removePrefix("xfer ").trim()) }
                        .onFailure { Timber.w(it, "clip relay: xfer callback failed") }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish(c, "closed $code")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(c, "failure ${t.javaClass.simpleName} ${response?.code ?: ""}")
            }
        })
    }

    private fun finish(c: Conn, why: String) {
        val notifyUnexpected: Boolean
        synchronized(this) {
            if (c.closed) return
            c.closed = true
            val wasCurrent = conn === c
            c.open = false
            c.pinger?.cancel()
            c.syncCheck?.cancel()
            c.opened.complete(false)
            c.gone()
            if (wasCurrent) conn = null
            notifyUnexpected = wasCurrent
        }
        Timber.i("clip relay: %s", why)
        if (notifyUnexpected) onStateChanged(false, true)
    }

    /**
     * 补收并检验连接：已连上时请中转重新补发（"sync"），几秒内没有回应就当连接已死，断开后重连
     * （重连时中转会自动补发）；没连上时什么也不做，由调用方 ensure。
     */
    fun syncOrReconnect() {
        val c = conn ?: return
        if (!c.open || c.closed) return
        c.replaying = true
        if (c.ws?.send("sync") != true) {
            c.ws?.cancel()
            return
        }
        c.syncCheck?.cancel()
        c.syncCheck = scope.launch {
            delay(SYNC_TIMEOUT_MS)
            if (c.replaying && !c.closed) {
                Timber.i("clip relay: sync timeout, reconnect")
                c.ws?.cancel() // 触发 onFailure → finish → 由 ClipSync 重连
            }
        }
    }

    /** 等连接建立（最多几秒）；已连上立即返回 true */
    suspend fun awaitOpen(): Boolean {
        val c = conn ?: return false
        if (c.open) return true
        if (c.closed) return false
        return withTimeoutOrNull(CONNECT_TIMEOUT_MS) { c.opened.await() } == true
    }

    /**
     * 发送一条密文，等到中转应答才算送达；未连上、超过上限或连接其实已断都返回 false。
     * 只看 send 的返回值不行：刚切网、刚亮屏时连接早断了，写进去也不报错，内容就悄悄丢了。
     */
    suspend fun send(sealed: ByteArray): Boolean {
        if (sealed.size > MAX_MSG) return false
        val c = conn ?: return false
        if (!c.open) return false
        if (c.ws?.send(sealed.toByteString()) != true) return false
        val ok = withTimeoutOrNull(CONFIRM_TIMEOUT_MS + sealed.size / 50) { c.ping().await() }
        if (ok == null) {
            Timber.i("clip relay: no answer after send, reconnect")
            c.ws?.cancel()
        }
        return ok == true
    }

    @Synchronized
    fun close() {
        conn?.let { close(it) }
        conn = null
    }

    private fun close(c: Conn) {
        if (c.closed) return
        c.closed = true
        val wasOpen = c.open
        c.open = false
        c.pinger?.cancel()
        c.syncCheck?.cancel()
        c.opened.complete(false)
        c.gone()
        runCatching { c.ws?.close(1000, null) }
        if (wasOpen) onStateChanged(false, false)
    }
}
