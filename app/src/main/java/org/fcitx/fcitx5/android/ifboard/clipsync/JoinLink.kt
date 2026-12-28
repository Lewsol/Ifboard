/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 扫码配对用的临时加密通道。与 Windows 端 JoinLink.cs 一致。
 *
 * 显示通行证的是服务端 S，扫它的是客户端 C，用通行证里的临时钥匙走和剪贴板同步一样的握手（[ClipHandshake]）。
 *  · 局域网：TCP，每帧 4 字节大端长度 + 内容，端口临时开、用完就关。
 *  · 中转：临时钥匙派生的房间，每帧一条二进制消息 = 类型(1) + 连接号(8) + 内容。类型 0 是 C 说「我来了」，1 是内容。
 *    中转会补发每台设备的最后一条，靠连接号认出不是这一次的。
 */
package org.fcitx.fcitx5.android.ifboard.clipsync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.fcitx.fcitx5.android.ifboard.IfboardHttp
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 一条能收发整帧的线路 */
internal interface JoinPipe {
    val viaRelay: Boolean
    suspend fun send(frame: ByteArray)
    /** 断开时返回 null */
    suspend fun recv(): ByteArray?
    fun close()
}

internal class SocketPipe(private val socket: Socket, scope: CoroutineScope) : JoinPipe {
    override val viaRelay = false
    private val out = DataOutputStream(socket.getOutputStream().buffered())
    private val frames = Channel<ByteArray>(4)
    private val writing = Mutex()

    init {
        socket.tcpNoDelay = true
        scope.launch(Dispatchers.IO) {
            try {
                val input = DataInputStream(socket.getInputStream().buffered())
                while (true) {
                    val n = input.readInt()
                    if (n < 4 || n > JoinLink.MAX_FRAME) break
                    frames.send(ByteArray(n).also { input.readFully(it) })
                }
            } catch (_: IOException) {
            } finally {
                // 对方断开前发来的还要能读完，所以这里不是 cancel
                frames.close()
                runCatching { socket.close() }
            }
        }
    }

    override suspend fun send(frame: ByteArray) = withContext(Dispatchers.IO) {
        writing.withLock {
            out.writeInt(frame.size)
            out.write(frame)
            out.flush()
        }
    }

    fun owns(s: Socket) = s === socket

    override suspend fun recv(): ByteArray? = frames.receiveCatching().getOrNull()

    /** 用 cancel：对方还在发的话，上面的读取会停在放不进去或者正要放的地方，只 close 会一直停着或抛出错误 */
    override fun close() {
        runCatching { socket.close() }
        frames.cancel()
    }
}

/** 连到中转临时房间的一条 WebSocket；测试里换成假的 */
internal interface RelayLine {
    /** 断开时返回 null */
    suspend fun recv(): ByteArray?
    fun send(frame: ByteArray): Boolean
    fun close()
}

private class WebSocketLine private constructor() : WebSocketListener(), RelayLine {
    /** 连接可能在 newWebSocket 返回之前就失败了，那时这里还是空的 */
    @Volatile
    private var ws: WebSocket? = null
    private val opened = CompletableDeferred<Boolean>()
    private val frames = Channel<ByteArray>(Channel.UNLIMITED)

    override fun onOpen(webSocket: WebSocket, response: Response) {
        opened.complete(true)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        frames.trySend(bytes.toByteArray())
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = close()

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = close()

    override suspend fun recv(): ByteArray? = frames.receiveCatching().getOrNull()

    override fun send(frame: ByteArray): Boolean = ws?.send(frame.toByteString()) == true

    override fun close() {
        opened.complete(false)
        frames.close()
        ws?.close(1000, null)
    }

    companion object {
        private val http: OkHttpClient by lazy {
            IfboardHttp.shared.newBuilder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS).build()
        }

        suspend fun open(relay: String, room: String): RelayLine? {
            // 设备号也是临时的，中转看不出是哪台设备
            val dev = "j" + ClipSyncCrypto.randomBytes(8).joinToString("") { "%02x".format(it) }
            val req = runCatching { Request.Builder().url("$relay/v1/$room?dev=$dev").build() }.getOrNull() ?: return null
            val line = WebSocketLine()
            line.ws = http.newWebSocket(req, line)
            try {
                if (withTimeoutOrNull(10_000) { line.opened.await() } == true) return line
            } catch (e: CancellationException) {
                line.close()
                throw e
            }
            line.close()
            return null
        }
    }
}

/** 房间里的一次连接 */
private class RelayPipe(private val line: RelayLine, private val id: ByteArray) : JoinPipe {
    override val viaRelay = true
    private val frames = Channel<ByteArray>(Channel.UNLIMITED)

    fun accept(frame: ByteArray): Boolean {
        if (frame.size <= HEAD || frame[0] != DATA || !frame.copyOfRange(1, HEAD).contentEquals(id)) return false
        frames.trySend(frame.copyOfRange(HEAD, frame.size))
        return true
    }

    override suspend fun send(frame: ByteArray) {
        if (!line.send(byteArrayOf(DATA) + id + frame)) throw IOException("relay closed")
    }

    override suspend fun recv(): ByteArray? = frames.receiveCatching().getOrNull()

    /** 只结束这一次；线路由开它的人关 */
    override fun close() {
        frames.close()
    }

    companion object {
        const val OPEN: Byte = 0
        const val DATA: Byte = 1
        const val HEAD = 9
    }
}

/** 握手完成的通道，之后每条都是加密的 [ClipMessage] */
internal class JoinSession(
    private val pipe: JoinPipe,
    private val channel: SecureChannel,
    /** 两边显示同一个 4 位数字，用来核对连上的是不是眼前这台 */
    val code: String,
    private val onClose: () -> Unit
) {
    val viaRelay get() = pipe.viaRelay
    lateinit var peer: ClipMessage
        internal set
    val peerName: String get() = peer.str("name")?.filter { !it.isISOControl() }?.trim()?.take(40)?.ifEmpty { null } ?: "另一台设备"
    val peerPlat: String get() = peer.str("plat").orEmpty()
    private val sending = Mutex()

    suspend fun send(m: ClipMessage) = sending.withLock { pipe.send(channel.seal(m.encode())) }

    /** 断开、超时或解不开时返回 null，通道不能再用 */
    suspend fun recv(timeoutMs: Long): ClipMessage? {
        val frame = withTimeoutOrNull(timeoutMs) { pipe.recv() } ?: return null
        return channel.open(frame)?.let { ClipMessage.decode(it) } ?: null.also { close() }
    }

    fun close() {
        pipe.close()
        onClose()
    }
}

internal object JoinLink {
    /** 中转单条上限 1 MiB，两条路用一样的大小 */
    const val MAX_FRAME = 1024 * 1024
    private const val STEP_MS = 10_000L

    /** 局域网里谁都能连上来乱发。没料到的错误只该结束那一次连接，没人接住的话整个应用（连同键盘）都会退出 */
    private fun newScope() = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Timber.w(e, "join link failed") }
    )

    private class Shaken(val channel: SecureChannel, val code: String)

    private fun shaken(auth: ByteArray, z: ByteArray, a: ByteArray, b: ByteArray, server: Boolean): Shaken {
        val (c2s, s2c) = ClipHandshake.sessionKeys(auth, z, a, b)
        z.fill(0)
        val h = ClipSyncKeys.hmac(c2s, "code".toByteArray())
        val n = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        val ch = if (server) SecureChannel(s2c, c2s) else SecureChannel(c2s, s2c)
        c2s.fill(0)
        s2c.fill(0)
        return Shaken(ch, "%04d".format(java.util.Locale.ROOT, n % 10_000))
    }

    private suspend fun JoinPipe.next() = withTimeoutOrNull(STEP_MS) { recv() }

    private fun ByteArray.starts(magic: ByteArray) = size >= 4 && copyOf(4).contentEquals(magic)

    /** S：先发 A。对方没有同一张通行证时返回 null */
    private suspend fun serve(pipe: JoinPipe, auth: ByteArray): Shaken? {
        val kp = ClipHandshake.newKeyPair()
        val a = ClipHandshake.MAGIC_S + ClipHandshake.encodePub(kp) + ClipSyncCrypto.randomBytes(16)
        pipe.send(a)
        val b = pipe.next() ?: return null
        if (b.size != ClipHandshake.B_LEN || !b.starts(ClipHandshake.MAGIC_C)) return null
        val mac = ClipHandshake.macC(auth, a, b.copyOf(b.size - 32))
        if (!MessageDigest.isEqual(mac, b.copyOfRange(b.size - 32, b.size))) return null
        val z = runCatching { ClipHandshake.agree(kp, b.copyOfRange(4, 4 + ClipHandshake.PUB_LEN)) }.getOrNull() ?: return null
        pipe.send(ClipHandshake.MAGIC_K + ClipHandshake.macS(auth, a, b))
        return shaken(auth, z, a, b, server = true)
    }

    /** C：[a] 是对方发来的第一帧 */
    private suspend fun answer(pipe: JoinPipe, a: ByteArray, auth: ByteArray): Shaken? {
        if (a.size != ClipHandshake.A_LEN || !a.starts(ClipHandshake.MAGIC_S)) return null
        val kp = ClipHandshake.newKeyPair()
        val head = ClipHandshake.MAGIC_C + ClipHandshake.encodePub(kp) + ClipSyncCrypto.randomBytes(16)
        val b = head + ClipHandshake.macC(auth, a, head)
        pipe.send(b)
        val k = pipe.next() ?: return null
        if (k.size != ClipHandshake.K_LEN || !k.starts(ClipHandshake.MAGIC_K) ||
            !MessageDigest.isEqual(k.copyOfRange(4, 36), ClipHandshake.macS(auth, a, b))
        ) return null
        val z = runCatching { ClipHandshake.agree(kp, a.copyOfRange(4, 4 + ClipHandshake.PUB_LEN)) }.getOrNull() ?: return null
        return shaken(auth, z, a, b, server = false)
    }

    /** 这台设备在局域网里的地址，不要移动网络和 VPN 的 */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.name.lowercase().let { n -> SKIP.none(n::startsWith) } }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
            .filter { JoinTicket.isPrivateIp(it) }.distinct()
    }.getOrDefault(emptyList())

    private val SKIP = listOf("rmnet", "ccmni", "tun", "ppp", "dummy", "pdp")

    /** 显示通行证的一方：开门等对方来，只接待第一个握手成功的 */
    class Host(
        private val secret: ByteArray,
        private val gives: Boolean,
        private val me: ClipMessage,
        private val relay: String?,
        private val addresses: List<String> = localAddresses(),
        private val openLine: suspend (String, String) -> RelayLine? = { r, room -> WebSocketLine.open(r, room) }
    ) {
        private val scope = newScope()
        private val keys = ClipSyncKeys.fromSecret(secret)
        private val server = ServerSocket(0, 16)
        private val arrived = CompletableDeferred<JoinSession?>()
        private val busy = AtomicInteger()
        private var relayJob: Job? = null

        fun ticket(nowMs: Long = System.currentTimeMillis()) = JoinTicket(
            secret, gives, nowMs / 60_000 + JoinTicket.VALID_MIN,
            addresses.take(JoinTicket.MAX_LAN).map { it to server.localPort }, relay
        )

        /** 等人来，[validMs] 之后通行证作废。没人来返回 null */
        suspend fun await(validMs: Long = JoinTicket.VALID_MIN * 60_000): JoinSession? {
            scope.launch { acceptLoop() }
            if (relay != null) relayJob = scope.launch { relayLoop(relay) }
            val s = try {
                withTimeoutOrNull(validMs) { arrived.await() }
            } catch (e: CancellationException) {
                close()
                throw e
            }
            // 时间到的同时刚好有人进来：按过期算
            if (s == null && !arrived.complete(null)) arrived.await()?.close()
            runCatching { server.close() }
            if (s == null || !s.viaRelay) relayJob?.cancel()
            if (s == null) close()
            return s
        }

        private suspend fun acceptLoop() {
            while (scope.isActive) {
                val socket = try { server.accept() } catch (_: IOException) { return }
                if (busy.incrementAndGet() > MAX_BUSY) {
                    busy.decrementAndGet()
                    runCatching { socket.close() }
                    continue
                }
                scope.launch {
                    try {
                        welcome(SocketPipe(socket, scope))
                    } catch (_: IOException) {
                        runCatching { socket.close() } // 刚连上就断了
                    } finally {
                        busy.decrementAndGet()
                    }
                }
            }
        }

        private suspend fun relayLoop(relay: String) {
            while (!arrived.isCompleted) {
                val line = openLine(relay, keys.room)
                if (line == null) {
                    delay(3000)
                    continue
                }
                try {
                    var pipe: RelayPipe? = null
                    var talk: Job? = null
                    var id = ByteArray(0)
                    while (true) {
                        val f = line.recv() ?: break
                        if (f.size == RelayPipe.HEAD && f[0] == RelayPipe.OPEN) {
                            val now = f.copyOfRange(1, RelayPipe.HEAD)
                            if (now.contentEquals(id) || arrived.isCompleted) continue
                            id = now
                            pipe?.close()
                            talk?.cancel()
                            val p = RelayPipe(line, now)
                            pipe = p
                            talk = scope.launch { welcome(p) }
                        } else pipe?.accept(f)
                    }
                    pipe?.close()
                } finally {
                    line.close()
                }
                delay(1000)
            }
        }

        private suspend fun welcome(pipe: JoinPipe) {
            var ok = false
            try {
                val shaken = serve(pipe, keys.auth) ?: return
                val s = JoinSession(pipe, shaken.channel, shaken.code) { scope.cancel() }
                s.peer = s.recv(STEP_MS)?.takeIf { it.op == "hello" } ?: return
                if (arrived.isCompleted) return
                s.send(me)
                ok = arrived.complete(s)
            } catch (_: IOException) {
            } finally {
                if (!ok) pipe.close()
            }
        }

        fun close() {
            arrived.complete(null)
            runCatching { server.close() }
            scope.cancel()
        }

        private companion object {
            const val MAX_BUSY = 8
        }
    }

    /** 扫到通行证的一方：先试局域网，再试中转。都连不上返回 null */
    suspend fun connect(
        ticket: JoinTicket,
        me: ClipMessage,
        openLine: suspend (String, String) -> RelayLine? = { r, room -> WebSocketLine.open(r, room) }
    ): JoinSession? {
        val scope = newScope()
        var s: JoinSession? = null
        try {
            s = lan(ticket, me, scope) ?: relay(ticket, me, scope, openLine)
            return s
        } finally {
            if (s == null) scope.cancel()
        }
    }

    private suspend fun greet(pipe: JoinPipe, a: ByteArray, ticket: JoinTicket, me: ClipMessage, onClose: () -> Unit): JoinSession? {
        try {
            val shaken = answer(pipe, a, ticket.keys.auth) ?: return null
            val s = JoinSession(pipe, shaken.channel, shaken.code, onClose)
            s.send(me)
            s.peer = s.recv(STEP_MS)?.takeIf { it.op == "hello" } ?: return null
            return s
        } catch (_: IOException) {
            return null
        }
    }

    private suspend fun lan(ticket: JoinTicket, me: ClipMessage, scope: CoroutineScope): JoinSession? {
        if (ticket.lan.isEmpty()) return null
        val first = Channel<Pair<SocketPipe, ByteArray>>(Channel.UNLIMITED)
        val sockets = ticket.lan.map { Socket() }
        val tries = ticket.lan.mapIndexed { i, (host, port) ->
            scope.launch {
                try {
                    sockets[i].connect(InetSocketAddress(host, port), 3000)
                    val pipe = SocketPipe(sockets[i], scope)
                    pipe.next()?.let { first.send(pipe to it) }
                } catch (_: IOException) {
                }
            }
        }
        scope.launch {
            tries.forEach { it.join() }
            first.close()
        }
        val (pipe, a) = withTimeoutOrNull(4000) { first.receiveCatching().getOrNull() } ?: return null.also {
            sockets.forEach { runCatching { it.close() } }
        }
        tries.forEach { it.cancel() }
        val s = greet(pipe, a, ticket, me) { scope.cancel() }
        if (s == null) pipe.close()
        // 别的地址多半是同一台设备的另一张网卡，留一条就够
        sockets.forEach { if (!pipe.owns(it) || s == null) runCatching { it.close() } }
        return s
    }

    private suspend fun relay(
        ticket: JoinTicket, me: ClipMessage, scope: CoroutineScope, openLine: suspend (String, String) -> RelayLine?
    ): JoinSession? {
        val relay = ticket.relay ?: return null
        val line = openLine(relay, ticket.keys.room) ?: return null
        val id = ClipSyncCrypto.randomBytes(8)
        val pipe = RelayPipe(line, id)
        scope.launch {
            try {
                while (true) pipe.accept(line.recv() ?: break)
            } finally {
                pipe.close()
                line.close()
            }
        }
        line.send(byteArrayOf(RelayPipe.OPEN) + id)
        val a = pipe.next()
        val s = a?.let { greet(pipe, it, ticket, me) { scope.cancel() } }
        if (s == null) line.close()
        return s
    }
}
