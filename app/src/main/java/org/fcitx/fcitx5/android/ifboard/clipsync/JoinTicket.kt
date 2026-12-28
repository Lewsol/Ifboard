/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 二维码里的「通行证」。与 Windows 端 JoinTicket.cs 一致。
 */
package org.fcitx.fcitx5.android.ifboard.clipsync

import org.fcitx.fcitx5.android.ifboard.IfboardHttp

/**
 * 通行证里没有配对码，只有一把用一次就作废的临时钥匙，和显示它的那台设备的地址：
 *
 *   ifboard://join?v=1&k=<24 位临时钥匙>&r=g&t=<过期时间，unix 分钟>&a=<ip:端口,…>&w=<中转域名>
 *
 * r=g：显示的那台给配对信息；r=j：显示的那台想加入。
 * 过期、用过一次或关掉页面，显示的那台就不再应答，截图留着也没用；t 只用来给出准确的提示。
 * 拿着它的人还要等有配对信息的那台点「允许」，配对码才会在加密通道里传过去。
 */
class JoinTicket(
    val secret: ByteArray,
    /** 显示通行证的这台给配对信息（false 是它想加入） */
    val gives: Boolean,
    val expiresMin: Long,
    val lan: List<Pair<String, Int>>,
    /** 中转的网页地址（https://…）；只在用 Cloudflare 时有。自建中继的地址里有访问密钥，不放进来 */
    val relay: String?
) {
    val keys: ClipSyncKeys by lazy { ClipSyncKeys.fromSecret(secret) }

    fun expired(nowMs: Long) = nowMs / 60_000 >= expiresMin

    fun text(): String = buildString {
        append(PREFIX).append("v=").append(VERSION)
        append("&k=").append(PairingCode.format(secret).replace("-", ""))
        append("&r=").append(if (gives) 'g' else 'j')
        append("&t=").append(expiresMin)
        if (lan.isNotEmpty()) append("&a=").append(lan.joinToString(",") { "${it.first}:${it.second}" })
        relay?.let { append("&w=").append(it.removePrefix("https://")) }
    }

    sealed class Parsed {
        class Ok(val ticket: JoinTicket) : Parsed()
        /** 更新的版本做的码，这一版看不懂 */
        object TooNew : Parsed()
        object Broken : Parsed()
    }

    companion object {
        const val PREFIX = "ifboard://join?"
        const val VERSION = 1
        const val VALID_MIN = 5L
        const val MAX_LAN = 4

        fun looksLike(text: String) = SyncInvite.clean(text).startsWith(PREFIX, ignoreCase = true)

        fun parse(text: String): Parsed {
            val s = SyncInvite.clean(text)
            if (!s.startsWith(PREFIX, ignoreCase = true)) return Parsed.Broken
            val q = s.substring(PREFIX.length).split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val v = q["v"]?.toIntOrNull() ?: return Parsed.Broken
            if (v > VERSION) return Parsed.TooNew
            val secret = q["k"]?.let { PairingCode.parse(it) } ?: return Parsed.Broken
            val gives = when (q["r"]) { "g" -> true; "j" -> false; else -> return Parsed.Broken }
            val t = q["t"]?.toLongOrNull() ?: return Parsed.Broken
            // 只连局域网里的地址，别人造的码不能让手机去连外面的机器
            val lan = q["a"].orEmpty().split(',').mapNotNull { a ->
                val host = a.substringBeforeLast(':', "")
                val port = a.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return@mapNotNull null
                if (isPrivateIp(host)) host to port else null
            }.take(MAX_LAN)
            val relay = q["w"]?.takeIf { it.isNotEmpty() }?.let { ClipRelay.normalize("https://$it") }?.let { ClipRelay.web(it) }
                ?.takeIf { it.startsWith("https://") && !SyncInvite.isSelfHosted(it) }
            if (lan.isEmpty() && relay == null) return Parsed.Broken
            return Parsed.Ok(JoinTicket(secret, gives, t, lan, relay))
        }

        private val ipv4 = Regex("\\d{1,3}(\\.\\d{1,3}){3}")

        internal fun isPrivateIp(host: String): Boolean {
            if (!ipv4.matches(host)) return false
            val b = host.split('.').map { it.toInt() }
            return b.all { it <= 255 } && b[0] != 127 && b[0] != 0 && IfboardHttp.isLanHost(host)
        }
    }
}
