/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 扫码以后两台设备之间说的话。与 Windows 端 JoinFlow.cs 一致。
 *
 *   双方      hello {v, name, plat}
 *   给的一方  allow {code, relay, method}  或 deny
 *   加入的    joined {ok}
 *   加入的    want {kind}                  要不要搬设置；不搬就直接 bye
 *   给的一方  pack {size, sha}             或 nopack {why}
 *   加入的    get {at}  → 给的一方 part {at} + 内容，直到收完
 *   加入的    bye
 */
package org.fcitx.fcitx5.android.ifboard.clipsync

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

internal object JoinFlow {
    const val VERSION = 1
    /** 同一种设备之间：整份备份 */
    const val FULL = "full"
    /** 手机和电脑之间：两边都有的那些 */
    const val SHARED = "shared"

    /** 等用户点「允许」 */
    const val DECIDE_MS = 3 * 60_000L
    /** 等用户决定搬不搬设置 */
    private const val THINK_MS = 10 * 60_000L
    /** 对方打包词库、部署都要时间 */
    private const val PACK_MS = 3 * 60_000L
    private const val PART_MS = 60_000L
    const val PART = 512 * 1024
    private const val MAX_LAN = 64L * 1024 * 1024
    private const val MAX_RELAY = 15L * 1024 * 1024

    class Invite(val code: String, val relay: String?, val method: String)

    class Lost : IOException("连接断开了")

    fun hello(name: String) = ClipMessage.of("hello", "v" to VERSION, "name" to name, "plat" to "android")

    fun limit(s: JoinSession) = if (s.viaRelay) MAX_RELAY else MAX_LAN

    // ---------------------------------------------------------------- 给配对信息的一方

    suspend fun deny(s: JoinSession) {
        runCatching { s.send(ClipMessage.of("deny")) }
        s.close()
    }

    /** 返回对方有没有加入成功 */
    suspend fun allow(s: JoinSession, invite: Invite): Boolean {
        s.send(ClipMessage.of("allow", "code" to invite.code, "relay" to invite.relay, "method" to invite.method))
        val m = s.recv(DECIDE_MS) ?: throw Lost()
        return m.op == "joined" && m.long("ok") == 1L
    }

    /** 对方要设置就给，直到它说 bye 或断开。返回搬了没有。[build] 和 [onProgress] 都在后台线程上叫 */
    suspend fun serve(
        s: JoinSession, build: suspend (kind: String, limit: Long) -> File, onProgress: (Int) -> Unit
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { serveBlocking(s, build, onProgress) }

    private suspend fun serveBlocking(
        s: JoinSession, build: suspend (kind: String, limit: Long) -> File, onProgress: (Int) -> Unit
    ): Boolean {
        var file: File? = null
        var done = false
        try {
            while (true) {
                val m = s.recv(THINK_MS) ?: return done
                when (m.op) {
                    "want" -> {
                        file?.delete()
                        file = null
                        onProgress(0)
                        val why = try {
                            // 整份的只给同一种设备：别的设备读不了
                            val kind = if (m.str("kind") == FULL && s.peerPlat == "android") FULL else SHARED
                            val f = build(kind, limit(s))
                            file = f
                            check(f.length() in 1..limit(s)) { tooBig(f.length(), s) }
                            null
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            e.message ?: "没有打包成功"
                        }
                        val f = file
                        if (why == null && f != null) s.send(ClipMessage.of("pack", "size" to f.length(), "sha" to sha256(f)))
                        else {
                            f?.delete()
                            file = null
                            s.send(ClipMessage.of("nopack", "why" to why))
                        }
                    }
                    "get" -> {
                        val f = file ?: return done
                        val at = m.long("at")
                        if (at !in 0 until f.length()) return done
                        val part = ByteArray(minOf(PART.toLong(), f.length() - at).toInt())
                        RandomAccessFile(f, "r").use { it.seek(at); it.readFully(part) }
                        s.send(ClipMessage.of("part", "at" to at, body = part))
                        onProgress(((at + part.size) * 100 / f.length()).toInt())
                        if (at + part.size == f.length()) done = true
                    }
                    "bye" -> return done
                    else -> {} // 以后的版本多说的话
                }
            }
        } catch (_: IOException) {
            return done
        } finally {
            file?.delete()
            s.close()
        }
    }

    private fun tooBig(size: Long, s: JoinSession) =
        "设置和词库一共 ${size / 1_048_576} MB，" + if (s.viaRelay) "太大了。两台设备连同一个 Wi-Fi 再试" else "太大了，请用「备份到文件」搬"

    // ---------------------------------------------------------------- 加入的一方

    /** 等对方点「允许」；对方拒绝时返回 null */
    suspend fun awaitInvite(s: JoinSession): Invite? {
        val m = s.recv(DECIDE_MS + 15_000) ?: throw Lost()
        if (m.op != "allow") return null
        val code = m.str("code")?.takeIf { PairingCode.parse(it) != null } ?: return null
        val relay = m.str("relay")?.let { ClipRelay.normalize(it) }?.let { ClipRelay.web(it) }
        return Invite(code, relay, m.str("method").orEmpty())
    }

    suspend fun joined(s: JoinSession, ok: Boolean) = s.send(ClipMessage.of("joined", "ok" to if (ok) 1 else 0))

    suspend fun fetch(s: JoinSession, kind: String, dest: File, onProgress: (Int) -> Unit) {
        s.send(ClipMessage.of("want", "kind" to kind))
        val head = s.recv(PACK_MS) ?: throw Lost()
        if (head.op != "pack") throw IOException(head.str("why") ?: "那台设备没有给设置")
        val size = head.long("size")
        if (size !in 1..limit(s)) throw IOException("收到的内容不对")
        val sha = MessageDigest.getInstance("SHA-256")
        dest.outputStream().buffered().use { out ->
            var at = 0L
            while (at < size) {
                s.send(ClipMessage.of("get", "at" to at))
                val m = s.recv(PART_MS) ?: throw Lost()
                if (m.op != "part" || m.long("at") != at || m.body.isEmpty() || at + m.body.size > size) throw IOException("收到的内容不对")
                sha.update(m.body)
                out.write(m.body)
                at += m.body.size
                onProgress((at * 100 / size).toInt())
            }
        }
        if (hex(sha.digest()) != head.str("sha")) throw IOException("收到的内容不完整，请再试一次")
    }

    suspend fun bye(s: JoinSession) {
        runCatching { s.send(ClipMessage.of("bye")) }
        // 中转是排队发的，马上断开这句就丢了
        if (s.viaRelay) kotlinx.coroutines.delay(300)
        s.close()
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return hex(md.digest())
    }
}
